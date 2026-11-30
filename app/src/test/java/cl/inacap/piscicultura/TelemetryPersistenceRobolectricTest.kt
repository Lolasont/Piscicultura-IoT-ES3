package cl.inacap.piscicultura

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.inacap.piscicultura.data.local.PisciculturaDatabase
import cl.inacap.piscicultura.data.local.RoomTelemetryLocalDataSource
import cl.inacap.piscicultura.data.repository.EstacionRepository
import cl.inacap.piscicultura.data.repository.MqttTelemetryRecord
import cl.inacap.piscicultura.data.repository.SaveReadingResult
import cl.inacap.piscicultura.domain.Protocol
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TelemetryPersistenceRobolectricTest {

    private lateinit var db: PisciculturaDatabase
    private lateinit var localDataSource: RoomTelemetryLocalDataSource
    private lateinit var repository: EstacionRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PisciculturaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        localDataSource = RoomTelemetryLocalDataSource(db.telemetryDao())
        repository = EstacionRepository(localDataSource)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `room deduplicates by reading_id and flags AlreadyExists for re-ack`() = runBlocking {
        val record = MqttTelemetryRecord(
            readingId = "esp32-read-001",
            seq = 10L,
            turbidez = 33.5f,
            aireadorEncendido = false,
            modoAireador = Protocol.VAL_OFF,
            alimentadorActivo = false,
            alimentadorPospuesto = false,
            intervaloAlimentacionSeg = 30,
            timestampMs = null,
            uptimeMs = 12_000L,
            isHistorical = false,
            receivedAtMillis = 1000L
        )

        val firstInsert = repository.saveReadingToLocal(record)
        assertTrue(firstInsert is SaveReadingResult.SavedNew)

        val duplicateInsert = repository.saveReadingToLocal(record.copy(turbidez = 99.0f))
        assertTrue(duplicateInsert is SaveReadingResult.AlreadyExists)

        val saved = repository.observeRecentReadings(10).first()
        assertEquals(1, saved.size)
        assertEquals("esp32-read-001", saved.first().readingId)
        assertNull(saved.first().timestampMs)
        assertFalse(saved.first().timestampMsOriginalAvailable)
    }

    @Test
    fun `repository tracks live, historical, and total counts accurately`() = runBlocking {
        val liveRec = MqttTelemetryRecord(
            readingId = "live-1",
            seq = 1L,
            turbidez = 15.0f,
            aireadorEncendido = false,
            modoAireador = Protocol.VAL_OFF,
            alimentadorActivo = false,
            alimentadorPospuesto = false,
            intervaloAlimentacionSeg = 30,
            timestampMs = 1764096400000L,
            uptimeMs = 5_000L,
            isHistorical = false,
            receivedAtMillis = 1000L
        )
        val histRec1 = liveRec.copy(readingId = "hist-1", seq = 2L, isHistorical = true, timestampMs = 1764096300000L)
        val histRec2 = liveRec.copy(readingId = "hist-2", seq = 3L, isHistorical = true, timestampMs = 1764096350000L)

        repository.saveReadingsBatchToLocal(listOf(liveRec, histRec1, histRec2))

        assertEquals(3, repository.observeTotalCount().first())
        assertEquals(1, repository.observeLiveCount().first())
        assertEquals(2, repository.observeHistoricalCount().first())
        assertEquals("live-1", repository.loadLastSavedReading()?.readingId)
    }

    @Test
    fun `burst of 300+ readings saves all unique items without loss and flags duplicates for re-ack`() = runBlocking {
        val uniqueCount = 320
        val duplicateCount = 20
        val burst = ArrayList<MqttTelemetryRecord>(uniqueCount + duplicateCount)

        for (i in 1..uniqueCount) {
            burst.add(
                MqttTelemetryRecord(
                    readingId = "burst-read-$i",
                    seq = (i % 50).toLong() + 1L,
                    turbidez = (i % 80).toFloat(),
                    aireadorEncendido = i % 2 == 0,
                    modoAireador = if (i % 2 == 0) Protocol.VAL_ON else Protocol.VAL_OFF,
                    alimentadorActivo = false,
                    alimentadorPospuesto = false,
                    intervaloAlimentacionSeg = 30,
                    timestampMs = 1764096400000L + (i * 1000L),
                    uptimeMs = (i * 1000L),
                    isHistorical = true,
                    receivedAtMillis = 10_000L + i
                )
            )
        }
        // Duplicados dentro del mismo lote y en un lote posterior
        for (i in 1..duplicateCount) {
            burst.add(burst[i - 1])
        }

        val firstBatchResult = repository.saveReadingsBatchToLocal(burst)
        assertEquals(uniqueCount, firstBatchResult.savedNew.size)
        assertEquals(duplicateCount, firstBatchResult.alreadyExists.size)
        assertEquals(uniqueCount + duplicateCount, firstBatchResult.confirmedForAck.size)
        assertEquals(0, firstBatchResult.failedCount)

        // Segundo lote con 20 duplicados ya guardados en Room: no reinserta pero confirma ACK
        val replayDuplicates = burst.take(duplicateCount)
        val secondBatchResult = repository.saveReadingsBatchToLocal(replayDuplicates)
        assertEquals(0, secondBatchResult.savedNew.size)
        assertEquals(duplicateCount, secondBatchResult.alreadyExists.size)
        assertEquals(duplicateCount, secondBatchResult.confirmedForAck.size)

        assertEquals(uniqueCount, repository.observeTotalCount().first())
        assertEquals(uniqueCount, repository.observeHistoricalCount().first())
    }

    @Test
    fun `room persists DHT11 temperature fields and preserves null temperature for failed or legacy readings`() = runBlocking {
        val validTempRecord = MqttTelemetryRecord(
            readingId = "dht11-save-1",
            seq = 1L,
            turbidez = 18.0f,
            aireadorEncendido = false,
            modoAireador = Protocol.VAL_OFF,
            alimentadorActivo = false,
            alimentadorPospuesto = false,
            intervaloAlimentacionSeg = 30,
            temperatura = 27.5f,
            temperaturaDisponible = true,
            sensorTemperatura = "DHT11",
            sensorEstado = "ok",
            temperaturaMin = 18.0f,
            temperaturaMax = 26.0f,
            estadoGeneral = "alerta",
            timestampMs = 1764097000000L,
            uptimeMs = 15_000L,
            isHistorical = false,
            receivedAtMillis = 50_000L
        )
        val oldNullRecord = validTempRecord.copy(
            readingId = "legacy-save-0",
            seq = 0L,
            temperatura = null,
            temperaturaDisponible = false,
            sensorTemperatura = "DHT11",
            sensorEstado = "error",
            estadoGeneral = "alerta",
            timestampMs = 1764096000000L,
            isHistorical = true,
            receivedAtMillis = 40_000L
        )

        repository.saveReadingsBatchToLocal(listOf(oldNullRecord, validTempRecord))

        val latest = repository.loadLastSavedReading()
        assertEquals("dht11-save-1", latest?.readingId)
        assertTrue(latest?.temperaturaDisponible == true)
        assertEquals(27.5f, latest!!.temperatura!!, 0.01f)
        assertEquals("DHT11", latest.sensorTemperatura)
        assertEquals("ok", latest.sensorEstado)
        assertEquals(18.0f, latest.temperaturaMin!!, 0.01f)
        assertEquals(26.0f, latest.temperaturaMax!!, 0.01f)
        assertEquals("alerta", latest.estadoGeneral)

        val allSaved = repository.observeRecentReadings(10).first()
        assertEquals(2, allSaved.size)
        val savedNull = allSaved.first { it.readingId == "legacy-save-0" }
        assertNull(savedNull.temperatura)
        assertFalse(savedNull.temperaturaDisponible)
        assertEquals("error", savedNull.sensorEstado)
    }

    @Test
    fun `untimestamped historical reading received later never outranks live reading in Room`() = runBlocking {
        val earlierLive = MqttTelemetryRecord(
            readingId = "live-no-ts-1",
            seq = 5L,
            turbidez = 21.0f,
            aireadorEncendido = false,
            modoAireador = Protocol.VAL_OFF,
            alimentadorActivo = false,
            alimentadorPospuesto = false,
            intervaloAlimentacionSeg = 30,
            timestampMs = null,
            uptimeMs = 15_000L,
            isHistorical = false,
            receivedAtMillis = 10_000L
        )
        val laterUntimestampedHistorical = earlierLive.copy(
            readingId = "hist-no-ts-2",
            seq = 1L,
            turbidez = 88.0f,
            isHistorical = true,
            receivedAtMillis = 99_000L
        )

        repository.saveReadingsBatchToLocal(listOf(earlierLive, laterUntimestampedHistorical))

        val latest = repository.loadLastSavedReading()
        assertEquals("live-no-ts-1", latest?.readingId)
    }

    @Test
    fun `mqtt config storage defaults to hivemq 1883 and supports save and reset`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = cl.inacap.piscicultura.mqtt.MqttConfigStorage(context)
        val resetDefaults = storage.resetToDefaults()

        assertEquals("broker.hivemq.com", resetDefaults.host)
        assertEquals(1883, resetDefaults.port)
        assertFalse(resetDefaults.useTls)
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz", resetDefaults.namespace)

        storage.saveSettings(
            cl.inacap.piscicultura.mqtt.MqttConfigStorage.StoredMqttSettings(
                host = "mqtt.ejemplo.cl",
                port = 8883,
                useTls = true,
                namespace = "/custom/estanque/",
                username = "nodo1",
                tokenOrPassword = "secret"
            )
        )
        val loadedConfig = storage.loadConfig()
        assertEquals("ssl://mqtt.ejemplo.cl:8883", loadedConfig.brokerUri())
        assertEquals("custom/estanque/telemetria", loadedConfig.topicTelemetria)
        assertTrue(loadedConfig.deviceAuthProvider != null)

        storage.resetToDefaults()
        val afterReset = storage.loadConfig()
        assertEquals("tcp://broker.hivemq.com:1883", afterReset.brokerUri())
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz/comandos", afterReset.topicComandos)
    }
}
