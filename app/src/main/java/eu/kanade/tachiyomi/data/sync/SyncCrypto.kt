package eu.kanade.tachiyomi.data.sync

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypts sync packs with a key the user carries between devices. There is no server to derive or store it.
 */
internal object SyncCrypto {

    private const val MAGIC = "MHSYNC01"
    private const val KEY_DERIVATION_LABEL = "mihon-sync-v1"
    private const val GCM_TAG_BITS = 128
    private const val NONCE_BYTES = 12

    private val random = SecureRandom()

    fun newKey(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun encrypt(payload: ByteArray, key: String): ByteArray {
        val nonce = ByteArray(NONCE_BYTES)
        random.nextBytes(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            secretKey(key),
            GCMParameterSpec(GCM_TAG_BITS, nonce),
        )
        return MAGIC.toByteArray() + nonce + cipher.doFinal(payload)
    }

    fun decrypt(payload: ByteArray, key: String): ByteArray {
        val headerLength = MAGIC.length + NONCE_BYTES
        require(payload.size > headerLength) { "Sync file is too short" }
        require(String(payload, 0, MAGIC.length, Charsets.US_ASCII) == MAGIC) { "Not a Mihon sync file" }

        val nonce = payload.copyOfRange(MAGIC.length, headerLength)
        val ciphertext = payload.copyOfRange(headerLength, payload.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKey(key),
            GCMParameterSpec(GCM_TAG_BITS, nonce),
        )
        return cipher.doFinal(ciphertext)
    }

    private fun secretKey(key: String): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((KEY_DERIVATION_LABEL + key).toByteArray())
        return SecretKeySpec(digest, "AES")
    }
}
