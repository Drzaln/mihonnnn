package eu.kanade.tachiyomi.data.sync

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import javax.crypto.AEADBadTagException

class SyncCryptoTest {

    @Test
    fun `round trips a payload`() {
        val key = SyncCrypto.newKey()
        val payload = "Mihon sync".toByteArray()

        SyncCrypto.decrypt(SyncCrypto.encrypt(payload, key), key) shouldBe payload
    }

    @Test
    fun `rejects the wrong key`() {
        val encrypted = SyncCrypto.encrypt("secret".toByteArray(), SyncCrypto.newKey())

        assertThrows<AEADBadTagException> {
            val _ = SyncCrypto.decrypt(encrypted, SyncCrypto.newKey())
        }
    }

    @Test
    fun `rejects a tampered file`() {
        val key = SyncCrypto.newKey()
        val encrypted = SyncCrypto.encrypt("secret".toByteArray(), key)
        encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 1).toByte()

        assertThrows<AEADBadTagException> {
            val _ = SyncCrypto.decrypt(encrypted, key)
        }
    }

    @Test
    fun `generates distinct url safe keys`() {
        val first = SyncCrypto.newKey()
        val second = SyncCrypto.newKey()

        first shouldNotBe second
        first.all { it.isLetterOrDigit() || it == '-' || it == '_' } shouldBe true
    }
}
