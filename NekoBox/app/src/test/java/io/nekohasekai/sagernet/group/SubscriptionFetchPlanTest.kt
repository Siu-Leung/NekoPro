package io.nekohasekai.sagernet.group

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Only in-memory readiness and confirmation events. No listener, socket, or network access. */
class SubscriptionFetchPlanTest {
    private val https = "https://example.invalid/sub"

    @Test fun manualAndBackgroundUpdatesCannotDowngradeAfterReadyApproval() = runBlocking {
        for (manual in listOf(true, false)) for (only in listOf(true, false)) {
            var ready = true
            val plan = SubscriptionFetchPlan.forUpdate(https, only, manual, { ready }, { error("unexpected prompt") })!!
            ready = false
            val result = runCatching { plan.forceProxyForDownload { ready } }
            assertTrue(result.exceptionOrNull() is IllegalStateException)
        }
    }

    @Test fun editorCannotDowngradeAcrossConfirmationOrLoading() = runBlocking {
        var ready = true
        val plan = SubscriptionFetchPlan.forEditor(https, true) { ready }
        assertTrue(plan.startedWithProxy)
        ready = false
        assertTrue(runCatching { plan.forceProxyForDownload { ready } }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun backgroundConnectedOnlyAndDeclinedManualRequestsDoNotDownload() = runBlocking {
        assertNull(SubscriptionFetchPlan.forUpdate(https, true, false, { false }, { error("unexpected prompt") }))
        var prompts = 0
        for ((link, only) in listOf(https to true, "http://example.invalid/sub" to false)) {
            assertNull(SubscriptionFetchPlan.forUpdate(link, only, true, { false }, { prompts++; false }))
        }
        assertEquals(2, prompts)
    }

    @Test fun confirmedOfflineOrNormalOfflineHttpsRemainAllowedAndCanUpgradeToProxy() = runBlocking {
        for ((only, expectedPrompts) in listOf(true to 1, false to 0)) {
            var prompts = 0
            val plan = SubscriptionFetchPlan.forUpdate(https, only, true, { false }, { prompts++; true })!!
            assertEquals(expectedPrompts, prompts)
            assertFalse(plan.forceProxyForDownload { false })
            assertTrue(plan.forceProxyForDownload { true })
        }
    }

    @Test fun unknownReadinessAndCancellationDoNotBecomePermissionForDirect() = runBlocking {
        val plan = SubscriptionFetchPlan.forEditor(https, false) { true }
        val unknown = IllegalStateException("unknown service state")
        assertSame(unknown, runCatching { SubscriptionFetchPlan.forEditor(https, false) { throw unknown } }.exceptionOrNull())
        val cancel = CancellationException()
        assertSame(cancel, runCatching { plan.forceProxyForDownload { throw cancel } }.exceptionOrNull())
    }

    @Test fun policyIsSourceSpecificAndLocalEditorDoesNotWaitForAService() = runBlocking {
        val local = "content://test/document/1"
        val plan = SubscriptionFetchPlan.forEditor(local, true) { error("unexpected Binder lookup") }
        assertTrue(plan.matches(local, true))
        assertFalse(plan.matches(https, true))
        assertFalse(plan.matches(local, false))
        assertFalse(plan.forceProxyForDownload { error("unexpected Binder lookup") })
    }
}
