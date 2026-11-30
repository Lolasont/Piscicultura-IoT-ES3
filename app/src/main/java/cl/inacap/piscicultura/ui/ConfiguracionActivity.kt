package cl.inacap.piscicultura.ui

import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import cl.inacap.piscicultura.mqtt.MqttConfig
import cl.inacap.piscicultura.mqtt.MqttConfigStorage
import cl.inacap.piscicultura.security.HmacCrypto
import cl.inacap.piscicultura.security.HmacKeyStore
import com.example.R
import com.example.databinding.ActivityConfiguracionBinding
import com.google.android.material.snackbar.Snackbar

/**
 * Pantalla de configuración MQTT centralizada.
 * - Exige TLS (puerto 8883 por defecto, sin retroceso a 1883).
 * - Solicita y almacena cifrada (Android Keystore) la clave HMAC-SHA256 de 64 caracteres hex ASCII.
 */
class ConfiguracionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityConfiguracionBinding
    private lateinit var configStorage: MqttConfigStorage
    private lateinit var hmacKeyStore: HmacKeyStore

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityConfiguracionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        configStorage = MqttConfigStorage(this)
        hmacKeyStore = HmacKeyStore(this)

        populateFields(configStorage.loadSettings())
        setupListeners()
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }
    }

    private fun populateFields(settings: MqttConfigStorage.StoredMqttSettings) {
        binding.etConfigHost.setText(settings.host)
        binding.etConfigPort.setText(settings.port.toString())
        binding.etConfigNamespace.setText(settings.namespace)
        binding.switchConfigTls.isChecked = true
        binding.switchConfigTls.isEnabled = false
        binding.etConfigUsername.setText(settings.username)
        binding.etConfigPassword.setText(settings.tokenOrPassword)

        val currentHmacKey = hmacKeyStore.getKey()
        if (!currentHmacKey.isNullOrBlank()) {
            binding.etConfigHmacKey.setText(currentHmacKey)
        }
        updateHmacStatusLabel()
        updateTopicsPreview(settings.namespace)
    }

    private fun updateHmacStatusLabel() {
        binding.tvConfigHmacStatus.text = when {
            hmacKeyStore.isPersistedInKeystore() -> getString(R.string.config_hmac_status_saved)
            hmacKeyStore.hasKey() -> getString(R.string.config_hmac_status_session)
            else -> getString(R.string.config_hmac_status_missing)
        }
    }

    private fun setupListeners() {
        binding.btnConfigVolver.setOnClickListener {
            finish()
        }

        binding.etConfigNamespace.doAfterTextChanged { text ->
            val ns = text?.toString()?.trim()?.trim('/').orEmpty()
                .ifBlank { MqttConfig.DEFAULT_NAMESPACE }
            updateTopicsPreview(ns)
        }

        binding.etConfigHmacKey.doAfterTextChanged {
            binding.tilConfigHmacKey.error = null
        }

        binding.btnConfigSave.setOnClickListener {
            saveAndReturn()
        }

        binding.btnConfigReset.setOnClickListener {
            val defaults = configStorage.resetToDefaults()
            populateFields(defaults)
            binding.tilConfigHost.error = null
            binding.tilConfigPort.error = null
            binding.tilConfigNamespace.error = null
            binding.tilConfigHmacKey.error = null
            setResult(RESULT_OK)
            Snackbar.make(binding.root, getString(R.string.config_reset_done), Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun saveAndReturn() {
        val host = binding.etConfigHost.text?.toString()?.trim().orEmpty()
        val port = binding.etConfigPort.text?.toString()?.trim()?.toIntOrNull()
        val namespace = binding.etConfigNamespace.text?.toString()?.trim()?.trim('/').orEmpty()
        val hmacKeyInput = binding.etConfigHmacKey.text?.toString()?.trim().orEmpty()
        val username = binding.etConfigUsername.text?.toString()?.trim().orEmpty()
        val password = binding.etConfigPassword.text?.toString()?.trim().orEmpty()

        var valid = true
        if (host.isBlank()) {
            binding.tilConfigHost.error = getString(R.string.config_error_host)
            valid = false
        } else {
            binding.tilConfigHost.error = null
        }

        if (port == null || port !in 1..65535 || port == MqttConfig.LEGACY_INSECURE_PORT) {
            binding.tilConfigPort.error = getString(R.string.config_error_port)
            valid = false
        } else {
            binding.tilConfigPort.error = null
        }

        if (namespace.isBlank()) {
            binding.tilConfigNamespace.error = getString(R.string.config_error_namespace)
            valid = false
        } else {
            binding.tilConfigNamespace.error = null
        }

        if (!HmacCrypto.isValidHmacKey(hmacKeyInput)) {
            binding.tilConfigHmacKey.error = getString(R.string.config_error_hmac_key)
            valid = false
        } else {
            binding.tilConfigHmacKey.error = null
        }

        if (!valid) return

        val saveHmac = hmacKeyStore.saveKey(hmacKeyInput)
        if (saveHmac == HmacKeyStore.SaveResult.INVALID_KEY_FORMAT) {
            binding.tilConfigHmacKey.error = getString(R.string.config_error_hmac_key)
            return
        }

        configStorage.saveSettings(
            MqttConfigStorage.StoredMqttSettings(
                host = host,
                port = port!!,
                useTls = true,
                namespace = namespace,
                username = username,
                tokenOrPassword = password
            )
        )
        updateHmacStatusLabel()
        setResult(RESULT_OK)
        finish()
    }

    private fun updateTopicsPreview(namespace: String) {
        val clean = namespace.trim().trim('/').ifBlank { MqttConfig.DEFAULT_NAMESPACE }
        binding.tvConfigTopicsPreview.text = buildString {
            append("• $clean/telemetria (HMAC)\n")
            append("• $clean/comandos (HMAC)\n")
            append("• $clean/respuestas (HMAC)\n")
            append("• $clean/sync/ack (HMAC)\n")
            append("• $clean/estado (LWT orientativo sin firma)")
        }
    }
}
