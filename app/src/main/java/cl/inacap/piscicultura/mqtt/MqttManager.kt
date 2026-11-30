package cl.inacap.piscicultura.mqtt

import android.util.Log
import cl.inacap.piscicultura.domain.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gestor MQTT asíncrono basado en Coroutines, StateFlow y Eclipse Paho.
 * - Ejecuta conexiones, suscripciones, publicaciones y reconexiones fuera del hilo principal (Dispatchers.IO).
 * - Namespace: inacap/ti3042/piscicultura_riffo_ruiz (/telemetria, /respuestas, /estado, /comandos).
 * - Reconexión automática con espera exponencial: 1, 2, 4, 8, 16 y máximo 30 segundos.
 * - Preparado para TLS y autenticación de dispositivo mediante MqttConfig y DeviceAuthProvider.
 */
class MqttManager(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    @Volatile var config: MqttConfig = MqttConfig()
) {
    sealed class BrokerConnectionState {
        object Disconnected : BrokerConnectionState()
        object Connecting : BrokerConnectionState()
        object Connected : BrokerConnectionState()
        data class Reconnecting(val attempt: Int, val delaySeconds: Long) : BrokerConnectionState()
        data class Error(val reason: String) : BrokerConnectionState()
    }

    private data class RawIncomingMessage(
        val topic: String,
        val payload: String,
        val receivedAtMillis: Long
    )

    private val _connectionState = MutableStateFlow<BrokerConnectionState>(BrokerConnectionState.Disconnected)
    val connectionState: StateFlow<BrokerConnectionState> = _connectionState.asStateFlow()

    private val _telemetryState = MutableStateFlow<Protocol.MqttTelemetry?>(null)
    val telemetryState: StateFlow<Protocol.MqttTelemetry?> = _telemetryState.asStateFlow()

    // Canal ilimitado sin pérdida (nunca descarta lecturas históricas durante ráfagas del LittleFS).
    private val rawIncomingChannel = Channel<RawIncomingMessage>(Channel.UNLIMITED)
    private val telemetryChannel = Channel<Protocol.MqttTelemetry>(Channel.UNLIMITED)
    val telemetryEvents: Flow<Protocol.MqttTelemetry> = telemetryChannel.receiveAsFlow()

    private val _responseState = MutableStateFlow<Protocol.MqttCommandResponse?>(null)
    val responseState: StateFlow<Protocol.MqttCommandResponse?> = _responseState.asStateFlow()

    private val _deviceStatusState = MutableStateFlow<Protocol.MqttDeviceStatus?>(null)
    val deviceStatusState: StateFlow<Protocol.MqttDeviceStatus?> = _deviceStatusState.asStateFlow()

    private val connectionMutex = Mutex()
    private val manualDisconnect = AtomicBoolean(false)
    private val reconnectAttempt = AtomicInteger(0)

    @Volatile
    private var client: MqttAsyncClient? = null
    private var reconnectJob: Job? = null
    private var incomingWorkerJob: Job? = null
    private val ownsScope: Boolean = false

    init {
        startIncomingWorker()
    }

    private fun startIncomingWorker() {
        incomingWorkerJob?.cancel()
        incomingWorkerJob = scope.launch(Dispatchers.Default) {
            for (raw in rawIncomingChannel) {
                handleIncomingMessage(raw.topic, raw.payload, raw.receivedAtMillis)
            }
        }
    }

    /**
     * Drena lecturas de telemetría en micro-lotes sin perder ningún mensaje, esperando al primer
     * elemento y agrupando los siguientes que lleguen dentro de la ventana de ráfaga.
     */
    suspend fun receiveTelemetryBatch(
        maxBatchSize: Int = 40,
        burstWindowMs: Long = 180L
    ): List<Protocol.MqttTelemetry> {
        val firstResult = telemetryChannel.receiveCatching()
        val first = firstResult.getOrNull() ?: return emptyList()
        val batch = ArrayList<Protocol.MqttTelemetry>(maxBatchSize.coerceAtLeast(1))
        batch.add(first)

        // Si ya hay más elementos esperando o la primera lectura es histórica, drena en lote.
        val hasMoreImmediately = drainAvailableTelemetry(batch, maxBatchSize)
        if ((hasMoreImmediately || first.isHistorical) && batch.size < maxBatchSize) {
            val deadline = System.currentTimeMillis() + burstWindowMs
            while (batch.size < maxBatchSize) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                val next = withTimeoutOrNull(remaining.coerceAtMost(25L)) {
                    telemetryChannel.receiveCatching().getOrNull()
                } ?: break
                batch.add(next)
                drainAvailableTelemetry(batch, maxBatchSize)
            }
        }
        return batch
    }

    fun hasPendingBufferedTelemetry(): Boolean = !telemetryChannel.isEmpty

    private fun drainAvailableTelemetry(
        target: MutableList<Protocol.MqttTelemetry>,
        maxBatchSize: Int
    ): Boolean {
        var drained = false
        while (target.size < maxBatchSize) {
            val next = telemetryChannel.tryReceive().getOrNull() ?: break
            target.add(next)
            drained = true
        }
        return drained
    }

    fun conectar() {
        manualDisconnect.set(false)
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt.set(0)

        scope.launch(Dispatchers.IO) {
            connectInternal()
        }
    }

    fun updateConfigAndReconnect(newConfig: MqttConfig) {
        manualDisconnect.set(false)
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt.set(0)

        scope.launch(Dispatchers.IO) {
            connectionMutex.withLock {
                closeClientSafely(client)
                client = null
                config = newConfig
                connectInternalLocked()
            }
        }
    }

    private suspend fun connectInternal() {
        connectionMutex.withLock {
            connectInternalLocked()
        }
    }

    private suspend fun connectInternalLocked() {
        if (manualDisconnect.get()) return
        val existing = client
        if (existing != null && existing.isConnected) {
            _connectionState.value = BrokerConnectionState.Connected
            return
        }

            _connectionState.value = BrokerConnectionState.Connecting
            closeClientSafely(existing)
            client = null

            val clientId = config.clientIdPrefix + System.currentTimeMillis()
            try {
                val mqttClient = MqttAsyncClient(config.brokerUri(), clientId, MemoryPersistence())
                client = mqttClient

                val options = MqttConnectOptions().apply {
                    isCleanSession = true
                    connectionTimeout = config.connectionTimeoutSeconds
                    keepAliveInterval = config.keepAliveIntervalSeconds
                    // Se desactiva la reconexión interna de Paho para controlar exactamente 1,2,4,8,16,30s
                    isAutomaticReconnect = false
                }

                if (config.useTls) {
                    config.tlsSocketFactoryProvider?.invoke()?.let { factory ->
                        options.socketFactory = factory
                    }
                }

                config.deviceAuthProvider?.getDeviceCredentials()?.let { creds ->
                    creds.username?.let { options.userName = it }
                    creds.tokenOrPassword?.let { options.password = it.toCharArray() }
                }

                mqttClient.setCallback(object : MqttCallback {
                    override fun connectionLost(cause: Throwable?) {
                        Log.w(TAG, "Conexión perdida con broker MQTT", cause)
                        if (!manualDisconnect.get()) {
                            scheduleReconnect()
                        } else {
                            _connectionState.value = BrokerConnectionState.Disconnected
                        }
                    }

                    override fun messageArrived(topic: String?, message: MqttMessage?) {
                        val payload = message?.toString() ?: return
                        val safeTopic = topic.orEmpty()
                        rawIncomingChannel.trySend(
                            RawIncomingMessage(
                                topic = safeTopic,
                                payload = payload,
                                receivedAtMillis = System.currentTimeMillis()
                            )
                        )
                    }

                    override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
                })

                mqttClient.connect(options, null, object : IMqttActionListener {
                    override fun onSuccess(asyncActionToken: IMqttToken?) {
                        Log.i(TAG, "Conectado a ${config.brokerUri()}")
                        reconnectAttempt.set(0)
                        reconnectJob?.cancel()
                        reconnectJob = null
                        _connectionState.value = BrokerConnectionState.Connected
                        subscribeToTopics(mqttClient)
                    }

                    override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                        val msg = exception?.message ?: "No se pudo conectar al broker"
                        Log.e(TAG, "Fallo de conexión MQTT: $msg", exception)
                        if (!manualDisconnect.get()) {
                            scheduleReconnect()
                        } else {
                            _connectionState.value = BrokerConnectionState.Error(msg)
                        }
                    }
                })
            } catch (e: Exception) {
                val msg = e.message ?: "Error al inicializar cliente MQTT"
                Log.e(TAG, msg, e)
                if (!manualDisconnect.get()) {
                    scheduleReconnect()
                } else {
                    _connectionState.value = BrokerConnectionState.Error(msg)
                }
            }
    }

    private fun subscribeToTopics(mqttClient: MqttAsyncClient) {
        scope.launch(Dispatchers.IO) {
            try {
                if (!mqttClient.isConnected) return@launch
                val currentConfig = config
                val topics = arrayOf(
                    currentConfig.topicTelemetria,
                    currentConfig.topicRespuestas,
                    currentConfig.topicEstado
                )
                val qos = intArrayOf(0, 1, 1)
                mqttClient.subscribe(topics, qos, null, object : IMqttActionListener {
                    override fun onSuccess(asyncActionToken: IMqttToken?) {
                        Log.i(TAG, "Suscrito a ${topics.joinToString()}")
                    }

                    override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                        Log.e(TAG, "Error suscribiendo a tópicos MQTT", exception)
                    }
                })
            } catch (e: Exception) {
                Log.e(TAG, "Error suscribiendo a tópicos MQTT", e)
            }
        }
    }

    private fun handleIncomingMessage(topic: String, payload: String, receivedAtMillis: Long) {
        when (topic) {
            config.topicTelemetria -> {
                Protocol.parseMqttTelemetry(payload, nowMs = receivedAtMillis)?.let { telemetry ->
                    if (Protocol.isNewerTelemetryForPanel(telemetry, _telemetryState.value)) {
                        _telemetryState.value = telemetry
                    }
                    telemetryChannel.trySend(telemetry)
                }
            }
            config.topicRespuestas -> {
                Log.d(TAG, "Respuesta MQTT [$topic]: $payload")
                Protocol.parseMqttResponse(payload, nowMs = receivedAtMillis)?.let { response ->
                    _responseState.value = response
                }
            }
            config.topicEstado -> {
                Log.d(TAG, "Estado MQTT [$topic]: $payload")
                Protocol.parseMqttDeviceStatus(payload, nowMs = receivedAtMillis)?.let { status ->
                    _deviceStatusState.value = status
                }
            }
        }
    }

    private fun scheduleReconnect() {
        if (manualDisconnect.get()) return
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch(Dispatchers.IO) {
            if (manualDisconnect.get() || !isActive) return@launch
            val delays = config.backoffDelaysSeconds
            val attemptIndex = reconnectAttempt.getAndIncrement()
            val delaySeconds = delays[attemptIndex.coerceAtMost(delays.lastIndex)]
            val attemptNumber = attemptIndex + 1

            Log.i(TAG, "Reintento MQTT #$attemptNumber en ${delaySeconds}s...")
            _connectionState.value = BrokerConnectionState.Reconnecting(
                attempt = attemptNumber,
                delaySeconds = delaySeconds
            )

            delay(delaySeconds * 1000L)
            if (!manualDisconnect.get() && isActive) {
                connectInternal()
            }
        }
    }

    suspend fun publicarComandoJson(jsonPayload: String): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val activeClient = client
                if (activeClient == null || !activeClient.isConnected) {
                    Log.w(TAG, "No conectado al broker MQTT; comando no enviado: $jsonPayload")
                    return@withContext false
                }
                val message = MqttMessage(jsonPayload.toByteArray(Charsets.UTF_8)).apply {
                    qos = 1
                    isRetained = false
                }
                activeClient.publish(config.topicComandos, message)
                Log.i(TAG, "Publicado en ${config.topicComandos}: $jsonPayload")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Error publicando comando en ${config.topicComandos}", e)
                false
            }
        }
    }

    /**
     * Publica confirmaciones de almacenamiento en Room hacia /sync/ack por lotes concurrentes
     * (QoS 1, Retain desactivado), evitando bloquear la ingesta 5 segundos por mensaje.
     */
    suspend fun publicarSyncAckBatch(
        items: List<Pair<String, Long?>>,
        concurrency: Int = 8
    ): Int {
        if (items.isEmpty()) return 0
        return withContext(Dispatchers.IO) {
            val activeClient = client
            if (activeClient == null || !activeClient.isConnected) return@withContext 0
            var ackedCount = 0
            for (chunk in items.chunked(concurrency.coerceAtLeast(1))) {
                val chunkSuccesses = coroutineScope {
                    chunk.map { (readingId, seq) ->
                        async { publicarSyncAck(readingId, seq) }
                    }.awaitAll()
                }
                ackedCount += chunkSuccesses.count { it }
                if (client?.isConnected != true) break
            }
            ackedCount
        }
    }

    /**
     * Publica confirmación de almacenamiento en Room hacia /sync/ack con QoS 1 y Retain desactivado.
     */
    suspend fun publicarSyncAck(readingId: String, seq: Long?): Boolean {
        if (readingId.isBlank()) return false
        val payload = Protocol.buildSyncAckPayload(readingId, seq)
        return withContext(Dispatchers.IO) {
            try {
                val activeClient = client
                if (activeClient == null || !activeClient.isConnected) {
                    return@withContext false
                }
                val message = MqttMessage(payload.toByteArray(Charsets.UTF_8)).apply {
                    qos = 1
                    isRetained = false
                }
                withTimeoutOrNull(4000L) {
                    suspendCancellableCoroutine<Boolean> { cont ->
                        activeClient.publish(config.topicSyncAck, message, null, object : IMqttActionListener {
                            override fun onSuccess(asyncActionToken: IMqttToken?) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                                Log.w(TAG, "Fallo publicando sync/ack en ${config.topicSyncAck}", exception)
                                if (cont.isActive) cont.resume(false)
                            }
                        })
                    }
                } ?: false
            } catch (e: Exception) {
                Log.e(TAG, "Error publicando sync/ack en ${config.topicSyncAck}", e)
                false
            }
        }
    }

    fun desconectar() {
        manualDisconnect.set(true)
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt.set(0)

        _connectionState.value = BrokerConnectionState.Disconnected

        scope.launch(Dispatchers.IO) {
            connectionMutex.withLock {
                val current = client
                client = null
                closeClientSafely(current)
            }
        }
    }

    fun liberar() {
        desconectar()
        incomingWorkerJob?.cancel()
        incomingWorkerJob = null
        rawIncomingChannel.close()
        telemetryChannel.close()
        if (ownsScope) {
            scope.cancel()
        }
    }

    private fun closeClientSafely(target: MqttAsyncClient?) {
        if (target == null) return
        try {
            if (target.isConnected) {
                target.disconnectForcibly(500L, 500L)
            }
        } catch (_: Exception) {
        }
        try {
            target.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "MqttManager"
    }
}
