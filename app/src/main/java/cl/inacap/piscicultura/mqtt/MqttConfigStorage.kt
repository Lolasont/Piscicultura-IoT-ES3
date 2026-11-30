package cl.inacap.piscicultura.mqtt

import android.content.Context
import cl.inacap.piscicultura.security.DeviceAuthProvider
import cl.inacap.piscicultura.security.DeviceCredentials
import javax.net.ssl.SSLSocketFactory

/**
 * Almacenamiento centralizado de la configuración MQTT del estanque.
 * Mantiene por defecto broker.hivemq.com:1883 y el namespace del firmware funcional,
 * dejando preparada la activación de TLS (8883) y credenciales de dispositivo.
 */
class MqttConfigStorage(context: Context) {

    data class StoredMqttSettings(
        val host: String = MqttConfig.DEFAULT_HOST,
        val port: Int = MqttConfig.DEFAULT_PORT,
        val useTls: Boolean = false,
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
        val useTls = prefs.getBoolean(KEY_USE_TLS, false)
        val defaultPort = if (useTls) MqttConfig.DEFAULT_TLS_PORT else MqttConfig.DEFAULT_PORT
        val port = prefs.getInt(KEY_PORT, defaultPort)
            .takeIf { it in 1..65535 }
            ?: defaultPort
        val namespace = prefs.getString(KEY_NAMESPACE, MqttConfig.DEFAULT_NAMESPACE)
            ?.trim()
            ?.trim('/')
            ?.takeIf { it.isNotEmpty() }
            ?: MqttConfig.DEFAULT_NAMESPACE
        val username = prefs.getString(KEY_USERNAME, "")?.trim().orEmpty()
        val tokenOrPassword = prefs.getString(KEY_PASSWORD, "")?.trim().orEmpty()

        return StoredMqttSettings(
            host = host,
            port = port,
            useTls = useTls,
            namespace = namespace,
            username = username,
            tokenOrPassword = tokenOrPassword
        )
    }

    fun loadConfig(): MqttConfig {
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

        val tlsProvider: (() -> SSLSocketFactory?)? = if (settings.useTls) {
            { SSLSocketFactory.getDefault() as? SSLSocketFactory }
        } else {
            null
        }

        return MqttConfig(
            host = settings.host,
            port = settings.port,
            useTls = settings.useTls,
            namespace = settings.namespace,
            tlsSocketFactoryProvider = tlsProvider,
            deviceAuthProvider = authProvider
        )
    }

    fun saveSettings(settings: StoredMqttSettings) {
        prefs.edit()
            .putString(KEY_HOST, settings.host.trim().ifBlank { MqttConfig.DEFAULT_HOST })
            .putInt(KEY_PORT, settings.port.coerceIn(1, 65535))
            .putBoolean(KEY_USE_TLS, settings.useTls)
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
