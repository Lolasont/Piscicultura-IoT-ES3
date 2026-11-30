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
 * ViewModel para el Panel de Control (Estación de Monitoreo) basado en MQTT y Room local.
 * - Procesa ráfagas de telemetría fuera del hilo principal en micro-lotes sin descartar lecturas.
 * - Guarda lotes en Room con reading_id único antes de publicar confirmaciones QoS 1 en /sync/ack.
 * - Actualiza panel principal, gráficos y contadores por lotes, evitando saturación de UI y
 *   protegiendo contra sobrescritura por lecturas históricas o reinicios del ESP32.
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
        val esp32Online: Boolean = false,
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
        val lastDeviceStatus: Protocol.MqttDeviceStatus? = null,
        val brokerInfoText: String = "${MqttConfig.DEFAULT_HOST}:${MqttConfig.DEFAULT_PORT}",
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
    private val repository = EstacionRepository(
        localDataSource = RoomTelemetryLocalDataSource(
            PisciculturaDatabase.getInstance(appContext).telemetryDao()
        )
    )
    private val initialConfig = configStorage.loadConfig()
    private val mqttManager = MqttManager(
        scope = viewModelScope,
        config = initialConfig
    )

    private val _uiState = MutableStateFlow(
        UiState(brokerInfoText = formatBrokerLabel(initialConfig))
    )
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val _snackbarEvent = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val snackbarEvent: SharedFlow<String> = _snackbarEvent.asSharedFlow()

    private var watchdogJob: Job? = null
    private var burstCooldownJob: Job? = null
    private val pendingCommands = ConcurrentHashMap<String, Protocol.MqttOutgoingCommand>()

    @Volatile
    private var currentPanelReading: Protocol.MqttTelemetry? = null

    @Volatile
    private var lastMqttPacketAtMillis: Long = 0L

    init {
        preloadLatestReadingFromRoom()
        observeRoomPersistenceFlows()
        observeMqttFlows()
        startTelemetryWatchdog()
        conectarMqtt()
    }

    fun conectarMqtt() {
        if (!isNetworkAvailable()) {
            emitSnackbar("Sin conexión a Internet. Se intentará conectar al servidor MQTT en segundo plano.")
        }
        mqttManager.conectar()
    }

    fun desconectarMqtt() {
        burstCooldownJob?.cancel()
        burstCooldownJob = null
        mqttManager.desconectar()
        pendingCommands.clear()
        lastMqttPacketAtMillis = 0L
        _uiState.update { current ->
            current.copy(
                brokerState = MqttManager.BrokerConnectionState.Disconnected,
                isBrokerConnected = false,
                isConnectingOrReconnecting = false,
                esp32Online = false,
                isProcessingBurst = false
            )
        }
        emitSnackbar("Desconectado del servidor MQTT")
    }

    fun refreshMqttConfigFromStorage() {
        val updatedConfig = configStorage.loadConfig()
        burstCooldownJob?.cancel()
        burstCooldownJob = null
        pendingCommands.clear()
        lastMqttPacketAtMillis = 0L
        _uiState.update { current ->
            current.copy(
                brokerInfoText = formatBrokerLabel(updatedConfig),
                esp32Online = false,
                isProcessingBurst = false
            )
        }
        mqttManager.updateConfigAndReconnect(updatedConfig)
        emitSnackbar("Configuración MQTT actualizada. Reconectando…")
    }

    fun toggleAireador(encender: Boolean) {
        val current = _uiState.value
        if (!current.isBrokerConnected || !current.esp32Online) {
            emitSnackbar("No es posible enviar órdenes: el ESP32 o el servidor MQTT están desconectados.")
            return
        }
        val command = Protocol.buildAireadorCommand(encender)
        val feedback = if (encender) "Orden enviada: encender aireador" else "Orden enviada: apagar aireador"
        publishCommand(command, feedback)
    }

    fun dispensarAlimento() {
        val current = _uiState.value
        if (!current.isBrokerConnected || !current.esp32Online) {
            emitSnackbar("No es posible activar el alimentador: el ESP32 o el servidor MQTT están desconectados.")
            return
        }
        val command = Protocol.buildFeedCommand()
        publishCommand(command, "Orden de alimentación enviada")
    }

    fun actualizarIntervaloAlimentacion(segundos: Int) {
        if (segundos < Protocol.MIN_FEED_INTERVAL_SEC || segundos > Protocol.MAX_FEED_INTERVAL_SEC) {
            emitSnackbar(
                "Ingresa un intervalo válido entre ${Protocol.MIN_FEED_INTERVAL_SEC} y ${Protocol.MAX_FEED_INTERVAL_SEC} segundos."
            )
            return
        }
        val current = _uiState.value
        if (!current.isBrokerConnected || !current.esp32Online) {
            emitSnackbar("No es posible cambiar el intervalo: el ESP32 o el servidor MQTT están desconectados.")
            return
        }
        val command = Protocol.buildSetIntervalCommand(segundos)
        publishCommand(command, "Nuevo intervalo enviado ($segundos s)")
    }

    private fun publishCommand(command: Protocol.MqttOutgoingCommand, successFeedback: String) {
        pendingCommands[command.id] = command
        if (pendingCommands.size > 50) {
            val oldestKeys = pendingCommands.entries
                .sortedBy { it.value.sentAtMillis }
                .take(pendingCommands.size - 25)
                .map { it.key }
            oldestKeys.forEach { pendingCommands.remove(it) }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val sent = mqttManager.publicarComandoJson(command.jsonPayload)
            if (sent) {
                emitSnackbar(successFeedback)
            } else {
                pendingCommands.remove(command.id)
                emitSnackbar("No se pudo publicar la orden en el servidor MQTT.")
            }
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
        // Agrupa lecturas recientes, gráficos de turbidez/temperatura y contadores con conflate + ventana por lotes
        // para no saturar la UI ni redibujar los gráficos por cada lectura histórica en ráfagas.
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
                    lastMqttPacketAtMillis = 0L
                }
                _uiState.update { current ->
                    current.copy(
                        brokerState = state,
                        isBrokerConnected = connected,
                        isConnectingOrReconnecting = connectingOrRetry,
                        esp32Online = if (connected) current.esp32Online else false
                    )
                }
            }
        }

        // Procesamiento por lotes fuera del hilo principal sin descartar ninguna lectura.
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

                lastMqttPacketAtMillis = maxOf(
                    lastMqttPacketAtMillis,
                    batch.maxOf { it.receivedAtMillis }
                )

                // 1. Persistir el lote completo en Room antes de confirmar ACK.
                val records = batch.mapNotNull { MqttTelemetryRecord.fromMqttTelemetry(it) }
                val saveResult = repository.saveReadingsBatchToLocal(records)

                // 2. Enviar /sync/ack QoS 1 (sin retain) SOLO tras confirmar guardado o duplicado en Room.
                val ackTargets = saveResult.confirmedForAck.map { it.readingId to it.seq }
                if (ackTargets.isNotEmpty()) {
                    mqttManager.publicarSyncAckBatch(ackTargets, concurrency = ACK_BATCH_CONCURRENCY)
                }

                // 3. Actualizar el panel principal UNA sola vez por lote con la lectura más reciente
                //    (considerando timestamp_ms y reinicios del ESP32, sin asumir seq global).
                val winner = Protocol.selectMostRecentForPanel(batch, currentPanelReading)
                val stillBuffered = mqttManager.hasPendingBufferedTelemetry()
                val showBurstNow = isBurst || stillBuffered || _uiState.value.isProcessingBurst

                if (winner != null) {
                    currentPanelReading = winner
                    val now = System.currentTimeMillis()
                    val elapsedSec = ((now - winner.receivedAtMillis).coerceAtLeast(0L) / 1000L).toInt()
                    _uiState.update { current ->
                        current.copy(
                            esp32Online = true,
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
                            esp32Online = true,
                            isProcessingBurst = showBurstNow
                        )
                    }
                }

                if (showBurstNow && !stillBuffered) {
                    scheduleBurstIndicatorClear()
                }
            }
        }

        viewModelScope.launch {
            mqttManager.responseState.filterNotNull().collect { response ->
                val matched = if (response.id.isNotBlank()) pendingCommands.remove(response.id) else null
                val correlated = CorrelatedCommandResponse(
                    response = response,
                    matchedCommand = matched,
                    isCorrelated = matched != null
                )
                _uiState.update { current ->
                    current.copy(lastCorrelatedResponse = correlated)
                }

                if (!response.isSuccess) {
                    val cmdLabel = matched?.description ?: matched?.cmd ?: "Estanque"
                    val friendly = Protocol.describeResponseCode(response.codigo, isSuccess = false)
                    emitSnackbar("$cmdLabel: $friendly")
                }
            }
        }

        viewModelScope.launch {
            mqttManager.deviceStatusState.filterNotNull().collect { status ->
                if (status.isOnline) {
                    lastMqttPacketAtMillis = maxOf(lastMqttPacketAtMillis, status.receivedAtMillis)
                }
                _uiState.update { current ->
                    current.copy(
                        esp32Online = status.isOnline && current.isBrokerConnected,
                        lastDeviceStatus = status
                    )
                }
            }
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
                    val lastActivity = lastMqttPacketAtMillis
                    val elapsedSec = if (lastTs > 0L) {
                        ((now - lastTs).coerceAtLeast(0L) / 1000L).toInt()
                    } else {
                        0
                    }
                    val activityElapsedMs = if (lastActivity > 0L) {
                        (now - lastActivity).coerceAtLeast(0L)
                    } else {
                        Long.MAX_VALUE
                    }
                    val timedOut = activityElapsedMs > mqttManager.config.esp32OfflineTimeoutMs
                    val stillOnline = current.isBrokerConnected && current.esp32Online && !timedOut

                    val nextCountdown = current.proxAlimentacionSeg?.let { segs ->
                        if (stillOnline && segs > 0 && current.alimentadorActivo != true && current.alimentadorPospuesto != true) {
                            segs - 1
                        } else {
                            segs
                        }
                    }

                    current.copy(
                        esp32Online = stillOnline,
                        secondsSinceLastTelemetry = elapsedSec,
                        proxAlimentacionSeg = nextCountdown
                    )
                }
            }
        }
    }

    private fun formatBrokerLabel(config: MqttConfig): String {
        val tlsTag = if (config.useTls) " TLS" else ""
        return "${config.host}:${config.port}$tlsTag"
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
        mqttManager.liberar()
    }

    companion object {
        private const val INGEST_BATCH_SIZE = 40
        private const val INGEST_BURST_WINDOW_MS = 180L
        private const val ACK_BATCH_CONCURRENCY = 8
        private const val UI_BATCH_THROTTLE_MS = 350L
        private const val BURST_INDICATOR_HOLD_MS = 700L
        private const val CHART_POINT_LIMIT = 30
    }
}
