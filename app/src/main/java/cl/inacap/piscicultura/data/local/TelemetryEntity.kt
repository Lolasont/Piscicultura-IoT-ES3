package cl.inacap.piscicultura.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import cl.inacap.piscicultura.data.repository.MqttTelemetryRecord

/**
 * Entidad Room para persistir localmente todas las lecturas recibidas por MQTT.
 * Se conservan las columnas existentes en la versión 2 del esquema para evitar pérdida de datos
 * al actualizar instalaciones previas de la aplicación.
 */
@Entity(
    tableName = "telemetry_readings",
    indices = [
        Index(value = ["syncStatus"]),
        Index(value = ["timestampMs", "receivedAtMillis"])
    ]
)
data class TelemetryEntity(
    @PrimaryKey
    val readingId: String,
    val seq: Long?,
    val turbidez: Float,
    val aireadorEncendido: Boolean,
    val modoAireador: String,
    val alimentadorActivo: Boolean,
    val alimentadorPospuesto: Boolean,
    val intervaloAlimentacionSeg: Int?,
    val proxAlimentacionSeg: Int?,
    val temperatura: Float? = null,
    val temperaturaDisponible: Boolean = false,
    val sensorTemperatura: String? = null,
    val sensorEstado: String? = null,
    val temperaturaMin: Float? = null,
    val temperaturaMax: Float? = null,
    val estadoGeneral: String? = null,
    val timestampMs: Long? = null,
    val uptimeMs: Long? = null,
    val isHistorical: Boolean = false,
    val receivedAtMillis: Long,
    val syncStatus: String = SYNC_STATUS_LOCAL,
    val syncedAtMillis: Long? = null,
    val lastSyncError: String? = null
) {
    fun toDomainRecord(): MqttTelemetryRecord {
        return MqttTelemetryRecord(
            readingId = readingId,
            seq = seq,
            turbidez = turbidez,
            aireadorEncendido = aireadorEncendido,
            modoAireador = modoAireador,
            alimentadorActivo = alimentadorActivo,
            alimentadorPospuesto = alimentadorPospuesto,
            intervaloAlimentacionSeg = intervaloAlimentacionSeg,
            proxAlimentacionSeg = proxAlimentacionSeg,
            temperatura = temperatura,
            temperaturaDisponible = temperaturaDisponible,
            sensorTemperatura = sensorTemperatura,
            sensorEstado = sensorEstado,
            temperaturaMin = temperaturaMin,
            temperaturaMax = temperaturaMax,
            estadoGeneral = estadoGeneral,
            timestampMs = timestampMs,
            uptimeMs = uptimeMs,
            isHistorical = isHistorical,
            timestampMsOriginalAvailable = timestampMs != null,
            receivedAtMillis = receivedAtMillis
        )
    }

    companion object {
        const val SYNC_STATUS_LOCAL = "LOCAL"

        fun fromRecord(record: MqttTelemetryRecord): TelemetryEntity {
            return TelemetryEntity(
                readingId = record.readingId,
                seq = record.seq,
                turbidez = record.turbidez,
                aireadorEncendido = record.aireadorEncendido,
                modoAireador = record.modoAireador,
                alimentadorActivo = record.alimentadorActivo,
                alimentadorPospuesto = record.alimentadorPospuesto,
                intervaloAlimentacionSeg = record.intervaloAlimentacionSeg,
                proxAlimentacionSeg = record.proxAlimentacionSeg,
                temperatura = record.temperatura,
                temperaturaDisponible = record.temperaturaDisponible,
                sensorTemperatura = record.sensorTemperatura,
                sensorEstado = record.sensorEstado,
                temperaturaMin = record.temperaturaMin,
                temperaturaMax = record.temperaturaMax,
                estadoGeneral = record.estadoGeneral,
                timestampMs = record.timestampMs,
                uptimeMs = record.uptimeMs,
                isHistorical = record.isHistorical,
                receivedAtMillis = record.receivedAtMillis,
                syncStatus = SYNC_STATUS_LOCAL,
                syncedAtMillis = null,
                lastSyncError = null
            )
        }
    }
}
