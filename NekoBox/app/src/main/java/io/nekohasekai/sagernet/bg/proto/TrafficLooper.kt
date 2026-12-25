package io.nekohasekai.sagernet.bg.proto

import androidx.room.withTransaction
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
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
    val settlementSeq: Long = 0L,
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
    private val tagsByProfile = HashMap<Long, MutableSet<String>>()
    private var memberTagsById: Map<Long, String> = emptyMap()
    private var nextSettlementSeq: Long = 0L
    private val latestSettlementSeq = HashMap<Long, Long>()
    private val persistedSettlementSeq = HashMap<Long, Long>()
    private val lastEmittedTotals = HashMap<Long, Pair<Long, Long>>()
    private val lastPersistedTotals = HashMap<Long, Pair<Long, Long>>()

    private var selectorMemberTags: Set<String>? = null
    private val sessionTagTx = HashMap<String, Long>()
    private val sessionTagRx = HashMap<String, Long>()
    private var pendingMainTx: Long = 0L
    private var pendingMainRx: Long = 0L
    private var pendingBypassTx: Long = 0L
    private var pendingBypassRx: Long = 0L
    private var lastSampleTickMs: Long = clockMs()

    private fun drainUpdater() {
        val batch = trafficUpdater?.updateAll() ?: return
        for ((tag, delta) in batch.tagDeltas) {
            if (tag.isEmpty()) continue
            val (dTx, dRx) = delta
            if (tag == TAG_BYPASS || tag == TAG_DIRECT) {
                pendingBypassTx += dTx
                pendingBypassRx += dRx
            } else {
                sessionTagTx[tag] = (sessionTagTx[tag] ?: 0L) + dTx
                sessionTagRx[tag] = (sessionTagRx[tag] ?: 0L) + dRx
                pendingMainTx += dTx
                pendingMainRx += dRx
            }
        }
    }

    fun clearGenerationForGroup(groupId: Long): Long =
        groupClearGenerations[groupId] ?: 0L

    fun isStaleSettlement(groupId: Long, capturedGroupGeneration: Long): Boolean =
        clearGenerationForGroup(groupId) != capturedGroupGeneration

    fun isStaleSettlement(
        profileId: Long,
        groupId: Long,
        capturedGroupGeneration: Long,
        settlementSeq: Long,
    ): Boolean {
        if (isStaleSettlement(groupId, capturedGroupGeneration)) return true
        val latest = latestSettlementSeq[profileId] ?: 0L
        if (settlementSeq < latest) return true
        val persisted = persistedSettlementSeq[profileId] ?: 0L
        return settlementSeq <= persisted
    }

    fun needsPersistence(profileId: Long, tx: Long, rx: Long): Boolean =
        lastPersistedTotals[profileId] != (tx to rx)

    fun markSettlementPersisted(profileId: Long, settlementSeq: Long) {
        val prev = persistedSettlementSeq[profileId] ?: 0L
        if (settlementSeq > prev) {
            persistedSettlementSeq[profileId] = settlementSeq
        }
    }

    fun markSettlementPersisted(profileId: Long, settlementSeq: Long, tx: Long, rx: Long) {
        markSettlementPersisted(profileId, settlementSeq)
        lastPersistedTotals[profileId] = tx to rx
    }

    private fun allocateSettlementSeq(profileId: Long): Long {
        val seq = ++nextSettlementSeq
        latestSettlementSeq[profileId] = seq
        return seq
    }

    val isInitialized: Boolean
        get() = trafficUpdater != null

    fun ensureInitialized(
        trafficMap: Map<String, List<ProxyEntity>>,
        selectorGroupId: Long,
        activeProfileId: Long,
        queryStats: (tag: String, direction: String) -> Long,
        selectorCandidateTags: Set<String>? = null,
        profileTags: Map<Long, String> = emptyMap(),
    ) {
        if (trafficUpdater != null) return
        val startRealtime = clockMs()
        lastSampleTickMs = startRealtime
        itemBypass.lastUpdate = startRealtime
        idMap.clear()
        tagMap.clear()
        tagsByProfile.clear()
        lastEmittedTotals.clear()
        lastPersistedTotals.clear()
        memberTagsById = profileTags
        sessionTagTx.clear()
        sessionTagRx.clear()
        pendingMainTx = 0L
        pendingMainRx = 0L
        pendingBypassTx = 0L
        pendingBypassRx = 0L
        idMap[-1L] = itemBypass

        val isSelector = selectorGroupId >= 0L
        selectorMemberTags = if (isSelector) selectorCandidateTags else null
        trafficMap.forEach { (tag, ents) ->
            // Only mark inactive selector-group members as ignored; keep routing-rule extraProxies active.
            val isSelectorOnlyTag = isSelector && (selectorCandidateTags == null || tag in selectorCandidateTags)
            for (ent in ents) {
                tagsByProfile.getOrPut(ent.id) { linkedSetOf() }.add(tag)
                val existing = idMap[ent.id]
                if (existing != null) {
                    if (tag.isNotEmpty() && tag != existing.tag && tag !in existing.secondaryTags) {
                        val updatedSecondary = existing.secondaryTags + tag
                        existing.secondaryTags = updatedSecondary
                    }
                    if (!isSelectorOnlyTag) {
                        existing.ignore = false
                    }
                    tagMap[tag] = existing
                    Logs.d("traffic count aggregate $tag to ${ent.id}")
                    continue
                }
                val item = TrafficUpdater.TrafficLooperData(
                    tag = tag,
                    rx = ent.rx,
                    tx = ent.tx,
                    rxBase = ent.rx,
                    txBase = ent.tx,
                    lastUpdate = startRealtime,
                    ignore = isSelectorOnlyTag,
                )
                idMap[ent.id] = item
                tagMap[tag] = item
                val initialTotals = ent.tx to ent.rx
                lastEmittedTotals[ent.id] = initialTotals
                lastPersistedTotals[ent.id] = initialTotals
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

    // TrafficUpdater drains each tag once per batch. Give every hop the same
    // selector delta, while the global counters still consume each tag once.
    private fun activateInitialSelection(id: Long) {
        val active = memberTagsById[id] ?: tagsByProfile[id]?.firstOrNull() ?: return
        val previous = selectorNowFakeTag
        selectorNowFakeTag = active
        selectorNowId = id
        val now = clockMs()
        for ((profileId, tags) in tagsByProfile) {
            val item = idMap.getValue(profileId)
            val selected = active in tags
            // Legacy callers without an explicit candidate set mark fixed routes themselves.
            if (selectorMemberTags == null && !selected && previous !in tags) continue
            val counted = tags.filter { it == active || selectorMemberTags?.contains(it) != true }
            item.ignore = !selected && (selectorMemberTags == null || counted.isEmpty())
            item.tag = if (selected) TAG_PROXY else counted.firstOrNull() ?: tags.first()
            item.secondaryTags = counted.filter { it != item.tag }
            item.txRate = 0L
            item.rxRate = 0L
            item.lastUpdate = now
        }
    }

    fun selectMain(
        id: Long,
        trafficMap: Map<String, List<ProxyEntity>>?,
        collectPersistence: Boolean,
    ): List<SettledProfileTraffic> {
        if (selectorNowId == id || id !in idMap) return emptyList()
        drainUpdater()
        val settled = mutableListOf<SettledProfileTraffic>()
        if (collectPersistence) {
            val oldMembers = trafficMap?.get(selectorNowFakeTag).orEmpty()
            val ids = oldMembers.mapTo(linkedSetOf()) { it.id }
            if (selectorNowId >= 0L) ids.add(selectorNowId)
            for (oldId in ids) {
                val data = idMap[oldId] ?: continue
                val group = oldMembers.firstOrNull { it.id == oldId }?.groupId ?: 0L
                oldMembers.filter { it.id == oldId }.forEach {
                    it.tx = data.tx
                    it.rx = data.rx
                }
                settled.add(SettledProfileTraffic(
                    profileId = oldId, tx = data.tx, rx = data.rx, groupId = group,
                    clearGeneration = clearGenerationForGroup(group),
                    settlementSeq = allocateSettlementSeq(oldId),
                ))
            }
        }
        activateInitialSelection(id)
        return settled
    }

    fun sampleTick(includeProfileSnapshots: Boolean): TrafficTickSample {
        drainUpdater()
        val now = clockMs()
        val elapsedMs = now - lastSampleTickMs
        lastSampleTickMs = now

        val mainTxRate = if (elapsedMs > 0L) pendingMainTx * 1000L / elapsedMs else 0L
        val mainRxRate = if (elapsedMs > 0L) pendingMainRx * 1000L / elapsedMs else 0L
        val bypassTxRate = if (elapsedMs > 0L) pendingBypassTx * 1000L / elapsedMs else 0L
        val bypassRxRate = if (elapsedMs > 0L) pendingBypassRx * 1000L / elapsedMs else 0L
        pendingMainTx = 0L
        pendingMainRx = 0L
        pendingBypassTx = 0L
        pendingBypassRx = 0L

        var mainTx = 0L
        for (bytes in sessionTagTx.values) {
            mainTx += bytes
        }
        var mainRx = 0L
        for (bytes in sessionTagRx.values) {
            mainRx += bytes
        }

        val perProfileSnapshots = if (includeProfileSnapshots) {
            val dirtySnapshots = ArrayList<TrafficData>()
            for ((id, item) in idMap) {
                if (id < 0L) continue
                val totals = item.tx to item.rx
                if (lastEmittedTotals[id] != totals) {
                    lastEmittedTotals[id] = totals
                    dirtySnapshots.add(TrafficData(id = id, rx = item.rx, tx = item.tx))
                }
            }
            dirtySnapshots
        } else {
            emptyList()
        }
        return TrafficTickSample(
            mainTxRate = mainTxRate,
            mainRxRate = mainRxRate,
            bypassTxRate = bypassTxRate,
            bypassRxRate = bypassRxRate,
            mainTx = mainTx,
            mainRx = mainRx,
            perProfileSnapshots = perProfileSnapshots,
        )
    }

    fun settleAllSnapshots(): Map<Long, Pair<Long, Long>> {
        drainUpdater()
        return idMap.mapValues { (_, v) -> v.tx to v.rx }
    }

    fun settleAllSnapshotsWithSeq(): Map<Long, Triple<Long, Long, Long>> {
        drainUpdater()
        return idMap.entries
            .filter { (id, _) -> id >= 0L }
            .associate { (id, v) -> id to Triple(v.tx, v.rx, allocateSettlementSeq(id)) }
    }

    fun clearGroupTraffic(groupId: Long, trafficMap: Map<String, List<ProxyEntity>>?) {
        // Drain unread read-and-reset byte deltas accumulated in sing-box StatsService
        // up to this instant BEFORE zeroing in-memory counters so pre-clear bytes are never resurrected.
        drainUpdater()
        val clearedAt = clockMs()
        var clearedActiveSelector = false
        trafficMap?.forEach { (tag, entities) ->
            var tagHasClearedEntity = false
            for (ent in entities) {
                if (ent.groupId == groupId) {
                    tagHasClearedEntity = true
                    if (ent.id == selectorNowId) {
                        clearedActiveSelector = true
                    }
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
                    lastEmittedTotals.remove(ent.id)
                    lastPersistedTotals.remove(ent.id)
                    val seq = allocateSettlementSeq(ent.id)
                    markSettlementPersisted(ent.id, seq)
                }
            }
            if (tagHasClearedEntity) {
                sessionTagTx.remove(tag)
                sessionTagRx.remove(tag)
            }
        }
        if (clearedActiveSelector) {
            sessionTagTx.remove(TAG_PROXY)
            sessionTagRx.remove(TAG_PROXY)
        }
        pendingMainTx = 0L
        pendingMainRx = 0L
        pendingBypassTx = 0L
        pendingBypassRx = 0L
        lastSampleTickMs = clearedAt
        clearGeneration++
        groupClearGenerations[groupId] = clearGeneration
    }
}

internal suspend fun persistSettledTraffic(
    tracker: SelectorTrafficTracker,
    stateLock: Any,
    persistMutex: Mutex,
    trafficMap: Map<String, List<ProxyEntity>>,
    ensureInitialized: () -> Boolean,
    updateTraffic: suspend (profileId: Long, tx: Long, rx: Long) -> Unit,
): Map<Long, TrafficData> = persistSettledTraffic(
    tracker = tracker,
    stateLock = stateLock,
    persistMutex = persistMutex,
    trafficMap = trafficMap,
    ensureInitialized = ensureInitialized,
    runInTx = { block -> block() },
    updateTraffic = updateTraffic,
)

internal suspend fun persistSettledTraffic(
    tracker: SelectorTrafficTracker,
    stateLock: Any,
    persistMutex: Mutex,
    trafficMap: Map<String, List<ProxyEntity>>,
    ensureInitialized: () -> Boolean,
    runInTx: suspend (suspend () -> Unit) -> Unit,
    updateTraffic: suspend (profileId: Long, tx: Long, rx: Long) -> Unit,
): Map<Long, TrafficData> {
    val (snapshots, capturedGroupGens) = synchronized(stateLock) {
        if (!ensureInitialized()) return emptyMap()
        val settledMap = tracker.settleAllSnapshotsWithSeq()
        val groupGens = HashMap<Long, Long>()
        trafficMap.values.forEach { ents ->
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
        val handledIds = HashSet<Long>()
        val dirtyUpdates = ArrayList<SettledProfileTraffic>()
        trafficMap.forEach { (_, ents) ->
            for (ent in ents) {
                if (!handledIds.add(ent.id)) continue
                val (txVal, rxVal, seq) = snapshots[ent.id] ?: continue
                val capturedGen = capturedGroupGens[ent.groupId] ?: 0L
                val shouldPersist = synchronized(stateLock) {
                    if (tracker.isStaleSettlement(ent.id, ent.groupId, capturedGen, seq)) {
                        false
                    } else if (!tracker.needsPersistence(ent.id, txVal, rxVal)) {
                        tracker.markSettlementPersisted(ent.id, seq, txVal, rxVal)
                        false
                    } else {
                        true
                    }
                }
                if (!shouldPersist) continue
                ent.rx = rxVal
                ent.tx = txVal
                dirtyUpdates.add(
                    SettledProfileTraffic(
                        profileId = ent.id,
                        tx = txVal,
                        rx = rxVal,
                        groupId = ent.groupId,
                        clearGeneration = capturedGen,
                        settlementSeq = seq,
                    )
                )
            }
        }
        if (dirtyUpdates.isNotEmpty()) {
            val committed = ArrayList<SettledProfileTraffic>(dirtyUpdates.size)
            runInTx {
                for (item in dirtyUpdates) {
                    val stillDirty = synchronized(stateLock) {
                        if (tracker.isStaleSettlement(item.profileId, item.groupId, item.clearGeneration, item.settlementSeq)) {
                            false
                        } else if (!tracker.needsPersistence(item.profileId, item.tx, item.rx)) {
                            false
                        } else {
                            true
                        }
                    }
                    if (!stillDirty) continue
                    updateTraffic(item.profileId, item.tx, item.rx)
                    committed.add(item)
                    traffic[item.profileId] = TrafficData(
                        id = item.profileId,
                        rx = item.rx,
                        tx = item.tx,
                    )
                }
            }
            // Only advance in-memory persisted watermarks AFTER the transaction commits
            // successfully; on rollback runInTx throws and nothing is marked persisted.
            synchronized(stateLock) {
                for (item in committed) {
                    tracker.markSettlementPersisted(item.profileId, item.settlementSeq, item.tx, item.rx)
                }
            }
        }
    }
    return traffic
}

/**
 * Background coroutine loop that polls `v2rayapi.StatsService` counters and broadcasts
 * live proxy/direct throughput (`SpeedDisplayData`) and per-profile byte totals (`TrafficData`).
 */
class TrafficLooper(
    val data: BaseService.Data,
    private val sc: CoroutineScope,
    // A service may detach its active proxy before dispatching close() to IO.
    // Final settlement must still drain this session, never a replacement's counters.
    private val proxy: ProxyInstance,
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
        if (!proxy.isInitialized()) return false
        val candidateTags = if (proxy.config.selectorGroupId >= 0L) {
            proxy.config.selectorCandidateTags ?: proxy.config.profileTagMap.values.toSet()
        } else {
            null
        }
        tracker.ensureInitialized(
            trafficMap = proxy.config.trafficMap,
            selectorGroupId = proxy.config.selectorGroupId,
            activeProfileId = proxy.activeProfileId,
            queryStats = proxy.box::queryStats,
            selectorCandidateTags = candidateTags,
            profileTags = proxy.config.profileTagMap,
        )
        return true
    }

    /**
     * Drains current core counters and persists settled per-profile byte totals to Room under
     * [persistMutex], safe against concurrent `stop()`, `selectMain()`, and `clearGroupTraffic()`.
     */
    suspend fun persistNow() {
        if (!DataStore.profileTrafficStatistics) return
        if (!proxy.isConfigInitialized) return
        val trafficMap = proxy.config.trafficMap
        persistSettledTraffic(
            tracker = tracker,
            stateLock = stateLock,
            persistMutex = persistMutex,
            trafficMap = trafficMap,
            ensureInitialized = ::ensureInitializedLocked,
            runInTx = { block -> SagerDatabase.instance.withTransaction { block() } },
            updateTraffic = ProfileManager::updateTraffic,
        )
    }

    suspend fun stop() {
        val runningJob = job
        job = null
        runningJob?.cancel()
        withTimeoutOrNull(2000L) {
            runningJob?.join()
        }
        if (!DataStore.profileTrafficStatistics) return
        if (!proxy.isConfigInitialized) return
        val trafficMap = proxy.config.trafficMap
        val traffic = persistSettledTraffic(
            tracker = tracker,
            stateLock = stateLock,
            persistMutex = persistMutex,
            trafficMap = trafficMap,
            ensureInitialized = ::ensureInitializedLocked,
            runInTx = { block -> SagerDatabase.instance.withTransaction { block() } },
            updateTraffic = ProfileManager::updateTraffic,
        )
        if (data.proxy !== proxy) return // No callbacks to a detached or replacement service.
        withTimeoutOrNull(500L) {
            data.binder.broadcast { b ->
                for (t in traffic) {
                    b.cbTrafficUpdate(t.value)
                }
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
                trafficMap = proxy.config.trafficMap,
                collectPersistence = persistEnabled,
            )
        }
        if (persistEnabled && settledRecords.isNotEmpty()) {
            sc.launch {
                persistMutex.withLock {
                    val dirtyRecords = ArrayList<SettledProfileTraffic>()
                    for (settled in settledRecords) {
                        val shouldPersist = synchronized(stateLock) {
                            if (tracker.isStaleSettlement(
                                    profileId = settled.profileId,
                                    groupId = settled.groupId,
                                    capturedGroupGeneration = settled.clearGeneration,
                                    settlementSeq = settled.settlementSeq,
                                )
                            ) {
                                false
                            } else if (!tracker.needsPersistence(settled.profileId, settled.tx, settled.rx)) {
                                tracker.markSettlementPersisted(
                                    settled.profileId,
                                    settled.settlementSeq,
                                    settled.tx,
                                    settled.rx,
                                )
                                false
                            } else {
                                true
                            }
                        }
                        if (shouldPersist) {
                            dirtyRecords.add(settled)
                        }
                    }
                    if (dirtyRecords.isNotEmpty()) {
                        val committed = ArrayList<SettledProfileTraffic>(dirtyRecords.size)
                        SagerDatabase.instance.withTransaction {
                            for (settled in dirtyRecords) {
                                val stillValid = synchronized(stateLock) {
                                    !tracker.isStaleSettlement(
                                        profileId = settled.profileId,
                                        groupId = settled.groupId,
                                        capturedGroupGeneration = settled.clearGeneration,
                                        settlementSeq = settled.settlementSeq,
                                    ) && tracker.needsPersistence(settled.profileId, settled.tx, settled.rx)
                                }
                                if (stillValid) {
                                    ProfileManager.updateTraffic(settled.profileId, settled.tx, settled.rx)
                                    committed.add(settled)
                                }
                            }
                        }
                        // Advance persisted watermarks only after withTransaction commits.
                        synchronized(stateLock) {
                            for (settled in committed) {
                                tracker.markSettlementPersisted(
                                    settled.profileId,
                                    settled.settlementSeq,
                                    settled.tx,
                                    settled.rx,
                                )
                            }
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
                    tracker.clearGroupTraffic(groupId, proxy.config.trafficMap)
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

            val hasForegroundListener = data.state == BaseService.State.Connected &&
                data.binder.callbackIdMap.containsValue(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
            val sample = synchronized(stateLock) {
                tracker.sampleTick(includeProfileSnapshots = profileTrafficStatistics && hasForegroundListener)
            }
            if (!sc.isActive || data.proxy !== proxy) return

            val speed = SpeedDisplayData(
                sample.mainTxRate,
                sample.mainRxRate,
                sample.bypassTxRate,
                sample.bypassRxRate,
                sample.mainTx,
                sample.mainRx,
            )

            if (hasForegroundListener) {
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