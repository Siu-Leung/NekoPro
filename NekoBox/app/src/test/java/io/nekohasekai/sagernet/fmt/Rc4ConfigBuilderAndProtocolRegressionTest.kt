package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildSingBoxOutboundHysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.hysteria.resolveHysteria1ServerEndpoint
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.masque.parseMasque
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.socks.parseSOCKS
import io.nekohasekai.sagernet.fmt.socks.toV2rayN
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStreamSettings
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundTLS
import io.nekohasekai.sagernet.fmt.v2ray.isTLS
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.fmt.v2ray.parseV2RayN
import io.nekohasekai.sagernet.fmt.wireguard.parseWireGuardLink
import io.nekohasekai.sagernet.group.RawUpdater
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.SingBoxDnsServerParser
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.toUri
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.utils.Util
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Rc4ConfigBuilderAndProtocolRegressionTest {

    @Test
    fun ruleEditorRejectsPartlyInvalidPortFiltersWithoutChangingLegacyRules() {
        for (bad in listOf("80, abc", "443, 0-10", "65536, :443", "1:2:3, 53", "65535, 5000-1000")) {
            assertTrue("Legacy runtime keeps reading the valid subset: $bad", parseRulePortFilter(bad).valid)
            assertFalse("Editor must reject a mixed list: $bad", parseRulePortFilter(bad, strict = true).valid)
        }
        val valid = parseRulePortFilter("80, :443, 2000:, 5000-6000", strict = true)
        assertTrue(valid.valid)
        assertEquals(listOf(80), valid.ports)
        assertEquals(listOf(":443", "2000:", "5000:6000"), valid.portRanges)
        assertTrue(parseRulePortFilter("", strict = true).valid)
    }

    @Test
    fun configBuilderPortFilterValidationAndHijackDnsScoping() {
        val empty = parseRulePortFilter("   ")
        assertTrue(empty.valid)
        assertNull(empty.ports)
        assertNull(empty.portRanges)

        val valid = parseRulePortFilter("80, 443, 1000-2000, 8000:8080")
        assertTrue(valid.valid)
        assertEquals(listOf(80, 443), valid.ports)
        assertEquals(listOf("1000:2000", "8000:8080"), valid.portRanges)

        val singleOnly = parseRulePortFilter("443")
        assertTrue(singleOnly.valid)
        assertEquals(listOf(443), singleOnly.ports)
        assertNull(singleOnly.portRanges)

        // All invalid entries -> valid = false (so rule is skipped instead of matching all ports)
        for (bad in listOf("0", "65536", "abc", "5000-1000", "0-10", "10:70000", "1:2:3")) {
            val res = parseRulePortFilter(bad)
            assertFalse("Expected invalid port filter for '$bad'", res.valid)
            assertNull(res.ports)
            assertNull(res.portRanges)
        }

        // Both hijack-dns rules MUST be scoped to tun-in and mixed-in
        val hijackRules = buildHijackDnsRouteRules()
        assertEquals(2, hijackRules.size)
        hijackRules.forEach { rule ->
            assertEquals("hijack-dns", rule.action)
            assertEquals(listOf("tun-in", TAG_MIXED), rule.inbound)
        }
        assertEquals(listOf(53), hijackRules[0].port)
        assertEquals(listOf("dns"), hijackRules[1].protocol)
    }

    @Test
    fun configBuilderTagCollisionDuplicateHopEndpointsAndFullConfigRejection() {
        // Custom tag extraction scans +outbounds / outbounds+ / +endpoints / endpoints+
        val customJson = """
            {
              "+outbounds": [{"type": "socks", "tag": "pre-out"}],
              "outbounds+": [{"type": "socks", "tag": "app-out"}],
              "+endpoints": [{"type": "wireguard", "tag": "pre-ep"}],
              "endpoints+": [{"type": "tailscale", "tag": "app-ep"}]
            }
        """.trimIndent()
        val tags = extractCustomOutboundTags(customJson)
        assertEquals(setOf("pre-out", "app-out", "pre-ep", "app-ep"), tags)

        assertTrue(isEndpointCustomType("wireguard"))
        assertTrue(isEndpointCustomType("tailscale"))
        assertTrue(isEndpointCustomType("TAILSCALE"))
        assertFalse(isEndpointCustomType("socks"))

        // Duplicate-hop tags include index so they never self-loop, and global tag uses allocator
        val allocator = SelectorTagAllocator(listOf("g-10", "c-5-1-10"))
        val hop0 = resolveChainHopOutboundTag(
            chainId = 5L,
            index = 0,
            lastIndex = 2,
            hopEntityId = 10L,
            hopDisplayName = "NodeA",
            rootEntityDisplayName = "DupChain",
            buildSelector = false,
            globalOutbounds = emptyMap(),
            selectorCandidateTags = emptyList(),
            allocator = allocator,
        )
        val hop1 = resolveChainHopOutboundTag(
            chainId = 5L,
            index = 1,
            lastIndex = 2,
            hopEntityId = 10L,
            hopDisplayName = "NodeA",
            rootEntityDisplayName = "DupChain",
            buildSelector = false,
            globalOutbounds = emptyMap(),
            selectorCandidateTags = emptyList(),
            allocator = allocator,
        )
        val hop2 = resolveChainHopOutboundTag(
            chainId = 5L,
            index = 2,
            lastIndex = 2,
            hopEntityId = 10L,
            hopDisplayName = "NodeA",
            rootEntityDisplayName = "DupChain",
            buildSelector = false,
            globalOutbounds = emptyMap(),
            selectorCandidateTags = emptyList(),
            allocator = allocator,
        )
        assertEquals("c-5-0-10", hop0.tagOut)
        assertEquals("c-5-1-10-1", hop1.tagOut)
        assertEquals("g-10-1", hop2.tagOut)
        assertEquals(3, setOf(hop0.tagOut, hop1.tagOut, hop2.tagOut).size)

        // Snapshot/restore rolls back broken chain tag & DNS plan allocations atomically
        val snap = allocator.snapshot()
        assertEquals("TempTag", allocator.allocate("TempTag"))
        allocator.restore(snap)
        assertEquals("TempTag", allocator.allocate("TempTag"))

        val dnsPlan = GroupNodeDnsPlan()
        val dnsSnap = dnsPlan.snapshot()
        dnsPlan.bind(groupId = 99L, addresses = listOf("https://1.1.1.1/dns-query"), nodeAddress = "broken.example")
        assertTrue(dnsPlan.servers.isNotEmpty())
        dnsPlan.restore(dnsSnap)
        assertTrue(dnsPlan.servers.isEmpty())

        // Full-config ConfigBean(type == 0) is rejected as a chain hop
        val fullCfgEntity = ProxyEntity(id = 50L, type = ProxyEntity.TYPE_CONFIG).apply {
            putBean(ConfigBean().apply {
                type = 0
                name = "FullConfig"
                config = """{"outbounds":[{"type":"direct","tag":"direct"}]}"""
                initializeDefaultValues()
            })
        }
        val chainWithFullCfg = ProxyEntity(id = 51L, type = ProxyEntity.TYPE_CHAIN).apply {
            putBean(ChainBean().apply {
                name = "BadChain"
                proxies = mutableListOf(50L)
                initializeDefaultValues()
            })
        }
        assertThrows(IllegalStateException::class.java) {
            resolveChainHops(
                root = chainWithFullCfg,
                lookupEntities = { mapOf(50L to fullCfgEntity) },
                onWarning = {},
            )
        }
    }

    @Test
    fun v2raySecurityUppercaseDoesNotDowngradeToPlaintextAndHandlesCsvSniWsEdAndXhttp() {
        val validHex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        assertThrows(IllegalArgumentException::class.java) {
            parseV2Ray(
                "vless://00000000-0000-4000-8000-000000000001@node.example:443?security=TLS&type=http&host=a.example.com,b.example.com&allowInsecure=1&pcs=deadbeef#UpperTLS"
            )
        }
        val vlessUpper = parseV2Ray(
            "vless://00000000-0000-4000-8000-000000000001@node.example:443?security=TLS&type=http&host=a.example.com,b.example.com&allowInsecure=1&pcs=$validHex#UpperTLS"
        ).apply { initializeDefaultValues() }
        assertEquals("tls", vlessUpper.security)
        assertTrue(vlessUpper.isTLS())
        assertEquals("a.example.com", vlessUpper.sni)
        assertFalse("Pinned VLESS URI must force allowInsecure=false", vlessUpper.allowInsecure == true)
        assertNotNull(buildSingBoxOutboundTLS(vlessUpper, globalAllowInsecure = false))

        val realityUpper = parseV2Ray(
            "vless://00000000-0000-4000-8000-000000000001@node.example:443?security=Reality&pbk=pubKey123&sni=www.example.com#UpperReality"
        ).apply { initializeDefaultValues() }
        assertEquals("tls", realityUpper.security)
        assertEquals("pubKey123", realityUpper.realityPubKey)

        // parseV2RayN uppercase TLS
        val v2rayNJson = """{"v":"2","ps":"VN","add":"node.example","port":"443","id":"00000000-0000-4000-8000-000000000001","aid":"0","net":"ws","host":"h1.example,h2.example","path":"/ws?v=1&ed=2048","tls":"TLS"}"""
        val v2rayNBean = parseV2RayN("vmess://" + Util.b64EncodeOneLine(v2rayNJson.toByteArray(Charsets.UTF_8))).apply { initializeDefaultValues() }
        assertTrue(v2rayNBean.isTLS())
        assertEquals("h1.example", v2rayNBean.sni)
        val wsTransport = buildSingBoxOutboundStreamSettings(v2rayNBean) as SingBoxOptions.V2RayTransportOptions_WebsocketOptions
        assertEquals("/ws?v=1", wsTransport.path)
        assertEquals(2048, wsTransport.max_early_data)
        assertEquals("Sec-WebSocket-Protocol", wsTransport.early_data_header_name)

        // Trojan peer must not overwrite explicit sni
        val trojan = parseTrojan("trojan://secret@node.example:443?sni=explicit.example&peer=fallback.example")
        assertEquals("explicit.example", trojan.sni)

        // Non-VLESS xhttp must fail fast
        val vmessXhttp = VMessBean().apply {
            alterId = 0
            serverAddress = "node.example"
            serverPort = 443
            uuid = "00000000-0000-4000-8000-000000000001"
            type = "xhttp"
            initializeDefaultValues()
        }
        assertThrows(IllegalArgumentException::class.java) {
            buildSingBoxOutboundStandardV2RayBean(vmessXhttp, globalAllowInsecure = false)
        }
        val trojanXhttp = TrojanBean().apply {
            serverAddress = "node.example"
            serverPort = 443
            password = "pw"
            type = "xhttp"
            initializeDefaultValues()
        }
        assertThrows(IllegalArgumentException::class.java) {
            buildSingBoxOutboundStandardV2RayBean(trojanXhttp, globalAllowInsecure = false)
        }
    }

    @Test
    fun hysteriaSyncsPortUsesMappedAddressValidatesRangeAndGuardsPinInsecure() {
        val validHex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        assertThrows(IllegalArgumentException::class.java) {
            parseHysteria2("hy2://pw@hy.example:8443?pinSHA256=abcdef&insecure=1&mport=20000-20100")
        }
        val hy2Pinned = parseHysteria2("hy2://pw@hy.example:8443?pinSHA256=$validHex&insecure=1&mport=20000-20100")
        assertEquals(20000, hy2Pinned.serverPort)
        assertFalse("Valid pinSHA256 must force allowInsecure=false", hy2Pinned.allowInsecure == true)

        // Mapped wechat-video Hysteria1 config emits finalAddress:finalPort instead of bypassing chain
        val hy1Mapped = HysteriaBean().apply {
            protocolVersion = 1
            protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
            serverAddress = "remote.example"
            serverPorts = "10000"
            initializeDefaultValues()
            finalAddress = LOCALHOST
            finalPort = 54321
        }
        assertEquals("127.0.0.1:54321", hy1Mapped.resolveHysteria1ServerEndpoint())
        val hy1Unmapped = HysteriaBean().apply {
            protocolVersion = 1
            protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
            serverAddress = "remote.example"
            serverPorts = "10000-10100"
            initializeDefaultValues()
            finalAddress = "remote.example"
            finalPort = 10000
        }
        assertEquals("remote.example:10000-10100", hy1Unmapped.resolveHysteria1ServerEndpoint())

        // Invalid single port and invalid hop port range rejected
        val invalidSingle = HysteriaBean().apply {
            protocolVersion = 2
            serverAddress = "hy.example"
            serverPorts = "70000"
            authPayload = "pw"
            initializeDefaultValues()
        }
        assertThrows(IllegalArgumentException::class.java) {
            buildSingBoxOutboundHysteriaBean(invalidSingle, globalAllowInsecure = false)
        }

        val invalidRange = HysteriaBean().apply {
            protocolVersion = 2
            serverAddress = "hy.example"
            serverPorts = "5000-1000"
            authPayload = "pw"
            initializeDefaultValues()
        }
        assertThrows(IllegalArgumentException::class.java) {
            buildSingBoxOutboundHysteriaBean(invalidRange, globalAllowInsecure = false)
        }
    }

    @Test
    fun socksV2rayNRoundTripAndDefaultPort1080() {
        val original = SOCKSBean().apply {
            serverAddress = "socks.example"
            serverPort = 1088
            username = "alice"
            password = "p@ss:1"
            name = "My Socks"
            initializeDefaultValues()
        }
        val v2rayNUri = original.toV2rayN()
        val parsed = parseSOCKS(v2rayNUri)
        assertEquals("socks.example", parsed.serverAddress)
        assertEquals(1088, parsed.serverPort)
        assertEquals("alice", parsed.username)
        assertEquals("p@ss:1", parsed.password)
        assertEquals("My Socks", parsed.name)

        // Default port when omitted is 1080, not HTTP 80
        assertEquals(1080, parseSOCKS("socks5://1.2.3.4").serverPort)
        assertEquals(80, parseSOCKS("socks5://1.2.3.4:80").serverPort)
    }

    @Test
    fun masqueWireGuardAnyTlsAndDnsParserEdgeCases() {
        // MASQUE restores '+' in Base64 keys
        val masque = parseMasque(
            "masque://162.159.198.1:443?private_key=ab+cd/ef=&public_key=gh+ij/kl=#M1"
        )
        assertEquals("ab+cd/ef=", masque.privateKey)
        assertEquals("gh+ij/kl=", masque.publicKey)

        // WireGuard restores '+' in Base64 reserved token
        val wg = parseWireGuardLink(
            "wg://priv+Key/1=@198.51.100.10:51820?publickey=pub+Key/2=&reserved=ab+c"
        )
        assertEquals("priv+Key/1=", wg.privateKey)
        assertEquals("pub+Key/2=", wg.peerPublicKey)
        assertEquals("ab+c", wg.reserved)

        // AnyTLS toUri preserves custom PEM and ECH via universal link
        val anyTlsPem = AnyTLSBean().apply {
            serverAddress = "any.example"
            serverPort = 443
            password = "pw"
            certificates = "-----BEGIN CERTIFICATE-----\nAAA\n-----END CERTIFICATE-----"
            initializeDefaultValues()
        }
        assertTrue(anyTlsPem.toUri().startsWith("sn://"))

        val anyTlsEch = AnyTLSBean().apply {
            serverAddress = "any.example"
            serverPort = 443
            password = "pw"
            echConfig = "-----BEGIN ECH CONFIGS-----\nAAA\n-----END ECH CONFIGS-----"
            initializeDefaultValues()
        }
        assertTrue(anyTlsEch.toUri().startsWith("sn://"))

        // SingBoxDnsServerParser rejects out-of-range ports even when strict = false
        assertThrows(IllegalArgumentException::class.java) {
            SingBoxDnsServerParser.parse("udp://1.1.1.1:0", "dns-bad")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingBoxDnsServerParser.parse("udp://1.1.1.1:70000", "dns-bad")
        }
        // Userinfo with '@' does not break IPv6 bracketing
        val withUserInfo = SingBoxDnsServerParser.parse("https://user:pass@dns.example:8443/dns-query", "dns-auth")
        assertEquals("dns.example", withUserInfo.server)
        assertEquals(8443, withUserInfo.server_port)
    }

    @Test
    fun rawUpdaterHandlesEchPemTuicV5SsPluginBandwidthSmuxAnyTlsIdleAndSingBoxEndpoints() = runBlocking {
        val yaml = """
            proxies:
              - name: VLESS-ECH
                type: vless
                server: vless.example
                port: 443
                uuid: 00000000-0000-4000-8000-000000000001
                tls: true
                smux:
                  enabled: true
                  protocol: yamux
                  max-streams: 4
                ech-opts:
                  enable: true
                  config: AEj+DQBFAgAgACBf1234567890
              - name: TUIC-V5-EmptyToken
                type: tuic
                server: tuic.example
                port: 443
                uuid: 00000000-0000-4000-8000-000000000002
                password: real-v5-password
                token: ""
              - name: SS-UoT
                type: ss
                server: ss.example
                port: 8388
                cipher: aes-256-gcm
                password: pw
                udp-over-tcp: true
              - name: SS-UnsupportedPlugin
                type: ss
                server: ss2.example
                port: 8388
                cipher: aes-256-gcm
                password: pw
                plugin: shadow-tls
              - name: HY2-Bandwidth
                type: hysteria2
                server: hy2.example
                port: 443
                password: pw
                up: 100Mbps
                down: 1 Gbps
              - name: AnyTLS-Idle
                type: anytls
                server: any.example
                port: 443
                password: pw
                idle-session-check-interval: 30
                idle-session-timeout: 60s
                min-idle-session: 2
                ech-opts:
                  enable: true
                  config: AAAA
        """.trimIndent()

        val parsed = RawUpdater.parseSubscription(yaml)!!
        // SS-UnsupportedPlugin is skipped cleanly (5 supported entries parsed)
        assertEquals(5, parsed.size)

        val vless = parsed[0] as VMessBean
        assertEquals(2, vless.muxType) // yamux
        assertTrue(vless.echConfig!!.startsWith("-----BEGIN ECH CONFIGS-----\n"))
        assertTrue(vless.echConfig!!.endsWith("\n-----END ECH CONFIGS-----"))

        val tuic = parsed[1] as TuicBean
        assertEquals(5, tuic.protocolVersion)
        assertEquals("real-v5-password", tuic.token)

        val ss = parsed[2] as ShadowsocksBean
        assertEquals(true, ss.sUoT)

        val hy2 = parsed[3] as HysteriaBean
        assertEquals(100, hy2.uploadMbps)
        assertEquals(1000, hy2.downloadMbps)

        val anyTls = parsed[4] as AnyTLSBean
        assertEquals("30s", anyTls.idleSessionCheckInterval)
        assertEquals("60s", anyTls.idleSessionTimeout)
        assertEquals(2, anyTls.minIdleSession)
        assertTrue(anyTls.echConfig!!.startsWith("-----BEGIN ECH CONFIGS-----\n"))

        // sing-box 1.14 JSON import with endpoints (wireguard + tailscale)
        val singBoxJson = """
            {
              "outbounds": [
                {"type": "direct", "tag": "direct"}
              ],
              "endpoints": [
                {"type": "wireguard", "tag": "wg-ep", "address": ["10.0.0.2/32"]},
                {"type": "tailscale", "tag": "ts-ep"}
              ]
            }
        """.trimIndent()
        val importedEndpoints = RawUpdater.parseSubscription(singBoxJson)!!
        assertEquals(2, importedEndpoints.size)
        assertEquals("wg-ep", importedEndpoints[0].name)
        assertEquals("ts-ep", importedEndpoints[1].name)
    }
}
