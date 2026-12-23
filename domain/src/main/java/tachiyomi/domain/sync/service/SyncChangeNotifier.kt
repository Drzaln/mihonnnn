package tachiyomi.domain.sync.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.util.concurrent.atomic.AtomicInteger

/**
 * Signals local writes to user data carried by sync packs. Notifications are suppressed while applying a remote pack
 * so it does not trigger another exchange.
 */
@Inject
@SingleIn(AppScope::class)
class SyncChangeNotifier {

    private val suppressedDepth = AtomicInteger(0)

    @Volatile
    private var listener: (() -> Unit)? = null

    fun setListener(listener: (() -> Unit)?) {
        this.listener = listener
    }

    fun notifyChange() {
        if (suppressedDepth.get() == 0) {
            listener?.invoke()
        }
    }

    suspend fun <T> withoutNotifying(block: suspend () -> T): T {
        suppressedDepth.incrementAndGet()
        try {
            return block()
        } finally {
            suppressedDepth.decrementAndGet()
        }
    }
}
