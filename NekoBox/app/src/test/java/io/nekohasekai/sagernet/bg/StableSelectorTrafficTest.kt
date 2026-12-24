package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.bg.proto.SelectorTrafficTracker
import io.nekohasekai.sagernet.bg.proto.persistSettledTraffic
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.selectorOnlyTrafficTags
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StableSelectorTrafficTest {
    @Test
    fun fixedRuleToInitialProfileSurvivesHotSwitchAndFinalDrain() = runBlocking {
        val a = ProxyEntity(id = 1L, groupId = 9L)
        val b = ProxyEntity(id = 2L, groupId = 9L)
        val trafficMap = linkedMapOf("A" to listOf(a), "B" to listOf(b))
        val tags = mapOf(1L to "A", 2L to "B")
        val candidates = selectorOnlyTrafficTags(trafficMap.keys, tags, sequenceOf(0L, -1L, -2L, 1L, 1L, 99L))
        assertEquals(setOf("B"), candidates)
        assertEquals(setOf("A", "B"), trafficMap.keys)
        val counters = mutableMapOf<Pair<String, String>, Long>()
        val tracker = SelectorTrafficTracker(clockMs = { 1000L })
        tracker.ensureInitialized(trafficMap, 9L, 1L, { tag, dir ->
            counters.remove(tag to dir) ?: 0L
        }, candidates)
        assertTrue(tracker.idMap.getValue(2L).ignore)
        tracker.selectMain(2L, trafficMap, collectPersistence = true)
        assertFalse(tracker.idMap.getValue(1L).ignore)
        counters["A" to "uplink"] = 32L
        counters["proxy" to "uplink"] = 100L
        counters["B" to "downlink"] = 4L
        val tick = tracker.sampleTick(includeProfileSnapshots = true)
        assertEquals(132L, tick.mainTx)
        assertEquals(4L, tick.mainRx)
        counters["A" to "downlink"] = 5L
        val persisted = mutableMapOf<Long, Pair<Long, Long>>()
        persistSettledTraffic(tracker, Any(), Mutex(), trafficMap, { true }) { id, tx, rx ->
            persisted[id] = tx to rx
        }
        assertEquals(mapOf(1L to (32L to 5L), 2L to (100L to 4L)), persisted)
        assertTrue(counters.isEmpty())
    }

    @Test
    fun currentSelectionAndDirectRulesDoNotPinInactiveProfiles() {
        val tags = mapOf(1L to "A", 2L to "B")
        val members = setOf("A", "B")
        assertEquals(members, selectorOnlyTrafficTags(members, tags, sequenceOf(0L, -1L, -2L, 99L)))
        assertEquals(emptySet<String>(), selectorOnlyTrafficTags(members, tags, sequenceOf(1L, 2L)))
    }

    @Test
    fun selectorGroup300NodesEmitsAndPersistsOnlyDirtyActiveNodeInSingleTransaction() = runBlocking {
        var nowMs = 1_000L
        val entities = (1L..300L).map { id ->
            ProxyEntity(id = id, groupId = 7L, tx = id * 10L, rx = id * 20L)
        }
        val trafficMap = LinkedHashMap<String, List<ProxyEntity>>(300)
        val profileTags = LinkedHashMap<Long, String>(300)
        for (ent in entities) {
            val tag = "node-${ent.id}"
            trafficMap[tag] = listOf(ent)
            profileTags[ent.id] = tag
        }
        val candidateTags = trafficMap.keys.toSet()
        val counters = HashMap<Pair<String, String>, Long>()

        val tracker = SelectorTrafficTracker(clockMs = { nowMs })
        tracker.ensureInitialized(
            trafficMap = trafficMap,
            selectorGroupId = 7L,
            activeProfileId = 42L,
            queryStats = { tag, dir -> counters.remove(tag to dir) ?: 0L },
            selectorCandidateTags = candidateTags,
            profileTags = profileTags,
        )

        // Idle tick: 0 bytes transferred -> 0 per-profile snapshots emitted across all 300 nodes
        nowMs += 1_000L
        val idleTick = tracker.sampleTick(includeProfileSnapshots = true)
        assertTrue(idleTick.perProfileSnapshots.isEmpty())

        // Active node 42L transfers traffic -> ONLY node 42L is emitted
        counters["proxy" to "uplink"] = 500L
        counters["proxy" to "downlink"] = 1_500L
        nowMs += 1_000L
        val activeTick = tracker.sampleTick(includeProfileSnapshots = true)
        assertEquals(1, activeTick.perProfileSnapshots.size)
        val emitted = activeTick.perProfileSnapshots.single()
        assertEquals(42L, emitted.id)
        assertEquals(42L * 10L + 500L, emitted.tx)
        assertEquals(42L * 20L + 1_500L, emitted.rx)

        // Next idle tick without further traffic -> 0 snapshots emitted again
        nowMs += 1_000L
        assertTrue(tracker.sampleTick(includeProfileSnapshots = true).perProfileSnapshots.isEmpty())

        // Trailing bytes before settlement on node 42L -> persistSettledTraffic updates ONLY node 42L in 1 transaction
        counters["proxy" to "uplink"] = 100L
        val updatedCalls = ArrayList<Triple<Long, Long, Long>>()
        var txCount = 0
        val stateLock = Any()
        val persistMutex = Mutex()
        val settled = persistSettledTraffic(
            tracker = tracker,
            stateLock = stateLock,
            persistMutex = persistMutex,
            trafficMap = trafficMap,
            ensureInitialized = { true },
            runInTx = { block ->
                txCount++
                block()
            },
            updateTraffic = { id, tx, rx ->
                updatedCalls.add(Triple(id, tx, rx))
            },
        )
        assertEquals(1, txCount)
        assertEquals(listOf(Triple(42L, 42L * 10L + 600L, 42L * 20L + 1_500L)), updatedCalls)
        assertEquals(setOf(42L), settled.keys)

        // Second persistSettledTraffic with no new bytes -> 0 DB updates and 0 transactions opened
        updatedCalls.clear()
        txCount = 0
        val secondSettled = persistSettledTraffic(
            tracker = tracker,
            stateLock = stateLock,
            persistMutex = persistMutex,
            trafficMap = trafficMap,
            ensureInitialized = { true },
            runInTx = { block ->
                txCount++
                block()
            },
            updateTraffic = { id, tx, rx ->
                updatedCalls.add(Triple(id, tx, rx))
            },
        )
        assertEquals(0, txCount)
        assertTrue(updatedCalls.isEmpty())
        assertTrue(secondSettled.isEmpty())
    }
}
