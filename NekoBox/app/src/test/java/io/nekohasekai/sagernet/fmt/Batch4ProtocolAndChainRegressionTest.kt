package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.hysteria.toUri as hysteriaToUri
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.juicity.parseJuicity
import io.nekohasekai.sagernet.fmt.masque.buildSingBoxOutboundMasqueBean
import io.nekohasekai.sagernet.fmt.masque.parseMasque
import io.nekohasekai.sagernet.fmt.mieru.parseMieruLinks
import io.nekohasekai.sagernet.fmt.naive.parseNaive
import io.nekohasekai.sagernet.fmt.naive.toUri as naiveToUri
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.socks.parseSOCKS
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGo
import io.nekohasekai.sagernet.fmt.tuic.parseTuic
import io.nekohasekai.sagernet.fmt.tuic.toUri as tuicToUri
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.fmt.v2ray.toUriVMessVLESSTrojan
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.fmt.wireguard.parseWireGuardLink
import io.nekohasekai.sagernet.ktx.linkBuilder
import io.nekohasekai.sagernet.ktx.toLink
import io.nekohasekai.sagernet.ktx.urlSafe
import moe.matsuri.nb4a.proxy.anytls.parseAnytls
import moe.matsuri.nb4a.proxy.snell.parseSnell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Batch4ProtocolAndChainRegressionTest {

    @Test
    fun toLinkAppendsDefaultPortOnlyInAuthorityWithoutMutatingCredentialsQueryOrFragment() {
        val trickySecret = "p@ss:14514:secret"
        val trickyQuery = "https://target.example:14514/path"
        val trickyFragment = "Node:14514"

        val built = linkBuilder()
            .username(trickySecret)
            .host("edge.example.com")
            .port(443)
            .addQueryParameter("uri", trickyQuery)
            .encodedFragment(trickyFragment.urlSafe())
            .toLink("trojan")

        assertTrue(built.startsWith("trojan://"))
        assertTrue(built.contains("@edge.example.com:443/"))
        val parsedBack = parseTrojan(built)
        assertEquals(trickySecret, parsedBack.password)
        assertEquals("edge.example.com", parsedBack.serverAddress)
        assertEquals(443, parsedBack.serverPort)
        assertEquals(trickyFragment, parsedBack.name)

        // IPv6 host on default port 443
        val ipv6Built = linkBuilder()
            .username("uuid-14514")
            .host("[2001:db8::14514]")
            .port(443)
            .toLink("vless")
        assertEquals("vless://uuid-14514@[2001:db8::14514]:443/", ipv6Built)

        // appendDefaultPort = false omits :443
        val noDefaultPort = linkBuilder()
            .username("alice")
            .password("pw:14514")
            .host("mieru.example.com")
            .port(443)
            .toLink("mierus", appendDefaultPort = false)
        assertFalse(noDefaultPort.contains("mieru.example.com:443"))
        assertTrue(noDefaultPort.contains("pw%3A14514@mieru.example.com/"))
    }

    @Test
    fun vlessPacketEncodingNoneRoundTripsWithoutTurningIntoXudp() {
        val noneLink =
            "vless://00000000-0000-0000-0000-000000000001@example.test:443?type=tcp&security=tls&packetEncoding=none#VLESS-None"
        val parsedNone = parseV2Ray(noneLink).apply { initializeDefaultValues() }
        assertEquals(0, parsedNone.packetEncoding)

        val exportedNone = parsedNone.toUriVMessVLESSTrojan(isTrojan = false)
        assertTrue("Expected packetEncoding=none in $exportedNone", exportedNone.contains("packetEncoding=none"))

        val reparsedNone = parseV2Ray(exportedNone).apply { initializeDefaultValues() }
        assertEquals(0, reparsedNone.packetEncoding)

        // Unspecified packetEncoding on VLESS still defaults to XUDP (2)
        val defaultLink =
            "vless://00000000-0000-0000-0000-000000000001@example.test:443?type=tcp&security=tls#VLESS-Default"
        val parsedDefault = parseV2Ray(defaultLink).apply { initializeDefaultValues() }
        assertEquals(2, parsedDefault.packetEncoding)

        // Trojan with packetEncoding == 0 omits packetEncoding query parameter
        val trojan = parseTrojan("trojan://secret@example.test:443?security=tls#Trojan").apply {
            initializeDefaultValues()
        }
        assertEquals(0, trojan.packetEncoding)
        assertFalse(trojan.toUriVMessVLESSTrojan(isTrojan = true).contains("packetEncoding="))
    }

    @Test
    fun trojanAndTrojanGoPreserveColonsInsidePasswords() {
        val trojanMidColon = parseTrojan("TROJAN://part1:part2:part3@trojan.example.test:443?sni=trojan.example.test")
        assertEquals("part1:part2:part3", trojanMidColon.password)

        val trojanTrailingColon = parseTrojan("trojan://trailing:@trojan.example.test:443")
        assertEquals("trailing:", trojanTrailingColon.password)

        val trojanGoColon = parseTrojanGo("TROJAN-GO://alpha:beta@go.example.test:443?type=ws&path=%2Fws")
        assertEquals("alpha:beta", trojanGoColon.password)
    }

    @Test
    fun allProxyParsersAcceptUppercaseSchemesAndEnforceQuicTcpPingRules() {
        assertEquals(true, parseV2Ray("VLESS://00000000-0000-0000-0000-000000000001@example.test:443?type=tcp").isVLESS)
        assertEquals(SOCKSBean.PROTOCOL_SOCKS4, parseSOCKS("SOCKS4://1.2.3.4:1080").protocol)
        assertEquals(SOCKSBean.PROTOCOL_SOCKS4A, parseSOCKS("SOCKS4A://1.2.3.4:1080").protocol)
        assertEquals(SOCKSBean.PROTOCOL_SOCKS5, parseSOCKS("SOCKS5://1.2.3.4:1080").protocol)
        assertEquals(1, parseHysteria1("HYSTERIA://example.test:443?auth=pw&upmbps=50&downmbps=100").protocolVersion)
        assertEquals(2, parseHysteria2("HY2://pw@example.test:443").protocolVersion)
        assertEquals(2, parseHysteria2("HYSTERIA2://pw@example.test:443").protocolVersion)
        assertEquals(5, parseTuic("TUIC://00000000-0000-0000-0000-000000000001:tok@example.test:443").protocolVersion)
        assertEquals("example.test", parseJuicity("JUICITY://00000000-0000-0000-0000-000000000001:pw@example.test:443").serverAddress)
        assertEquals("example.test", parseAnytls("ANYTLS://pw@example.test:443").serverAddress)
        assertEquals("TCP", parseMieruLinks("MIERUS://u:p@example.test?port=443&protocol=TCP").single().protocol)
        assertEquals(4, parseSnell("SNELL://psk@example.test:8443?version=4").version)

        val wg = parseWireGuardLink(
            "WG://aB+c/dE=@198.51.100.10:51820?publickey=PubKey+123%2F456%3D&address=172.16.0.2/32&mtu=1400#WG-Upper",
        ).apply { initializeDefaultValues() }
        assertEquals("aB+c/dE=", wg.privateKey)
        assertEquals("PubKey+123/456=", wg.peerPublicKey)
        assertEquals("172.16.0.2/32", wg.localAddress)
        assertEquals(1400, wg.mtu)
        assertEquals("WG-Upper", wg.name)

        // StandardV2RayBean uppercase H2 -> http and QUIC canTCPing == false
        val upperH2 = VMessBean().apply {
            type = "H2"
            initializeDefaultValues()
        }
        assertEquals("http", upperH2.type)
        assertTrue(upperH2.canTCPing())

        val quicV2ray = VMessBean().apply {
            type = "QUIC"
            initializeDefaultValues()
        }
        assertEquals("quic", quicV2ray.type)
        assertFalse(quicV2ray.canTCPing())

        // Naive uppercase scheme, extra-headers '+' preservation, and QUIC canTCPing == false
        val naiveQuic = parseNaive("NAIVE+QUIC://user:pass@example.test:443?extra-headers=X-Token%3A%20Ab%2BCd+Ef%3D%3D")
        assertEquals("quic", naiveQuic.proto)
        assertEquals("X-Token: Ab+Cd+Ef==", naiveQuic.extraHeaders)
        assertFalse(naiveQuic.canTCPing())
        assertEquals("X-Token: Ab+Cd+Ef==", parseNaive(naiveQuic.naiveToUri()).extraHeaders)

        val naiveHttps = parseNaive("NAIVE+HTTPS://user:pass@example.test:443")
        assertEquals("https", naiveHttps.proto)
        assertTrue(naiveHttps.canTCPing())

        // WireGuard non-positive MTU normalized to 1420
        val wgZeroMtu = WireGuardBean().apply {
            mtu = 0
            initializeDefaultValues()
        }
        assertEquals(1420, wgZeroMtu.mtu)
    }

    @Test
    fun hysteriaColonMultiPortMultilineAlpnSnellQueryAtAndMasqueL4ProxyWorkCorrectly() {
        val hy1 = HysteriaBean().apply {
            protocolVersion = 1
            serverAddress = "hy.example.test"
            serverPorts = "20000:20100"
            authPayloadType = HysteriaBean.TYPE_STRING
            authPayload = "secret"
            alpn = "h3\nh3-29"
            initializeDefaultValues()
        }
        val hy1Uri = hy1.hysteriaToUri()
        assertTrue("Expected mport in $hy1Uri", hy1Uri.contains("mport=20000%3A20100") || hy1Uri.contains("mport=20000:20100"))
        assertTrue("Expected comma ALPN in $hy1Uri", hy1Uri.contains("alpn=h3%2Ch3-29") || hy1Uri.contains("alpn=h3,h3-29"))
        assertEquals("20000:20100", parseHysteria1(hy1Uri).serverPorts)

        val tuic = parseTuic("tuic://00000000-0000-0000-0000-000000000001:tok@example.test:443").apply {
            alpn = "h3\nh3-29"
            initializeDefaultValues()
        }
        val tuicUri = tuic.tuicToUri()
        assertEquals("h3,h3-29", parseTuic(tuicUri).alpn)

        // Snell '@' inside query parameters must not append trailing ':' to PSK
        val snell = parseSnell("snell://mypsk@example.test:8443?version=4&obfs=http&obfs-host=edge@cdn.example.test")
        assertEquals("mypsk", snell.psk)

        // MASQUE h3-l4proxy disables UDP on outbound options and bean.network()
        val masqueL4 = parseMasque("MASQUE://privKey@162.159.198.1:443?public_key=pubKey&network=h3-l4proxy").apply {
            initializeDefaultValues()
        }
        assertEquals("tcp", masqueL4.network())
        val masqueOpt = buildSingBoxOutboundMasqueBean(masqueL4, globalAllowInsecure = false)
        assertEquals("h3-l4proxy", masqueOpt.network)
        assertEquals(false, masqueOpt.udp)
    }

    @Test
    fun chainResolutionFailsClosedWhenAnyHopIsMissingInsteadOfShorteningChain() {
        fun socksEntity(id: Long, label: String) = ProxyEntity(id = id, type = ProxyEntity.TYPE_SOCKS).apply {
            putBean(SOCKSBean().apply {
                name = label
                serverAddress = "10.0.0.$id"
                serverPort = 1080
                initializeDefaultValues()
            })
        }

        val hop1 = socksEntity(101L, "Entry-Hop")
        val hop2 = socksEntity(102L, "Exit-Hop")
        val front = socksEntity(103L, "Front-Hop")
        val landing = socksEntity(104L, "Landing-Hop")

        val validChain = ProxyEntity(id = 200L, type = ProxyEntity.TYPE_CHAIN).apply {
            putBean(ChainBean().apply {
                name = "Two-Hop-Chain"
                proxies = mutableListOf(101L, 102L)
                initializeDefaultValues()
            })
        }

        val db = mapOf(
            101L to hop1,
            102L to hop2,
            103L to front,
            104L to landing,
            200L to validChain,
        )

        val resolved = resolveChainHops(
            root = validChain,
            lookupEntities = { ids -> ids.mapNotNull { id -> db[id]?.let { id to it } }.toMap() },
            frontProxy = front,
            landingProxy = landing,
            onWarning = {},
        )
        // Expected order in sing-box chain builder (index 0 = final exit, lastIndex = global entry):
        // [Landing-Hop (104), Exit-Hop (102), Entry-Hop (101), Front-Hop (103)]
        assertEquals(listOf(104L, 102L, 101L, 103L), resolved.map { it.id })

        // Now simulate hop 101L being deleted from DB while ChainBean still references [101L, 102L]
        val dbAfterDelete = db - 101L
        val err = runCatching {
            resolveChainHops(
                root = validChain,
                lookupEntities = { ids -> ids.mapNotNull { id -> dbAfterDelete[id]?.let { id to it } }.toMap() },
                onWarning = {},
            )
        }.exceptionOrNull()
        assertTrue("Expected missing hop error, got $err", err is IllegalStateException)
        assertTrue(err!!.message!!.contains("missing hop #101"))

        // Empty chain also fails closed
        val emptyChain = ProxyEntity(id = 201L, type = ProxyEntity.TYPE_CHAIN).apply {
            putBean(ChainBean().apply {
                name = "Empty-Chain"
                proxies = mutableListOf()
                initializeDefaultValues()
            })
        }
        val emptyErr = runCatching {
            resolveChainHops(
                root = emptyChain,
                lookupEntities = { emptyMap() },
                onWarning = {},
            )
        }.exceptionOrNull()
        assertTrue(emptyErr is IllegalStateException)
    }
}
