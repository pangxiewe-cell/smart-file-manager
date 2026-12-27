package me.insitu.files.ui

import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Singleton
class AppTaskScheduler @Inject constructor() {
    private val writeLane = Mutex()
    private val bgPending = AtomicBoolean(false)

    suspend fun <T> withDbWriteLane(block: suspend () -> T): T = writeLane.withLock { block() }

    suspend fun runCoalescedBackground(block: suspend () -> Unit) {
        if (!bgPending.compareAndSet(false, true)) return
        try {
            writeLane.withLock { block() }
        } finally {
            bgPending.set(false)
        }
    }
}
