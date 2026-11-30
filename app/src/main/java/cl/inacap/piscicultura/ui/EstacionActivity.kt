package cl.inacap.piscicultura.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import cl.inacap.piscicultura.domain.Protocol
import cl.inacap.piscicultura.mqtt.MqttManager
import com.example.R
import com.example.databinding.ActivityEstacionBinding
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Actividad Principal (Estación de Monitoreo vía MQTT TLS + HMAC-SHA256).
 * - Habilita controles únicamente tras telemetría en vivo firmada y reciente (nunca por /estado ni históricas).
 * - Muestra errores claros ante clave faltante, fallos TLS, rechazo HMAC, timeout o desfase NTP.
 */
class EstacionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityEstacionBinding
    private val viewModel: EstacionViewModel by viewModels()

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val fullDateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault())

    private val configLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            viewModel.refreshMqttConfigFromStorage()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityEstacionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        setupListeners()
        observeViewModel()
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }
    }

    private fun setupListeners() {
        binding.btnNavMonitoring.setOnClickListener {
            binding.root.smoothScrollTo(0, 0)
        }

        binding.btnNavHistory.setOnClickListener {
            startActivity(Intent(this, HistorialActivity::class.java))
        }

        binding.btnNavConfig.setOnClickListener {
            configLauncher.launch(Intent(this, ConfiguracionActivity::class.java))
        }

        binding.btnConnect.setOnClickListener {
            viewModel.conectarMqtt()
        }

        binding.btnDisconnect.setOnClickListener {
            viewModel.desconectarMqtt()
        }

        binding.btnForzarAlimentacion.setOnClickListener {
            viewModel.dispensarAlimento()
        }

        binding.btnAireadorOn.setOnClickListener {
            viewModel.toggleAireador(true)
        }

        binding.btnAireadorOff.setOnClickListener {
            viewModel.toggleAireador(false)
        }

        binding.btnInterval15.setOnClickListener {
            binding.tilFeedInterval.error = null
            binding.etFeedIntervalSec.setText("15")
            viewModel.actualizarIntervaloAlimentacion(15)
        }

        binding.btnInterval30.setOnClickListener {
            binding.tilFeedInterval.error = null
            binding.etFeedIntervalSec.setText("30")
            viewModel.actualizarIntervaloAlimentacion(30)
        }

        binding.btnInterval60.setOnClickListener {
            binding.tilFeedInterval.error = null
            binding.etFeedIntervalSec.setText("60")
            viewModel.actualizarIntervaloAlimentacion(60)
        }

        binding.btnApplyFeedInterval.setOnClickListener {
            val raw = binding.etFeedIntervalSec.text?.toString()?.trim().orEmpty()
            val parsed = raw.toIntOrNull()
            if (parsed == null || parsed < Protocol.MIN_FEED_INTERVAL_SEC || parsed > Protocol.MAX_FEED_INTERVAL_SEC) {
                binding.tilFeedInterval.error = getString(R.string.estacion_feed_interval_hint)
            } else {
                binding.tilFeedInterval.error = null
                viewModel.actualizarIntervaloAlimentacion(parsed)
            }
        }

        binding.btnOpenHistory.setOnClickListener {
            startActivity(Intent(this, HistorialActivity::class.java))
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        renderUi(state)
                    }
                }

                launch {
                    viewModel.snackbarEvent.collect { message ->
                        Snackbar.make(binding.root, message, Snackbar.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun renderUi(state: EstacionViewModel.UiState) {
        renderBrokerAndEsp32Status(state)
        renderStatusBanner(state)
        renderTelemetryFreshness(state)
        renderTemperatureCard(state)
        renderTelemetryCards(state)
        renderLastResponse(state)
        renderFeedIntervalSection(state)
        renderSyncAndHistoryCard(state)
        updateRemoteControlsEnabled(state.controlsEnabled)
    }

    private fun renderBrokerAndEsp32Status(state: EstacionViewModel.UiState) {
        val brokerText = when (val b = state.brokerState) {
            is MqttManager.BrokerConnectionState.Connected ->
                getString(R.string.estacion_mqtt_status_connected, state.brokerInfoText)
            is MqttManager.BrokerConnectionState.Connecting ->
                getString(R.string.estacion_mqtt_status_connecting, state.brokerInfoText)
            is MqttManager.BrokerConnectionState.Reconnecting ->
                getString(R.string.estacion_mqtt_status_reconnecting, b.delaySeconds, b.attempt)
            is MqttManager.BrokerConnectionState.Error ->
                b.reason
            is MqttManager.BrokerConnectionState.Disconnected ->
                getString(R.string.estacion_mqtt_status_disconnected)
        }

        binding.tvMqttBrokerStatus.text = getString(R.string.estacion_broker_label, brokerText)

        val lwtAdvisory = when (state.advisoryLwtOnline) {
            true -> " " + getString(R.string.estacion_lwt_advisory_suffix, "online")
            false -> " " + getString(R.string.estacion_lwt_advisory_suffix, "offline")
            null -> ""
        }

        val esp32Summary = when {
            !state.isHmacKeyConfigured -> "Clave HMAC pendiente"
            !state.isBrokerConnected -> getString(R.string.estacion_mqtt_status_disconnected)
            state.controlsEnabled -> getString(R.string.estacion_mqtt_esp32_online)
            state.hasReceivedAnyTelemetry -> getString(R.string.estacion_mqtt_esp32_offline)
            else -> getString(R.string.estacion_mqtt_esp32_waiting)
        }
        binding.tvEsp32StatusDetail.text = getString(R.string.estacion_esp32_label, "$esp32Summary$lwtAdvisory")
        binding.tvEsp32StatusDetail.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    !state.isHmacKeyConfigured -> R.color.status_warning
                    state.isBrokerConnected && state.controlsEnabled -> R.color.status_ok
                    state.isBrokerConnected && state.hasReceivedAnyTelemetry && !state.controlsEnabled -> R.color.status_alert
                    state.isBrokerConnected -> R.color.status_warning
                    else -> R.color.md_theme_onSurfaceVariant
                }
            )
        )

        when {
            !state.isHmacKeyConfigured -> {
                binding.tvEstacionConnectionStatus.text = getString(R.string.estacion_banner_hmac_missing_title)
                binding.tvEstacionConnectionStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
                binding.viewConnectionDot.setBackgroundResource(R.drawable.circle_status_inactive)
            }
            state.isBrokerConnected && state.controlsEnabled -> {
                binding.tvEstacionConnectionStatus.text = getString(R.string.estacion_mqtt_esp32_online)
                binding.tvEstacionConnectionStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
                binding.viewConnectionDot.setBackgroundResource(R.drawable.circle_status_connected)
            }
            state.isBrokerConnected && state.hasReceivedAnyTelemetry && !state.controlsEnabled -> {
                binding.tvEstacionConnectionStatus.text = getString(R.string.estacion_banner_esp32_offline_title)
                binding.tvEstacionConnectionStatus.setTextColor(ContextCompat.getColor(this, R.color.status_alert))
                binding.viewConnectionDot.setBackgroundResource(R.drawable.circle_status_inactive)
            }
            state.isBrokerConnected -> {
                binding.tvEstacionConnectionStatus.text = getString(R.string.estacion_mqtt_esp32_waiting)
                binding.tvEstacionConnectionStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
                binding.viewConnectionDot.setBackgroundResource(R.drawable.circle_status_inactive)
            }
            state.isConnectingOrReconnecting -> {
                binding.tvEstacionConnectionStatus.text = brokerText
                binding.tvEstacionConnectionStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
                binding.viewConnectionDot.setBackgroundResource(R.drawable.circle_status_inactive)
            }
            else -> {
                binding.tvEstacionConnectionStatus.text = getString(R.string.estacion_mqtt_status_disconnected)
                binding.tvEstacionConnectionStatus.setTextColor(ContextCompat.getColor(this, R.color.md_theme_onSurfaceVariant))
                binding.viewConnectionDot.setBackgroundResource(R.drawable.circle_status_inactive)
            }
        }

        val canConnect = !state.isBrokerConnected && !state.isConnectingOrReconnecting
        val canDisconnect = state.isBrokerConnected || state.isConnectingOrReconnecting

        binding.btnConnect.isEnabled = canConnect
        binding.btnConnect.alpha = if (canConnect) 1.0f else 0.4f

        binding.btnDisconnect.isEnabled = canDisconnect
        binding.btnDisconnect.alpha = if (canDisconnect) 1.0f else 0.4f
        binding.btnDisconnect.strokeColor = ContextCompat.getColorStateList(
            this,
            if (canDisconnect) R.color.status_alert else R.color.md_theme_outline
        )
        binding.btnDisconnect.setTextColor(
            ContextCompat.getColor(
                this,
                if (canDisconnect) R.color.status_alert else R.color.md_theme_onSurfaceVariant
            )
        )
    }

    private fun renderStatusBanner(state: EstacionViewModel.UiState) {
        when {
            !state.isHmacKeyConfigured -> {
                binding.cardStatusBanner.setBackgroundResource(R.drawable.bg_banner_warning)
                binding.imgBannerStatus.setImageResource(R.drawable.ic_warning)
                binding.imgBannerStatus.imageTintList = ContextCompat.getColorStateList(this, R.color.status_warning)
                binding.tvBannerTitle.text = getString(R.string.estacion_banner_hmac_missing_title)
                binding.tvBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
                binding.tvBannerDesc.text = getString(R.string.estacion_banner_hmac_missing_desc)
            }
            state.brokerState is MqttManager.BrokerConnectionState.Error -> {
                binding.cardStatusBanner.setBackgroundResource(R.drawable.bg_banner_alert)
                binding.imgBannerStatus.setImageResource(R.drawable.ic_warning)
                binding.imgBannerStatus.imageTintList = ContextCompat.getColorStateList(this, R.color.status_alert)
                binding.tvBannerTitle.text = getString(R.string.estacion_banner_alert_title)
                binding.tvBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.status_alert))
                binding.tvBannerDesc.text = state.brokerState.reason
            }
            !state.isBrokerConnected -> {
                binding.cardStatusBanner.setBackgroundResource(R.drawable.bg_banner_info)
                binding.imgBannerStatus.setImageResource(R.drawable.ic_info)
                binding.imgBannerStatus.imageTintList = ContextCompat.getColorStateList(this, R.color.md_theme_primary)
                binding.tvBannerTitle.text = when (val b = state.brokerState) {
                    is MqttManager.BrokerConnectionState.Reconnecting ->
                        getString(R.string.estacion_mqtt_status_reconnecting, b.delaySeconds, b.attempt)
                    is MqttManager.BrokerConnectionState.Connecting ->
                        getString(R.string.estacion_mqtt_status_connecting, state.brokerInfoText)
                    else -> getString(R.string.estacion_mqtt_status_disconnected)
                }
                binding.tvBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.md_theme_primary))
                val reconnectError = (state.brokerState as? MqttManager.BrokerConnectionState.Reconnecting)?.lastError
                binding.tvBannerDesc.text = when {
                    !reconnectError.isNullOrBlank() -> reconnectError
                    state.hasReceivedAnyTelemetry -> getString(R.string.estacion_banner_esp32_offline_desc)
                    else -> getString(R.string.estacion_banner_waiting_desc)
                }
            }
            !state.controlsEnabled && state.hasReceivedAnyTelemetry -> {
                binding.cardStatusBanner.setBackgroundResource(R.drawable.bg_banner_alert)
                binding.imgBannerStatus.setImageResource(R.drawable.ic_warning)
                binding.imgBannerStatus.imageTintList = ContextCompat.getColorStateList(this, R.color.status_alert)
                binding.tvBannerTitle.text = getString(R.string.estacion_banner_esp32_offline_title)
                binding.tvBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.status_alert))
                binding.tvBannerDesc.text = state.controlBlockReason
                    ?: state.lastSecurityNotice
                    ?: getString(R.string.estacion_banner_esp32_offline_desc)
            }
            state.hasReceivedAnyTelemetry -> {
                val turbOutOfRange = (state.turbidez ?: 0f) > 60.0f
                val tempVal = state.temperatura
                val tempValid = state.isTemperaturaDisponible && tempVal != null
                val tempOutOfRange = tempValid &&
                    (tempVal!! < state.temperaturaMin || tempVal > state.temperaturaMax)
                val sensorError = state.sensorEstado.equals("error", ignoreCase = true) ||
                    (!state.isTemperaturaDisponible && state.sensorTemperatura != null)
                val generalAlert = state.estadoGeneral.equals("alerta", ignoreCase = true)

                when {
                    turbOutOfRange || tempOutOfRange || generalAlert -> {
                        binding.cardStatusBanner.setBackgroundResource(R.drawable.bg_banner_alert)
                        binding.imgBannerStatus.setImageResource(R.drawable.ic_warning)
                        binding.imgBannerStatus.imageTintList =
                            ContextCompat.getColorStateList(this, R.color.status_alert)
                        binding.tvBannerTitle.text = getString(R.string.estacion_banner_alert_title)
                        binding.tvBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.status_alert))
                        binding.tvBannerDesc.text = when {
                            turbOutOfRange && tempOutOfRange -> String.format(
                                Locale.getDefault(),
                                "Turbidez (>60%%) y temp. ambiental (%.1f °C) fuera de rango.",
                                tempVal
                            )
                            tempOutOfRange -> String.format(
                                Locale.getDefault(),
                                "Temp. ambiental (%.1f °C) fuera del rango %.1f–%.1f °C.",
                                tempVal,
                                state.temperaturaMin,
                                state.temperaturaMax
                            )
                            turbOutOfRange -> "La turbidez del agua supera el 60 % recomendado."
                            else -> "El estanque reporta estado de alerta en telemetría."
                        }
                    }
                    sensorError -> {
                        binding.cardStatusBanner.setBackgroundResource(R.drawable.bg_banner_warning)
                        binding.imgBannerStatus.setImageResource(R.drawable.ic_warning)
                        binding.imgBannerStatus.imageTintList =
                            ContextCompat.getColorStateList(this, R.color.status_warning)
                        binding.tvBannerTitle.text = getString(R.string.estacion_temp_unavailable)
                        binding.tvBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
                        binding.tvBannerDesc.text = "El sensor ambiental DHT11 reportó error de lectura."
                    }
                    state.rejectedMacCount > 0 && state.lastSecurityNotice != null -> {
                        binding.cardStatusBanner.setBackgroundResource(R.drawable.bg_banner_warning)
                        binding.imgBannerStatus.setImageResource(R.drawable.ic_warning)
                        binding.imgBannerStatus.imageTintList =
                            ContextCompat.getColorStateList(this, R.color.status_warning)
                        binding.tvBannerTitle.text = getString(R.string.estacion_banner_ok_title)
                        binding.tvBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
                        binding.tvBannerDesc.text = "${state.lastSecurityNotice} (${state.rejectedMacCount} descartados)"
                    }
                    else -> {
                        binding.cardStatusBanner.setBackgroundResource(R.drawable.bg_banner_ok)
                        binding.imgBannerStatus.setImageResource(R.drawable.ic_check_circle)
                        binding.imgBannerStatus.imageTintList =
                            ContextCompat.getColorStateList(this, R.color.status_ok)
                        binding.tvBannerTitle.text = getString(R.string.estacion_banner_ok_title)
                        binding.tvBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
                        binding.tvBannerDesc.text = getString(R.string.estacion_banner_ok_desc)
                    }
                }
            }
            else -> {
                binding.cardStatusBanner.setBackgroundResource(R.drawable.bg_banner_info)
                binding.imgBannerStatus.setImageResource(R.drawable.ic_info)
                binding.imgBannerStatus.imageTintList = ContextCompat.getColorStateList(this, R.color.md_theme_primary)
                binding.tvBannerTitle.text = getString(R.string.estacion_banner_waiting_title)
                binding.tvBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.md_theme_primary))
                binding.tvBannerDesc.text = state.lastSecurityNotice
                    ?: state.controlBlockReason
                    ?: getString(R.string.estacion_mqtt_esp32_waiting)
            }
        }
    }

    private fun renderTelemetryFreshness(state: EstacionViewModel.UiState) {
        if (state.hasReceivedAnyTelemetry && state.lastTelemetryAtMillis > 0L) {
            val formattedTime = timeFormat.format(Date(state.lastTelemetryAtMillis))
            val relative = formatRelativeSeconds(state.secondsSinceLastTelemetry)
            binding.tvUltimaActualizacion.text = "Recibido: $formattedTime ($relative)"
        } else {
            binding.tvUltimaActualizacion.text = getString(R.string.estacion_waiting_telemetry)
        }

        val showOfflineWarning = state.hasReceivedAnyTelemetry && !state.controlsEnabled
        binding.tvAlertaDesactualizado.visibility = if (showOfflineWarning) View.VISIBLE else View.GONE
        binding.tvUltimaActualizacion.setTextColor(
            ContextCompat.getColor(
                this,
                if (showOfflineWarning) R.color.status_warning else R.color.md_theme_onSurfaceVariant
            )
        )

        if (state.hasReceivedAnyTelemetry) {
            binding.tvOriginalTimestamp.text = if (state.currentTimestampMs != null) {
                getString(
                    R.string.estacion_timestamp_original,
                    fullDateFormat.format(Date(state.currentTimestampMs))
                )
            } else {
                getString(R.string.estacion_timestamp_unavailable)
            }
            binding.tvOriginalTimestamp.visibility = View.VISIBLE
        } else {
            binding.tvOriginalTimestamp.visibility = View.GONE
        }
    }

    private fun renderTemperatureCard(state: EstacionViewModel.UiState) {
        val neutralColor = ContextCompat.getColor(this, R.color.md_theme_onSurfaceVariant)
        val okColor = ContextCompat.getColor(this, R.color.status_ok)
        val warningColor = ContextCompat.getColor(this, R.color.status_warning)
        val alertColor = ContextCompat.getColor(this, R.color.status_alert)
        val primaryColor = ContextCompat.getColor(this, R.color.md_theme_primary)
        val outlineColor = ContextCompat.getColor(this, R.color.md_theme_outline)
        val density = resources.displayMetrics.density

        val sensorName = state.sensorTemperatura?.takeIf { it.isNotBlank() } ?: "DHT11"
        binding.tvTempIdealLabel.text = getString(
            R.string.estacion_temp_range_label,
            sensorName,
            state.temperaturaMin,
            state.temperaturaMax
        )

        if (!state.hasReceivedAnyTelemetry) {
            binding.tvTempValor.text = "--.- °C"
            binding.tvTempValor.textSize = 22f
            binding.tvTempValor.setTextColor(neutralColor)
            binding.tvTempEstadoRango.text = getString(R.string.estacion_temp_no_sensor_note)
            binding.tvTempEstadoRango.setTextColor(neutralColor)
            binding.imgTempIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.md_theme_onSurfaceVariant)
            binding.cardEstacionTemp.strokeColor = outlineColor
            binding.cardEstacionTemp.strokeWidth = (1f * density).toInt()
            return
        }

        val temp = state.temperatura
        val sensorError = state.sensorEstado.equals("error", ignoreCase = true) ||
            !state.isTemperaturaDisponible ||
            temp == null

        if (sensorError) {
            binding.tvTempValor.text = getString(R.string.estacion_temp_unavailable)
            binding.tvTempValor.textSize = 16f
            binding.tvTempValor.setTextColor(if (state.controlsEnabled) warningColor else neutralColor)
            binding.tvTempEstadoRango.text = if (state.sensorEstado.equals("error", ignoreCase = true)) {
                "$sensorName • Error de lectura"
            } else {
                getString(R.string.estacion_temp_sensor_error)
            }
            binding.tvTempEstadoRango.setTextColor(if (state.controlsEnabled) alertColor else neutralColor)
            binding.imgTempIcon.imageTintList = ContextCompat.getColorStateList(
                this,
                if (state.controlsEnabled) R.color.status_warning else R.color.md_theme_onSurfaceVariant
            )
            binding.cardEstacionTemp.strokeColor = if (state.controlsEnabled) warningColor else outlineColor
            binding.cardEstacionTemp.strokeWidth = ((if (state.controlsEnabled) 1.5f else 1f) * density).toInt()
            return
        }

        val validTemp = temp!!
        val outOfRange = validTemp < state.temperaturaMin || validTemp > state.temperaturaMax
        val sensorStatusTag = state.sensorEstado?.uppercase(Locale.getDefault()) ?: "OK"

        binding.tvTempValor.text = String.format(Locale.getDefault(), "%.1f °C", validTemp)
        binding.tvTempValor.textSize = 24f
        binding.tvTempValor.setTextColor(
            when {
                !state.controlsEnabled -> neutralColor
                outOfRange -> alertColor
                else -> primaryColor
            }
        )

        binding.tvTempEstadoRango.text = if (outOfRange) {
            getString(R.string.estacion_temp_sensor_ok_alert, "$sensorName $sensorStatusTag")
        } else {
            getString(R.string.estacion_temp_sensor_ok_normal, "$sensorName $sensorStatusTag")
        }
        binding.tvTempEstadoRango.setTextColor(
            when {
                !state.controlsEnabled -> neutralColor
                outOfRange -> alertColor
                else -> okColor
            }
        )
        binding.imgTempIcon.imageTintList = ContextCompat.getColorStateList(
            this,
            when {
                !state.controlsEnabled -> R.color.md_theme_onSurfaceVariant
                outOfRange -> R.color.status_alert
                else -> R.color.md_theme_primary
            }
        )
        binding.cardEstacionTemp.strokeColor = if (state.controlsEnabled && outOfRange) alertColor else outlineColor
        binding.cardEstacionTemp.strokeWidth = ((if (state.controlsEnabled && outOfRange) 2f else 1f) * density).toInt()
    }

    private fun renderTelemetryCards(state: EstacionViewModel.UiState) {
        val neutralColor = ContextCompat.getColor(this, R.color.md_theme_onSurfaceVariant)
        val alertColor = ContextCompat.getColor(this, R.color.status_alert)
        val okColor = ContextCompat.getColor(this, R.color.status_ok)
        val outlineColor = ContextCompat.getColor(this, R.color.md_theme_outline)
        val density = resources.displayMetrics.density

        if (!state.hasReceivedAnyTelemetry) {
            binding.tvTurbValor.text = "--.- %"
            binding.tvTurbValor.setTextColor(neutralColor)
            binding.tvTurbEstadoRango.text = "Sin datos"
            binding.tvTurbEstadoRango.setTextColor(neutralColor)
            binding.cardEstacionTurb.strokeColor = outlineColor
            binding.cardEstacionTurb.strokeWidth = (1f * density).toInt()

            binding.tvAireadorValor.text = "SIN DATOS"
            binding.tvAireadorValor.setTextColor(neutralColor)
            binding.tvAireadorModoDisplay.text = "Sin datos"

            binding.tvAlimentadorValor.text = "SIN DATOS"
            binding.tvAlimentadorValor.setTextColor(neutralColor)
            binding.tvAlimentadorMensajeDisplay.text = "Sin datos"
            binding.tvAlimentadorMensajeDisplay.setTextColor(neutralColor)
            updateAeratorButtonsHighlight(null)
            return
        }

        val turb = state.turbidez ?: 0f
        binding.tvTurbValor.text = String.format(Locale.getDefault(), "%.1f %%", turb)
        val turbExcedida = turb > 60.0f
        binding.tvTurbValor.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    !state.controlsEnabled -> R.color.md_theme_onSurfaceVariant
                    turbExcedida -> R.color.status_alert
                    else -> R.color.md_theme_primary
                }
            )
        )
        binding.tvTurbEstadoRango.text = if (turbExcedida) "Agua turbia (>60%)" else "Normal (<=60%)"
        binding.tvTurbEstadoRango.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    !state.controlsEnabled -> R.color.md_theme_onSurfaceVariant
                    turbExcedida -> R.color.status_alert
                    else -> R.color.status_ok
                }
            )
        )
        binding.cardEstacionTurb.strokeColor = if (state.controlsEnabled && turbExcedida) alertColor else outlineColor
        binding.cardEstacionTurb.strokeWidth = ((if (state.controlsEnabled && turbExcedida) 2f else 1f) * density).toInt()

        val aireadorOn = state.aireadorEncendido == true
        binding.tvAireadorValor.text = if (aireadorOn) "ENCENDIDO" else "APAGADO"
        binding.tvAireadorValor.setTextColor(
            when {
                !state.controlsEnabled -> neutralColor
                aireadorOn -> alertColor
                else -> okColor
            }
        )
        binding.tvAireadorModoDisplay.text = if (state.controlsEnabled) {
            getString(R.string.estacion_aerator_direct_label)
        } else {
            getString(R.string.estacion_aerator_last_state)
        }
        updateAeratorButtonsHighlight(state.aireadorEncendido)

        when {
            state.alimentadorActivo == true -> {
                binding.tvAlimentadorValor.text = "DISPENSANDO"
                binding.tvAlimentadorValor.setTextColor(
                    if (state.controlsEnabled) alertColor else neutralColor
                )
                binding.tvAlimentadorMensajeDisplay.text = "Dispensando alimento..."
                binding.tvAlimentadorMensajeDisplay.setTextColor(neutralColor)
            }
            state.alimentadorPospuesto == true -> {
                binding.tvAlimentadorValor.text = "POSPUESTO"
                binding.tvAlimentadorValor.setTextColor(
                    ContextCompat.getColor(
                        this,
                        if (state.controlsEnabled) R.color.status_warning else R.color.md_theme_onSurfaceVariant
                    )
                )
                binding.tvAlimentadorMensajeDisplay.text = "En espera (aireador encendido)"
                binding.tvAlimentadorMensajeDisplay.setTextColor(neutralColor)
            }
            else -> {
                binding.tvAlimentadorValor.text = "EN ESPERA"
                binding.tvAlimentadorValor.setTextColor(
                    if (state.controlsEnabled) okColor else neutralColor
                )
                val segs = state.proxAlimentacionSeg
                val intervalo = state.intervaloAlimentacionSeg
                binding.tvAlimentadorMensajeDisplay.text = when {
                    !state.controlsEnabled && intervalo != null -> "Último intervalo: $intervalo s"
                    segs != null -> "Próxima comida en: $segs s"
                    intervalo != null -> "Cada $intervalo s"
                    else -> "Operativo"
                }
                binding.tvAlimentadorMensajeDisplay.setTextColor(neutralColor)
            }
        }
    }

    private fun updateAeratorButtonsHighlight(isOn: Boolean?) {
        val density = resources.displayMetrics.density
        binding.btnAireadorOn.strokeWidth = ((if (isOn == true) 2.5f else 1f) * density).toInt()
        binding.btnAireadorOff.strokeWidth = ((if (isOn == false) 2.5f else 1f) * density).toInt()
    }

    private fun renderLastResponse(state: EstacionViewModel.UiState) {
        val timeoutMsg = state.commandTimeoutMessage
        val correlated = state.lastCorrelatedResponse

        when {
            state.isCommandPending -> {
                binding.tvLastResponseBadge.text = "PENDIENTE"
                binding.tvLastResponseBadge.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
                binding.tvLastResponseMessage.text = getString(R.string.estacion_response_pending)
                binding.tvLastResponseTime.visibility = View.GONE
            }
            !timeoutMsg.isNullOrBlank() -> {
                binding.tvLastResponseBadge.text = "TIMEOUT"
                binding.tvLastResponseBadge.setTextColor(ContextCompat.getColor(this, R.color.status_alert))
                binding.tvLastResponseMessage.text = timeoutMsg
                binding.tvLastResponseTime.visibility = View.GONE
            }
            correlated == null -> {
                binding.tvLastResponseBadge.text = "--"
                binding.tvLastResponseBadge.setTextColor(ContextCompat.getColor(this, R.color.md_theme_onSurfaceVariant))
                binding.tvLastResponseMessage.text = getString(R.string.estacion_response_none)
                binding.tvLastResponseTime.visibility = View.GONE
            }
            else -> {
                val resp = correlated.response
                val badgeColor = ContextCompat.getColor(
                    this,
                    if (resp.isSuccess) R.color.status_ok else R.color.status_alert
                )
                binding.tvLastResponseBadge.text = "${resp.tipo}: ${resp.codigo}"
                binding.tvLastResponseBadge.setTextColor(badgeColor)

                val friendlyDesc = Protocol.describeResponseCode(resp.codigo, resp.isSuccess)
                val shortId = if (resp.id.length > 8) "${resp.id.take(8)}…" else resp.id
                val matched = correlated.matchedCommand
                binding.tvLastResponseMessage.text = when {
                    matched != null -> getString(R.string.estacion_response_correlated, matched.description, friendlyDesc)
                    resp.id.isNotBlank() -> getString(R.string.estacion_response_uncorrelated, friendlyDesc, shortId)
                    else -> friendlyDesc
                }

                val formattedTime = timeFormat.format(Date(resp.receivedAtMillis))
                val uptimeMs = resp.uptimeMs
                binding.tvLastResponseTime.text = if (uptimeMs != null) {
                    val uptimeSec = (uptimeMs / 1000L).toInt()
                    getString(
                        R.string.estacion_response_time_uptime,
                        formattedTime,
                        formatDurationWords(uptimeSec)
                    )
                } else {
                    getString(R.string.estacion_response_time_prefix, formattedTime)
                }
                binding.tvLastResponseTime.visibility = View.VISIBLE
            }
        }
    }

    private fun renderFeedIntervalSection(state: EstacionViewModel.UiState) {
        val intervalo = state.intervaloAlimentacionSeg
        binding.tvCurrentFeedInterval.text = if (intervalo != null) {
            getString(R.string.estacion_feed_interval_current, intervalo)
        } else {
            getString(R.string.estacion_feed_interval_unknown)
        }

        val density = resources.displayMetrics.density
        val primaryColor = ContextCompat.getColorStateList(this, R.color.md_theme_primary)
        val outlineColor = ContextCompat.getColorStateList(this, R.color.md_theme_outline)
        val presetButtons = listOf(
            binding.btnInterval15 to 15,
            binding.btnInterval30 to 30,
            binding.btnInterval60 to 60
        )
        presetButtons.forEach { (button, seconds) ->
            val isSelected = intervalo == seconds
            button.strokeWidth = ((if (isSelected) 2f else 1f) * density).toInt()
            button.strokeColor = if (isSelected) primaryColor else outlineColor
        }
    }

    private fun renderSyncAndHistoryCard(state: EstacionViewModel.UiState) {
        binding.tvSyncCounts.text = getString(
            R.string.estacion_local_counts,
            state.totalSavedCount,
            state.liveSavedCount,
            state.historicalSavedCount
        )
        binding.btnOpenHistory.text = getString(R.string.estacion_sync_btn_history, state.totalSavedCount)

        binding.progressSyncDiscrete.visibility = if (state.isProcessingBurst) View.VISIBLE else View.GONE

        when {
            state.isProcessingBurst -> {
                binding.tvSyncStatusHeadline.text = getString(R.string.estacion_sync_processing_burst)
                binding.imgSyncIndicator.setImageResource(R.drawable.ic_info)
                binding.imgSyncIndicator.imageTintList =
                    ContextCompat.getColorStateList(this, R.color.md_theme_primary)
            }
            state.totalSavedCount == 0 -> {
                binding.tvSyncStatusHeadline.text = getString(R.string.estacion_sync_status_empty)
                binding.imgSyncIndicator.setImageResource(R.drawable.ic_info)
                binding.imgSyncIndicator.imageTintList =
                    ContextCompat.getColorStateList(this, R.color.md_theme_onSurfaceVariant)
            }
            else -> {
                binding.tvSyncStatusHeadline.text = getString(R.string.estacion_sync_status_saved)
                binding.imgSyncIndicator.setImageResource(R.drawable.ic_check_circle)
                binding.imgSyncIndicator.imageTintList =
                    ContextCompat.getColorStateList(this, R.color.status_ok)
            }
        }

        binding.chartTurbidityTrend.submitBatch(state.turbidityChartPoints)
        binding.chartTemperatureTrend.submitBatch(
            newPoints = state.temperatureChartPoints,
            tempMin = state.temperaturaMin,
            tempMax = state.temperaturaMax
        )

        if (state.recentReadings.isEmpty()) {
            binding.tvHistoryPreviewSummary.text = getString(R.string.estacion_history_preview_empty)
        } else {
            val previewLines = state.recentReadings.take(3).joinToString("\n") { rec ->
                val originTag = if (rec.isHistorical) {
                    getString(R.string.historial_badge_historical)
                } else {
                    getString(R.string.historial_badge_live)
                }
                val whenLabel = if (rec.timestampMs != null) {
                    timeFormat.format(Date(rec.timestampMs))
                } else {
                    getString(R.string.estacion_timestamp_unavailable)
                }
                val tempLabel = if (rec.temperaturaDisponible && rec.temperatura != null) {
                    String.format(Locale.getDefault(), "%.1f °C", rec.temperatura)
                } else {
                    "N/D"
                }
                String.format(
                    Locale.getDefault(),
                    "• Temp: %s • Turb: %.1f%% • %s • %s",
                    tempLabel,
                    rec.turbidez,
                    whenLabel,
                    originTag
                )
            }
            binding.tvHistoryPreviewSummary.text = previewLines
        }
    }

    private fun updateRemoteControlsEnabled(enabled: Boolean) {
        val alpha = if (enabled) 1.0f else 0.5f
        binding.btnForzarAlimentacion.isEnabled = enabled
        binding.btnForzarAlimentacion.alpha = alpha
        binding.btnAireadorOn.isEnabled = enabled
        binding.btnAireadorOn.alpha = alpha
        binding.btnAireadorOff.isEnabled = enabled
        binding.btnAireadorOff.alpha = alpha
        binding.btnInterval15.isEnabled = enabled
        binding.btnInterval15.alpha = alpha
        binding.btnInterval30.isEnabled = enabled
        binding.btnInterval30.alpha = alpha
        binding.btnInterval60.isEnabled = enabled
        binding.btnInterval60.alpha = alpha
        binding.etFeedIntervalSec.isEnabled = enabled
        binding.tilFeedInterval.isEnabled = enabled
        binding.btnApplyFeedInterval.isEnabled = enabled
        binding.btnApplyFeedInterval.alpha = alpha
    }

    private fun formatRelativeSeconds(seconds: Int): String {
        val safe = seconds.coerceAtLeast(0)
        return when {
            safe < 60 -> "hace $safe s"
            safe < 3600 -> "hace ${safe / 60} min"
            else -> "hace ${safe / 3600} h"
        }
    }

    private fun formatDurationWords(seconds: Int): String {
        val safe = seconds.coerceAtLeast(0)
        return when {
            safe < 60 -> "$safe s"
            safe < 3600 -> "${safe / 60} min ${safe % 60} s"
            else -> "${safe / 3600} h ${(safe % 3600) / 60} min"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            viewModel.desconectarMqtt()
        }
    }
}
