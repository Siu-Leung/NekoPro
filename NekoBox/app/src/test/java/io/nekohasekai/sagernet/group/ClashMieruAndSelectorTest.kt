package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SubscriptionBean
import io.nekohasekai.sagernet.fmt.KryoConverters
import io.nekohasekai.sagernet.fmt.mieru.MieruBean
import io.nekohasekai.sagernet.fmt.mieru.buildSingBoxOutboundMieruBean
import io.nekohasekai.sagernet.fmt.mieru.parseMieruLinks
import io.nekohasekai.sagernet.fmt.mieru.toUri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClashMieruAndSelectorTest {
    private fun yaml(ports: String) = """
        proxies:
          - name: sample
            type: mieru
            server: node.example
            username: demo
            password: test
            transport: udp
            mtu: 1360
            multiplexing: high
            handshake_mode: no_wait
            traffic_pattern: sample
            $ports
    """.trimIndent()

    @Test
    fun listsAndCsvProduceIndependentPersistableBindings() = runBlocking<Unit> {
        for (input in listOf("ports: [81, '82:83', 65535]", "ports: '81, 82-83, 65535'", "port: '81,82:83,65535'")) {
            val subscription = RawUpdater.parseSubscription(yaml(input))!!.map { it as MieruBean }
            val manual = RawUpdater.parseRaw(yaml(input))!!.map { it as MieruBean }
            assertEquals(listOf("sample", "sample:82-83/UDP", "sample:65535/UDP"), subscription.map { it.name })
            assertEquals(subscription.map { it.name }, manual.map { it.name })
            assertEquals(listOf(81, 82, 65535), subscription.map { it.serverPort })
            assertEquals(listOf("", "82-83", ""), subscription.map { it.portRange })
            for (bean in subscription + manual) {
                val stored = bean.clone()
                val outbound = buildSingBoxOutboundMieruBean(stored)
                assertEquals("UDP", outbound.transport)
                assertEquals(1360, outbound.mtu)
                assertEquals("MULTIPLEXING_HIGH", outbound.multiplexing)
                assertEquals("HANDSHAKE_NO_WAIT", outbound.handshake_mode)
                assertEquals("sample", outbound.traffic_pattern)
                if (bean.portRange.isNullOrEmpty()) {
                    assertEquals(bean.serverPort, outbound.server_port)
                    assertNull(outbound.port_range)
                } else {
                    assertNull(outbound.server_port)
                    assertEquals("82-83", outbound.port_range)
                }
                val shared = parseMieruLinks(stored.toUri()).single()
                assertEquals(stored.serverPort, shared.serverPort)
                assertEquals(stored.portRange, shared.portRange)
            }
        }
    }

    @Test
    fun extraBindingCannotMaskAMissingSourceRow() = runBlocking<Unit> {
        val source = yaml("ports: ['82-83', 81]")
        val accepted = RawUpdater.parseSubscription(
            source + "\n  - {name: ignored, type: ssr}\n  - {name: other, type: socks5, server: b.example, port: 1000}"
        )!!
        assertEquals(listOf("sample", "sample:81/UDP", "other"), accepted.map { it.name })
        assertEquals(listOf(82, 81, 1000), accepted.map { it.serverPort })
        val malformed = source + "\n  - {name: broken, type: socks5, server: b.example}"
        val error = runCatching { RawUpdater.parseSubscription(malformed) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("parsed 1 (skipped 0 unsupported) of 2"))
    }

    @Test
    fun generatedNamesDoNotReplaceExistingProviderNames() = runBlocking<Unit> {
        val source = yaml("ports: [81, 82]") +
            "\n  - {name: 'sample:82/UDP', type: socks5, server: b.example, port: 1000}"
        val nodes = RawUpdater.parseSubscription(source)!!
        assertEquals(listOf("sample", "sample:82/UDP (1)", "sample:82/UDP"), nodes.map { it.name })
        assertEquals("b.example", nodes.single { it.name == "sample:82/UDP" }.serverAddress)
    }

    @Test
    fun invalidTailNeverProducesAPartialSnapshot() = runBlocking<Unit> {
        val group = ProxyGroup(id = 1L, type = GroupType.SUBSCRIPTION, subscription = SubscriptionBean())
        val tooMany = (1..257).joinToString(",")
        for (ports in listOf("[81, 0]", "[81, null]", "[81, 65536]", "'81,90-89'", "'81,,83'", "'$tooMany'")) {
            val text = yaml("ports: $ports") + "\n  - {name: other, type: socks5, server: b.example, port: 1000}"
            assertTrue(runCatching { RawUpdater.parseSubscription(text) }.exceptionOrNull() is InvalidMieruPortsException)
            assertTrue(runCatching { RawUpdater.parseRaw(text) }.exceptionOrNull() is InvalidMieruPortsException)
            val failure = runCatching { RawUpdater.applyEditedSubscriptionConfig(group, text) }.exceptionOrNull()
            assertTrue(failure is InvalidMieruPortsException)
        }
        val range = RawUpdater.parseSubscription(yaml("port-range: '1:65535'"))!!.single() as MieruBean
        assertEquals("1-65535", range.portRange)
        assertEquals("sample", range.name)
    }

    @Test
    fun selectorDefaultsApplyOnlyToNewGroupsAndSharedSubscriptions() {
        val existing = ProxyGroup(
            id = 9L, isSelector = false, type = GroupType.SUBSCRIPTION,
            subscription = SubscriptionBean().apply { link = "https://example.test/profile" },
        )
        val restored = KryoConverters.deserializeStrict(ProxyGroup(), KryoConverters.serialize(existing))
        assertFalse(restored.isSelector)
        val refreshed = RawUpdater.mergeSubscriptionFieldsIntoLiveGroup(
            liveGroup = restored,
            downloadedSub = existing.subscription!!,
            adoptedNodeDnsCandidate = emptyList(),
            clearAdoptedDnsWhenEmpty = false,
            updatedAtEpochSec = 100,
        )!!
        assertFalse(refreshed.isSelector)
        assertTrue(ProxyGroup().isSelector)
        val shared = KryoConverters.serialize(existing.copy().apply { export = true })
        val imported = KryoConverters.deserialize(ProxyGroup().apply { export = true }, shared)
        assertTrue(imported.isSelector)
        assertEquals(existing.subscription!!.link, imported.subscription!!.link)
    }
}
