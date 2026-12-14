package io.nekohasekai.sagernet.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Serializes final settlement from destroyed services with replacement startup. */
internal class ServiceTeardownBarrier {
    private val lock = Any()
    private var pending: Deferred<Unit> = CompletableDeferred(Unit)

    fun track(): Cleanup = synchronized(lock) {
        val done = CompletableDeferred<Unit>()
        Cleanup(pending, done).also { pending = done }
    }

    suspend fun awaitIdle(timeoutMs: Long = 10_000L): Boolean {
        val observed = synchronized(lock) { pending }
        return withTimeoutOrNull(timeoutMs) {
            observed.await()
            true
        } ?: false
    }

    class Cleanup internal constructor(
        private val previous: Deferred<Unit>,
        private val completed: CompletableDeferred<Unit>,
    ) {
        suspend fun finish(block: suspend () -> Unit) = withContext(NonCancellable) {
            try {
                previous.await()
                block()
            } finally {
                completed.complete(Unit)
            }
        }
    }
}
