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
}
