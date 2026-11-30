package cl.inacap.piscicultura.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [TelemetryEntity::class],
    version = 2,
    exportSchema = false
)
abstract class PisciculturaDatabase : RoomDatabase() {

    abstract fun telemetryDao(): TelemetryDao

    companion object {
        @Volatile
        private var INSTANCE: PisciculturaDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE telemetry_readings ADD COLUMN temperatura REAL")
                db.execSQL("ALTER TABLE telemetry_readings ADD COLUMN sensorTemperatura TEXT")
                db.execSQL("ALTER TABLE telemetry_readings ADD COLUMN sensorEstado TEXT")
                db.execSQL("ALTER TABLE telemetry_readings ADD COLUMN temperaturaMin REAL")
                db.execSQL("ALTER TABLE telemetry_readings ADD COLUMN temperaturaMax REAL")
                db.execSQL("ALTER TABLE telemetry_readings ADD COLUMN estadoGeneral TEXT")
            }
        }

        fun getInstance(context: Context): PisciculturaDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    PisciculturaDatabase::class.java,
                    "piscicultura_telemetry.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
