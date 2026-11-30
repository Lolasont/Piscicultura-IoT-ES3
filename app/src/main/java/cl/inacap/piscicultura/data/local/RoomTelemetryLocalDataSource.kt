package cl.inacap.piscicultura.data.local

import cl.inacap.piscicultura.data.repository.BatchSaveResult
import cl.inacap.piscicultura.data.repository.MqttTelemetryRecord
import cl.inacap.piscicultura.data.repository.SaveReadingResult
import cl.inacap.piscicultura.data.repository.TelemetryLocalDataSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class RoomTelemetryLocalDataSource(
    private val dao: TelemetryDao
) : TelemetryLocalDataSource {

    override suspend fun saveReading(record: MqttTelemetryRecord): SaveReadingResult {
        if (record.readingId.isBlank()) {
            return SaveReadingResult.Failed("reading_id vacío o no disponible")
        }
        return try {
            val rowId = dao.insertIgnore(TelemetryEntity.fromRecord(record))
            if (rowId != -1L) {
                SaveReadingResult.SavedNew
            } else if (dao.existsByReadingId(record.readingId)) {
                SaveReadingResult.AlreadyExists
            } else {
                SaveReadingResult.Failed("No se pudo confirmar la persistencia en Room")
            }
        } catch (e: Exception) {
            SaveReadingResult.Failed(e.message ?: "Error al guardar en Room")
        }
    }

    override suspend fun saveBatch(records: List<MqttTelemetryRecord>): BatchSaveResult {
        if (records.isEmpty()) return BatchSaveResult()

        val valid = ArrayList<MqttTelemetryRecord>(records.size)
        var invalidCount = 0
        for (rec in records) {
            if (rec.readingId.isBlank()) {
                invalidCount++
            } else {
                valid.add(rec)
            }
        }
        if (valid.isEmpty()) {
            return BatchSaveResult(
                failedCount = invalidCount,
                lastError = "reading_id vacío o no disponible"
            )
        }

        // Deduplicar dentro del mismo lote manteniendo duplicados para reenviar ACK sin reinsertar.
        val uniqueById = LinkedHashMap<String, MqttTelemetryRecord>(valid.size)
        val inBatchDuplicates = ArrayList<MqttTelemetryRecord>()
        for (rec in valid) {
            if (uniqueById.containsKey(rec.readingId)) {
                inBatchDuplicates.add(rec)
            } else {
                uniqueById[rec.readingId] = rec
            }
        }

        return try {
            val uniqueList = uniqueById.values.toList()
            val entities = uniqueList.map { TelemetryEntity.fromRecord(it) }
            val rowIds = dao.insertIgnoreAll(entities)

            val savedNew = ArrayList<MqttTelemetryRecord>()
            val conflictCandidates = ArrayList<MqttTelemetryRecord>()

            for (i in uniqueList.indices) {
                val rec = uniqueList[i]
                val rowId = rowIds.getOrElse(i) { -1L }
                if (rowId != -1L) {
                    savedNew.add(rec)
                } else {
                    conflictCandidates.add(rec)
                }
            }

            val alreadyExists = ArrayList<MqttTelemetryRecord>(conflictCandidates.size + inBatchDuplicates.size)
            var missingAfterConflict = 0
            if (conflictCandidates.isNotEmpty()) {
                val existingIds = HashSet<String>(conflictCandidates.size)
                for (chunk in conflictCandidates.map { it.readingId }.chunked(SQLITE_BIND_CHUNK)) {
                    existingIds.addAll(dao.getExistingReadingIds(chunk))
                }
                for (candidate in conflictCandidates) {
                    if (existingIds.contains(candidate.readingId)) {
                        alreadyExists.add(candidate)
                    } else {
                        missingAfterConflict++
                    }
                }
            }
            alreadyExists.addAll(inBatchDuplicates)

            BatchSaveResult(
                savedNew = savedNew,
                alreadyExists = alreadyExists,
                failedCount = invalidCount + missingAfterConflict,
                lastError = if (missingAfterConflict > 0) "No se pudo confirmar persistencia en Room" else null
            )
        } catch (e: Exception) {
            BatchSaveResult(
                failedCount = records.size,
                lastError = e.message ?: "Error al guardar lote en Room"
            )
        }
    }

    override suspend fun getLastReading(): MqttTelemetryRecord? {
        return dao.getLatestReading()?.toDomainRecord()
    }

    override fun observeRecentReadings(limit: Int): Flow<List<MqttTelemetryRecord>> {
        return dao.observeRecentReadings(limit).map { list ->
            list.map { it.toDomainRecord() }
        }
    }

    override fun observeLiveCount(): Flow<Int> = dao.observeLiveCount()

    override fun observeHistoricalCount(): Flow<Int> = dao.observeHistoricalCount()

    override fun observeTotalCount(): Flow<Int> = dao.observeTotalCount()

    companion object {
        private const val SQLITE_BIND_CHUNK = 400
    }
}
