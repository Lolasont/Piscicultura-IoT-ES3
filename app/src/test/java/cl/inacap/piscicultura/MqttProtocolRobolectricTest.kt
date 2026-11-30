package cl.inacap.piscicultura

import cl.inacap.piscicultura.domain.Protocol
import cl.inacap.piscicultura.mqtt.MqttConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MqttProtocolRobolectricTest {

    @Test
    fun `mqtt config defaults match hivemq and namespace`() {
        val cfg = MqttConfig()
        assertEquals("tcp://broker.hivemq.com:1883", cfg.brokerUri())
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz/telemetria", cfg.topicTelemetria)
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz/respuestas", cfg.topicRespuestas)
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz/estado", cfg.topicEstado)
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz/comandos", cfg.topicComandos)
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz/sync/ack", cfg.topicSyncAck)
        assertEquals(listOf(1L, 2L, 4L, 8L, 16L, 30L), cfg.backoffDelaysSeconds)
    }

    @Test
    fun `aireador commands use uppercase cmd, UUID id, and real boolean valor`() {
        val onCmd = Protocol.buildAireadorCommand(true)
        val offCmd = Protocol.buildAireadorCommand(false)

        assertNotEquals(onCmd.id, offCmd.id)
        assertEquals(onCmd.id, UUID.fromString(onCmd.id).toString())
        assertEquals(offCmd.id, UUID.fromString(offCmd.id).toString())

        val onJson = JSONObject(onCmd.jsonPayload)
        assertEquals(onCmd.id, onJson.getString("id"))
        assertEquals("AIREADOR", onJson.getString("cmd"))
        assertTrue(onJson.get("valor") is Boolean)
        assertEquals(true, onJson.getBoolean("valor"))

        val offJson = JSONObject(offCmd.jsonPayload)
        assertEquals(offCmd.id, offJson.getString("id"))
        assertEquals("AIREADOR", offJson.getString("cmd"))
        assertTrue(offJson.get("valor") is Boolean)
        assertEquals(false, offJson.getBoolean("valor"))
    }

    @Test
    fun `feed command uses uppercase FEED and UUID id`() {
        val feedCmd = Protocol.buildFeedCommand()
        val feedJson = JSONObject(feedCmd.jsonPayload)

        assertEquals(feedCmd.id, UUID.fromString(feedCmd.id).toString())
        assertEquals(feedCmd.id, feedJson.getString("id"))
        assertEquals("FEED", feedJson.getString("cmd"))
        assertFalse(feedJson.has("accion"))
        assertFalse(feedJson.has("valor"))
    }

    @Test
    fun `set interval command uses SET_INTERVAL, UUID id, and clamps 5 to 300 seconds`() {
        val validCmd = Protocol.buildSetIntervalCommand(30)
        val validJson = JSONObject(validCmd.jsonPayload)
        assertEquals(validCmd.id, UUID.fromString(validCmd.id).toString())
        assertEquals(validCmd.id, validJson.getString("id"))
        assertEquals("SET_INTERVAL", validJson.getString("cmd"))
        assertEquals(30, validJson.getInt("valor"))

        val lowJson = JSONObject(Protocol.buildSetIntervalCommand(1).jsonPayload)
        assertEquals(5, lowJson.getInt("valor"))

        val highJson = JSONObject(Protocol.buildSetIntervalCommand(999).jsonPayload)
        assertEquals(300, highJson.getInt("valor"))
    }

    @Test
    fun `parseMqttTelemetry reads reading_id, seq, timestamp_ms, uptime_ms and preserves null timestamp_ms`() {
        val rawWithTs = """{"reading_id":"esp32-00123","seq":123,"turbidez":42.5,"aireador":true,"alimentador":false,"intervalo_ms":30000,"timestamp_ms":1764096446000,"uptime_ms":145200}"""
        val parsed = Protocol.parseMqttTelemetry(rawWithTs, nowMs = 123456L)
        assertNotNull(parsed)
        assertEquals("esp32-00123", parsed!!.readingId)
        assertEquals(123L, parsed.seq)
        assertEquals(1764096446000L, parsed.timestampMs)
        assertEquals(145200L, parsed.uptimeMs)
        assertEquals(42.5f, parsed.turbidez, 0.01f)
        assertTrue(parsed.aireadorEncendido)
        assertFalse(parsed.alimentadorActivo)
        assertEquals(30, parsed.intervaloAlimentacionSeg)
        assertFalse(parsed.temperaturaDisponible)
        assertEquals(123456L, parsed.receivedAtMillis)

        val rawNullTs = """{"reading_id":"esp32-00124","seq":124,"turbidez":22.0,"aireador":false,"alimentador":false,"timestamp_ms":null,"uptime_ms":150000}"""
        val parsedNullTs = Protocol.parseMqttTelemetry(rawNullTs, nowMs = 124000L)
        assertNotNull(parsedNullTs)
        assertEquals("esp32-00124", parsedNullTs!!.readingId)
        assertEquals(124L, parsedNullTs.seq)
        assertEquals(null, parsedNullTs.timestampMs)
    }

    @Test
    fun `buildSyncAckPayload produces exact reading_id and seq json`() {
        val json = JSONObject(Protocol.buildSyncAckPayload("IDENTIFICADOR_RECIBIDO", 123L))
        assertEquals("IDENTIFICADOR_RECIBIDO", json.getString("reading_id"))
        assertEquals(123L, json.getLong("seq"))
    }

    @Test
    fun `historical readings do not overwrite newer live reading in panel`() {
        val currentLive = Protocol.MqttTelemetry(
            readingId = "r-200",
            seq = 200L,
            turbidez = 18.0f,
            aireadorEncendido = false,
            alimentadorActivo = false,
            alimentadorPospuesto = false,
            intervaloAlimentacionSeg = 30,
            proxAlimentacionSeg = 15,
            timestampMs = 1764096500000L,
            uptimeMs = 200_000L,
            isHistorical = false,
            receivedAtMillis = 5000L
        )

        val olderHistoricalByTs = currentLive.copy(
            readingId = "r-150",
            seq = 150L,
            timestampMs = 1764096400000L,
            uptimeMs = 150_000L,
            isHistorical = true,
            receivedAtMillis = 6000L
        )
        assertFalse(Protocol.isNewerTelemetryForPanel(olderHistoricalByTs, currentLive))

        val olderHistoricalNullTs = currentLive.copy(
            readingId = "r-151",
            seq = 151L,
            timestampMs = null,
            uptimeMs = 151_000L,
            isHistorical = true,
            receivedAtMillis = 7000L
        )
        assertFalse(Protocol.isNewerTelemetryForPanel(olderHistoricalNullTs, currentLive))

        val newerLive = currentLive.copy(
            readingId = "r-201",
            seq = 201L,
            timestampMs = 1764096510000L,
            uptimeMs = 210_000L,
            isHistorical = false,
            receivedAtMillis = 8000L
        )
        assertTrue(Protocol.isNewerTelemetryForPanel(newerLive, currentLive))
    }

    @Test
    fun `post-reboot live reading with lower seq beats pre-reboot reading without timestamp_ms`() {
        val preRebootLive = Protocol.MqttTelemetry(
            readingId = "boot1-500",
            seq = 500L,
            turbidez = 25.0f,
            aireadorEncendido = false,
            alimentadorActivo = false,
            alimentadorPospuesto = false,
            intervaloAlimentacionSeg = 30,
            proxAlimentacionSeg = 15,
            timestampMs = null,
            uptimeMs = 450_000L,
            isHistorical = false,
            receivedAtMillis = 10_000L
        )

        val postRebootLiveLowerSeq = preRebootLive.copy(
            readingId = "boot2-1",
            seq = 1L,
            turbidez = 31.0f,
            timestampMs = null,
            uptimeMs = 4_000L,
            isHistorical = false,
            receivedAtMillis = 11_000L
        )
        assertTrue(Protocol.isNewerTelemetryForPanel(postRebootLiveLowerSeq, preRebootLive))

        val replayedPreRebootHistoricalHighSeq = preRebootLive.copy(
            readingId = "boot1-999",
            seq = 999L,
            turbidez = 12.0f,
            timestampMs = null,
            uptimeMs = 990_000L,
            isHistorical = true,
            receivedAtMillis = 12_000L
        )
        assertFalse(Protocol.isNewerTelemetryForPanel(replayedPreRebootHistoricalHighSeq, postRebootLiveLowerSeq))
    }

    @Test
    fun `selectMostRecentForPanel picks single newest reading from burst`() {
        val batch = listOf(
            Protocol.MqttTelemetry("hist-1", 10L, 11f, false, false, false, 30, 10, timestampMs = 1000L, uptimeMs = 10_000L, isHistorical = true, receivedAtMillis = 5000L),
            Protocol.MqttTelemetry("hist-2", 11L, 12f, false, false, false, 30, 10, timestampMs = 2000L, uptimeMs = 20_000L, isHistorical = true, receivedAtMillis = 5010L),
            Protocol.MqttTelemetry("live-new", 1L, 48f, true, false, false, 30, 10, timestampMs = 3000L, uptimeMs = 3_000L, isHistorical = false, receivedAtMillis = 5020L),
            Protocol.MqttTelemetry("hist-old", 99L, 90f, false, false, false, 30, 10, timestampMs = 1500L, uptimeMs = 99_000L, isHistorical = true, receivedAtMillis = 5030L)
        )
        val winner = Protocol.selectMostRecentForPanel(batch, null)
        assertNotNull(winner)
        assertEquals("live-new", winner!!.readingId)
        assertEquals(48f, winner.turbidez, 0.01f)
    }

    @Test
    fun `parseMqttResponse parses id, tipo, codigo and uptime_ms for ACK and ERR`() {
        val sentCmd = Protocol.buildSetIntervalCommand(45)
        val ackRaw = """{"id":"${sentCmd.id}","tipo":"ACK","codigo":"INTERVAL_UPDATED","uptime_ms":98765}"""
        val ack = Protocol.parseMqttResponse(ackRaw, nowMs = 2000L)
        assertNotNull(ack)
        assertEquals(sentCmd.id, ack!!.id)
        assertEquals("ACK", ack.tipo)
        assertEquals("INTERVAL_UPDATED", ack.codigo)
        assertEquals(98765L, ack.uptimeMs)
        assertTrue(ack.isSuccess)

        val errRaw = """{"id":"${sentCmd.id}","tipo":"ERR","codigo":"INVALID_FIELDS","uptime_ms":99000}"""
        val err = Protocol.parseMqttResponse(errRaw, nowMs = 3000L)
        assertNotNull(err)
        assertEquals(sentCmd.id, err!!.id)
        assertEquals("ERR", err.tipo)
        assertEquals("INVALID_FIELDS", err.codigo)
        assertEquals(99000L, err.uptimeMs)
        assertFalse(err.isSuccess)
    }

    @Test
    fun `parseMqttDeviceStatus handles online and offline`() {
        val online = Protocol.parseMqttDeviceStatus("""{"online":true}""")
        assertNotNull(online)
        assertTrue(online!!.isOnline)

        val offline = Protocol.parseMqttDeviceStatus("offline")
        assertNotNull(offline)
        assertFalse(offline!!.isOnline)
    }

    @Test
    fun `parseMqttTelemetry parses DHT11 temperature fields and handles sensor error null cleanly`() {
        val validJson = """
            {
              "reading_id": "dht11-ok-1",
              "seq": 10,
              "turbidez": 25.0,
              "aireador": false,
              "alimentador": false,
              "temperatura": 23.4,
              "temperatura_disponible": true,
              "sensor_temperatura": "DHT11",
              "sensor_estado": "ok",
              "temperatura_min": 18.0,
              "temperatura_max": 26.0,
              "estado": "normal",
              "timestamp_ms": 1764096600000,
              "uptime_ms": 50000
            }
        """.trimIndent()
        val parsedOk = Protocol.parseMqttTelemetry(validJson, nowMs = 9000L)
        assertNotNull(parsedOk)
        assertTrue(parsedOk!!.temperaturaDisponible)
        assertEquals(23.4f, parsedOk.temperatura!!, 0.01f)
        assertEquals("DHT11", parsedOk.sensorTemperatura)
        assertEquals("ok", parsedOk.sensorEstado)
        assertEquals(18.0f, parsedOk.temperaturaMin!!, 0.01f)
        assertEquals(26.0f, parsedOk.temperaturaMax!!, 0.01f)
        assertEquals("normal", parsedOk.estadoGeneral)

        val errJson = """
            {
              "reading_id": "dht11-err-2",
              "seq": 11,
              "turbidez": 25.0,
              "aireador": false,
              "alimentador": false,
              "temperatura": null,
              "temperatura_disponible": false,
              "sensor_temperatura": "DHT11",
              "sensor_estado": "error",
              "temperatura_min": 18.0,
              "temperatura_max": 26.0,
              "estado": "alerta",
              "timestamp_ms": 1764096610000,
              "uptime_ms": 60000
            }
        """.trimIndent()
        val parsedErr = Protocol.parseMqttTelemetry(errJson, nowMs = 10000L)
        assertNotNull(parsedErr)
        assertFalse(parsedErr!!.temperaturaDisponible)
        assertEquals(null, parsedErr.temperatura)
        assertEquals("DHT11", parsedErr.sensorTemperatura)
        assertEquals("error", parsedErr.sensorEstado)
        assertEquals("alerta", parsedErr.estadoGeneral)
    }

    @Test
    fun `old null-temperature readings do not overwrite valid reading, while newer live sensor error updates panel`() {
        val currentValid = Protocol.MqttTelemetry(
            readingId = "live-valid-100",
            seq = 100L,
            turbidez = 20.0f,
            aireadorEncendido = false,
            alimentadorActivo = false,
            alimentadorPospuesto = false,
            intervaloAlimentacionSeg = 30,
            proxAlimentacionSeg = 12,
            temperatura = 22.5f,
            temperaturaDisponible = true,
            sensorTemperatura = "DHT11",
            sensorEstado = "ok",
            temperaturaMin = 18.0f,
            temperaturaMax = 26.0f,
            estadoGeneral = "normal",
            timestampMs = 1764096700000L,
            uptimeMs = 100_000L,
            isHistorical = false,
            receivedAtMillis = 20_000L
        )

        val oldHistoricalNull = currentValid.copy(
            readingId = "old-hist-10",
            seq = 10L,
            temperatura = null,
            temperaturaDisponible = false,
            sensorTemperatura = null,
            sensorEstado = null,
            timestampMs = 1764096000000L,
            isHistorical = true,
            receivedAtMillis = 21_000L
        )
        assertFalse(Protocol.isNewerTelemetryForPanel(oldHistoricalNull, currentValid))

        val legacyUntimestampedNull = currentValid.copy(
            readingId = "legacy-null-1",
            seq = 1L,
            temperatura = null,
            temperaturaDisponible = false,
            sensorTemperatura = null,
            sensorEstado = null,
            timestampMs = null,
            isHistorical = false,
            receivedAtMillis = 22_000L
        )
        assertFalse(Protocol.isNewerTelemetryForPanel(legacyUntimestampedNull, currentValid))

        val newerLiveSensorError = currentValid.copy(
            readingId = "live-err-101",
            seq = 101L,
            temperatura = null,
            temperaturaDisponible = false,
            sensorTemperatura = "DHT11",
            sensorEstado = "error",
            timestampMs = 1764096710000L,
            uptimeMs = 110_000L,
            isHistorical = false,
            receivedAtMillis = 25_000L
        )
        assertTrue(Protocol.isNewerTelemetryForPanel(newerLiveSensorError, currentValid))
    }

    @Test
    fun `describeResponseCode translates ACK and ERR codes into clear messages`() {
        val ackDesc = Protocol.describeResponseCode("INTERVAL_UPDATED", isSuccess = true)
        assertTrue(ackDesc.contains("INTERVAL_UPDATED"))

        val errFields = Protocol.describeResponseCode("INVALID_FIELDS", isSuccess = false)
        assertTrue(errFields.contains("INVALID_FIELDS"))

        val errInterlock = Protocol.describeResponseCode("INTERLOCK_ACTIVE", isSuccess = false)
        assertTrue(errInterlock.contains("INTERLOCK_ACTIVE"))
        assertTrue(errInterlock.contains("aireador", ignoreCase = true))

        val unknownErr = Protocol.describeResponseCode("CUSTOM_ERR_99", isSuccess = false)
        assertTrue(unknownErr.contains("CUSTOM_ERR_99"))
    }
}
