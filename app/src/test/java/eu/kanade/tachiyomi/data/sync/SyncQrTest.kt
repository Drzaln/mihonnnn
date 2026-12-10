package eu.kanade.tachiyomi.data.sync

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class SyncQrTest {

    @Test
    fun `round trips a key`() {
        val key = SyncCrypto.newKey()

        SyncQr.decode(SyncQr.encode(key)) shouldBe key
    }

    @Test
    fun `rejects unrelated codes`() {
        SyncQr.decode("https://example.com") shouldBe null
        SyncQr.decode("mihon-sync:short") shouldBe null
    }
}
