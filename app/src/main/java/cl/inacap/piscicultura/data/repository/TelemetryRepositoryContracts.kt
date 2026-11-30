package cl.inacap.piscicultura.data.repository

import cl.inacap.piscicultura.domain.Protocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext

/**
 * Registro normalizado de telemetría persistido localmente en Room.
 */
data class MqttTelemetryRecord(
    val readingId: String,
    val seq: Long? = null,
    val turbidez: Float,
    val aireadorEncendido: Boolean,
    val modoAireador: String,
    val alimentadorActivo: Boolean,
    val alimentadorPospuesto: Boolean,
    val intervaloAlimentacionSeg: Int?,
    val proxAlimentacionSeg: Int? = null,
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
    val timestampMsOriginalAvailable: Boolean = timestampMs != null,
    val receivedAtMillis: Long
) {
    fun toMqttTelemetry(): Protocol.MqttTelemetry {
        return Protocol.MqttTelemetry(
            readingId = readingId,
            seq = seq,
            turbidez = turbidez,
            aireadorEncendido = aireadorEncendido,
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
            receivedAtMillis = receivedAtMillis
        )
    }

    companion object {
        fun fromMqttTelemetry(telemetry: Protocol.MqttTelemetry): MqttTelemetryRecord? {
            val id = telemetry.readingId?.trim().orEmpty()
            if (id.isEmpty()) return null
            return MqttTelemetryRecord(
                readingId = id,
                seq = telemetry.seq,
                turbidez = telemetry.turbidez,
                aireadorEncendido = telemetry.aireadorEncendido,
                modoAireador = if (telemetry.aireadorEncendido) Protocol.VAL_ON else Protocol.VAL_OFF,
                alimentadorActivo = telemetry.alimentadorActivo,
                alimentadorPospuesto = telemetry.alimentadorPospuesto,
                intervaloAlimentacionSeg = telemetry.intervaloAlimentacionSeg,
                proxAlimentacionSeg = telemetry.proxAlimentacionSeg,
                temperatura = telemetry.temperatura,
                temperaturaDisponible = telemetry.temperaturaDisponible,
                sensorTemperatura = telemetry.sensorTemperatura,
                sensorEstado = telemetry.sensorEstado,
                temperaturaMin = telemetry.temperaturaMin,
                temperaturaMax = telemetry.temperaturaMax,
                estadoGeneral = telemetry.estadoGeneral,
                timestampMs = telemetry.timestampMs,
                uptimeMs = telemetry.uptimeMs,
                isHistorical = telemetry.isHistorical,
                timestampMsOriginalAvailable = telemetry.timestampMs != null,
                receivedAtMillis = telemetry.receivedAtMillis
            )
        }
    }
}

sealed class SaveReadingResult {
    object SavedNew : SaveReadingResult()
    object AlreadyExists : SaveReadingResult()
    data class Failed(val reason: String) : SaveReadingResult()
}

data class BatchSaveResult(
    val savedNew: List<MqttTelemetryRecord> = emptyList(),
    val alreadyExists: List<MqttTelemetryRecord> = emptyList(),
    val failedCount: Int = 0,
    val lastError: String? = null
) {
    val confirmedForAck: List<MqttTelemetryRecord>
        get() = savedNew + alreadyExists
}

/**
 * Puerto de persistencia local implementado con Room DAO.
 */
interface TelemetryLocalDataSource {
    suspend fun saveReading(record: MqttTelemetryRecord): SaveReadingResult
    suspend fun saveBatch(records: List<MqttTelemetryRecord>): BatchSaveResult
    suspend fun getLastReading(): MqttTelemetryRecord?
    fun observeRecentReadings(limit: Int = 200): Flow<List<MqttTelemetryRecord>>
    fun observeLiveCount(): Flow<Int>
    fun observeHistoricalCount(): Flow<Int>
    fun observeTotalCount(): Flow<Int>
}

/**
 * Repositorio local de telemetría basado en Room.
 * Garantiza persistencia por lotes con reading_id único antes de confirmar /sync/ack al ESP32.
 */
class EstacionRepository(
    private val localDataSource: TelemetryLocalDataSource? = null
) {
    suspend fun saveReadingToLocal(record: MqttTelemetryRecord): SaveReadingResult {
        return withContext(Dispatchers.IO) {
            localDataSource?.saveReading(record) ?: SaveReadingResult.Failed("LocalDataSource no configurado")
        }
    }

    suspend fun saveReadingsBatchToLocal(records: List<MqttTelemetryRecord>): BatchSaveResult {
        if (records.isEmpty()) return BatchSaveResult()
        return withContext(Dispatchers.IO) {
            localDataSource?.saveBatch(records) ?: BatchSaveResult(
                failedCount = records.size,
                lastError = "LocalDataSource no configurado"
            )
        }
    }

    suspend fun loadLastSavedReading(): MqttTelemetryRecord? {
        return withContext(Dispatchers.IO) {
            localDataSource?.getLastReading()
        }
    }

    fun observeRecentReadings(limit: Int = 200): Flow<List<MqttTelemetryRecord>> {
        return localDataSource?.observeRecentReadings(limit) ?: flowOf(emptyList())
    }

    fun observeLiveCount(): Flow<Int> = localDataSource?.observeLiveCount() ?: flowOf(0)

    fun observeHistoricalCount(): Flow<Int> = localDataSource?.observeHistoricalCount() ?: flowOf(0)

    fun observeTotalCount(): Flow<Int> = localDataSource?.observeTotalCount() ?: flowOf(0)
}
