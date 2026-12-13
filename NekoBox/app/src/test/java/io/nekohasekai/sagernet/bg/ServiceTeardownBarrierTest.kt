package io.nekohasekai.sagernet.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceTeardownBarrierTest {
    @Test
    fun `replacement waits for final traffic settlement`() = runBlocking {
        val barrier = ServiceTeardownBarrier()
        val cleanup = barrier.track()
        val allowSettle = CompletableDeferred<Unit>()
        var total = 100L
        launch {
            cleanup.finish {
                allowSettle.await()
                total += 25
            }
        }
        val replacement = async {
            check(barrier.awaitIdle())
            total + 15
        }
        yield()
        assertFalse(replacement.isCompleted)
        allowSettle.complete(Unit)
        assertEquals(140L, replacement.await())
    }

    @Test
    fun `timeout does not claim cleanup completed`() = runBlocking {
        val barrier = ServiceTeardownBarrier()
        val cleanup = barrier.track()
        assertFalse(barrier.awaitIdle(timeoutMs = 1))
        cleanup.finish {}
        assertTrue(barrier.awaitIdle())
    }

    @Test
    fun `later cleanup waits and a failure still unlocks startup`() = runBlocking {
        val barrier = ServiceTeardownBarrier()
        val first = barrier.track()
        val second = barrier.track()
        val later = async { second.finish {} }
        yield()
        assertFalse(later.isCompleted)
        assertTrue(runCatching { first.finish { error("test failure") } }.isFailure)
        later.await()
        assertTrue(barrier.awaitIdle())
    }
}
