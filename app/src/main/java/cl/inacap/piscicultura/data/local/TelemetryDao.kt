package cl.inacap.piscicultura.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TelemetryDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: TelemetryEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoreAll(entities: List<TelemetryEntity>): List<Long>

    @Query("SELECT EXISTS(SELECT 1 FROM telemetry_readings WHERE readingId = :readingId)")
    suspend fun existsByReadingId(readingId: String): Boolean

    @Query("SELECT readingId FROM telemetry_readings WHERE readingId IN (:readingIds)")
    suspend fun getExistingReadingIds(readingIds: List<String>): List<String>

    @Query(
        """
        SELECT * FROM telemetry_readings
        ORDER BY CASE WHEN timestampMs IS NOT NULL THEN 0 ELSE 1 END ASC,
                 COALESCE(timestampMs, 0) DESC,
                 isHistorical ASC,
                 receivedAtMillis DESC
        LIMIT :limit
        """
    )
    fun observeRecentReadings(limit: Int = 200): Flow<List<TelemetryEntity>>

    @Query("SELECT COUNT(*) FROM telemetry_readings WHERE isHistorical = 0")
    fun observeLiveCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM telemetry_readings WHERE isHistorical = 1")
    fun observeHistoricalCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM telemetry_readings")
    fun observeTotalCount(): Flow<Int>

    @Query(
        """
        SELECT * FROM telemetry_readings
        ORDER BY CASE WHEN timestampMs IS NOT NULL THEN 0 ELSE 1 END ASC,
                 COALESCE(timestampMs, 0) DESC,
                 isHistorical ASC,
                 receivedAtMillis DESC
        LIMIT 1
        """
    )
    suspend fun getLatestReading(): TelemetryEntity?
}
