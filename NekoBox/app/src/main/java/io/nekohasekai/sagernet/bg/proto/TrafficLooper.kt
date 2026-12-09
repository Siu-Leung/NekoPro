package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.TAG_BYPASS
import io.nekohasekai.sagernet.fmt.TAG_DIRECT
import io.nekohasekai.sagernet.fmt.TAG_PROXY
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SettledProfileTraffic(
    val profileId: Long,
    val tx: Long,
    val rx: Long,
    val groupId: Long = 0L,
    val clearGeneration: Long = 0L,
)

internal data class TrafficTickSample(
    val mainTxRate: Long,
    val mainRxRate: Long,
    val bypassTxRate: Long,
    val bypassRxRate: Long,
    val mainTx: Long,
    val mainRx: Long,
    val perProfileSnapshots: List<TrafficData>,
)

/**
 * Deterministic in-memory traffic settlement state machine shared by [TrafficLooper] and JVM tests.
 *
 * Guarantees `A12` accounting invariants:
 * 1. On `selectMain(newId)`, all bytes accumulated on `TAG_PROXY` (+ `oldData.secondaryTags`) up to
 *    the switch instant are drained via [TrafficUpdater.updateAll] and credited to `oldData`
 *    **before** `TAG_PROXY` is reassigned to `newData`.
 * 2. On `settleAllSnapshots()`, a final [TrafficUpdater.updateAll] drains `<1s` short sessions and
 *    partial trailing intervals before returning final `(tx, rx)` totals for Room persistence.
 */
internal class SelectorTrafficTracker(
    private val clockMs: () -> Long = ::monotonicRealtimeMs,
) {
    val idMap = LinkedHashMap<Long, TrafficUpdater.TrafficLooperData>()
    val tagMap = LinkedHashMap<String, TrafficUpdater.TrafficLooperData>()
    val itemBypass = TrafficUpdater.TrafficLooperData(
        tag = TAG_BYPASS,
        secondaryTags = listOf(TAG_DIRECT),
        lastUpdate = clockMs(),
    )

    var trafficUpdater: TrafficUpdater? = null
        private set

    var selectorNowId: Long = -114514L
    var selectorNowFakeTag: String = ""

    var clearGeneration: Long = 0L
        private set
    private val groupClearGenerations = HashMap<Long, Long>()

    fun clearGenerationForGroup(groupId: Long): Long =
        groupClearGenerations[groupId] ?: 0L

    fun isStaleSettlement(groupId: Long, capturedGroupGeneration: Long): Boolean =
        clearGenerationForGroup(groupId) != capturedGroupGeneration

    val isInitialized: Boolean
        get() = trafficUpdater != null

    fun ensureInitialized(
        trafficMap: Map<String, List<ProxyEntity>>,
        selectorGroupId: Long,
        activeProfileId: Long,
        queryStats: (tag: String, direction: String) -> Long,
    ) {
        if (trafficUpdater != null) return
        val startRealtime = clockMs()
        itemBypass.lastUpdate = startRealtime
        idMap.clear()
        tagMap.clear()
        idMap[-1L] = itemBypass

        val isSelector = selectorGroupId >= 0L
        trafficMap.forEach { (tag, ents) ->
            for (ent in ents) {
                val item = TrafficUpdater.TrafficLooperData(
                    tag = tag,
                    rx = ent.rx,
                    tx = ent.tx,
                    rxBase = ent.rx,
                    txBase = ent.tx,
                    lastUpdate = startRealtime,
                    ignore = isSelector,
                )
                idMap[ent.id] = item
                tagMap[tag] = item
                Logs.d("traffic count $tag to ${ent.id}")
            }
        }
        if (isSelector) {
            activateInitialSelection(activeProfileId)
        }
        trafficUpdater = TrafficUpdater(
            queryStats = queryStats,
            items = idMap.values.toList(),
            clockMs = clockMs,
        )
    }

    private fun activateInitialSelection(id: Long) {
        val initialData = idMap[id] ?: return
        selectorNowFakeTag = initialData.tag
        selectorNowId = id
        initialData.apply {
            tag = TAG_PROXY
            secondaryTags = if (selectorNowFakeTag.isNotEmpty() && selectorNowFakeTag != TAG_PROXY) {
                listOf(selectorNowFakeTag)
            } else {
                emptyList()
            }
            lastUpdate = clockMs()
            ignore = false
        }
    }

    fun selectMain(
        id: Long,
        trafficMap: Map<String, List<ProxyEntity>>?,
        collectPersistence: Boolean,
    ): List<SettledProfileTraffic> {
        if (selectorNowId == id) return emptyList()
        val newData = idMap[id] ?: return emptyList()
        val oldId = selectorNowId
        val oldFakeTag = selectorNowFakeTag
        val oldData = idMap[oldId]

        Logs.d("select traffic count $TAG_PROXY to $id, old id is $oldId")

        val settled = ArrayList<SettledProfileTraffic>(1)
        if (oldData != null) {
            // Drain TAG_PROXY + oldData.secondaryTags FIRST so pre-switch bytes go strictly to oldData.
            trafficUpdater?.updateAll()
            oldData.apply {
                tag = oldFakeTag
                secondaryTags = emptyList()
                ignore = true
                txRate = 0L
                rxRate = 0L
            }
            if (collectPersistence) {
                val matchedEntities = trafficMap?.get(oldFakeTag)
                    ?.filter { it.id == oldId }
                    .orEmpty()
                for (ent in matchedEntities) {
                    ent.tx = oldData.tx
                    ent.rx = oldData.rx
                }
                if (oldId >= 0L) {
                    val entGroupId = matchedEntities.firstOrNull()?.groupId ?: 0L
                    settled.add(
                        SettledProfileTraffic(
                            profileId = oldId,
                            tx = oldData.tx,
                            rx = oldData.rx,
                            groupId = entGroupId,
                            clearGeneration = clearGenerationForGroup(entGroupId),
                        )
                    )
                }
            }
        }

        selectorNowFakeTag = newData.tag
        selectorNowId = id
        newData.apply {
            tag = TAG_PROXY
            // WHY: In sing-box 1.14, TCP/UDP `RoutedConnection` counts against the outer Selector
            // tag (`proxy`), whereas L3 `RoutedFlow` counts against the resolved leaf outbound tag
            // (`chain[last]`). Summing both non-overlapping counters guarantees exact speed in Selector mode.
            secondaryTags = if (selectorNowFakeTag.isNotEmpty() && selectorNowFakeTag != TAG_PROXY) {
                listOf(selectorNowFakeTag)
            } else {
                emptyList()
            }
            lastUpdate = clockMs()
            ignore = false
        }
        return settled
    }

    fun sampleTick(includeProfileSnapshots: Boolean): TrafficTickSample {
        trafficUpdater?.updateAll()
        var mainTxRate = 0L
        var mainRxRate = 0L
        var mainTx = 0L
        var mainRx = 0L
        tagMap.forEach { (_, it) ->
            if (!it.ignore) {
                mainTxRate += it.txRate
                mainRxRate += it.rxRate
            }
            mainTx += it.tx - it.txBase
            mainRx += it.rx - it.rxBase
        }
        val perProfileSnapshots = if (includeProfileSnapshots) {
            idMap.mapNotNull { (id, item) ->
                if (id >= 0L) TrafficData(id = id, rx = item.rx, tx = item.tx) else null
            }
        } else {
            emptyList()
        }
        return TrafficTickSample(
            mainTxRate = mainTxRate,
            mainRxRate = mainRxRate,
            bypassTxRate = itemBypass.txRate,
            bypassRxRate = itemBypass.rxRate,
            mainTx = mainTx,
            mainRx = mainRx,
            perProfileSnapshots = perProfileSnapshots,
        )
    }

    fun settleAllSnapshots(): Map<Long, Pair<Long, Long>> {
        trafficUpdater?.updateAll()
        return idMap.mapValues { (_, v) -> v.tx to v.rx }
    }

    fun clearGroupTraffic(groupId: Long, trafficMap: Map<String, List<ProxyEntity>>?) {
        // Drain unread read-and-reset byte deltas accumulated in sing-box StatsService
        // up to this instant BEFORE zeroing in-memory counters so pre-clear bytes are never resurrected.
        trafficUpdater?.updateAll()
        val clearedAt = clockMs()
        trafficMap?.values?.forEach { entities ->
            for (ent in entities) {
                if (ent.groupId == groupId) {
                    ent.tx = 0L
                    ent.rx = 0L
                    idMap[ent.id]?.apply {
                        tx = 0L
                        rx = 0L
                        txBase = 0L
                        rxBase = 0L
                        txRate = 0L
                        rxRate = 0L
                        lastUpdate = clearedAt
                    }
                }
            }
        }
        clearGeneration++
        groupClearGenerations[groupId] = clearGeneration
    }
}

/**
 * Background coroutine loop that polls `v2rayapi.StatsService` counters and broadcasts
 * live proxy/direct throughput (`SpeedDisplayData`) and per-profile byte totals (`TrafficData`).
 */
class TrafficLooper(
    val data: BaseService.Data,
    private val sc: CoroutineScope,
) {

    private val stateLock = Any()
    private val persistMutex = Mutex()
    private var job: Job? = null
    private val tracker = SelectorTrafficTracker()

    val selectorNowId: Long
        get() = synchronized(stateLock) { tracker.selectorNowId }

    val isInitialized: Boolean
        get() = synchronized(stateLock) { tracker.isInitialized }

    private fun ensureInitializedLocked(): Boolean {
        if (tracker.isInitialized) return true
        val proxy = data.proxy ?: return false
        if (!proxy.isInitialized()) return false
        tracker.ensureInitialized(
            trafficMap = proxy.config.trafficMap,
            selectorGroupId = proxy.config.selectorGroupId,
            activeProfileId = proxy.activeProfileId,
            queryStats = proxy.box::queryStats,
        )
        return true
    }

    suspend fun stop() {
        val runningJob = job
        job = null
        runningJob?.cancel()
        withTimeoutOrNull(2000L) {
            runningJob?.join()
        }
        if (!DataStore.profileTrafficStatistics) return
        val (snapshots, capturedGroupGens) = synchronized(stateLock) {
            ensureInitializedLocked()
            val settledMap = tracker.settleAllSnapshots()
            val groupGens = HashMap<Long, Long>()
            data.proxy?.config?.trafficMap?.values?.forEach { ents ->
                for (ent in ents) {
                    if (!groupGens.containsKey(ent.groupId)) {
                        groupGens[ent.groupId] = tracker.clearGenerationForGroup(ent.groupId)
                    }
                }
            }
            settledMap to groupGens
        }
        val traffic = mutableMapOf<Long, TrafficData>()
        persistMutex.withLock {
            data.proxy?.config?.trafficMap?.forEach { (_, ents) ->
                for (ent in ents) {
                    val (txVal, rxVal) = snapshots[ent.id] ?: continue
                    val capturedGen = capturedGroupGens[ent.groupId] ?: 0L
                    val isStale = synchronized(stateLock) {
                        tracker.isStaleSettlement(ent.groupId, capturedGen)
                    }
                    if (isStale) continue
                    ent.rx = rxVal
                    ent.tx = txVal
                    ProfileManager.updateTraffic(ent.id, txVal, rxVal)
                    traffic[ent.id] = TrafficData(
                        id = ent.id,
                        rx = rxVal,
                        tx = txVal,
                    )
                }
            }
        }
        data.binder.broadcast { b ->
            for (t in traffic) {
                b.cbTrafficUpdate(t.value)
            }
        }
        Logs.d("finally traffic post done")
    }

    fun start() {
        synchronized(stateLock) {
            ensureInitializedLocked()
        }
        job = sc.launch { loop() }
    }

    fun selectMain(id: Long) {
        val persistEnabled = DataStore.profileTrafficStatistics
        val settledRecords = synchronized(stateLock) {
            ensureInitializedLocked()
            tracker.selectMain(
                id = id,
                trafficMap = data.proxy?.config?.trafficMap,
                collectPersistence = persistEnabled,
            )
        }
        if (persistEnabled && settledRecords.isNotEmpty()) {
            sc.launch {
                persistMutex.withLock {
                    for (settled in settledRecords) {
                        val isStale = synchronized(stateLock) {
                            tracker.isStaleSettlement(settled.groupId, settled.clearGeneration)
                        }
                        if (!isStale) {
                            ProfileManager.updateTraffic(settled.profileId, settled.tx, settled.rx)
                        }
                    }
                }
            }
        }
    }

    /**
     * Drains unread core stats, zeroes in-memory byte counters and session baselines for all
     * tracked profiles in [groupId], and increments the group's clear generation under
     * [persistMutex] so in-flight `selectMain` and `stop()` coroutines never write stale
     * pre-clear totals back to Room.
     */
    fun clearGroupTraffic(groupId: Long) {
        runBlocking {
            persistMutex.withLock {
                synchronized(stateLock) {
                    ensureInitializedLocked()
                    tracker.clearGroupTraffic(groupId, data.proxy?.config?.trafficMap)
                }
            }
        }
    }

    private suspend fun loop() {
        val delayMs = DataStore.speedInterval.toLong()
        val profileTrafficStatistics = DataStore.profileTrafficStatistics
        if (delayMs == 0L) return

        // If already initialized in start(), sleep one interval before the first periodic sample;
        // otherwise poll until proxy initialization completes.
        if (synchronized(stateLock) { ensureInitializedLocked() }) {
            delay(delayMs)
        }

        while (sc.isActive) {
            val initializedNow = synchronized(stateLock) {
                val alreadyInit = tracker.isInitialized
                if (!alreadyInit) {
                    ensureInitializedLocked()
                    false
                } else {
                    true
                }
            }
            if (!initializedNow) {
                delay(delayMs)
                continue
            }

            val sample = synchronized(stateLock) {
                tracker.sampleTick(includeProfileSnapshots = profileTrafficStatistics)
            }
            if (!sc.isActive) return

            val speed = SpeedDisplayData(
                sample.mainTxRate,
                sample.mainRxRate,
                sample.bypassTxRate,
                sample.bypassRxRate,
                sample.mainTx,
                sample.mainRx,
            )

            if (data.state == BaseService.State.Connected &&
                data.binder.callbackIdMap.containsValue(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
            ) {
                data.binder.broadcast { b ->
                    if (data.binder.callbackIdMap[b.asBinder()] == SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND) {
                        b.cbSpeedUpdate(speed)
                        if (profileTrafficStatistics) {
                            sample.perProfileSnapshots.forEach(b::cbTrafficUpdate)
                        }
                    }
                }
            }

            data.notification?.apply {
                if (listenPostSpeed) postNotificationSpeedUpdate(speed)
            }

            delay(delayMs)
        }
    }
}