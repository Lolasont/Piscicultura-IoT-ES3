package cl.inacap.piscicultura

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cl.inacap.piscicultura.domain.Protocol
import cl.inacap.piscicultura.mqtt.MqttConfig
import cl.inacap.piscicultura.mqtt.MqttManager
import cl.inacap.piscicultura.mqtt.TlsSupport
import cl.inacap.piscicultura.security.HmacCrypto
import cl.inacap.piscicultura.security.HmacKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecurityAndHmacRobolectricTest {

    // Clave sintética exclusivamente para pruebas unitarias (nunca usar en producción).
    private val testHmacKeyAscii = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun `hmac uses exact 64 ASCII bytes not hex-decoded and binds full topic plus LF plus exact payload`() {
        val topic = "inacap/ti3042/piscicultura_riffo_ruiz/comandos"
        // Espacios deliberados para comprobar que no se reserializa el JSON interior antes de firmar/verificar.
        val exactPayload = """{ "id" : "11111111-1111-4111-8111-111111111111", "cmd" : "FEED", "boot_session" : "boot-1", "counter" : 1764096446000 }"""

        val macHex = HmacCrypto.computeMacHex(testHmacKeyAscii, topic, exactPayload)
        assertEquals(64, macHex.length)
        assertEquals(macHex.lowercase(), macHex)

        // Vector conocido independiente para esta clave ASCII + tópico + LF + payload exacto:
        // Si se hubiera decodificado la clave hex (32 bytes en vez de 64 bytes ASCII), el digest sería distinto.
        val rawHexDecodedKey = testHmacKeyAscii.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val macWithDecodedKey = javax.crypto.Mac.getInstance("HmacSHA256").apply {
            init(javax.crypto.spec.SecretKeySpec(rawHexDecodedKey, "HmacSHA256"))
        }.doFinal((topic + "\n" + exactPayload).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertNotEquals(macWithDecodedKey, macHex)

        val envelope = HmacCrypto.wrapSignedEnvelope(testHmacKeyAscii, topic, exactPayload)
        val parsedEnvelope = JSONObject(envelope)
        assertTrue(parsedEnvelope.get("payload") is String)
        assertEquals(exactPayload, parsedEnvelope.getString("payload"))
        assertEquals(macHex, parsedEnvelope.getString("mac"))

        val verified = HmacCrypto.verifyAndUnwrapEnvelope(envelope, topic, testHmacKeyAscii)
        assertTrue(verified is HmacCrypto.VerifyResult.Verified)
        assertEquals(exactPayload, (verified as HmacCrypto.VerifyResult.Verified).innerPayload)
    }

    @Test
    fun `altered signature, wrong topic, malformed envelope, or object payload are rejected before processing`() {
        val topic = "inacap/ti3042/piscicultura_riffo_ruiz/telemetria"
        val wrongTopic = "inacap/ti3042/piscicultura_riffo_ruiz/respuestas"
        val payload = """{"reading_id":"r1","seq":1,"turbidez":22.0,"aireador":false,"alimentador":false,"historica":false,"boot_session":"b1","timestamp_ms":1764096446000}"""

        val validEnvelope = HmacCrypto.wrapSignedEnvelope(testHmacKeyAscii, topic, payload)

        // 1. Cambio de tópico -> rechazo MAC_MISMATCH
        val wrongTopicRes = HmacCrypto.verifyAndUnwrapEnvelope(validEnvelope, wrongTopic, testHmacKeyAscii)
        assertEquals(HmacCrypto.VerifyResult.Rejected(HmacCrypto.RejectReason.MAC_MISMATCH), wrongTopicRes)

        // 2. Firma alterada en 1 carácter
        val obj = JSONObject(validEnvelope)
        val origMac = obj.getString("mac")
        val tamperedMac = (if (origMac.first() == 'a') "b" else "a") + origMac.drop(1)
        val tamperedEnv = JSONObject().put("payload", obj.getString("payload")).put("mac", tamperedMac).toString()
        assertEquals(
            HmacCrypto.VerifyResult.Rejected(HmacCrypto.RejectReason.MAC_MISMATCH),
            HmacCrypto.verifyAndUnwrapEnvelope(tamperedEnv, topic, testHmacKeyAscii)
        )

        // 3. MAC faltante o formato inválido (mayúsculas / corta)
        val missingMacEnv = JSONObject().put("payload", payload).toString()
        assertEquals(
            HmacCrypto.VerifyResult.Rejected(HmacCrypto.RejectReason.MISSING_MAC),
            HmacCrypto.verifyAndUnwrapEnvelope(missingMacEnv, topic, testHmacKeyAscii)
        )
        val upperMacEnv = JSONObject().put("payload", payload).put("mac", origMac.uppercase()).toString()
        assertEquals(
            HmacCrypto.VerifyResult.Rejected(HmacCrypto.RejectReason.INVALID_MAC_FORMAT),
            HmacCrypto.verifyAndUnwrapEnvelope(upperMacEnv, topic, testHmacKeyAscii)
        )

        // 4. payload como objeto JSON en lugar de cadena String
        val objectPayloadEnv = """{"payload":{"turbidez":22.0},"mac":"$origMac"}"""
        assertEquals(
            HmacCrypto.VerifyResult.Rejected(HmacCrypto.RejectReason.INVALID_PAYLOAD_TYPE),
            HmacCrypto.verifyAndUnwrapEnvelope(objectPayloadEnv, topic, testHmacKeyAscii)
        )

        // 5. Sobre malformado
        assertEquals(
            HmacCrypto.VerifyResult.Rejected(HmacCrypto.RejectReason.MALFORMED_ENVELOPE),
            HmacCrypto.verifyAndUnwrapEnvelope("no-es-json", topic, testHmacKeyAscii)
        )
    }

    @Test
    fun `mqtt manager discards invalid mac and corrupt payloads while allowing advisory estado`() = runBlocking {
        val cfg = MqttConfig(hmacKeyProvider = { testHmacKeyAscii })
        val manager = MqttManager(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            config = cfg
        )

        // A. Firma inválida en /telemetria -> descartada antes de telemetryState/channel
        val innerLive = """{"reading_id":"live-100","seq":1,"turbidez":30.0,"aireador":false,"alimentador":false,"historica":false,"boot_session":"sess-1","timestamp_ms":1764096500000,"uptime_ms":5000}"""
        val badMacEnv = JSONObject()
            .put("payload", innerLive)
            .put("mac", "0".repeat(64))
            .toString()
        manager.handleIncomingMessage(cfg.topicTelemetria, badMacEnv, 1764096500100L)
        assertNull(manager.telemetryState.value)
        assertFalse(manager.hasPendingBufferedTelemetry())

        // B. Firma válida con datos interiores corruptos -> verificada pero descartada por parser sin crash
        val corruptInnerEnv = HmacCrypto.wrapSignedEnvelope(testHmacKeyAscii, cfg.topicTelemetria, "{corrupt_json")
        manager.handleIncomingMessage(cfg.topicTelemetria, corruptInnerEnv, 1764096500200L)
        assertNull(manager.telemetryState.value)
        assertFalse(manager.hasPendingBufferedTelemetry())

        // C. Firma válida + JSON válido -> procesado
        val validTelemetryEnv = HmacCrypto.wrapSignedEnvelope(testHmacKeyAscii, cfg.topicTelemetria, innerLive)
        manager.handleIncomingMessage(cfg.topicTelemetria, validTelemetryEnv, 1764096500300L)
        assertEquals("live-100", manager.telemetryState.value?.readingId)
        assertEquals("sess-1", manager.telemetryState.value?.bootSession)
        assertTrue(manager.hasPendingBufferedTelemetry())

        // D. Respuesta con firma inválida se descarta; con firma válida se procesa
        val respInner = """{"id":"cmd-1","tipo":"ERR","codigo":"INVALID_SESSION","uptime_ms":5100,"boot_session":"sess-2","timestamp_ms":1764096500400}"""
        val respBadTopicEnv = HmacCrypto.wrapSignedEnvelope(testHmacKeyAscii, cfg.topicTelemetria, respInner)
        manager.handleIncomingMessage(cfg.topicRespuestas, respBadTopicEnv, 1764096500450L)
        assertNull(manager.responseState.value)

        val respValidEnv = HmacCrypto.wrapSignedEnvelope(testHmacKeyAscii, cfg.topicRespuestas, respInner)
        manager.handleIncomingMessage(cfg.topicRespuestas, respValidEnv, 1764096500500L)
        assertEquals("INVALID_SESSION", manager.responseState.value?.codigo)
        assertEquals("sess-2", manager.responseState.value?.bootSession)

        // E. /estado sigue siendo texto plano sin firma (solo orientativo)
        manager.handleIncomingMessage(cfg.topicEstado, "online", 1764096500600L)
        assertEquals(true, manager.deviceStatusState.first()?.isOnline)
    }

    @Test
    fun `control authorization rejects historical, missing boot_session, null timestamp_ms, and stale NTP timestamp`() {
        val nowMs = 1_764_096_500_000L

        val validLive = Protocol.MqttTelemetry(
            readingId = "ok-1",
            seq = 1L,
            turbidez = 20.0f,
            aireadorEncendido = false,
            alimentadorActivo = false,
            alimentadorPospuesto = false,
            intervaloAlimentacionSeg = 30,
            proxAlimentacionSeg = 15,
            timestampMs = nowMs - 15_000L,
            uptimeMs = 10_000L,
            isHistorical = false,
            bootSession = "boot-xyz",
            receivedAtMillis = nowMs
        )
        assertEquals(
            Protocol.ControlTelemetryValidation.VALID_FRESH,
            Protocol.validateTelemetryForControl(validLive, nowMs)
        )

        // Histórica nunca habilita controles
        assertEquals(
            Protocol.ControlTelemetryValidation.HISTORICAL_IGNORED,
            Protocol.validateTelemetryForControl(validLive.copy(isHistorical = true), nowMs)
        )

        // Sin boot_session nunca habilita controles
        assertEquals(
            Protocol.ControlTelemetryValidation.MISSING_BOOT_SESSION,
            Protocol.validateTelemetryForControl(validLive.copy(bootSession = null), nowMs)
        )

        // timestamp_ms null se conserva sin inventar fecha y no habilita controles
        assertEquals(
            Protocol.ControlTelemetryValidation.MISSING_TIMESTAMP,
            Protocol.validateTelemetryForControl(validLive.copy(timestampMs = null), nowMs)
        )

        // timestamp_ms antiguo (> 60 s respecto a NTP) rechazado para habilitar controles
        assertEquals(
            Protocol.ControlTelemetryValidation.TIMESTAMP_TOO_OLD_OR_SKEWED,
            Protocol.validateTelemetryForControl(validLive.copy(timestampMs = nowMs - 65_000L), nowMs)
        )

        // timestamp_ms futuro > 60 s rechazado para habilitar controles
        assertEquals(
            Protocol.ControlTelemetryValidation.TIMESTAMP_TOO_OLD_OR_SKEWED,
            Protocol.validateTelemetryForControl(validLive.copy(timestampMs = nowMs + 65_000L), nowMs)
        )
    }

    @Test
    fun `hmac key store validates 64 hex chars, encrypts via backend, and never saves plaintext on fallback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val memoryOnlyBackend = object : HmacKeyStore.CipherBackend {
            override fun isAvailable(): Boolean = false
            override fun encrypt(plaintext: ByteArray) = error("unavailable")
            override fun decrypt(blob: HmacKeyStore.EncryptedBlob) = error("unavailable")
        }

        val sessionStore = HmacKeyStore(context, memoryOnlyBackend)
        sessionStore.clearKey()
        assertEquals(HmacKeyStore.SaveResult.INVALID_KEY_FORMAT, sessionStore.saveKey("1234"))
        assertEquals(HmacKeyStore.SaveResult.INVALID_KEY_FORMAT, sessionStore.saveKey("z".repeat(64)))
        assertEquals(HmacKeyStore.SaveResult.SAVED_SESSION_MEMORY_ONLY, sessionStore.saveKey(testHmacKeyAscii))
        assertEquals(testHmacKeyAscii, sessionStore.getKey())
        assertFalse(sessionStore.isPersistedInKeystore())

        // Nueva instancia cuando Keystore no está disponible NO recupera clave en texto plano de disco
        val freshSessionStore = HmacKeyStore(context, memoryOnlyBackend)
        assertNull(freshSessionStore.getKey())

        // Con backend cifrado AES-GCM persistente
        val secretKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val encryptedBackend = object : HmacKeyStore.CipherBackend {
            override fun isAvailable(): Boolean = true
            override fun encrypt(plaintext: ByteArray): HmacKeyStore.EncryptedBlob {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, secretKey)
                return HmacKeyStore.EncryptedBlob(cipher.iv, cipher.doFinal(plaintext))
            }

            override fun decrypt(blob: HmacKeyStore.EncryptedBlob): ByteArray {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, blob.iv))
                return cipher.doFinal(blob.ciphertext)
            }
        }

        val encryptedStore1 = HmacKeyStore(context, encryptedBackend)
        assertEquals(HmacKeyStore.SaveResult.SAVED_KEYSTORE_ENCRYPTED, encryptedStore1.saveKey(testHmacKeyAscii))
        assertTrue(encryptedStore1.isPersistedInKeystore())

        // Confirmar que SharedPreferences NO contiene la clave en texto plano
        val rawPrefs = context.getSharedPreferences("piscicultura_hmac_secure_prefs", Context.MODE_PRIVATE).all
        assertFalse(rawPrefs.values.any { it.toString().contains(testHmacKeyAscii) })

        val encryptedStore2 = HmacKeyStore(context, encryptedBackend)
        assertEquals(testHmacKeyAscii, encryptedStore2.getKey())
    }

    @Test
    fun `tls socket factory supports zero-arg createSocket with SNI and HTTPS verification and rejects 1883 downgrade`() {
        val factory = TlsSupport.createSystemVerifiedSocketFactory("broker.hivemq.com")
        assertNotNull(factory)

        val unconnectedSocket = factory.createSocket()
        assertTrue(unconnectedSocket is javax.net.ssl.SSLSocket)
        val sslSocket = unconnectedSocket as javax.net.ssl.SSLSocket
        assertEquals("HTTPS", sslSocket.sslParameters.endpointIdentificationAlgorithm)
        val sniNames = sslSocket.sslParameters.serverNames
        if (sniNames != null) {
            assertTrue(sniNames.any { it is javax.net.ssl.SNIHostName && it.asciiName == "broker.hivemq.com" })
        }
        sslSocket.close()

        val normalizedCfg = MqttConfig(host = " ssl://broker.hivemq.com ", port = 8883, useTls = true)
        assertEquals("ssl://broker.hivemq.com:8883", normalizedCfg.brokerUri())

        val invalidCfg = MqttConfig(port = 1883, useTls = false)
        var threw = false
        try {
            invalidCfg.brokerUri()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun `mqtt manager describeConnectionFailure exposes reasonCode and nested causes instead of plain MqttException`() {
        val manager = MqttManager(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            config = MqttConfig(hmacKeyProvider = { testHmacKeyAscii })
        )

        val nestedTls = org.eclipse.paho.client.mqttv3.MqttException(
            javax.net.ssl.SSLHandshakeException("Chain validation failed").apply {
                initCause(java.security.cert.CertPathValidatorException("Trust anchor not found"))
            }
        )
        val tlsDesc = manager.describeConnectionFailure(nestedTls)
        assertTrue(tlsDesc.contains("reasonCode=0"))
        assertTrue(tlsDesc.contains("SSLHandshakeException"))
        assertTrue(tlsDesc.contains("CertPathValidatorException"))
        assertTrue(tlsDesc.contains("1883"))

        val nestedNet = org.eclipse.paho.client.mqttv3.MqttException(
            org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_SERVER_CONNECT_ERROR.toInt(),
            java.net.UnknownHostException("broker.hivemq.com")
        )
        val netDesc = manager.describeConnectionFailure(nestedNet)
        assertTrue(netDesc.contains("reasonCode=32103"))
        assertTrue(netDesc.contains("UnknownHostException"))
    }
}
