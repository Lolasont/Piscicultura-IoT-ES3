package cl.inacap.piscicultura.mqtt

import android.content.Context
import cl.inacap.piscicultura.security.DeviceAuthProvider
import cl.inacap.piscicultura.security.DeviceCredentials

/**
 * Almacenamiento centralizado de la configuración MQTT del estanque.
 * Mantiene por defecto broker.hivemq.com:8883 (TLS obligatorio) y el namespace del firmware,
 * sin credenciales de broker para HiveMQ público y sin retroceso inseguro a 1883.
 */
class MqttConfigStorage(context: Context) {

    data class StoredMqttSettings(
        val host: String = MqttConfig.DEFAULT_HOST,
        val port: Int = MqttConfig.DEFAULT_TLS_PORT,
        val useTls: Boolean = true,
        val namespace: String = MqttConfig.DEFAULT_NAMESPACE,
        val username: String = "",
        val tokenOrPassword: String = ""
    )

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadSettings(): StoredMqttSettings {
        val host = prefs.getString(KEY_HOST, MqttConfig.DEFAULT_HOST)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: MqttConfig.DEFAULT_HOST

        val rawPort = prefs.getInt(KEY_PORT, MqttConfig.DEFAULT_TLS_PORT)
        val safePort = if (rawPort == MqttConfig.LEGACY_INSECURE_PORT || rawPort !in 1..65535) {
            MqttConfig.DEFAULT_TLS_PORT
        } else {
            rawPort
        }

        val namespace = prefs.getString(KEY_NAMESPACE, MqttConfig.DEFAULT_NAMESPACE)
            ?.trim()
            ?.trim('/')
            ?.takeIf { it.isNotEmpty() }
            ?: MqttConfig.DEFAULT_NAMESPACE
        val username = prefs.getString(KEY_USERNAME, "")?.trim().orEmpty()
        val tokenOrPassword = prefs.getString(KEY_PASSWORD, "")?.trim().orEmpty()

        return StoredMqttSettings(
            host = host,
            port = safePort,
            useTls = true,
            namespace = namespace,
            username = username,
            tokenOrPassword = tokenOrPassword
        )
    }

    fun loadConfig(hmacKeyProvider: (() -> String?)? = null): MqttConfig {
        val settings = loadSettings()
        val authProvider: DeviceAuthProvider? =
            if (settings.username.isNotBlank() || settings.tokenOrPassword.isNotBlank()) {
                object : DeviceAuthProvider {
                    override suspend fun getDeviceCredentials(): DeviceCredentials {
                        return DeviceCredentials(
                            deviceId = settings.namespace,
                            username = settings.username.ifBlank { null },
                            tokenOrPassword = settings.tokenOrPassword.ifBlank { null }
                        )
                    }
                }
            } else {
                null
            }

        return MqttConfig(
            host = settings.host,
            port = settings.port,
            useTls = true,
            namespace = settings.namespace,
            tlsSocketFactoryProvider = { TlsSupport.createSystemVerifiedSocketFactory(settings.host) },
            deviceAuthProvider = authProvider,
            hmacKeyProvider = hmacKeyProvider
        )
    }

    fun saveSettings(settings: StoredMqttSettings) {
        val validatedPort = settings.port
            .takeIf { it in 1..65535 && it != MqttConfig.LEGACY_INSECURE_PORT }
            ?: MqttConfig.DEFAULT_TLS_PORT

        prefs.edit()
            .putString(KEY_HOST, settings.host.trim().ifBlank { MqttConfig.DEFAULT_HOST })
            .putInt(KEY_PORT, validatedPort)
            .putBoolean(KEY_USE_TLS, true)
            .putString(
                KEY_NAMESPACE,
                settings.namespace.trim().trim('/').ifBlank { MqttConfig.DEFAULT_NAMESPACE }
            )
            .putString(KEY_USERNAME, settings.username.trim())
            .putString(KEY_PASSWORD, settings.tokenOrPassword.trim())
            .apply()
    }

    fun resetToDefaults(): StoredMqttSettings {
        val defaults = StoredMqttSettings()
        saveSettings(defaults)
        return defaults
    }

    companion object {
        private const val PREFS_NAME = "piscicultura_mqtt_prefs"
        private const val KEY_HOST = "mqtt_host"
        private const val KEY_PORT = "mqtt_port"
        private const val KEY_USE_TLS = "mqtt_use_tls"
        private const val KEY_NAMESPACE = "mqtt_namespace"
        private const val KEY_USERNAME = "mqtt_username"
        private const val KEY_PASSWORD = "mqtt_password"
    }
}
