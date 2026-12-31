package io.nekohasekai.sagernet.bg

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SelectorRestartGuardTest {
    @Test fun missingTargetAndBrokenGraphNeverStopWorkingProfile() = runBlocking {
        for (missing in listOf(true, false)) {
            var saved = 2L // UI eagerly persisted B while A remains active
            var pending = 2L
            var stops = 0
            val permit = permitSelectorRestart({ true }, {
                checkSelectorTarget({ if (missing) null else 2L }) {
                    throw IllegalStateException("missing front proxy")
                }
            }) {
                assertEquals(if (missing) SelectorTargetCheck.MISSING else SelectorTargetCheck.INVALID, it)
                pending = 0
                assertTrue(repairRejectedSelection(2, 1, saved) { saved = it })
            }
            if (permit) stops++
            assertEquals(0, stops)
            assertEquals(0L, pending)
            assertEquals(1L, saved)
        }
    }

    @Test fun validLocalTargetStillPermitsRestart() = runBlocking {
        assertTrue(permitSelectorRestart({ true }, { checkSelectorTarget({ 2L }) { check(it == 2L) } }) {
            fail("valid B must not be rolled back")
        })
    }

    @Test fun newerTapWhileCheckingNeitherRestartsNorRestores() = runBlocking {
        for (result in listOf(SelectorTargetCheck.READY, SelectorTargetCheck.INVALID)) {
            var owner = true
            assertFalse(permitSelectorRestart({ owner }, { owner = false; result }) {
                fail("stale result must not clear the newer pending choice")
            })
        }
        // New C preference committed in UI process, but C broadcast not delivered yet.
        assertFalse(repairRejectedSelection(2, 1, 3) { fail("do not overwrite C") })
    }

    @Test fun unreadableDbKeepsAAndCancellationIsNotValidationFailure() = runBlocking {
        var rejected: SelectorTargetCheck? = null
        assertFalse(permitSelectorRestart({ true }, { throw IllegalStateException("database closed") }) { rejected = it })
        assertEquals(SelectorTargetCheck.UNREADABLE, rejected)
        try {
            permitSelectorRestart({ true }, { checkSelectorTarget<Long>({ throw CancellationException() }) {} }) {
                fail("canceled request has no side effects")
            }
            fail("cancellation should propagate")
        } catch (_: CancellationException) {}
    }

    @Test fun cancelledStartCannotOverrideQueuedRestart() {
        assertTrue(ownsStartOutcome(4, 4, true))
        assertFalse(ownsStartOutcome(4, 5, true))
        assertFalse(ownsStartOutcome(4, 4, false))
    }
}
