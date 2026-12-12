package io.nekohasekai.sagernet.fmt

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.group.RawUpdater
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StableProtocolImportTest {
    @Test
    fun typedHysteriaJsonKeepsProtocolAndPortAcrossImportShapes() = runBlocking {
        val entry = """
            {"type":"hysteria2","server":"hy.example","server_port":8443,"up_mbps":12,
             "tag":"hy-test","detour":"upstream","tls":{"enabled":true,"server_name":"hy.example"}}
        """.trimIndent()
        for (raw in listOf(entry, "[$entry]", """{"outbounds":[$entry]}""")) {
            for (subscription in listOf(false, true)) {
                val bean = (if (subscription) RawUpdater.parseSubscription(raw) else RawUpdater.parseRaw(raw))
                    .orEmpty().single() as ConfigBean
                assertEquals(1, bean.type)
                assertEquals("hy-test", bean.name)
                val outbound = JsonParser.parseString(bean.config).asJsonObject
                assertEquals("hysteria2", outbound["type"].asString)
                assertEquals(8443, outbound["server_port"].asInt)
                assertEquals(12, outbound["up_mbps"].asInt)
                assertEquals("hy.example", outbound["tls"].asJsonObject["server_name"].asString)
                assertEquals(!subscription, outbound.has("detour"))
                assertEquals(!subscription, outbound.has("tag"))
            }
        }
    }

    @Test
    fun typedPortHoppingKeepsAllRangesAndLegacyHy1StillParses() = runBlocking {
        for (type in listOf("hysteria", "hysteria2")) {
            val typed = """{"type":"$type","server":"hy.example","server_ports":["8000:8100","9000:9005"],"up_mbps":12}"""
            val bean = RawUpdater.parseSubscription(typed).orEmpty().single() as ConfigBean
            val json = JsonParser.parseString(bean.config).asJsonObject
            assertEquals(type, json["type"].asString)
            assertEquals(listOf("8000:8100", "9000:9005"), json["server_ports"].asJsonArray.map { it.asString })
        }
        val legacy = """{"server":"hy.example:8443","up_mbps":12,"down_mbps":18}"""
        val bean = RawUpdater.parseSubscription(legacy).orEmpty().single() as HysteriaBean
        assertEquals(1, bean.protocolVersion)
        assertEquals("hy.example", bean.serverAddress)
        assertEquals(8443, bean.serverPort)
    }

    @Test
    fun unsupportedEndpointIsIsolatedOnlyWhenOptional() {
        val group = """
            {"outbounds":[{"type":"socks","server":"s.example","server_port":1080}],
             "endpoints":[{"type":"tailscale","tag":"portable"},{"type":"wireguard","tag":"wg"}]}
        """.trimIndent()
        val members = runBlocking { RawUpdater.parseSubscription(group) }.orEmpty().mapIndexed { index, bean ->
            (index + 1L) to JsonParser.parseString((bean as ConfigBean).config).asJsonObject["type"].asString
        }
        val built = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        fun build(selected: Long) {
            buildSelectorMembersSafely(
                orderedMembers = members,
                selectedProxyId = selected,
                idOf = { it.first },
                isFullConfig = { false },
                buildMember = {
                    checkAndroidEndpointSupport(it.second, forExport = false)
                    it.second
                },
                onMemberBuilt = { _, tag -> built.add(tag) },
                onNonSelectedFailure = { member, _ -> skipped.add(member.second) },
            )
        }
        build(1L)
        assertEquals(listOf("socks", "wireguard"), built)
        assertEquals(listOf("tailscale"), skipped)
        val failure = assertThrows(IllegalStateException::class.java) { build(2L) }
        assertTrue(failure.message.orEmpty().contains("Tailscale"))
        var silentlySkipped = false
        assertThrows(IllegalStateException::class.java) {
            buildRuleTargetOrNull({
                checkAndroidEndpointSupport("TAILSCALE", forExport = false)
                "bad-target"
            }) { silentlySkipped = true }
        }
        assertFalse(silentlySkipped)
        assertNull(buildRuleTargetOrNull({ error("other invalid rule") }) { silentlySkipped = true })
        assertTrue(silentlySkipped)
        checkAndroidEndpointSupport("tailscale", forExport = true)
    }
}
