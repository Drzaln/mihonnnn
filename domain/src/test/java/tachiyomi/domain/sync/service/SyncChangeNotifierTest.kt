package tachiyomi.domain.sync.service

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class SyncChangeNotifierTest {

    private val notifier = SyncChangeNotifier()
    private var changes = 0L

    @Test
    fun `forwards changes to listener`() {
        notifier.setListener { changes++ }

        notifier.notifyChange()

        changes shouldBe 1L
    }

    @Test
    fun `suppresses changes while applying a pack`() = runTest {
        notifier.setListener { changes++ }

        notifier.withoutNotifying {
            notifier.notifyChange()
        }

        changes shouldBe 0L
        notifier.notifyChange()
        changes shouldBe 1L
    }

    @Test
    fun `resumes changes after a failed apply`() = runTest {
        notifier.setListener { changes++ }

        runCatching {
            notifier.withoutNotifying {
                error("apply failed")
            }
        }

        notifier.notifyChange()
        changes shouldBe 1L
    }
}
