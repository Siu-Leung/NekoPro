package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.bg.proto.SelectorTrafficTracker
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.ipinfo.IpInfoStore
import kotlinx.coroutines.test.runTest
import moe.matsuri.nb4a.net.LocalResolverImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Rc4RuntimeAndDbRegressionTest {

    private fun socksEntity(id: Long, groupId: Long = 1L, tx: Long = 0L, rx: Long = 0L): ProxyEntity =
        ProxyEntity(id = id, groupId = groupId, type = ProxyEntity.TYPE_SOCKS, tx = tx, rx = rx).apply {
            putBean(SOCKSBean().apply {
                name = "Node-$id"
                serverAddress = "10.0.0.$id"
                serverPort = 1080
                initializeDefaultValues()
            })
        }

    @Test
    fun trafficTrackerEnforcesMonotonicSettlementSeqAndAggregatesDuplicateEntityIds() {
        var nowMs = 1000L
        val counters = mutableMapOf<Pair<String, String>, Long>()
        fun addTraffic(tag: String, tx: Long, rx: Long) {
            counters[tag to "uplink"] = (counters[tag to "uplink"] ?: 0L) + tx
            counters[tag to "downlink"] = (counters[tag to "downlink"] ?: 0L) + rx
        }
        val queryStats: (String, String) -> Long = { tag, dir ->
            counters.remove(tag to dir) ?: 0L
        }

        val nodeA = socksEntity(10L, groupId = 1L)
        val nodeB = socksEntity(20L, groupId = 1L)
        val trafficMap = linkedMapOf(
            "Node-10" to listOf(nodeA),
            "Node-20" to listOf(nodeB),
            // Duplicate ent.id 10L also appears under an extra chain/hop tag
            "extra-hop-10" to listOf(nodeA),
        )

        val tracker = SelectorTrafficTracker(clockMs = { nowMs })
        tracker.ensureInitialized(
            trafficMap = trafficMap,
            selectorGroupId = 1L,
            activeProfileId = 10L,
            queryStats = queryStats,
        )

        // Both TAG_PROXY and duplicate secondary tag aggregate into node 10 without double-counting
        addTraffic("proxy", 100L, 200L)
        addTraffic("extra-hop-10", 50L, 70L)
        nowMs += 1000L
        val tick = tracker.sampleTick(includeProfileSnapshots = true)
        assertEquals(150L, tick.mainTx)
        assertEquals(270L, tick.mainRx)

        // Switch 10 -> 20 produces settlement #1 (seq1)
        val settled1 = tracker.selectMain(20L, trafficMap, collectPersistence = true).single()
        assertEquals(10L, settled1.profileId)
        assertEquals(150L, settled1.tx)
        assertEquals(270L, settled1.rx)

        // Switch 20 -> 10, accumulate more bytes, switch 10 -> 20 produces settlement #2 (seq2 > seq1)
        tracker.selectMain(10L, trafficMap, collectPersistence = true)
        addTraffic("proxy", 300L, 400L)
        nowMs += 1000L
        val settled2 = tracker.selectMain(20L, trafficMap, collectPersistence = true).single()
        assertEquals(10L, settled2.profileId)
        assertEquals(450L, settled2.tx)
        assertEquals(670L, settled2.rx)
        assertTrue(settled2.settlementSeq > settled1.settlementSeq)

        // Out-of-order stale write (settled1) MUST be rejected because seq2 is newer
        assertTrue(
            tracker.isStaleSettlement(settled1.profileId, settled1.groupId, settled1.clearGeneration, settled1.settlementSeq)
        )
        assertFalse(
            tracker.isStaleSettlement(settled2.profileId, settled2.groupId, settled2.clearGeneration, settled2.settlementSeq)
        )
        tracker.markSettlementPersisted(settled2.profileId, settled2.settlementSeq)
        // Re-persisting same or older seq is rejected
        assertTrue(
            tracker.isStaleSettlement(settled2.profileId, settled2.groupId, settled2.clearGeneration, settled2.settlementSeq)
        )
    }

    @Test
    fun cleanupDanglingProfileReferencesChunksOver500AndDisablesWithoutZeroingOutbound() = runTest {
        val deletedIds = (1L..1200L).toSet()
        val fetchedChunkSizes = ArrayList<Int>()
        val disabledChunkSizes = ArrayList<Int>()
        val updatedRules = ArrayList<RuleEntity>()

        val enabledRule = RuleEntity(id = 1L, name = "PinnedEnabled", enabled = true, outbound = 750L)
        val alreadyDisabledRule = RuleEntity(id = 2L, name = "PinnedDisabled", enabled = false, outbound = 1100L)
        val allRules = listOf(enabledRule, alreadyDisabledRule)

        val enabledAffected = ProfileManager.disableDanglingRulesForDeletedProfiles(
            deletedIds = deletedIds,
            getRulesByOutbounds = { chunk ->
                fetchedChunkSizes.add(chunk.size)
                allRules.filter { it.outbound in chunk }
            },
            disableRulesByOutbounds = { chunk ->
                disabledChunkSizes.add(chunk.size)
                allRules.count { it.outbound in chunk }
            },
            onRuleUpdated = { rule ->
                updatedRules.add(rule)
            },
        )

        assertTrue(enabledAffected)
        assertEquals(listOf(500, 500, 200), fetchedChunkSizes)
        assertTrue(disabledChunkSizes.all { it <= 500 })
        // Enabled rule is disabled, and its original outbound ID is preserved (NOT reset to 0!)
        assertFalse(enabledRule.enabled)
        assertEquals(750L, enabledRule.outbound)
        assertEquals(listOf(1L), updatedRules.map { it.id })

        // When only already-disabled rules match, enabledAffected is false
        val secondPass = ProfileManager.disableDanglingRulesForDeletedProfiles(
            deletedIds = setOf(1100L),
            getRulesByOutbounds = { listOf(alreadyDisabledRule) },
            disableRulesByOutbounds = { 1 },
            onRuleUpdated = {},
        )
        assertFalse(secondPass)
    }

    @Test
    fun networkRoamingDetectionIpInfoNoDirectFallbackAndLocalResolverFailFast() {
        val wifiA = NetworkIdentity(networkHandle = 100L, interfaceName = "wlan0", linkAddresses = setOf("192.168.1.10"))
        val wifiASame = NetworkIdentity(networkHandle = 100L, interfaceName = "wlan0", linkAddresses = setOf("192.168.1.10"))
        val wifiBHandle = NetworkIdentity(networkHandle = 101L, interfaceName = "wlan0", linkAddresses = setOf("192.168.1.10"))
        val wifiBAddr = NetworkIdentity(networkHandle = 100L, interfaceName = "wlan0", linkAddresses = setOf("192.168.2.10"))
        val cell = NetworkIdentity(networkHandle = 200L, interfaceName = "rmnet0", linkAddresses = setOf("10.0.0.5"))

        assertFalse(shouldResetConnectionsForNetworkTransition(null, wifiA))
        assertFalse(shouldResetConnectionsForNetworkTransition(wifiA, wifiASame))
        assertTrue(shouldResetConnectionsForNetworkTransition(wifiA, wifiBHandle))
        assertTrue(shouldResetConnectionsForNetworkTransition(wifiA, wifiBAddr))
        assertTrue(shouldResetConnectionsForNetworkTransition(wifiA, cell))

        // IpInfoStore never falls back to direct ISP client when service is connected
        assertFalse(IpInfoStore.shouldAllowDirectOwnerClient(serviceConnected = true))
        assertTrue(IpInfoStore.shouldAllowDirectOwnerClient(serviceConnected = false))

        // LocalResolverImpl fails fast when VPN is active and physical network is null
        assertTrue(LocalResolverImpl.shouldFailFastForMissingPhysicalNetwork(vpnActive = true, hasPhysicalNetwork = false))
        assertFalse(LocalResolverImpl.shouldFailFastForMissingPhysicalNetwork(vpnActive = true, hasPhysicalNetwork = true))
        assertFalse(LocalResolverImpl.shouldFailFastForMissingPhysicalNetwork(vpnActive = false, hasPhysicalNetwork = false))
    }
}
