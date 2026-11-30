package cl.inacap.piscicultura.mqtt

import cl.inacap.piscicultura.security.DeviceAuthProvider
import javax.net.ssl.SSLSocketFactory

/**
 * Configuración del cliente MQTT desacoplada de las credenciales.
 * Por defecto apunta a HiveMQ público (puerto 1883) para pruebas iniciales de la Sumativa 3,
 * y deja lista la configuración para habilitar TLS (puerto 8883) y autenticación de dispositivo.
 */
data class MqttConfig(
    val host: String = DEFAULT_HOST,
    val port: Int = DEFAULT_PORT,
    val useTls: Boolean = false,
    val namespace: String = DEFAULT_NAMESPACE,
    val clientIdPrefix: String = "PisciculturaAndroid_",
    val connectionTimeoutSeconds: Int = 10,
    val keepAliveIntervalSeconds: Int = 20,
    val backoffDelaysSeconds: List<Long> = listOf(1L, 2L, 4L, 8L, 16L, 30L),
    val esp32OfflineTimeoutMs: Long = 10_000L,
    val tlsSocketFactoryProvider: (() -> SSLSocketFactory?)? = null,
    val deviceAuthProvider: DeviceAuthProvider? = null
) {
    val topicTelemetria: String get() = "$namespace/telemetria"
    val topicRespuestas: String get() = "$namespace/respuestas"
    val topicEstado: String get() = "$namespace/estado"
    val topicComandos: String get() = "$namespace/comandos"
    val topicSyncAck: String get() = "$namespace/sync/ack"

    fun brokerUri(): String {
        val scheme = if (useTls) "ssl" else "tcp"
        return "$scheme://$host:$port"
    }

    companion object {
        const val DEFAULT_HOST = "broker.hivemq.com"
        const val DEFAULT_PORT = 1883
        const val DEFAULT_TLS_PORT = 8883
        const val DEFAULT_NAMESPACE = "inacap/ti3042/piscicultura_riffo_ruiz"
    }
}
