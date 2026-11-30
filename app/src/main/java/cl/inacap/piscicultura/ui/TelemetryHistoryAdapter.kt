package cl.inacap.piscicultura.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import cl.inacap.piscicultura.data.repository.MqttTelemetryRecord
import com.example.R
import com.example.databinding.ItemTelemetryHistoryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TelemetryHistoryAdapter :
    ListAdapter<MqttTelemetryRecord, TelemetryHistoryAdapter.HistoryViewHolder>(DiffCallback) {

    private val fullDateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault())
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryViewHolder {
        val binding = ItemTelemetryHistoryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return HistoryViewHolder(binding)
    }

    override fun onBindViewHolder(holder: HistoryViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class HistoryViewHolder(
        private val binding: ItemTelemetryHistoryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: MqttTelemetryRecord) {
            val ctx = binding.root.context
            val seqPrefix = item.seq?.let { "Seq #$it • " } ?: ""
            val shortId = if (item.readingId.length > 20) {
                "${item.readingId.take(18)}…"
            } else {
                item.readingId
            }
            binding.tvHistorySeqAndId.text = "${seqPrefix}ID: $shortId"

            if (item.isHistorical) {
                binding.tvHistoryOriginBadge.text = ctx.getString(R.string.historial_badge_historical)
                binding.tvHistoryOriginBadge.setTextColor(ContextCompat.getColor(ctx, R.color.md_theme_primary))
                binding.tvHistoryOriginBadge.setBackgroundResource(R.drawable.bg_banner_info)
            } else {
                binding.tvHistoryOriginBadge.text = ctx.getString(R.string.historial_badge_live)
                binding.tvHistoryOriginBadge.setTextColor(ContextCompat.getColor(ctx, R.color.status_ok))
                binding.tvHistoryOriginBadge.setBackgroundResource(R.drawable.bg_banner_ok)
            }

            val tempLabel = if (item.temperaturaDisponible && item.temperatura != null) {
                val sensorTag = item.sensorTemperatura?.takeIf { it.isNotBlank() } ?: "DHT11"
                val statusTag = item.sensorEstado?.takeIf { it.isNotBlank() } ?: "ok"
                String.format(Locale.getDefault(), "%.1f °C (%s %s)", item.temperatura, sensorTag, statusTag)
            } else if (item.sensorEstado.equals("error", ignoreCase = true)) {
                "${item.sensorTemperatura ?: "DHT11"} error"
            } else {
                "No disp."
            }
            val aireadorLabel = if (item.aireadorEncendido) "ENCENDIDO" else "APAGADO"
            val alimentadorLabel = when {
                item.alimentadorActivo -> "DISPENSANDO"
                item.alimentadorPospuesto -> "POSPUESTO"
                else -> "EN ESPERA"
            }
            binding.tvHistoryMetrics.text = String.format(
                Locale.getDefault(),
                "Temp. amb: %s • Turbidez: %.1f %% • Aireador: %s • Alimentador: %s",
                tempLabel,
                item.turbidez,
                aireadorLabel,
                alimentadorLabel
            )

            binding.tvHistoryOriginalTime.text = if (item.timestampMs != null) {
                ctx.getString(
                    R.string.estacion_timestamp_original,
                    fullDateFormat.format(Date(item.timestampMs))
                )
            } else {
                ctx.getString(R.string.estacion_timestamp_unavailable)
            }

            val uptimeLabel = item.uptimeMs?.let { ms ->
                ctx.getString(R.string.historial_uptime_available, "${ms / 1000L} s (${ms} ms)")
            } ?: ctx.getString(R.string.historial_uptime_unavailable)

            val receivedLabel = ctx.getString(
                R.string.historial_received_at,
                timeFormat.format(Date(item.receivedAtMillis))
            )
            binding.tvHistoryUptimeAndReceived.text = "$uptimeLabel • $receivedLabel"
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<MqttTelemetryRecord>() {
        override fun areItemsTheSame(oldItem: MqttTelemetryRecord, newItem: MqttTelemetryRecord): Boolean {
            return oldItem.readingId == newItem.readingId
        }

        override fun areContentsTheSame(oldItem: MqttTelemetryRecord, newItem: MqttTelemetryRecord): Boolean {
            return oldItem == newItem
        }
    }
}
