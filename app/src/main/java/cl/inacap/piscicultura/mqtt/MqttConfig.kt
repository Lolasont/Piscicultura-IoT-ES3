package cl.inacap.piscicultura.mqtt

import cl.inacap.piscicultura.security.DeviceAuthProvider
import javax.net.ssl.SSLSocketFactory

/**
 * Configuración del cliente MQTT desacoplada de las credenciales.
 * Conecta por defecto a broker.hivemq.com:8883 usando TLS estricto (Trust Store del sistema
 * y verificación de hostname, sin retroceso a TCP 1883) y HMAC-SHA256 por tópico.
 */
data class MqttConfig(
    val host: String = DEFAULT_HOST,
    val port: Int = DEFAULT_TLS_PORT,
    val useTls: Boolean = true,
    val namespace: String = DEFAULT_NAMESPACE,
    val clientIdPrefix: String = "PisciculturaAndroid_",
    val connectionTimeoutSeconds: Int = 10,
    val keepAliveIntervalSeconds: Int = 20,
    val backoffDelaysSeconds: List<Long> = listOf(1L, 2L, 4L, 8L, 16L, 30L),
    val esp32OfflineTimeoutMs: Long = 10_000L,
    val controlTimestampMaxSkewMs: Long = 60_000L,
    val commandTimeoutMs: Long = 8_000L,
    val tlsSocketFactoryProvider: (() -> SSLSocketFactory?)? = null,
    val deviceAuthProvider: DeviceAuthProvider? = null,
    val hmacKeyProvider: (() -> String?)? = null
) {
    val topicTelemetria: String get() = "$namespace/telemetria"
    val topicRespuestas: String get() = "$namespace/respuestas"
    val topicEstado: String get() = "$namespace/estado"
    val topicComandos: String get() = "$namespace/comandos"
    val topicSyncAck: String get() = "$namespace/sync/ack"

    fun normalizedHost(): String {
        val trimmed = host.trim()
        require(!trimmed.startsWith("tcp://", ignoreCase = true)) {
            "TLS es obligatorio; no se permite conexión sin cifrado (tcp://)."
        }
        val clean = trimmed
            .removePrefix("ssl://")
            .removePrefix("SSL://")
            .removePrefix("tls://")
            .removePrefix("TLS://")
            .trim()
            .trimEnd('/')
        require(clean.isNotEmpty() && !clean.contains("://")) {
            "Host MQTT inválido para TLS."
        }
        return clean
    }

    fun brokerUri(): String {
        require(useTls && port in 1..65535 && port != LEGACY_INSECURE_PORT) {
            "TLS es obligatorio; no se permite conexión sin cifrado o puerto 1883."
        }
        return "ssl://${normalizedHost()}:$port"
    }

    companion object {
        const val DEFAULT_HOST = "broker.hivemq.com"
        const val DEFAULT_PORT = 8883
        const val DEFAULT_TLS_PORT = 8883
        const val LEGACY_INSECURE_PORT = 1883
        const val DEFAULT_NAMESPACE = "inacap/ti3042/piscicultura_riffo_ruiz"
    }
}
