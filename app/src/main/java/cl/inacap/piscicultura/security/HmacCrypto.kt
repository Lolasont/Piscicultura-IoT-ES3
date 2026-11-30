package cl.inacap.piscicultura.security

import org.json.JSONObject
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Utilidad criptográfica HMAC-SHA256 para el contrato MQTT con ESP32.
 * - Clave: exactamente 64 caracteres hex ASCII usados directamente como bytes ASCII (sin decodificar hex).
 * - Mensaje firmado UTF-8: "<topico_completo>\n<payload_json_exacto>".
 * - Comparación MAC en tiempo constante con MessageDigest.isEqual.
 * - No reserializa el contenido de "payload" antes de verificar.
 */
object HmacCrypto {

    const val HMAC_KEY_ASCII_LENGTH = 64
    const val MAC_HEX_LENGTH = 64

    private val KEY_ASCII_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val MAC_LOWER_HEX_REGEX = Regex("^[0-9a-f]{64}$")

    enum class RejectReason {
        MISSING_HMAC_KEY,
        INVALID_TOPIC,
        MALFORMED_ENVELOPE,
        MISSING_PAYLOAD,
        INVALID_PAYLOAD_TYPE,
        MISSING_MAC,
        INVALID_MAC_FORMAT,
        MAC_MISMATCH
    }

    sealed class VerifyResult {
        data class Verified(
            val innerPayload: String,
            val macHex: String
        ) : VerifyResult()

        data class Rejected(val reason: RejectReason) : VerifyResult()
    }

    fun isValidHmacKey(key: String?): Boolean {
        return key != null && KEY_ASCII_HEX_REGEX.matches(key)
    }

    fun computeMacHex(
        hmacKeyAscii: String,
        fullTopic: String,
        exactPayload: String
    ): String {
        require(isValidHmacKey(hmacKeyAscii)) {
            "La clave HMAC debe contener exactamente 64 caracteres hexadecimales ASCII."
        }
        require(fullTopic.isNotBlank()) { "El tópico MQTT no puede estar vacío." }

        val keyBytes = hmacKeyAscii.toByteArray(Charsets.US_ASCII)
        val messageBytes = buildString(fullTopic.length + 1 + exactPayload.length) {
            append(fullTopic)
            append('\n')
            append(exactPayload)
        }.toByteArray(Charsets.UTF_8)

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        val digest = mac.doFinal(messageBytes)
        return digestToLowerHex(digest)
    }

    fun wrapSignedEnvelope(
        hmacKeyAscii: String,
        fullTopic: String,
        innerJsonPayload: String
    ): String {
        val macHex = computeMacHex(
            hmacKeyAscii = hmacKeyAscii,
            fullTopic = fullTopic,
            exactPayload = innerJsonPayload
        )
        return JSONObject().apply {
            put("payload", innerJsonPayload)
            put("mac", macHex)
        }.toString()
    }

    fun verifyAndUnwrapEnvelope(
        rawEnvelope: String,
        fullTopic: String,
        hmacKeyAscii: String?
    ): VerifyResult {
        if (!isValidHmacKey(hmacKeyAscii)) {
            return VerifyResult.Rejected(RejectReason.MISSING_HMAC_KEY)
        }
        if (fullTopic.isBlank()) {
            return VerifyResult.Rejected(RejectReason.INVALID_TOPIC)
        }

        val trimmed = rawEnvelope.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return VerifyResult.Rejected(RejectReason.MALFORMED_ENVELOPE)
        }

        val envelopeJson = try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            return VerifyResult.Rejected(RejectReason.MALFORMED_ENVELOPE)
        }

        if (!envelopeJson.has("payload") || envelopeJson.isNull("payload")) {
            return VerifyResult.Rejected(RejectReason.MISSING_PAYLOAD)
        }

        val payloadValue = envelopeJson.opt("payload")
        if (payloadValue !is String) {
            return VerifyResult.Rejected(RejectReason.INVALID_PAYLOAD_TYPE)
        }
        if (payloadValue.isEmpty()) {
            return VerifyResult.Rejected(RejectReason.MISSING_PAYLOAD)
        }

        if (!envelopeJson.has("mac") || envelopeJson.isNull("mac")) {
            return VerifyResult.Rejected(RejectReason.MISSING_MAC)
        }

        val macValue = envelopeJson.opt("mac")
        if (macValue !is String) {
            return VerifyResult.Rejected(RejectReason.MISSING_MAC)
        }
        if (!MAC_LOWER_HEX_REGEX.matches(macValue)) {
            return VerifyResult.Rejected(RejectReason.INVALID_MAC_FORMAT)
        }

        val expectedMacHex = computeMacHex(
            hmacKeyAscii = hmacKeyAscii!!,
            fullTopic = fullTopic,
            exactPayload = payloadValue
        )

        val expectedBytes = expectedMacHex.toByteArray(Charsets.US_ASCII)
        val providedBytes = macValue.toByteArray(Charsets.US_ASCII)
        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            return VerifyResult.Rejected(RejectReason.MAC_MISMATCH)
        }

        return VerifyResult.Verified(
            innerPayload = payloadValue,
            macHex = macValue
        )
    }

    private fun digestToLowerHex(bytes: ByteArray): String {
        val hexChars = CharArray(bytes.size * 2)
        val alphabet = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hexChars[i * 2] = alphabet[v ushr 4]
            hexChars[i * 2 + 1] = alphabet[v and 0x0F]
        }
        return String(hexChars)
    }
}
