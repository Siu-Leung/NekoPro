package io.nekohasekai.sagernet.bg

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.bg.proto.AndroidTunSettings
import io.nekohasekai.sagernet.bg.proto.SelectorTrafficTracker
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import org.junit.Assert.*
import org.junit.Test

class LifecycleConsistencyTest {
    @Test
    fun customRootRequiresRebuildInBothDirections() {
        fun node(id: Long, json: String) = ProxyEntity(id = id).apply {
            putBean(SOCKSBean().apply {
                initializeDefaultValues()
                customConfigJson = json
            })
        }
        val plain = node(1, "")
        val custom = node(2, """{"route":{"final":"direct"}}""")
        val snapshot = SelectorRuntimeSnapshot(true, true, 1L, 1L, emptyMap(), emptyMap(), emptyMap(), "")
        assertTrue(snapshot.matchesRoot(plain))
        assertFalse(snapshot.matchesRoot(custom))
        val rebuilt = snapshot.copy(rootCustomProfileId = 2L)
        assertTrue(rebuilt.matchesRoot(custom))
        assertFalse(rebuilt.matchesRoot(plain))
    }

    @Test
    fun chainSharesCountersButDoesNotMultiplyGlobalTraffic() {
        val a = ProxyEntity(id = 1, groupId = 1)
        val b = ProxyEntity(id = 2, groupId = 1)
        val chain = ProxyEntity(id = 3, groupId = 1)
        val map = linkedMapOf("chain" to listOf(a, b, chain), "A" to listOf(a), "B" to listOf(b))
        val counters = mutableMapOf("proxy" to 10L)
        val tracker = SelectorTrafficTracker { 1L }
        tracker.ensureInitialized(map, 1L, 3L, { tag, dir ->
            if (dir == "uplink") counters.remove(tag) ?: 0L else 0L
        }, map.keys, mapOf(1L to "A", 2L to "B", 3L to "chain"))
        val settled = tracker.selectMain(1, map, true)
        assertEquals(setOf(1L, 2L, 3L), settled.map { it.profileId }.toSet())
        counters["proxy"] = 5L
        assertEquals(15L, tracker.sampleTick(true).mainTx)
        assertEquals(15L, tracker.idMap.getValue(1L).tx)
        assertEquals(10L, tracker.idMap.getValue(2L).tx)
        assertEquals(10L, tracker.idMap.getValue(3L).tx)
    }

    @Test
    fun tunUsesGuiSnapshotAndLeavesOtherInboundsAlone() {
        val raw = """{"inbounds":[{"type":"tun","mtu":9000,"address":"192.0.2.1/24","stack":"mixed"},{"type":"mixed","listen_port":1234}]}"""
        for (mode in listOf(IPv6Mode.DISABLE, IPv6Mode.ONLY, IPv6Mode.ENABLE)) {
            val result = AndroidTunSettings(1400, mode).align(raw)
            val inbounds = JsonParser.parseString(result).asJsonObject.getAsJsonArray("inbounds")
            val tun = inbounds[0].asJsonObject
            val addresses = tun.getAsJsonArray("address").map { it.asString }
            assertEquals(mode != IPv6Mode.ONLY, VpnService.PRIVATE_VLAN4_CLIENT + "/30" in addresses)
            assertEquals(mode != IPv6Mode.DISABLE, VpnService.PRIVATE_VLAN6_CLIENT + "/126" in addresses)
            assertEquals(1400, tun["mtu"].asInt)
            assertEquals("mixed", tun["stack"].asString)
            assertEquals(1234, inbounds[1].asJsonObject["listen_port"].asInt)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun sshPasswordRequiresHostKey() {
        val bean = io.nekohasekai.sagernet.fmt.ssh.SSHBean().apply {
            initializeDefaultValues()
            authType = io.nekohasekai.sagernet.fmt.ssh.SSHBean.AUTH_TYPE_PASSWORD
            password = "example"
            publicKey = ""
        }
        io.nekohasekai.sagernet.fmt.ssh.buildSingBoxOutboundSSHBean(bean)
    }

    @Test
    fun endpointChangeClearsMeasurementsButPreservesUsage() {
        val row = ProxyEntity(id = 1L, tx = 123L, status = 2, ping = 110)
        row.speedTestDownloadBitsPerSecond = 500
        row.invalidateTestResults()
        assertEquals(0, row.status)
        assertEquals(0, row.ping)
        assertEquals(0L, row.speedTestDownloadBitsPerSecond)
        assertEquals(123L, row.tx)
    }
}
