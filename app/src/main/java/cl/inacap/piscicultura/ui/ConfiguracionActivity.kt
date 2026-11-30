package cl.inacap.piscicultura.ui

import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import cl.inacap.piscicultura.mqtt.MqttConfig
import cl.inacap.piscicultura.mqtt.MqttConfigStorage
import com.example.R
import com.example.databinding.ActivityConfiguracionBinding
import com.google.android.material.snackbar.Snackbar

/**
 * Pantalla de configuración MQTT centralizada.
 * Permite revisar o ajustar broker, puerto, namespace y parámetros preparados para TLS/autenticación.
 */
class ConfiguracionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityConfiguracionBinding
    private lateinit var configStorage: MqttConfigStorage

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityConfiguracionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        configStorage = MqttConfigStorage(this)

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
        binding.switchConfigTls.isChecked = settings.useTls
        binding.etConfigUsername.setText(settings.username)
        binding.etConfigPassword.setText(settings.tokenOrPassword)
        updateTopicsPreview(settings.namespace)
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

        binding.switchConfigTls.setOnCheckedChangeListener { _, isChecked ->
            val currentPort = binding.etConfigPort.text?.toString()?.trim()?.toIntOrNull()
            if (isChecked && currentPort == MqttConfig.DEFAULT_PORT) {
                binding.etConfigPort.setText(MqttConfig.DEFAULT_TLS_PORT.toString())
            } else if (!isChecked && currentPort == MqttConfig.DEFAULT_TLS_PORT) {
                binding.etConfigPort.setText(MqttConfig.DEFAULT_PORT.toString())
            }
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
            setResult(RESULT_OK)
            Snackbar.make(binding.root, getString(R.string.config_reset_done), Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun saveAndReturn() {
        val host = binding.etConfigHost.text?.toString()?.trim().orEmpty()
        val port = binding.etConfigPort.text?.toString()?.trim()?.toIntOrNull()
        val namespace = binding.etConfigNamespace.text?.toString()?.trim()?.trim('/').orEmpty()
        val useTls = binding.switchConfigTls.isChecked
        val username = binding.etConfigUsername.text?.toString()?.trim().orEmpty()
        val password = binding.etConfigPassword.text?.toString()?.trim().orEmpty()

        var valid = true
        if (host.isBlank()) {
            binding.tilConfigHost.error = getString(R.string.config_error_host)
            valid = false
        } else {
            binding.tilConfigHost.error = null
        }

        if (port == null || port !in 1..65535) {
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

        if (!valid) return

        configStorage.saveSettings(
            MqttConfigStorage.StoredMqttSettings(
                host = host,
                port = port!!,
                useTls = useTls,
                namespace = namespace,
                username = username,
                tokenOrPassword = password
            )
        )
        setResult(RESULT_OK)
        finish()
    }

    private fun updateTopicsPreview(namespace: String) {
        val clean = namespace.trim().trim('/').ifBlank { MqttConfig.DEFAULT_NAMESPACE }
        binding.tvConfigTopicsPreview.text = buildString {
            append("• $clean/telemetria\n")
            append("• $clean/comandos\n")
            append("• $clean/respuestas\n")
            append("• $clean/estado\n")
            append("• $clean/sync/ack")
        }
    }
}
