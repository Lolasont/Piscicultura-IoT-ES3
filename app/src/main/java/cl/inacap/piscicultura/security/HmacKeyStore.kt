package cl.inacap.piscicultura.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Almacenamiento seguro de la clave HMAC de 64 caracteres hex ASCII.
 * - En dispositivos con Android Keystore disponible, cifra la clave con AES-256-GCM y la guarda
 *   cifrada en SharedPreferences privadas.
 * - Si Android Keystore no está disponible (por ejemplo, en tests JVM), mantiene la clave solo
 *   en memoria durante la sesión actual sin escribir jamás texto plano en disco ni en logs.
 */
class HmacKeyStore(
    context: Context,
    private val keyBackend: CipherBackend = AndroidKeystoreCipherBackend()
) {

    enum class SaveResult {
        SAVED_KEYSTORE_ENCRYPTED,
        SAVED_SESSION_MEMORY_ONLY,
        INVALID_KEY_FORMAT
    }

    interface CipherBackend {
        fun isAvailable(): Boolean
        fun encrypt(plaintext: ByteArray): EncryptedBlob
        fun decrypt(blob: EncryptedBlob): ByteArray
    }

    data class EncryptedBlob(
        val iv: ByteArray,
        val ciphertext: ByteArray
    )

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var inMemorySessionKey: String? = null

    fun saveKey(rawKey: String): SaveResult {
        val candidate = rawKey.trim()
        if (!HmacCrypto.isValidHmacKey(candidate)) {
            return SaveResult.INVALID_KEY_FORMAT
        }
        inMemorySessionKey = candidate

        return try {
            if (!keyBackend.isAvailable()) {
                clearPersistedEncryptedBlob()
                SaveResult.SAVED_SESSION_MEMORY_ONLY
            } else {
                val encrypted = keyBackend.encrypt(candidate.toByteArray(Charsets.US_ASCII))
                prefs.edit()
                    .putString(KEY_IV_B64, Base64.encodeToString(encrypted.iv, Base64.NO_WRAP))
                    .putString(KEY_CIPHER_B64, Base64.encodeToString(encrypted.ciphertext, Base64.NO_WRAP))
                    .apply()
                SaveResult.SAVED_KEYSTORE_ENCRYPTED
            }
        } catch (_: Exception) {
            clearPersistedEncryptedBlob()
            SaveResult.SAVED_SESSION_MEMORY_ONLY
        }
    }

    fun getKey(): String? {
        inMemorySessionKey?.let { cached ->
            if (HmacCrypto.isValidHmacKey(cached)) return cached
        }

        val ivB64 = prefs.getString(KEY_IV_B64, null) ?: return null
        val cipherB64 = prefs.getString(KEY_CIPHER_B64, null) ?: return null

        return try {
            if (!keyBackend.isAvailable()) return null
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val ciphertext = Base64.decode(cipherB64, Base64.NO_WRAP)
            val decrypted = String(keyBackend.decrypt(EncryptedBlob(iv, ciphertext)), Charsets.US_ASCII)
            if (HmacCrypto.isValidHmacKey(decrypted)) {
                inMemorySessionKey = decrypted
                decrypted
            } else {
                clearKey()
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun hasKey(): Boolean = getKey() != null

    fun isPersistedInKeystore(): Boolean {
        return !prefs.getString(KEY_IV_B64, null).isNullOrBlank() &&
            !prefs.getString(KEY_CIPHER_B64, null).isNullOrBlank() &&
            keyBackend.isAvailable()
    }

    fun clearKey() {
        inMemorySessionKey = null
        clearPersistedEncryptedBlob()
    }

    private fun clearPersistedEncryptedBlob() {
        prefs.edit()
            .remove(KEY_IV_B64)
            .remove(KEY_CIPHER_B64)
            .apply()
    }

    class AndroidKeystoreCipherBackend : CipherBackend {

        override fun isAvailable(): Boolean {
            return try {
                KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                true
            } catch (_: Exception) {
                false
            }
        }

        override fun encrypt(plaintext: ByteArray): EncryptedBlob {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            return EncryptedBlob(
                iv = cipher.iv.copyOf(),
                ciphertext = cipher.doFinal(plaintext)
            )
        }

        override fun decrypt(blob: EncryptedBlob): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_BITS, blob.iv)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), spec)
            return cipher.doFinal(blob.ciphertext)
        }

        private fun getOrCreateSecretKey(): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            keyGenerator.init(spec)
            return keyGenerator.generateKey()
        }
    }

    companion object {
        private const val PREFS_NAME = "piscicultura_hmac_secure_prefs"
        private const val KEY_IV_B64 = "hmac_iv_b64"
        private const val KEY_CIPHER_B64 = "hmac_cipher_b64"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "piscicultura_hmac_aes256_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}
