package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.ui.SelectedProfileTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReloadDecisionTest {
    @Test
    fun onlyExplicitSelectorReloadCanSkipFullRebuild() {
        assertFalse(ReloadDecision.requiresFullRebuild(ReloadReason.SelectorOnly(7)))
        assertTrue(ReloadDecision.requiresFullRebuild(ReloadReason.RouteModeChanged))
        assertTrue(ReloadDecision.requiresFullRebuild(ReloadReason.CoreConfigChanged))
        assertTrue(ReloadDecision.requiresFullRebuild(ReloadReason.DnsChanged))
        assertTrue(ReloadDecision.requiresFullRebuild(ReloadReason.TunChanged))
        assertTrue(ReloadDecision.requiresFullRebuild(ReloadReason.ClashApiChanged))
    }

    @Test
    fun selectorSkipRequiresMatchingFingerprint() {
        assertTrue(ReloadDecision.shouldSelectOnly(ReloadReason.SelectorOnly(7), "same", "same"))
        assertFalse(ReloadDecision.shouldSelectOnly(ReloadReason.SelectorOnly(7), "old", "new"))
        assertFalse(ReloadDecision.shouldSelectOnly(ReloadReason.RouteModeChanged, "same", "same"))
    }

    @Test
    fun selectorSwitchBackAToBToAUsesMutableActiveProfileId() {
        // Initial service launch on A (id = 10L) in selector group 1L
        var activeProfileId = 10L
        val tagMap = mapOf(10L to "Node-A", 20L to "Node-B")

        // Redundant A -> A is skipped
        assertEquals(
            SelectorReloadAction.SKIP_ALREADY_ACTIVE,
            ReloadDecision.resolveSelectorAction(
                reason = ReloadReason.SelectorOnly(10L),
                activeProfileId = activeProfileId,
                isConnectingOrConnected = true,
                isConnectedAndInitialized = true,
                runningSelectorGroupId = 1L,
                targetGroupId = 1L,
                targetTag = tagMap[10L],
            ),
        )

        // A -> B fast-switches and updates activeProfileId to 20L
        assertEquals(
            SelectorReloadAction.FAST_SWITCH,
            ReloadDecision.resolveSelectorAction(
                reason = ReloadReason.SelectorOnly(20L),
                activeProfileId = activeProfileId,
                isConnectingOrConnected = true,
                isConnectedAndInitialized = true,
                runningSelectorGroupId = 1L,
                targetGroupId = 1L,
                targetTag = tagMap[20L],
            ),
        )
        activeProfileId = 20L

        // B -> A (back to initial profile 10L!) MUST fast-switch instead of skipping
        assertEquals(
            SelectorReloadAction.FAST_SWITCH,
            ReloadDecision.resolveSelectorAction(
                reason = ReloadReason.SelectorOnly(10L),
                activeProfileId = activeProfileId,
                isConnectingOrConnected = true,
                isConnectedAndInitialized = true,
                runningSelectorGroupId = 1L,
                targetGroupId = 1L,
                targetTag = tagMap[10L],
            ),
        )
    }

    @Test
    fun selectorFallsBackToFullReloadOnMissingTagDifferentGroupConnectingOrFailedCoreSwitch() {
        // Missing tag (null or blank) falls back to full reload
        assertEquals(
            SelectorReloadAction.FULL_RELOAD,
            ReloadDecision.resolveSelectorAction(
                reason = ReloadReason.SelectorOnly(30L),
                activeProfileId = 10L,
                isConnectingOrConnected = true,
                isConnectedAndInitialized = true,
                runningSelectorGroupId = 1L,
                targetGroupId = 1L,
                targetTag = null,
            ),
        )
        assertEquals(
            SelectorReloadAction.FULL_RELOAD,
            ReloadDecision.resolveSelectorAction(
                reason = ReloadReason.SelectorOnly(30L),
                activeProfileId = 10L,
                isConnectingOrConnected = true,
                isConnectedAndInitialized = true,
                runningSelectorGroupId = 1L,
                targetGroupId = 1L,
                targetTag = "  ",
            ),
        )

        // Different group falls back to full reload
        assertEquals(
            SelectorReloadAction.FULL_RELOAD,
            ReloadDecision.resolveSelectorAction(
                reason = ReloadReason.SelectorOnly(20L),
                activeProfileId = 10L,
                isConnectingOrConnected = true,
                isConnectedAndInitialized = true,
                runningSelectorGroupId = 1L,
                targetGroupId = 2L,
                targetTag = "Node-B",
            ),
        )

        // Switching while Connecting (not yet initialized) falls back to full reload
        assertEquals(
            SelectorReloadAction.FULL_RELOAD,
            ReloadDecision.resolveSelectorAction(
                reason = ReloadReason.SelectorOnly(20L),
                activeProfileId = 10L,
                isConnectingOrConnected = true,
                isConnectedAndInitialized = false,
                runningSelectorGroupId = 1L,
                targetGroupId = 1L,
                targetTag = "Node-B",
            ),
        )

        // Core selectOutbound(tag) returning false forces fallback to full reload
        assertTrue(ReloadDecision.shouldFallbackToFullReload(false))
        assertFalse(ReloadDecision.shouldFallbackToFullReload(true))
    }

    @Test
    fun selectedProfileTrackerRefreshesBothPreviousAndNewCardsAcrossCrossProcessUpdates() {
        val tracker = SelectedProfileTracker(initialId = 101L)
        // `:bg` writes 202L to cross-process DataStore before cbSelectorUpdate(202L) runs in UI
        assertEquals(
            listOf(101L, 202L),
            tracker.onProfileSelected(newId = 202L, fallbackOldId = 202L),
        )
        assertEquals(202L, tracker.currentId)

        // Switch back 202L -> 101L refreshes both 202L and 101L
        assertEquals(
            listOf(202L, 101L),
            tracker.onProfileSelected(newId = 101L, fallbackOldId = 101L),
        )

        // Redundant update for same ID refreshes only that ID once
        assertEquals(
            listOf(101L),
            tracker.onProfileSelected(newId = 101L, fallbackOldId = 101L),
        )

        // Unseeded tracker uses fallbackOldId when positive and distinct
        val unseeded = SelectedProfileTracker()
        assertEquals(
            listOf(55L, 66L),
            unseeded.onProfileSelected(newId = 66L, fallbackOldId = 55L),
        )
    }

    @Test
    fun routeModeSwitchCanStopCoversConnectingAndConnectedStates() {
        assertTrue(BaseService.State.Connecting.canStop)
        assertFalse(BaseService.State.Connecting.connected)
        assertTrue(BaseService.State.Connected.canStop)
        assertFalse(BaseService.State.Idle.canStop)
        assertFalse(BaseService.State.Stopping.canStop)
        assertFalse(BaseService.State.Stopped.canStop)
    }

    @Test
    fun wifiDisconnectThenCellularTriggersConnectionResetWhileInitialAndSameInterfaceDoNot() {
        var lastConnectedInterfaceName: String? = null

        fun onNetworkCallback(newInterfaceName: String?): Boolean {
            if (newInterfaceName == null) {
                // Transient disconnect (network == null): upstreamInterfaceName clears,
                // but lastConnectedInterfaceName is intentionally retained.
                return false
            }
            val previous = lastConnectedInterfaceName
            if (newInterfaceName.isNotEmpty()) {
                lastConnectedInterfaceName = newInterfaceName
            }
            return shouldResetConnectionsForInterfaceTransition(previous, newInterfaceName)
        }

        // 1. Fresh service start on Wi-Fi: no reset
        assertFalse(onNetworkCallback("wlan0"))
        assertEquals("wlan0", lastConnectedInterfaceName)

        // 2. LinkProperties update on the same Wi-Fi interface: no reset
        assertFalse(onNetworkCallback("wlan0"))

        // 3. Wi-Fi disconnects (network == null), then Cellular connects (rmnet_data0): MUST reset!
        assertFalse(onNetworkCallback(null))
        assertEquals("wlan0", lastConnectedInterfaceName)
        assertTrue(onNetworkCallback("rmnet_data0"))
        assertEquals("rmnet_data0", lastConnectedInterfaceName)

        // 4. Service stop clears lastConnectedInterfaceName so next start does not spuriously reset
        lastConnectedInterfaceName = null
        assertFalse(onNetworkCallback("wlan0"))
    }
}

