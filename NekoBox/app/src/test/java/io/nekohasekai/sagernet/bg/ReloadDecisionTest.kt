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
                loadGroup = { id -> if (id == 1L) group else null },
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
        val reconciledDashboardOutcome = coordinator.reconcileCoreCallback(
            callbackTag = "Node-A",
            readSnapshot = ::readRuntimeSnapshot,
            querySelectedCoreTag = liveCoreSelectedTag::get,
            loadProfile = { id -> db[id] },
            loadGroup = { id -> if (id == 1L) group else null },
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

        assertEquals(SelectorCallbackOutcome.Reconciled(1L), reconciledDashboardOutcome)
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

    @Test
    fun reconcileCoreCallbackReturnsRequiresFullReloadOnDeletedProfileDisabledSelectorOrStaleDigest() = runTest {
        fun makeNode(id: Long, tag: String, host: String, port: Int = 1080) =
            ProxyEntity(id = id, groupId = 1L, type = ProxyEntity.TYPE_SOCKS).apply {
                putBean(SOCKSBean().apply {
                    name = tag
                    serverAddress = host
                    serverPort = port
                    initializeDefaultValues()
                })
            }

        val nodeA = makeNode(10L, "Node-A", "a.example.test")
        val nodeBBuilt = makeNode(20L, "Node-B", "b-old.example.test")
        val builtGroup = ProxyGroup(id = 1L, isSelector = true)
        val builtProfileTagMap = mapOf(10L to "Node-A", 20L to "Node-B")
        val builtTagToId = mapOf("Node-A" to 10L, "Node-B" to 20L)
        val builtDigests = mapOf(
            10L to computeProfileConfigDigest(nodeA),
            20L to computeProfileConfigDigest(nodeBBuilt),
        )
        val builtGroupDigest = computeGroupMetaDigest(builtGroup)

        val liveDb = LinkedHashMap<Long, ProxyEntity>().apply {
            put(10L, nodeA)
            put(20L, nodeBBuilt)
        }
        var liveGroup: ProxyGroup? = builtGroup
        val liveCoreTag = AtomicReference("Node-B")
        var committedId = 10L

        val coordinator = SelectorSwitchCoordinator()

        fun snapshot() = SelectorRuntimeSnapshot(
            isConnectingOrConnected = true,
            isConnectedAndInitialized = true,
            activeProfileId = committedId,
            runningSelectorGroupId = 1L,
            profileTagMap = builtProfileTagMap,
            tagToProfileId = builtTagToId,
            profileConfigDigests = builtDigests,
            selectorGroupMetaDigest = builtGroupDigest,
        )

        suspend fun runReconcile(tag: String): SelectorCallbackOutcome =
            coordinator.reconcileCoreCallback(
                callbackTag = tag,
                readSnapshot = ::snapshot,
                querySelectedCoreTag = liveCoreTag::get,
                loadProfile = { id -> liveDb[id] },
                loadGroup = { gid -> if (gid == 1L) liveGroup else null },
                generateTitle = { it.displayName() },
                needsSync = { liveId, _ -> committedId != liveId },
                commitSelection = { liveId, _ -> committedId = liveId },
            )

        // 1. Deleted target profile B in Room -> RequiresFullReload(null) without mutating committedId!
        liveDb.remove(20L)
        liveCoreTag.set("Node-B")
        assertEquals(SelectorCallbackOutcome.RequiresFullReload(null), runReconcile("Node-B"))
        assertEquals(10L, committedId)

        // 2. Non-active profile B modified in DB (host changed) -> RequiresFullReload(20L) preserves target!
        liveDb[20L] = makeNode(20L, "Node-B", "b-new.example.test")
        assertEquals(SelectorCallbackOutcome.RequiresFullReload(20L), runReconcile("Node-B"))
        assertEquals(10L, committedId)

        // 3. Restore B's built host, but group.isSelector toggled to false in DB -> RequiresFullReload(20L)!
        liveDb[20L] = nodeBBuilt
        liveGroup = builtGroup.copy(isSelector = false)
        assertEquals(SelectorCallbackOutcome.RequiresFullReload(20L), runReconcile("Node-B"))
        assertEquals(10L, committedId)

        // 4. Unknown tag selected in core -> RequiresFullReload(null)!
        liveGroup = builtGroup
        liveCoreTag.set("Unknown-Tag")
        assertEquals(SelectorCallbackOutcome.RequiresFullReload(null), runReconcile("Unknown-Tag"))
        assertEquals(10L, committedId)

        // 5. Clean valid profile B + valid selector group -> Reconciled(20L)
        liveCoreTag.set("Node-B")
        assertEquals(SelectorCallbackOutcome.Reconciled(20L), runReconcile("Node-B"))
        assertEquals(20L, committedId)
    }

    @Test
    fun crossEntryDashboardToBTakesEffectThenImmediateUiSwitchBackToADoesNotSkip() = runTest {
        fun makeNode(id: Long, tag: String) =
            ProxyEntity(id = id, groupId = 1L, type = ProxyEntity.TYPE_SOCKS).apply {
                putBean(SOCKSBean().apply {
                    name = tag
                    serverAddress = "10.0.0.$id"
                    serverPort = 1080
                    initializeDefaultValues()
                })
            }

        val nodeA = makeNode(10L, "Node-A")
        val nodeB = makeNode(20L, "Node-B")
        val group = ProxyGroup(id = 1L, isSelector = true)
        val db = mapOf(10L to nodeA, 20L to nodeB)
        val profileTagMap = mapOf(10L to "Node-A", 20L to "Node-B")
        val tagToId = mapOf("Node-A" to 10L, "Node-B" to 20L)
        val digests = db.mapValues { (_, ent) -> computeProfileConfigDigest(ent) }
        val groupDigest = computeGroupMetaDigest(group)

        // Initial state: both Go core and Android activeProfileId are on A (10L).
        // Now Clash Dashboard switches Go core to "Node-B", BEFORE B's async callback updates activeProfileId!
        val liveCoreTag = AtomicReference("Node-B")
        var activeProfileId = 10L // still A!
        val coreSelectCalls = ArrayList<String>()

        val coordinator = SelectorSwitchCoordinator()
        val outcome = coordinator.requestUiSwitch(
            targetProfileId = 10L, // User immediately taps A in SwitchActivity / UI!
            readSnapshot = {
                SelectorRuntimeSnapshot(
                    isConnectingOrConnected = true,
                    isConnectedAndInitialized = true,
                    activeProfileId = activeProfileId,
                    runningSelectorGroupId = 1L,
                    profileTagMap = profileTagMap,
                    tagToProfileId = tagToId,
                    profileConfigDigests = digests,
                    selectorGroupMetaDigest = groupDigest,
                )
            },
            loadTargetAndGroup = { id, _ -> db[id] to group },
            loadProfile = { id -> db[id] },
            selectCoreOutbound = { tag ->
                coreSelectCalls.add(tag)
                liveCoreTag.set(tag)
                true
            },
            querySelectedCoreTag = liveCoreTag::get,
            generateTitle = { it.displayName() },
            commitSelection = { liveId, _ -> activeProfileId = liveId },
        )

        // MUST NOT return SkippedAlreadyActive; MUST execute selectCoreOutbound("Node-A")!
        assertTrue("Expected FastSwitched back to Node-A, got $outcome", outcome is SelectorSwitchOutcome.FastSwitched)
        assertEquals(listOf("Node-A"), coreSelectCalls)
        assertEquals("Node-A", liveCoreTag.get())
        assertEquals(10L, activeProfileId)

        // Once core tag IS "Node-A" and activeProfileId == 10L, a subsequent request for 10L skips cleanly
        val secondOutcome = coordinator.requestUiSwitch(
            targetProfileId = 10L,
            readSnapshot = {
                SelectorRuntimeSnapshot(
                    isConnectingOrConnected = true,
                    isConnectedAndInitialized = true,
                    activeProfileId = activeProfileId,
                    runningSelectorGroupId = 1L,
                    profileTagMap = profileTagMap,
                    tagToProfileId = tagToId,
                    profileConfigDigests = digests,
                    selectorGroupMetaDigest = groupDigest,
                )
            },
            loadTargetAndGroup = { id, _ -> db[id] to group },
            loadProfile = { id -> db[id] },
            selectCoreOutbound = { tag ->
                coreSelectCalls.add(tag)
                liveCoreTag.set(tag)
                true
            },
            querySelectedCoreTag = liveCoreTag::get,
            generateTitle = { it.displayName() },
            commitSelection = { liveId, _ -> activeProfileId = liveId },
        )
        assertEquals(SelectorSwitchOutcome.SkippedAlreadyActive, secondOutcome)
        assertEquals(listOf("Node-A"), coreSelectCalls)
    }

    @Test
    fun clearGroupTrafficDrainsUnreadCoreStatsWithoutResurrectionAndInvalidatesStaleSettlements() {
        fun makeNode(id: Long, groupId: Long, tag: String, initialTx: Long = 0L, initialRx: Long = 0L) =
            ProxyEntity(id = id, groupId = groupId, type = ProxyEntity.TYPE_SOCKS, tx = initialTx, rx = initialRx).apply {
                putBean(SOCKSBean().apply {
                    name = tag
                    serverAddress = "10.0.0.$id"
                    serverPort = 1080
                    initializeDefaultValues()
                })
            }

        val nodeA = makeNode(10L, groupId = 1L, tag = "Node-A", initialTx = 500L, initialRx = 900L)
        val nodeB = makeNode(20L, groupId = 1L, tag = "Node-B")
        val extraGroupNode = makeNode(99L, groupId = 2L, tag = "c-99-99", initialTx = 100L, initialRx = 100L)
        val trafficMap = mapOf(
            "Node-A" to listOf(nodeA),
            "Node-B" to listOf(nodeB),
            "c-99-99" to listOf(extraGroupNode),
        )

        val nowMs = AtomicLong(10_000L)
        val coreStats = ConcurrentHashMap<String, AtomicLong>()
        fun emitBytes(tag: String, tx: Long, rx: Long) {
            coreStats.computeIfAbsent("$tag:uplink") { AtomicLong(0L) }.addAndGet(tx)
            coreStats.computeIfAbsent("$tag:downlink") { AtomicLong(0L) }.addAndGet(rx)
        }

        val tracker = SelectorTrafficTracker(clockMs = nowMs::get).apply {
            ensureInitialized(
                trafficMap = trafficMap,
                selectorGroupId = 1L,
                activeProfileId = 10L,
                queryStats = { tag, dir -> coreStats.remove("$tag:$dir")?.get() ?: 0L },
            )
        }
        // Suppose extraGroupNode (group 2) is also active via a route rule
        tracker.idMap[99L]?.ignore = false

        // 1. Switch A -> B captures a pre-clear SettledProfileTraffic record for group 1 at clearGeneration = 0
        emitBytes(TAG_PROXY, tx = 200L, rx = 300L)
        nowMs.addAndGet(200L)
        val preClearSettled = tracker.selectMain(20L, trafficMap, collectPersistence = true)
        assertEquals(1, preClearSettled.size)
        assertEquals(1L, preClearSettled[0].groupId)
        assertEquals(0L, preClearSettled[0].clearGeneration)
        assertFalse(tracker.isStaleSettlement(preClearSettled[0].groupId, preClearSettled[0].clearGeneration))

        // 2. While on B (in group 1), core accumulates 73 unread uplink bytes and 41 unread downlink bytes
        //    BEFORE the next 1s looper tick; group 2 also accumulates 50 bytes.
        emitBytes(TAG_PROXY, tx = 73L, rx = 41L)
        emitBytes("Node-B", tx = 19L, rx = 0L)
        emitBytes("c-99-99", tx = 50L, rx = 25L)
        nowMs.addAndGet(300L)

        // 3. User taps "Clear traffic statistics" on group 1:
        //    MUST drain core's unread 73+19 tx / 41 rx bytes FIRST, zero group 1 counters, and advance generation!
        tracker.clearGroupTraffic(groupId = 1L, trafficMap = trafficMap)
        assertEquals(1L, tracker.clearGenerationForGroup(1L))
        assertEquals(0L, tracker.clearGenerationForGroup(2L))
        assertTrue(
            "Pre-clear settled record for group 1 MUST be marked stale",
            tracker.isStaleSettlement(preClearSettled[0].groupId, preClearSettled[0].clearGeneration),
        )

        // 4. Zero new network traffic occurs after clearGroupTraffic -> next sampleTick & settleAllSnapshots
        //    MUST stay 0 for group 1 (no 73-byte resurrection!), while group 2 keeps its 150 tx / 125 rx!
        nowMs.addAndGet(1_000L)
        val tickAfterClear = tracker.sampleTick(includeProfileSnapshots = true)
        val snapById = tickAfterClear.perProfileSnapshots.associateBy { it.id }
        assertEquals(0L, snapById[10L]?.tx)
        assertEquals(0L, snapById[10L]?.rx)
        assertEquals(0L, snapById[20L]?.tx)
        assertEquals(0L, snapById[20L]?.rx)
        assertEquals(150L, snapById[99L]?.tx)
        assertEquals(125L, snapById[99L]?.rx)

        val finalSettled = tracker.settleAllSnapshots()
        assertEquals(0L to 0L, finalSettled[10L])
        assertEquals(0L to 0L, finalSettled[20L])
        assertEquals(150L to 125L, finalSettled[99L])
    }
}

