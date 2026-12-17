package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.bg.NetworkIdentity
import io.nekohasekai.sagernet.bg.filterStableLinkAddresses
import io.nekohasekai.sagernet.bg.shouldResetConnectionsForNetworkTransition
import io.nekohasekai.sagernet.fmt.assembleRuntimeDnsRules
import io.nekohasekai.sagernet.fmt.buildDefaultDomainResolverOption
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildHysteria1Config
import io.nekohasekai.sagernet.fmt.hysteria.buildSingBoxOutboundHysteriaBean
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.tuic.buildSingBoxOutboundTuicBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundTLS
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import moe.matsuri.nb4a.SingBoxOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class V159Rc1AuditRegressionTest {

    private val validPinHex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    private val samplePem = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"

    @Test
    fun f04CellularLinkAddressFilteringAndResetDecisions() {
        val addrs = listOf(
            InetAddress.getByName("10.141.153.109"),
            InetAddress.getByName("fe80::1"),
            InetAddress.getByName("127.0.0.1"),
            InetAddress.getByName("::1"),
            InetAddress.getByName("224.0.0.251"),
            InetAddress.getByName("2409:8900:1::10"),
        )
        assertEquals(
            setOf("10.141.153.109"),
            filterStableLinkAddresses(addrs, ipv6Disabled = true),
        )
        assertEquals(
            setOf("10.141.153.109", "2409:8900:1:0:0:0:0:10"),
            filterStableLinkAddresses(addrs, ipv6Disabled = false),
        )

        val cellBefore = NetworkIdentity(101L, "rmnet_data0", setOf("10.141.153.109", "2409::1"))
        val cellWithTempV6 = NetworkIdentity(101L, "rmnet_data0", setOf("10.141.153.109", "2409::1", "2409::2"))
        val cellReplacedIp = NetworkIdentity(101L, "rmnet_data0", setOf("10.141.153.200", "2409::1"))

        // Appending a temporary cellular IPv6 SLAAC address must NOT kill active sockets.
        assertFalse(shouldResetConnectionsForNetworkTransition(cellBefore, cellWithTempV6))
        // Replacing an active address MUST reset sockets.
        assertTrue(shouldResetConnectionsForNetworkTransition(cellBefore, cellReplacedIp))
        // Recovering on the exact same PDN/IP after network loss MUST reset stale half-open sockets.
        assertTrue(shouldResetConnectionsForNetworkTransition(cellBefore, cellBefore, hadNetworkLoss = true))
    }

    @Test
    fun f18DefaultDomainResolverHonorsDirectDnsStrategyWithoutDeprecatedRuleStrategy() {
        assertEquals("dns-direct", buildDefaultDomainResolverOption(null))
        assertEquals("dns-direct", buildDefaultDomainResolverOption(""))
        assertEquals(
            mapOf("server" to "dns-direct", "strategy" to "ipv4_only"),
            buildDefaultDomainResolverOption("ipv4_only"),
        )

        // Ensure runtime DNS rules stay compatible with sing-box 1.14 modern query_type rules
        // (never emitting deprecated dns.rules[].strategy).
        val userDirectRule = SingBoxOptions.DNSRule_DefaultOptions().apply {
            domain_suffix = mutableListOf("cn")
            server = "dns-direct"
        }
        val rules = assembleRuntimeDnsRules(
            groupNodeDnsRules = emptyList(),
            directForceDomains = listOf("full:node.example.com"),
            userDnsRules = listOf(userDirectRule),
            enableDnsRouting = true,
            isGlobalMode = false,
            useFakeDns = true,
        )
        assertTrue(rules.none { it.asMap().containsKey("strategy") })
    }

    @Test
    fun f24ShadowsocksSip022PercentEncodedColonUserInfo() {
        val bean = parseShadowsocks("ss://2022-blake3-aes-128-gcm%3A4o4a5S5o6T6u7V7w8X8y9Z%3D%3D@198.51.100.10:8388#SS2022-Node")
        assertEquals("2022-blake3-aes-128-gcm", bean.method)
        assertEquals("4o4a5S5o6T6u7V7w8X8y9Z==", bean.password)
        assertEquals("198.51.100.10", bean.serverAddress)
        assertEquals(8388, bean.serverPort)
        assertEquals("SS2022-Node", bean.name)
    }

    @Test
    fun f37CertificatePinningFailsClosedOnExternalHysteria1AndCaPinConflict() {
        val extHy1 = HysteriaBean().apply {
            protocolVersion = 1
            protocol = HysteriaBean.PROTOCOL_FAKETCP
            serverAddress = "hy1.example"
            serverPorts = "443"
            pinnedPeerCertificateSha256 = validPinHex
            applyDefaultValues()
        }
        assertThrows(IllegalStateException::class.java) {
            extHy1.buildHysteria1Config(10808, null)
        }

        val conflictHy1 = HysteriaBean().apply {
            protocolVersion = 1
            protocol = HysteriaBean.PROTOCOL_UDP
            serverAddress = "hy1.example"
            serverPorts = "443"
            caText = samplePem
            pinnedPeerCertificateSha256 = validPinHex
            applyDefaultValues()
        }
        assertThrows(IllegalStateException::class.java) {
            buildSingBoxOutboundHysteriaBean(conflictHy1, globalAllowInsecure = false)
        }

        val conflictHy2 = HysteriaBean().apply {
            protocolVersion = 2
            protocol = HysteriaBean.PROTOCOL_UDP
            serverAddress = "hy2.example"
            serverPorts = "443"
            caText = samplePem
            pinnedPeerCertificateSha256 = validPinHex
            applyDefaultValues()
        }
        assertThrows(IllegalStateException::class.java) {
            buildSingBoxOutboundHysteriaBean(conflictHy2, globalAllowInsecure = false)
        }

        val conflictV2Ray = VMessBean().apply {
            alterId = -1
            serverAddress = "vless.example"
            serverPort = 443
            uuid = "11111111-1111-1111-1111-111111111111"
            security = "tls"
            certificates = samplePem
            pinnedPeerCertificateSha256 = validPinHex
            applyDefaultValues()
        }
        assertThrows(IllegalStateException::class.java) {
            buildSingBoxOutboundTLS(conflictV2Ray, globalAllowInsecure = false)
        }

        val conflictTuic = TuicBean().apply {
            protocolVersion = 5
            serverAddress = "tuic.example"
            serverPort = 443
            uuid = "11111111-1111-1111-1111-111111111111"
            token = "secret"
            caText = samplePem
            pinnedPeerCertificateSha256 = validPinHex
            applyDefaultValues()
        }
        assertThrows(IllegalStateException::class.java) {
            buildSingBoxOutboundTuicBean(conflictTuic, globalAllowInsecure = false)
        }
    }
}
