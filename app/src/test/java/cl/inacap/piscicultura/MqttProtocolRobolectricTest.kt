package cl.inacap.piscicultura

import cl.inacap.piscicultura.domain.Protocol
import cl.inacap.piscicultura.mqtt.MqttConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun `mqtt config defaults match hivemq TLS 8883 and namespace without 1883 fallback`() {
        val cfg = MqttConfig()
        assertEquals("ssl://broker.hivemq.com:8883", cfg.brokerUri())
        assertTrue(cfg.useTls)
        assertEquals(8883, cfg.port)
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz/telemetria", cfg.topicTelemetria)
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz/respuestas", cfg.topicRespuestas)
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz/estado", cfg.topicEstado)
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz/comandos", cfg.topicComandos)
        assertEquals("inacap/ti3042/piscicultura_riffo_ruiz/sync/ack", cfg.topicSyncAck)
        assertEquals(listOf(1L, 2L, 4L, 8L, 16L, 30L), cfg.backoffDelaysSeconds)
    }

    @Test
    fun `aireador commands use uppercase cmd, UUID id, boolean valor, boot_session and numeric counter`() {
        val session = "boot-abc-001"
        val c1 = Protocol.nextCommandCounter(1764096446000L, 0L)
        val c2 = Protocol.nextCommandCounter(1764096446000L, c1)
        assertEquals(1764096446000L, c1)
        assertEquals(1764096446001L, c2)

        val onCmd = Protocol.buildAireadorCommand(true, session, c1)
        val offCmd = Protocol.buildAireadorCommand(false, session, c2)

        assertNotEquals(onCmd.id, offCmd.id)
        assertEquals(onCmd.id, UUID.fromString(onCmd.id).toString())
        assertEquals(offCmd.id, UUID.fromString(offCmd.id).toString())

        val onJson = JSONObject(onCmd.jsonPayload)
        assertEquals(onCmd.id, onJson.getString("id"))
        assertEquals("AIREADOR", onJson.getString("cmd"))
        assertTrue(onJson.get("valor") is Boolean)
        assertEquals(true, onJson.getBoolean("valor"))
        assertEquals(session, onJson.getString("boot_session"))
        assertTrue(onJson.get("counter") is Number)
        assertEquals(c1, onJson.getLong("counter"))

        val offJson = JSONObject(offCmd.jsonPayload)
        assertEquals(offCmd.id, offJson.getString("id"))
        assertEquals("AIREADOR", offJson.getString("cmd"))
        assertTrue(offJson.get("valor") is Boolean)
        assertEquals(false, offJson.getBoolean("valor"))
        assertEquals(session, offJson.getString("boot_session"))
        assertTrue(offJson.get("counter") is Number)
        assertEquals(c2, offJson.getLong("counter"))
    }

    @Test
    fun `feed command uses uppercase FEED, UUID id, boot_session and numeric counter`() {
        val feedCmd = Protocol.buildFeedCommand("boot-feed-1", 1764096446123L)
        val feedJson = JSONObject(feedCmd.jsonPayload)

        assertEquals(feedCmd.id, UUID.fromString(feedCmd.id).toString())
        assertEquals(feedCmd.id, feedJson.getString("id"))
        assertEquals("FEED", feedJson.getString("cmd"))
        assertEquals("boot-feed-1", feedJson.getString("boot_session"))
        assertTrue(feedJson.get("counter") is Number)
        assertEquals(1764096446123L, feedJson.getLong("counter"))
        assertFalse(feedJson.has("accion"))
        assertFalse(feedJson.has("valor"))
    }

    @Test
    fun `set interval command uses SET_INTERVAL, UUID id, clamps 5 to 300 seconds, and includes boot_session`() {
        val validCmd = Protocol.buildSetIntervalCommand(30, "boot-int-1", 1764096446500L)
        val validJson = JSONObject(validCmd.jsonPayload)
        assertEquals(validCmd.id, UUID.fromString(validCmd.id).toString())
        assertEquals(validCmd.id, validJson.getString("id"))
        assertEquals("SET_INTERVAL", validJson.getString("cmd"))
        assertEquals(30, validJson.getInt("valor"))
        assertEquals("boot-int-1", validJson.getString("boot_session"))
        assertTrue(validJson.get("counter") is Number)
        assertEquals(1764096446500L, validJson.getLong("counter"))

        val lowJson = JSONObject(Protocol.buildSetIntervalCommand(1, "boot-int-1", 2L).jsonPayload)
        assertEquals(5, lowJson.getInt("valor"))

        val highJson = JSONObject(Protocol.buildSetIntervalCommand(999, "boot-int-1", 3L).jsonPayload)
        assertEquals(300, highJson.getInt("valor"))
    }

    @Test
    fun `parseMqttTelemetry reads boot_session, historica, reading_id, seq, timestamp_ms and preserves null timestamp_ms`() {
        val rawWithTs = """{"reading_id":"esp32-00123","seq":123,"turbidez":42.5,"aireador":true,"alimentador":false,"intervalo_ms":30000,"timestamp_ms":1764096446000,"uptime_ms":145200,"historica":false,"boot_session":"sess-99"}"""
        val parsed = Protocol.parseMqttTelemetry(rawWithTs, nowMs = 123456L)
        assertNotNull(parsed)
        assertEquals("esp32-00123", parsed!!.readingId)
        assertEquals(123L, parsed.seq)
        assertEquals(1764096446000L, parsed.timestampMs)
        assertEquals(145200L, parsed.uptimeMs)
        assertEquals("sess-99", parsed.bootSession)
        assertFalse(parsed.isHistorical)
        assertEquals(42.5f, parsed.turbidez, 0.01f)
        assertTrue(parsed.aireadorEncendido)
        assertFalse(parsed.alimentadorActivo)
        assertEquals(30, parsed.intervaloAlimentacionSeg)
        assertFalse(parsed.temperaturaDisponible)
        assertEquals(123456L, parsed.receivedAtMillis)

        val rawNullTs = """{"reading_id":"esp32-00124","seq":124,"turbidez":22.0,"aireador":false,"alimentador":false,"timestamp_ms":null,"uptime_ms":150000,"historica":true,"boot_session":"sess-98"}"""
        val parsedNullTs = Protocol.parseMqttTelemetry(rawNullTs, nowMs = 124000L)
        assertNotNull(parsedNullTs)
        assertEquals("esp32-00124", parsedNullTs!!.readingId)
        assertEquals(124L, parsedNullTs.seq)
        assertNull(parsedNullTs.timestampMs)
        assertTrue(parsedNullTs.isHistorical)
        assertEquals("sess-98", parsedNullTs.bootSession)
    }

    @Test
    fun `buildSyncAckPayload produces exact reading_id and seq json without boot_session or counter`() {
        val json = JSONObject(Protocol.buildSyncAckPayload("IDENTIFICADOR_RECIBIDO", 123L))
        assertEquals("IDENTIFICADOR_RECIBIDO", json.getString("reading_id"))
        assertEquals(123L, json.getLong("seq"))
        assertFalse(json.has("boot_session"))
        assertFalse(json.has("counter"))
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
            bootSession = "s-2",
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
            bootSession = "boot-1",
            receivedAtMillis = 10_000L
        )

        val postRebootLiveLowerSeq = preRebootLive.copy(
            readingId = "boot2-1",
            seq = 1L,
            turbidez = 31.0f,
            timestampMs = null,
            uptimeMs = 4_000L,
            isHistorical = false,
            bootSession = "boot-2",
            receivedAtMillis = 11_000L
        )
        assertTrue(Protocol.isNewerTelemetryForPanel(postRebootLiveLowerSeq, preRebootLive))

        val replayedSameSessionLowerUptime = postRebootLiveLowerSeq.copy(
            readingId = "boot2-0",
            seq = 0L,
            uptimeMs = 2_000L,
            receivedAtMillis = 12_000L
        )
        assertFalse(Protocol.isNewerTelemetryForPanel(replayedSameSessionLowerUptime, postRebootLiveLowerSeq))
    }

    @Test
    fun `selectMostRecentForPanel picks single newest reading from burst`() {
        val batch = listOf(
            Protocol.MqttTelemetry("hist-1", 10L, 11f, false, false, false, 30, 10, timestampMs = 1000L, uptimeMs = 10_000L, isHistorical = true, bootSession = "s1", receivedAtMillis = 5000L),
            Protocol.MqttTelemetry("hist-2", 11L, 12f, false, false, false, 30, 10, timestampMs = 2000L, uptimeMs = 20_000L, isHistorical = true, bootSession = "s1", receivedAtMillis = 5010L),
            Protocol.MqttTelemetry("live-new", 1L, 48f, true, false, false, 30, 10, timestampMs = 3000L, uptimeMs = 3_000L, isHistorical = false, bootSession = "s2", receivedAtMillis = 5020L),
            Protocol.MqttTelemetry("hist-old", 99L, 90f, false, false, false, 30, 10, timestampMs = 1500L, uptimeMs = 99_000L, isHistorical = true, bootSession = "s1", receivedAtMillis = 5030L)
        )
        val winner = Protocol.selectMostRecentForPanel(batch, null)
        assertNotNull(winner)
        assertEquals("live-new", winner!!.readingId)
        assertEquals(48f, winner.turbidez, 0.01f)
    }

    @Test
    fun `parseMqttResponse parses id, tipo, codigo, uptime_ms, boot_session and timestamp_ms`() {
        val sentCmd = Protocol.buildSetIntervalCommand(45, "boot-sess-5", 1764096500000L)
        val ackRaw = """{"id":"${sentCmd.id}","tipo":"ACK","codigo":"INTERVAL_UPDATED","uptime_ms":98765,"boot_session":"boot-sess-5","timestamp_ms":1764096501000}"""
        val ack = Protocol.parseMqttResponse(ackRaw, nowMs = 1764096501500L)
        assertNotNull(ack)
        assertEquals(sentCmd.id, ack!!.id)
        assertEquals("ACK", ack.tipo)
        assertEquals("INTERVAL_UPDATED", ack.codigo)
        assertEquals(98765L, ack.uptimeMs)
        assertEquals("boot-sess-5", ack.bootSession)
        assertEquals(1764096501000L, ack.timestampMs)
        assertTrue(ack.isSuccess)
        assertTrue(Protocol.isResponseValidForSession(ack, "boot-sess-5", sentCmd, nowMs = 1764096502000L))
        assertFalse(Protocol.isResponseValidForSession(ack, "boot-sess-OTHER", sentCmd, nowMs = 1764096502000L))

        val errRaw = """{"id":"${sentCmd.id}","tipo":"ERR","codigo":"REPLAY_OR_EXPIRED","uptime_ms":99000,"boot_session":"boot-sess-5","timestamp_ms":1764096502000}"""
        val err = Protocol.parseMqttResponse(errRaw, nowMs = 1764096502500L)
        assertNotNull(err)
        assertEquals(sentCmd.id, err!!.id)
        assertEquals("ERR", err.tipo)
        assertEquals("REPLAY_OR_EXPIRED", err.codigo)
        assertEquals(99000L, err.uptimeMs)
        assertFalse(err.isSuccess)
    }

    @Test
    fun `parseMqttDeviceStatus handles plain online and offline LWT`() {
        val online = Protocol.parseMqttDeviceStatus("online")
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
              "historica": false,
              "boot_session": "s-dht-1",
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
        assertEquals("s-dht-1", parsedOk.bootSession)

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
              "historica": false,
              "boot_session": "s-dht-1",
              "timestamp_ms": 1764096610000,
              "uptime_ms": 60000
            }
        """.trimIndent()
        val parsedErr = Protocol.parseMqttTelemetry(errJson, nowMs = 10000L)
        assertNotNull(parsedErr)
        assertFalse(parsedErr!!.temperaturaDisponible)
        assertNull(parsedErr.temperatura)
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
            bootSession = "s-valid",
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
    fun `describeResponseCode translates INVALID_SESSION, REPLAY_OR_EXPIRED, STORAGE_ERROR and existing codes`() {
        assertTrue(Protocol.describeResponseCode("INVALID_SESSION", false).contains("INVALID_SESSION"))
        assertTrue(Protocol.describeResponseCode("REPLAY_OR_EXPIRED", false).contains("REPLAY_OR_EXPIRED"))
        assertTrue(Protocol.describeResponseCode("STORAGE_ERROR", false).contains("STORAGE_ERROR"))
        assertTrue(Protocol.describeResponseCode("INTERVAL_UPDATED", true).contains("INTERVAL_UPDATED"))
        assertTrue(Protocol.describeResponseCode("INVALID_FIELDS", false).contains("INVALID_FIELDS"))
        assertTrue(Protocol.describeResponseCode("INTERLOCK_ACTIVE", false).contains("INTERLOCK_ACTIVE"))
    }
}
