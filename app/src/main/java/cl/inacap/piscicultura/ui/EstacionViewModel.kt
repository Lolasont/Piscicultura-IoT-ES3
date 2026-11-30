package cl.inacap.piscicultura.ui

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cl.inacap.piscicultura.data.local.PisciculturaDatabase
import cl.inacap.piscicultura.data.local.RoomTelemetryLocalDataSource
import cl.inacap.piscicultura.data.repository.EstacionRepository
import cl.inacap.piscicultura.data.repository.MqttTelemetryRecord
import cl.inacap.piscicultura.domain.Protocol
import cl.inacap.piscicultura.mqtt.MqttConfig
import cl.inacap.piscicultura.mqtt.MqttConfigStorage
import cl.inacap.piscicultura.mqtt.MqttManager
import cl.inacap.piscicultura.security.HmacCrypto
import cl.inacap.piscicultura.security.HmacKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * ViewModel para el Panel de Control (Estación de Monitoreo) sobre TLS 8883 + HMAC-SHA256 + Room.
 * - Habilita controles únicamente con clave HMAC válida y telemetría en vivo firmada,
 *   con boot_session activa y timestamp_ms dentro de la ventana NTP (±60 s).
 * - /estado LWT se mantiene solo como señal orientativa y nunca habilita controles por sí sola.
 * - Persiste lotes en Room por reading_id antes de publicar /sync/ack firmado (QoS 1, sin retain).
 */
class EstacionViewModel(application: Application) : AndroidViewModel(application) {

    data class CorrelatedCommandResponse(
        val response: Protocol.MqttCommandResponse,
        val matchedCommand: Protocol.MqttOutgoingCommand?,
        val isCorrelated: Boolean
    )

    data class UiState(
        val brokerState: MqttManager.BrokerConnectionState = MqttManager.BrokerConnectionState.Disconnected,
        val isBrokerConnected: Boolean = false,
        val isConnectingOrReconnecting: Boolean = false,
        val isHmacKeyConfigured: Boolean = false,
        val isHmacPersistedInKeystore: Boolean = false,
        val esp32Online: Boolean = false,
        val controlsEnabled: Boolean = false,
        val controlBlockReason: String? = null,
        val advisoryLwtOnline: Boolean? = null,
        val activeBootSession: String? = null,
        val hasReceivedAnyTelemetry: Boolean = false,
        val temperatura: Float? = null,
        val isTemperaturaDisponible: Boolean = false,
        val sensorTemperatura: String? = null,
        val sensorEstado: String? = null,
        val temperaturaMin: Float = Protocol.DEFAULT_TEMP_MIN_C,
        val temperaturaMax: Float = Protocol.DEFAULT_TEMP_MAX_C,
        val estadoGeneral: String? = null,
        val turbidez: Float? = null,
        val aireadorEncendido: Boolean? = null,
        val alimentadorActivo: Boolean? = null,
        val alimentadorPospuesto: Boolean? = null,
        val intervaloAlimentacionSeg: Int? = null,
        val proxAlimentacionSeg: Int? = null,
        val currentReadingId: String? = null,
        val currentSeq: Long? = null,
        val currentTimestampMs: Long? = null,
        val uptimeMs: Long? = null,
        val lastTelemetryAtMillis: Long = 0L,
        val secondsSinceLastTelemetry: Int = 0,
        val lastCorrelatedResponse: CorrelatedCommandResponse? = null,
        val isCommandPending: Boolean = false,
        val commandTimeoutMessage: String? = null,
        val rejectedMacCount: Int = 0,
        val lastSecurityNotice: String? = null,
        val lastDeviceStatus: Protocol.MqttDeviceStatus? = null,
        val brokerInfoText: String = "${MqttConfig.DEFAULT_HOST}:${MqttConfig.DEFAULT_TLS_PORT} TLS",
        val isProcessingBurst: Boolean = false,
        val liveSavedCount: Int = 0,
        val historicalSavedCount: Int = 0,
        val totalSavedCount: Int = 0,
        val recentReadings: List<MqttTelemetryRecord> = emptyList(),
        val turbidityChartPoints: List<Float> = emptyList(),
        val temperatureChartPoints: List<Float> = emptyList()
    )

    private data class PersistenceSnapshot(
        val live: Int,
        val historical: Int,
        val total: Int,
        val recent: List<MqttTelemetryRecord>,
        val chartPoints: List<Float>,
        val tempChartPoints: List<Float>
    )

    private val appContext = application.applicationContext
    private val configStorage = MqttConfigStorage(appContext)
    private val hmacKeyStore = HmacKeyStore(appContext)
    private val repository = EstacionRepository(
        localDataSource = RoomTelemetryLocalDataSource(
            PisciculturaDatabase.getInstance(appContext).telemetryDao()
        )
    )

    private val initialConfig = configStorage.loadConfig(hmacKeyProvider = { hmacKeyStore.getKey() })
    private val mqttManager = MqttManager(
        scope = viewModelScope,
        config = initialConfig
    )

    private val _uiState = MutableStateFlow(
        UiState(
            isHmacKeyConfigured = hmacKeyStore.hasKey(),
            isHmacPersistedInKeystore = hmacKeyStore.isPersistedInKeystore(),
            brokerInfoText = formatBrokerLabel(initialConfig),
            controlBlockReason = if (!hmacKeyStore.hasKey()) {
                "Configura la clave HMAC de 64 caracteres hex en Configuración para verificar telemetría y habilitar controles."
            } else {
                null
            }
        )
    )
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val _snackbarEvent = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val snackbarEvent: SharedFlow<String> = _snackbarEvent.asSharedFlow()

    private var watchdogJob: Job? = null
    private var burstCooldownJob: Job? = null

    private val pendingCommands = ConcurrentHashMap<String, Protocol.MqttOutgoingCommand>()
    private val commandTimeoutJobs = ConcurrentHashMap<String, Job>()

    private val seenLiveReadingIds = LinkedHashSet<String>()
    private val sessionLock = Any()

    @Volatile
    private var currentPanelReading: Protocol.MqttTelemetry? = null

    @Volatile
    private var lastAuthorizedLiveReading: Protocol.MqttTelemetry? = null

    @Volatile
    private var lastFreshSignedLiveAtMillis: Long = 0L

    @Volatile
    private var activeBootSessionInternal: String? = null

    @Volatile
    private var lastCommandCounter: Long = 0L

    init {
        preloadLatestReadingFromRoom()
        observeRoomPersistenceFlows()
        observeMqttFlows()
        startTelemetryWatchdog()
        conectarMqtt()
    }

    fun conectarMqtt() {
        val hasHmac = hmacKeyStore.hasKey()
        _uiState.update {
            it.copy(
                isHmacKeyConfigured = hasHmac,
                isHmacPersistedInKeystore = hmacKeyStore.isPersistedInKeystore()
            )
        }
        if (!hasHmac) {
            emitSnackbar("Ingresa la clave HMAC (64 hex) en Configuración para validar datos y controlar equipos.")
        }
        if (!isNetworkAvailable()) {
            emitSnackbar("Sin conexión a Internet. Se intentará conectar por TLS al servidor MQTT en segundo plano.")
        }
        mqttManager.conectar()
    }

    fun desconectarMqtt() {
        burstCooldownJob?.cancel()
        burstCooldownJob = null
        resetControlContext(reason = "Desconectado del servidor MQTT")
        mqttManager.desconectar()
        _uiState.update { current ->
            current.copy(
                brokerState = MqttManager.BrokerConnectionState.Disconnected,
                isBrokerConnected = false,
                isConnectingOrReconnecting = false,
                esp32Online = false,
                controlsEnabled = false,
                advisoryLwtOnline = null,
                isProcessingBurst = false
            )
        }
        emitSnackbar("Desconectado del servidor MQTT")
    }

    fun refreshMqttConfigFromStorage() {
        val updatedConfig = configStorage.loadConfig(hmacKeyProvider = { hmacKeyStore.getKey() })
        val hasHmac = hmacKeyStore.hasKey()
        burstCooldownJob?.cancel()
        burstCooldownJob = null
        resetControlContext(
            reason = if (hasHmac) {
                "Esperando telemetría firmada actual del ESP32…"
            } else {
                "Clave HMAC pendiente en Configuración"
            }
        )
        _uiState.update { current ->
            current.copy(
                brokerInfoText = formatBrokerLabel(updatedConfig),
                isHmacKeyConfigured = hasHmac,
                isHmacPersistedInKeystore = hmacKeyStore.isPersistedInKeystore(),
                esp32Online = false,
                controlsEnabled = false,
                advisoryLwtOnline = null,
                rejectedMacCount = 0,
                lastSecurityNotice = null,
                isProcessingBurst = false
            )
        }
        mqttManager.updateConfigAndReconnect(updatedConfig)
        emitSnackbar("Configuración TLS/MQTT actualizada. Reconectando…")
    }

    fun toggleAireador(encender: Boolean) {
        val session = validateControlsReadyOrNotify() ?: return
        val counter = nextCounterLocked()
        val command = Protocol.buildAireadorCommand(encender, session, counter)
        val feedback = if (encender) "Orden firmada enviada: encender aireador" else "Orden firmada enviada: apagar aireador"
        publishCommand(command, feedback)
    }

    fun dispensarAlimento() {
        val session = validateControlsReadyOrNotify() ?: return
        val counter = nextCounterLocked()
        val command = Protocol.buildFeedCommand(session, counter)
        publishCommand(command, "Orden firmada de alimentación enviada")
    }

    fun actualizarIntervaloAlimentacion(segundos: Int) {
        if (segundos < Protocol.MIN_FEED_INTERVAL_SEC || segundos > Protocol.MAX_FEED_INTERVAL_SEC) {
            emitSnackbar(
                "Ingresa un intervalo válido entre ${Protocol.MIN_FEED_INTERVAL_SEC} y ${Protocol.MAX_FEED_INTERVAL_SEC} segundos."
            )
            return
        }
        val session = validateControlsReadyOrNotify() ?: return
        val counter = nextCounterLocked()
        val command = Protocol.buildSetIntervalCommand(segundos, session, counter)
        publishCommand(command, "Nuevo intervalo firmado enviado ($segundos s)")
    }

    private fun validateControlsReadyOrNotify(): String? {
        val current = _uiState.value
        if (!hmacKeyStore.hasKey()) {
            emitSnackbar("Configura la clave HMAC de 64 hex antes de enviar órdenes.")
            return null
        }
        if (!current.isBrokerConnected) {
            emitSnackbar("No es posible enviar órdenes: el servidor MQTT TLS está desconectado.")
            return null
        }
        val session = activeBootSessionInternal
        if (!current.controlsEnabled || session.isNullOrBlank()) {
            val detail = current.controlBlockReason
                ?: "Esperando telemetría firmada en vivo reciente del ESP32."
            emitSnackbar("Controles bloqueados: $detail")
            return null
        }
        return session
    }

    private fun nextCounterLocked(): Long {
        synchronized(sessionLock) {
            val next = Protocol.nextCommandCounter(System.currentTimeMillis(), lastCommandCounter)
            lastCommandCounter = next
            return next
        }
    }

    private fun publishCommand(command: Protocol.MqttOutgoingCommand, successFeedback: String) {
        pendingCommands[command.id] = command
        _uiState.update {
            it.copy(
                isCommandPending = true,
                commandTimeoutMessage = null
            )
        }

        viewModelScope.launch(Dispatchers.IO) {
            val sent = mqttManager.publicarComandoJson(command.jsonPayload)
            if (sent) {
                startCommandTimeout(command)
                emitSnackbar(successFeedback)
            } else {
                pendingCommands.remove(command.id)
                _uiState.update { it.copy(isCommandPending = pendingCommands.isNotEmpty()) }
                emitSnackbar("No se pudo firmar o publicar la orden en el servidor MQTT.")
            }
        }
    }

    private fun startCommandTimeout(command: Protocol.MqttOutgoingCommand) {
        commandTimeoutJobs.remove(command.id)?.cancel()
        val timeoutMs = mqttManager.config.commandTimeoutMs
        val job = viewModelScope.launch {
            delay(timeoutMs)
            val timedOut = pendingCommands.remove(command.id)
            commandTimeoutJobs.remove(command.id)
            if (timedOut != null) {
                val msg = "Tiempo de espera agotado para «${timedOut.description}» (no se reenvía automáticamente). " +
                    "Los mensajes con MAC inválida se descartan sin respuesta."
                _uiState.update {
                    it.copy(
                        isCommandPending = pendingCommands.isNotEmpty(),
                        commandTimeoutMessage = msg
                    )
                }
                emitSnackbar("Sin respuesta del ESP32 (timeout): ${timedOut.description}")
            }
        }
        commandTimeoutJobs[command.id] = job
    }

    private fun resetControlContext(reason: String? = null) {
        synchronized(sessionLock) {
            activeBootSessionInternal = null
            lastCommandCounter = 0L
            lastFreshSignedLiveAtMillis = 0L
            lastAuthorizedLiveReading = null
        }
        pendingCommands.clear()
        commandTimeoutJobs.values.forEach { it.cancel() }
        commandTimeoutJobs.clear()
        _uiState.update {
            it.copy(
                activeBootSession = null,
                controlsEnabled = false,
                esp32Online = false,
                isCommandPending = false,
                controlBlockReason = reason ?: it.controlBlockReason
            )
        }
    }

    private fun preloadLatestReadingFromRoom() {
        viewModelScope.launch(Dispatchers.IO) {
            val latest = repository.loadLastSavedReading() ?: return@launch
            val telemetry = latest.toMqttTelemetry()
            if (Protocol.isNewerTelemetryForPanel(telemetry, currentPanelReading)) {
                currentPanelReading = telemetry
                val now = System.currentTimeMillis()
                val elapsedSec = ((now - telemetry.receivedAtMillis).coerceAtLeast(0L) / 1000L).toInt()
                _uiState.update { current ->
                    if (current.hasReceivedAnyTelemetry) {
                        current
                    } else {
                        current.copy(
                            hasReceivedAnyTelemetry = true,
                            temperatura = telemetry.temperatura,
                            isTemperaturaDisponible = telemetry.temperaturaDisponible,
                            sensorTemperatura = telemetry.sensorTemperatura,
                            sensorEstado = telemetry.sensorEstado,
                            temperaturaMin = telemetry.temperaturaMin ?: current.temperaturaMin,
                            temperaturaMax = telemetry.temperaturaMax ?: current.temperaturaMax,
                            estadoGeneral = telemetry.estadoGeneral,
                            turbidez = telemetry.turbidez,
                            aireadorEncendido = telemetry.aireadorEncendido,
                            alimentadorActivo = telemetry.alimentadorActivo,
                            alimentadorPospuesto = telemetry.alimentadorPospuesto,
                            intervaloAlimentacionSeg = telemetry.intervaloAlimentacionSeg,
                            proxAlimentacionSeg = telemetry.proxAlimentacionSeg,
                            currentReadingId = telemetry.readingId,
                            currentSeq = telemetry.seq,
                            currentTimestampMs = telemetry.timestampMs,
                            uptimeMs = telemetry.uptimeMs,
                            lastTelemetryAtMillis = telemetry.receivedAtMillis,
                            secondsSinceLastTelemetry = elapsedSec
                        )
                    }
                }
            }
        }
    }

    private fun observeRoomPersistenceFlows() {
        viewModelScope.launch(Dispatchers.Default) {
            combine(
                repository.observeLiveCount(),
                repository.observeHistoricalCount(),
                repository.observeTotalCount(),
                repository.observeRecentReadings(limit = CHART_POINT_LIMIT)
            ) { live, historical, total, recent ->
                val chronological = recent.asReversed()
                val chartPoints = chronological.map { it.turbidez }
                val tempChartPoints = chronological.mapNotNull { rec ->
                    if (rec.temperaturaDisponible && rec.temperatura != null) rec.temperatura else null
                }
                PersistenceSnapshot(
                    live = live,
                    historical = historical,
                    total = total,
                    recent = recent.take(5),
                    chartPoints = chartPoints,
                    tempChartPoints = tempChartPoints
                )
            }
                .distinctUntilChanged()
                .conflate()
                .collect { snapshot ->
                    _uiState.update { current ->
                        current.copy(
                            liveSavedCount = snapshot.live,
                            historicalSavedCount = snapshot.historical,
                            totalSavedCount = snapshot.total,
                            recentReadings = snapshot.recent,
                            turbidityChartPoints = snapshot.chartPoints,
                            temperatureChartPoints = snapshot.tempChartPoints
                        )
                    }
                    delay(UI_BATCH_THROTTLE_MS)
                }
        }
    }

    private fun observeMqttFlows() {
        viewModelScope.launch {
            mqttManager.connectionState.collect { state ->
                val connected = state is MqttManager.BrokerConnectionState.Connected
                val connectingOrRetry = state is MqttManager.BrokerConnectionState.Connecting ||
                    state is MqttManager.BrokerConnectionState.Reconnecting
                if (!connected) {
                    resetControlContext(
                        reason = when (state) {
                            is MqttManager.BrokerConnectionState.Error -> state.reason
                            is MqttManager.BrokerConnectionState.Reconnecting ->
                                state.lastError ?: "Reconectando por TLS al servidor MQTT…"
                            else -> "Servidor MQTT desconectado"
                        }
                    )
                }
                _uiState.update { current ->
                    current.copy(
                        brokerState = state,
                        isBrokerConnected = connected,
                        isConnectingOrReconnecting = connectingOrRetry,
                        esp32Online = if (connected) current.esp32Online else false,
                        controlsEnabled = if (connected) current.controlsEnabled else false
                    )
                }
            }
        }

        // Procesamiento por lotes fuera del hilo principal sin descartar lecturas verificadas.
        viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                val batch = mqttManager.receiveTelemetryBatch(
                    maxBatchSize = INGEST_BATCH_SIZE,
                    burstWindowMs = INGEST_BURST_WINDOW_MS
                )
                if (batch.isEmpty()) break

                val isBurst = batch.size > 1 ||
                    batch.any { it.isHistorical } ||
                    mqttManager.hasPendingBufferedTelemetry()

                if (isBurst) {
                    burstCooldownJob?.cancel()
                    burstCooldownJob = null
                    if (!_uiState.value.isProcessingBurst) {
                        _uiState.update { it.copy(isProcessingBurst = true) }
                    }
                }

                // 1. Persistir el lote completo verificado en Room antes de confirmar ACK.
                val records = batch.mapNotNull { MqttTelemetryRecord.fromMqttTelemetry(it) }
                val saveResult = repository.saveReadingsBatchToLocal(records)

                // 2. Enviar /sync/ack firmado HMAC QoS 1 (sin retain) SOLO tras confirmar commit en Room.
                val ackTargets = saveResult.confirmedForAck.map { it.readingId to it.seq }
                if (ackTargets.isNotEmpty()) {
                    mqttManager.publicarSyncAckBatch(ackTargets, concurrency = ACK_BATCH_CONCURRENCY)
                }

                // 3. Evaluar telemetría EN VIVO verificada para sesión activa y habilitación de controles.
                val now = System.currentTimeMillis()
                var sessionChangedNotice: String? = null
                var latestControlBlockReason: String? = null
                var acceptedLiveInBatch = false

                for (item in batch) {
                    if (item.isHistorical) {
                        // Lecturas históricas NUNCA habilitan controles ni actualizan boot_session.
                        continue
                    }

                    val rid = item.readingId
                    val alreadySeenLive = !rid.isNullOrBlank() && synchronized(sessionLock) {
                        seenLiveReadingIds.contains(rid)
                    }
                    if (alreadySeenLive) {
                        continue
                    }
                    if (!rid.isNullOrBlank()) {
                        synchronized(sessionLock) {
                            if (seenLiveReadingIds.size >= MAX_SEEN_LIVE_IDS) {
                                val first = seenLiveReadingIds.firstOrNull()
                                if (first != null) seenLiveReadingIds.remove(first)
                            }
                            seenLiveReadingIds.add(rid)
                        }
                    }

                    when (
                        val validation = Protocol.validateTelemetryForControl(
                            telemetry = item,
                            nowMs = now,
                            maxSkewMs = mqttManager.config.controlTimestampMaxSkewMs
                        )
                    ) {
                        Protocol.ControlTelemetryValidation.VALID_FRESH -> {
                            val isNewerThanLastAuth = Protocol.isNewerTelemetryForPanel(
                                item,
                                lastAuthorizedLiveReading
                            )
                            if (isNewerThanLastAuth) {
                                var sessionRotated = false
                                synchronized(sessionLock) {
                                    val prevSession = activeBootSessionInternal
                                    if (prevSession != null && item.bootSession != prevSession) {
                                        lastCommandCounter = 0L
                                        sessionRotated = true
                                    }
                                    activeBootSessionInternal = item.bootSession
                                    lastFreshSignedLiveAtMillis = now
                                    lastAuthorizedLiveReading = item
                                }
                                if (sessionRotated) {
                                    pendingCommands.clear()
                                    commandTimeoutJobs.values.forEach { it.cancel() }
                                    commandTimeoutJobs.clear()
                                    sessionChangedNotice =
                                        "El ESP32 inició una nueva sesión; comandos previos cancelados."
                                }
                                acceptedLiveInBatch = true
                                latestControlBlockReason = null
                            }
                        }

                        Protocol.ControlTelemetryValidation.TIMESTAMP_TOO_OLD_OR_SKEWED -> {
                            latestControlBlockReason =
                                "Telemetría firmada con fecha antigua o desfasada > 60 s respecto a NTP. " +
                                    "Mantén la hora automática del móvil activada."
                        }

                        Protocol.ControlTelemetryValidation.MISSING_TIMESTAMP -> {
                            latestControlBlockReason =
                                "Telemetría en vivo sin timestamp NTP válido; controles bloqueados."
                        }

                        Protocol.ControlTelemetryValidation.MISSING_BOOT_SESSION -> {
                            latestControlBlockReason =
                                "Telemetría en vivo sin boot_session válida; controles bloqueados."
                        }

                        Protocol.ControlTelemetryValidation.HISTORICAL_IGNORED -> Unit
                    }
                }

                // 4. Actualizar panel con la lectura más reciente (protegiendo lecturas en vivo frente a históricas).
                val winner = Protocol.selectMostRecentForPanel(batch, currentPanelReading)
                val stillBuffered = mqttManager.hasPendingBufferedTelemetry()
                val showBurstNow = isBurst || stillBuffered || _uiState.value.isProcessingBurst

                val isControlReadyNow = _uiState.value.isBrokerConnected &&
                    hmacKeyStore.hasKey() &&
                    !activeBootSessionInternal.isNullOrBlank() &&
                    lastFreshSignedLiveAtMillis > 0L &&
                    (now - lastFreshSignedLiveAtMillis) <= mqttManager.config.esp32OfflineTimeoutMs

                if (winner != null) {
                    currentPanelReading = winner
                    val elapsedSec = ((now - winner.receivedAtMillis).coerceAtLeast(0L) / 1000L).toInt()
                    _uiState.update { current ->
                        current.copy(
                            esp32Online = isControlReadyNow,
                            controlsEnabled = isControlReadyNow,
                            activeBootSession = activeBootSessionInternal,
                            controlBlockReason = if (isControlReadyNow) {
                                null
                            } else {
                                latestControlBlockReason ?: current.controlBlockReason ?: buildDefaultBlockReason(current)
                            },
                            isCommandPending = pendingCommands.isNotEmpty(),
                            hasReceivedAnyTelemetry = true,
                            temperatura = winner.temperatura,
                            isTemperaturaDisponible = winner.temperaturaDisponible,
                            sensorTemperatura = winner.sensorTemperatura ?: current.sensorTemperatura,
                            sensorEstado = winner.sensorEstado,
                            temperaturaMin = winner.temperaturaMin ?: current.temperaturaMin,
                            temperaturaMax = winner.temperaturaMax ?: current.temperaturaMax,
                            estadoGeneral = winner.estadoGeneral,
                            turbidez = winner.turbidez,
                            aireadorEncendido = winner.aireadorEncendido,
                            alimentadorActivo = winner.alimentadorActivo,
                            alimentadorPospuesto = winner.alimentadorPospuesto,
                            intervaloAlimentacionSeg = winner.intervaloAlimentacionSeg ?: current.intervaloAlimentacionSeg,
                            proxAlimentacionSeg = winner.proxAlimentacionSeg ?: current.proxAlimentacionSeg,
                            currentReadingId = winner.readingId,
                            currentSeq = winner.seq,
                            currentTimestampMs = winner.timestampMs,
                            uptimeMs = winner.uptimeMs ?: current.uptimeMs,
                            lastTelemetryAtMillis = winner.receivedAtMillis,
                            secondsSinceLastTelemetry = elapsedSec,
                            isProcessingBurst = showBurstNow
                        )
                    }
                } else {
                    _uiState.update { current ->
                        current.copy(
                            esp32Online = isControlReadyNow,
                            controlsEnabled = isControlReadyNow,
                            activeBootSession = activeBootSessionInternal,
                            controlBlockReason = if (isControlReadyNow) {
                                null
                            } else {
                                latestControlBlockReason ?: current.controlBlockReason
                            },
                            isCommandPending = pendingCommands.isNotEmpty(),
                            isProcessingBurst = showBurstNow
                        )
                    }
                }

                if (sessionChangedNotice != null) {
                    emitSnackbar(sessionChangedNotice)
                } else if (!acceptedLiveInBatch && latestControlBlockReason != null && !_uiState.value.controlsEnabled) {
                    // Avisa solo si no hay sesión activa habilitada
                }

                if (showBurstNow && !stillBuffered) {
                    scheduleBurstIndicatorClear()
                }
            }
        }

        // Respuestas ACK/ERR ya verificadas por HMAC en MqttManager
        viewModelScope.launch {
            mqttManager.responseState.filterNotNull().collect { response ->
                val matched = if (response.id.isNotBlank()) pendingCommands[response.id] else null
                if (matched == null) {
                    // Respuesta no correlacionada con ninguna orden pendiente local: descartar.
                    return@collect
                }

                val isInvalidSessionErr = !response.isSuccess &&
                    response.codigo.equals("INVALID_SESSION", ignoreCase = true)

                if (isInvalidSessionErr) {
                    pendingCommands.remove(response.id)
                    commandTimeoutJobs.remove(response.id)?.cancel()
                    resetControlContext(
                        reason = "Sesión expirada o reiniciada en el ESP32; esperando telemetría actual."
                    )
                    _uiState.update { current ->
                        current.copy(
                            lastCorrelatedResponse = CorrelatedCommandResponse(
                                response = response,
                                matchedCommand = matched,
                                isCorrelated = true
                            ),
                            commandTimeoutMessage = null,
                            isCommandPending = false
                        )
                    }
                    emitSnackbar(Protocol.describeResponseCode(response.codigo, isSuccess = false))
                    return@collect
                }

                val sessionValid = Protocol.isResponseValidForSession(
                    response = response,
                    activeBootSession = activeBootSessionInternal,
                    pendingCommand = matched
                )
                if (!sessionValid) {
                    // Si la respuesta pertenece a otra boot_session distinta, reiniciar contexto y descartar UI.
                    if (!response.bootSession.isNullOrBlank() && response.bootSession != activeBootSessionInternal) {
                        resetControlContext(
                            reason = "Cambio de sesión detectado; esperando telemetría fresca del ESP32."
                        )
                        emitSnackbar("La respuesta no corresponde a la sesión activa; esperando telemetría fresca.")
                    }
                    return@collect
                }

                pendingCommands.remove(response.id)
                commandTimeoutJobs.remove(response.id)?.cancel()

                _uiState.update { current ->
                    current.copy(
                        lastCorrelatedResponse = CorrelatedCommandResponse(
                            response = response,
                            matchedCommand = matched,
                            isCorrelated = true
                        ),
                        commandTimeoutMessage = null,
                        isCommandPending = pendingCommands.isNotEmpty()
                    )
                }

                if (!response.isSuccess) {
                    val friendly = Protocol.describeResponseCode(response.codigo, isSuccess = false)
                    emitSnackbar("${matched.description}: $friendly")
                }
            }
        }

        // /estado LWT sin firma: señal estrictamente orientativa, nunca habilita controles.
        viewModelScope.launch {
            mqttManager.deviceStatusState.filterNotNull().collect { status ->
                _uiState.update { current ->
                    current.copy(
                        advisoryLwtOnline = status.isOnline,
                        lastDeviceStatus = status
                    )
                }
            }
        }

        // Descarte de sobres/MAC inválidos sin tocar Room ni estado operativo.
        viewModelScope.launch {
            mqttManager.securityRejectionEvents.collect { event ->
                val notice = when (event.reason) {
                    HmacCrypto.RejectReason.MISSING_HMAC_KEY ->
                        "Mensajes descartados: falta configurar la clave HMAC de 64 hex."
                    HmacCrypto.RejectReason.MAC_MISMATCH ->
                        "Mensaje descartado por firma HMAC inválida."
                    HmacCrypto.RejectReason.INVALID_PAYLOAD_TYPE,
                    HmacCrypto.RejectReason.MALFORMED_ENVELOPE,
                    HmacCrypto.RejectReason.MISSING_MAC,
                    HmacCrypto.RejectReason.INVALID_MAC_FORMAT,
                    HmacCrypto.RejectReason.MISSING_PAYLOAD ->
                        "Mensaje descartado por formato o firma inválida."
                    HmacCrypto.RejectReason.INVALID_TOPIC ->
                        "Mensaje descartado por tópico inválido."
                }
                _uiState.update { current ->
                    current.copy(
                        rejectedMacCount = current.rejectedMacCount + 1,
                        lastSecurityNotice = notice
                    )
                }
            }
        }
    }

    private fun buildDefaultBlockReason(state: UiState): String {
        return when {
            !state.isHmacKeyConfigured ->
                "Clave HMAC pendiente en Configuración."
            !state.isBrokerConnected ->
                "Servidor MQTT TLS desconectado."
            state.advisoryLwtOnline == false ->
                "Señal LWT (/estado) indica offline; esperando telemetría firmada actual."
            else ->
                "Esperando telemetría firmada en vivo reciente (no histórica) para habilitar controles."
        }
    }

    private fun scheduleBurstIndicatorClear() {
        burstCooldownJob?.cancel()
        burstCooldownJob = viewModelScope.launch {
            delay(BURST_INDICATOR_HOLD_MS)
            if (!mqttManager.hasPendingBufferedTelemetry()) {
                _uiState.update { it.copy(isProcessingBurst = false) }
            }
        }
    }

    private fun startTelemetryWatchdog() {
        watchdogJob = viewModelScope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(1000L)
                val now = System.currentTimeMillis()
                _uiState.update { current ->
                    val lastTs = current.lastTelemetryAtMillis
                    val elapsedSec = if (lastTs > 0L) {
                        ((now - lastTs).coerceAtLeast(0L) / 1000L).toInt()
                    } else {
                        0
                    }

                    val freshAt = lastFreshSignedLiveAtMillis
                    val timedOut = freshAt <= 0L ||
                        (now - freshAt) > mqttManager.config.esp32OfflineTimeoutMs

                    val stillAuthorized = current.isBrokerConnected &&
                        hmacKeyStore.hasKey() &&
                        !activeBootSessionInternal.isNullOrBlank() &&
                        !timedOut

                    val nextCountdown = current.proxAlimentacionSeg?.let { segs ->
                        if (stillAuthorized && segs > 0 && current.alimentadorActivo != true && current.alimentadorPospuesto != true) {
                            segs - 1
                        } else {
                            segs
                        }
                    }

                    current.copy(
                        esp32Online = stillAuthorized,
                        controlsEnabled = stillAuthorized,
                        controlBlockReason = if (stillAuthorized) {
                            null
                        } else if (timedOut && current.isBrokerConnected && current.hasReceivedAnyTelemetry) {
                            current.controlBlockReason ?: "Sin telemetría firmada en vivo reciente; controles deshabilitados."
                        } else {
                            current.controlBlockReason
                        },
                        secondsSinceLastTelemetry = elapsedSec,
                        proxAlimentacionSeg = nextCountdown
                    )
                }
            }
        }
    }

    private fun formatBrokerLabel(config: MqttConfig): String {
        return "${config.host}:${config.port} TLS"
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun emitSnackbar(msg: String) {
        viewModelScope.launch {
            _snackbarEvent.emit(msg)
        }
    }

    override fun onCleared() {
        super.onCleared()
        watchdogJob?.cancel()
        burstCooldownJob?.cancel()
        commandTimeoutJobs.values.forEach { it.cancel() }
        commandTimeoutJobs.clear()
        mqttManager.liberar()
    }

    companion object {
        private const val INGEST_BATCH_SIZE = 40
        private const val INGEST_BURST_WINDOW_MS = 180L
        private const val ACK_BATCH_CONCURRENCY = 8
        private const val UI_BATCH_THROTTLE_MS = 350L
        private const val BURST_INDICATOR_HOLD_MS = 700L
        private const val CHART_POINT_LIMIT = 30
        private const val MAX_SEEN_LIVE_IDS = 500
    }
}
