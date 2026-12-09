package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.bg.proto.SelectorTrafficTracker
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.fmt.TAG_PROXY
import io.nekohasekai.sagernet.fmt.computeGroupMetaDigest
import io.nekohasekai.sagernet.fmt.computeProfileConfigDigest
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.ui.SelectedProfileTracker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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

    @Test
    fun staleUnselectedMemberOrGroupMetaDigestMismatchTriggersFullReloadInsteadOfFastSwitch() {
        fun node(id: Long, host: String, port: Int, customJson: String = "") =
            ProxyEntity(id = id, groupId = 1L, type = ProxyEntity.TYPE_SOCKS).apply {
                putBean(SOCKSBean().apply {
                    name = "Node-$id"
                    serverAddress = host
                    serverPort = port
                    customOutboundJson = customJson
                    initializeDefaultValues()
                })
            }

        val nodeA = node(10L, "a.example.test", 1080)
        val nodeBBuilt = node(20L, "b-old.example.test", 1080)
        val groupBuilt = ProxyGroup(id = 1L, isSelector = true, frontProxy = -1L, landingProxy = -1L).apply {
            saveManualNodeDns("https://doh1.example/dns-query")
        }

        val builtDigests = mapOf(
            10L to computeProfileConfigDigest(nodeA),
            20L to computeProfileConfigDigest(nodeBBuilt),
        )
        val builtGroupDigest = computeGroupMetaDigest(groupBuilt)

        // 1. Unchanged unselected member B takes FAST_SWITCH
        val nodeBUnchanged = node(20L, "b-old.example.test", 1080)
        assertEquals(
            SelectorReloadAction.FAST_SWITCH,
            ReloadDecision.resolveSelectorAction(
                reason = ReloadReason.SelectorOnly(20L),
                activeProfileId = 10L,
                isConnectingOrConnected = true,
                isConnectedAndInitialized = true,
                runningSelectorGroupId = 1L,
                targetGroupId = 1L,
                targetTag = "Node-20",
                builtProfileDigest = builtDigests[20L],
                currentProfileDigest = computeProfileConfigDigest(nodeBUnchanged),
                builtGroupMetaDigest = builtGroupDigest,
                currentGroupMetaDigest = computeGroupMetaDigest(groupBuilt),
            ),
        )

        // 2. Unselected member B modified by subscription refresh (new host/port/customJson) -> FULL_RELOAD!
        val nodeBModifiedHost = node(20L, "b-new.example.test", 1080)
        assertEquals(
            SelectorReloadAction.FULL_RELOAD,
            ReloadDecision.resolveSelectorAction(
                reason = ReloadReason.SelectorOnly(20L),
                activeProfileId = 10L,
                isConnectingOrConnected = true,
                isConnectedAndInitialized = true,
                runningSelectorGroupId = 1L,
                targetGroupId = 1L,
                targetTag = "Node-20",
                builtProfileDigest = builtDigests[20L],
                currentProfileDigest = computeProfileConfigDigest(nodeBModifiedHost),
                builtGroupMetaDigest = builtGroupDigest,
                currentGroupMetaDigest = computeGroupMetaDigest(groupBuilt),
            ),
        )

        val nodeBModifiedCustomJson = node(20L, "b-old.example.test", 1080, customJson = """{"tcp_fast_open":true}""")
        assertEquals(
            SelectorReloadAction.FULL_RELOAD,
            ReloadDecision.resolveSelectorAction(
                reason = ReloadReason.SelectorOnly(20L),
                activeProfileId = 10L,
                isConnectingOrConnected = true,
                isConnectedAndInitialized = true,
                runningSelectorGroupId = 1L,
                targetGroupId = 1L,
                targetTag = "Node-20",
                builtProfileDigest = builtDigests[20L],
                currentProfileDigest = computeProfileConfigDigest(nodeBModifiedCustomJson),
                builtGroupMetaDigest = builtGroupDigest,
                currentGroupMetaDigest = computeGroupMetaDigest(groupBuilt),
            ),
        )

        // 3. Group frontProxy / Private DNS changed in Room -> FULL_RELOAD!
        val groupModifiedDns = ProxyGroup(id = 1L, isSelector = true, frontProxy = -1L, landingProxy = -1L).apply {
            saveManualNodeDns("https://doh2.example/dns-query")
        }
        assertEquals(
            SelectorReloadAction.FULL_RELOAD,
            ReloadDecision.resolveSelectorAction(
                reason = ReloadReason.SelectorOnly(20L),
                activeProfileId = 10L,
                isConnectingOrConnected = true,
                isConnectedAndInitialized = true,
                runningSelectorGroupId = 1L,
                targetGroupId = 1L,
                targetTag = "Node-20",
                builtProfileDigest = builtDigests[20L],
                currentProfileDigest = computeProfileConfigDigest(nodeBUnchanged),
                builtGroupMetaDigest = builtGroupDigest,
                currentGroupMetaDigest = computeGroupMetaDigest(groupModifiedDns),
            ),
        )
    }

    @Test
    fun rapidConcurrentUiSwitchesAndInterleavedDashboardCallbacksConvergeToLiveCoreSelection() = runTest {
        fun makeNode(id: Long, tag: String) =
            ProxyEntity(id = id, groupId = 1L, type = ProxyEntity.TYPE_SOCKS).apply {
                putBean(SOCKSBean().apply {
                    name = tag
                    serverAddress = "10.0.0.$id"
                    serverPort = 1080
                    initializeDefaultValues()
                })
            }

        val nodeA = makeNode(1L, "Node-A")
        val nodeB = makeNode(2L, "Node-B")
        val nodeC = makeNode(3L, "Node-C")
        val group = ProxyGroup(id = 1L, isSelector = true)
        val db = mapOf(1L to nodeA, 2L to nodeB, 3L to nodeC)
        val profileTagMap = mapOf(1L to "Node-A", 2L to "Node-B", 3L to "Node-C")
        val tagToProfileId = mapOf("Node-A" to 1L, "Node-B" to 2L, "Node-C" to 3L)
        val profileDigests = db.mapValues { (_, ent) -> computeProfileConfigDigest(ent) }
        val groupMetaDigest = computeGroupMetaDigest(group)

        val liveCoreSelectedTag = AtomicReference("Node-A")
        var activeProfileId = 1L
        var selectedProxy = 1L
        var currentProfile = 1L
        var notificationTitle = "Node-A"
        val selectorBroadcasts = ArrayList<Long>()

        val nowMs = AtomicLong(1_000L)
        val coreStats = ConcurrentHashMap<String, AtomicLong>()
        fun addTraffic(tag: String, dir: String, bytes: Long) {
            coreStats.computeIfAbsent("$tag:$dir") { AtomicLong(0L) }.addAndGet(bytes)
        }
        val trafficMap = mapOf(
            "Node-A" to listOf(nodeA),
            "Node-B" to listOf(nodeB),
            "Node-C" to listOf(nodeC),
        )
        val trafficTracker = SelectorTrafficTracker(clockMs = nowMs::get).apply {
            ensureInitialized(
                trafficMap = trafficMap,
                selectorGroupId = 1L,
                activeProfileId = 1L,
                queryStats = { tag, dir -> coreStats.remove("$tag:$dir")?.get() ?: 0L },
            )
        }

        val coordinator = SelectorSwitchCoordinator()

        fun readRuntimeSnapshot() = SelectorRuntimeSnapshot(
            isConnectingOrConnected = true,
            isConnectedAndInitialized = true,
            activeProfileId = activeProfileId,
            runningSelectorGroupId = 1L,
            profileTagMap = profileTagMap,
            tagToProfileId = tagToProfileId,
            profileConfigDigests = profileDigests,
            selectorGroupMetaDigest = groupMetaDigest,
        )

        fun applyCommitted(liveId: Long, title: String) {
            trafficTracker.selectMain(liveId, trafficMap, collectPersistence = true)
            activeProfileId = liveId
            selectedProxy = liveId
            currentProfile = liveId
            notificationTitle = title
            selectorBroadcasts.add(liveId)
        }

        val delayedDashboardCallbackForB = CompletableDeferred<Unit>()

        // 1. Traffic flows while on A, then rapid UI clicks A -> B -> C fire concurrently
        addTraffic(TAG_PROXY, "uplink", 400L)
        nowMs.addAndGet(100L)

        val switchToB = async {
            coordinator.requestUiSwitch(
                targetProfileId = 2L,
                readSnapshot = ::readRuntimeSnapshot,
                loadTargetAndGroup = { id, _ -> db[id] to group },
                loadProfile = { id -> db[id] },
                selectCoreOutbound = { tag ->
                    liveCoreSelectedTag.set(tag)
                    true
                },
                querySelectedCoreTag = liveCoreSelectedTag::get,
                generateTitle = { it.displayName() },
                commitSelection = { liveId, title -> applyCommitted(liveId, title) },
            )
        }

        // Delayed core callback from B arrives AFTER C has already been selected!
        val staleCallbackJob = launch {
            delayedDashboardCallbackForB.await()
            coordinator.reconcileCoreCallback(
                callbackTag = "Node-B",
                readSnapshot = ::readRuntimeSnapshot,
                querySelectedCoreTag = liveCoreSelectedTag::get,
                loadProfile = { id -> db[id] },
                generateTitle = { it.displayName() },
                needsSync = { liveId, expectedTitle ->
                    activeProfileId != liveId ||
                        selectedProxy != liveId ||
                        currentProfile != liveId ||
                        notificationTitle != expectedTitle ||
                        trafficTracker.selectorNowId != liveId
                },
                commitSelection = { liveId, title -> applyCommitted(liveId, title) },
            )
        }

        assertTrue(switchToB.await() is SelectorSwitchOutcome.FastSwitched)
        addTraffic(TAG_PROXY, "uplink", 700L)
        nowMs.addAndGet(100L)

        val switchToC = coordinator.requestUiSwitch(
            targetProfileId = 3L,
            readSnapshot = ::readRuntimeSnapshot,
            loadTargetAndGroup = { id, _ -> db[id] to group },
            loadProfile = { id -> db[id] },
            selectCoreOutbound = { tag ->
                liveCoreSelectedTag.set(tag)
                true
            },
            querySelectedCoreTag = liveCoreSelectedTag::get,
            generateTitle = { it.displayName() },
            commitSelection = { liveId, title -> applyCommitted(liveId, title) },
        )
        assertTrue(switchToC is SelectorSwitchOutcome.FastSwitched)

        // Release the delayed callback carrying stale callbackTag="Node-B":
        // because core is now on "Node-C", it MUST NOT roll state/title/traffic backward to B!
        delayedDashboardCallbackForB.complete(Unit)
        staleCallbackJob.join()

        assertEquals("Node-C", liveCoreSelectedTag.get())
        assertEquals(3L, activeProfileId)
        assertEquals(3L, selectedProxy)
        assertEquals(3L, currentProfile)
        assertEquals("Node-C", notificationTitle)
        assertEquals(3L, trafficTracker.selectorNowId)

        // Now simulate Clash Dashboard PUT /proxies/proxy switching core directly C -> A
        addTraffic(TAG_PROXY, "uplink", 900L)
        nowMs.addAndGet(100L)
        liveCoreSelectedTag.set("Node-A")
        val reconciledDashboardId = coordinator.reconcileCoreCallback(
            callbackTag = "Node-A",
            readSnapshot = ::readRuntimeSnapshot,
            querySelectedCoreTag = liveCoreSelectedTag::get,
            loadProfile = { id -> db[id] },
            generateTitle = { it.displayName() },
            needsSync = { liveId, expectedTitle ->
                activeProfileId != liveId ||
                    selectedProxy != liveId ||
                    currentProfile != liveId ||
                    notificationTitle != expectedTitle ||
                    trafficTracker.selectorNowId != liveId
            },
            commitSelection = { liveId, title -> applyCommitted(liveId, title) },
        )

        assertEquals(1L, reconciledDashboardId)
        assertEquals("Node-A", liveCoreSelectedTag.get())
        assertEquals(1L, activeProfileId)
        assertEquals(1L, selectedProxy)
        assertEquals(1L, currentProfile)
        assertEquals("Node-A", notificationTitle)
        assertEquals(1L, trafficTracker.selectorNowId)
        assertEquals(listOf(2L, 3L, 1L), selectorBroadcasts)

        // Verify per-node settled traffic across A -> B -> C -> A!
        val finalSnapshots = trafficTracker.settleAllSnapshots()
        assertEquals(400L to 0L, finalSnapshots[1L])
        assertEquals(700L to 0L, finalSnapshots[2L])
        assertEquals(900L to 0L, finalSnapshots[3L])
    }

    @Test
    fun a12TrafficSettlementCreditsPreSwitchAndShortSubSecondStopBytesToExactActiveProfiles() {
        fun makeNode(id: Long, tag: String, initialTx: Long = 0L, initialRx: Long = 0L) =
            ProxyEntity(id = id, groupId = 1L, type = ProxyEntity.TYPE_SOCKS, tx = initialTx, rx = initialRx).apply {
                putBean(SOCKSBean().apply {
                    name = tag
                    serverAddress = "10.0.0.$id"
                    serverPort = 1080
                    initializeDefaultValues()
                })
            }

        val nodeA = makeNode(10L, "Node-A", initialTx = 100L, initialRx = 200L)
        val nodeB = makeNode(20L, "Node-B")
        val nodeC = makeNode(30L, "Node-C")
        val trafficMap = mapOf(
            "Node-A" to listOf(nodeA),
            "Node-B" to listOf(nodeB),
            "Node-C" to listOf(nodeC),
        )

        val nowMs = AtomicLong(5_000L)
        val coreStats = ConcurrentHashMap<String, AtomicLong>()
        fun emitBytes(tag: String, tx: Long, rx: Long) {
            coreStats.computeIfAbsent("$tag:uplink") { AtomicLong(0L) }.addAndGet(tx)
            coreStats.computeIfAbsent("$tag:downlink") { AtomicLong(0L) }.addAndGet(rx)
        }

        val persistedHistory = ArrayList<Triple<Long, Long, Long>>()
        val tracker = SelectorTrafficTracker(clockMs = nowMs::get).apply {
            ensureInitialized(
                trafficMap = trafficMap,
                selectorGroupId = 1L,
                activeProfileId = 10L,
                queryStats = { tag, dir -> coreStats.remove("$tag:$dir")?.get() ?: 0L },
            )
        }

        // Phase 1 (on A): 1,000 tx / 2,000 rx on outer `proxy` + 300 tx / 400 rx L3 flow on `Node-A`
        emitBytes(TAG_PROXY, tx = 1_000L, rx = 2_000L)
        emitBytes("Node-A", tx = 300L, rx = 400L)
        nowMs.addAndGet(250L) // < 1s!

        // Switch A -> B: MUST settle A's delta (1300 tx, 2400 rx) + base (100 tx, 200 rx) = (1400, 2600)
        val settledFromA = tracker.selectMain(20L, trafficMap, collectPersistence = true)
        assertEquals(1, settledFromA.size)
        assertEquals(10L, settledFromA[0].profileId)
        assertEquals(1_400L, settledFromA[0].tx)
        assertEquals(2_600L, settledFromA[0].rx)
        settledFromA.forEach { persistedHistory.add(Triple(it.profileId, it.tx, it.rx)) }

        // Phase 2 (on B, sub-millisecond switch intervalMs == 0!): 500 tx / 800 rx on `proxy`
        emitBytes(TAG_PROXY, tx = 500L, rx = 800L)
        // Notice nowMs does NOT advance (0ms elapsed): bytes MUST STILL be drained and credited to B!
        val settledFromB = tracker.selectMain(30L, trafficMap, collectPersistence = true)
        assertEquals(1, settledFromB.size)
        assertEquals(20L, settledFromB[0].profileId)
        assertEquals(500L, settledFromB[0].tx)
        assertEquals(800L, settledFromB[0].rx)
        settledFromB.forEach { persistedHistory.add(Triple(it.profileId, it.tx, it.rx)) }

        // Phase 3 (on C, < 1s short trailing session before stop()): 250 tx / 600 rx on `proxy` + 50 tx on `Node-C`
        emitBytes(TAG_PROXY, tx = 250L, rx = 600L)
        emitBytes("Node-C", tx = 50L, rx = 0L)
        nowMs.addAndGet(120L) // < 1s before stop()

        val finalStopSnapshots = tracker.settleAllSnapshots()
        assertEquals(1_400L to 2_600L, finalStopSnapshots[10L])
        assertEquals(500L to 800L, finalStopSnapshots[20L])
        assertEquals(300L to 600L, finalStopSnapshots[30L])
        assertEquals(
            listOf(
                Triple(10L, 1_400L, 2_600L),
                Triple(20L, 500L, 800L),
            ),
            persistedHistory,
        )
    }
}

