package io.nekohasekai.sagernet.bg

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RequestServiceReadinessTest {
    @Test
    fun initiallyStoppedIsNotTheSameAsStoppingDuringWait() {
        runBlocking {
            assertFalse(awaitRequestServiceReady({ BaseService.State.Stopped }) { fail("must not wait") })

            val states = listOf(BaseService.State.Connecting, BaseService.State.Stopped).iterator()
            var waits = 0
            val failure = runCatching {
                awaitRequestServiceReady({ states.next() }) { waits++ }
            }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals("Proxy service stopped before the request", failure?.message)
            assertEquals(1, waits)
        }
    }

    @Test
    fun reconnectAllowsTheRequestWhenReady() {
        runBlocking {
            val states = listOf(BaseService.State.Connecting, BaseService.State.Connected).iterator()
            assertTrue(awaitRequestServiceReady({ states.next() }) {})
        }
    }
}
