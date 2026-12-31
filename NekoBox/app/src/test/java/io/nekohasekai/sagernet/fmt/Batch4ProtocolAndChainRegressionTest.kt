package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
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
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.ssh.buildSingBoxOutboundSSHBean
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGo
import io.nekohasekai.sagernet.fmt.tuic.parseTuic
import io.nekohasekai.sagernet.fmt.tuic.toUri as tuicToUri
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.fmt.v2ray.toUriVMessVLESSTrojan
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.fmt.wireguard.parseWireGuardLink
import io.nekohasekai.sagernet.ktx.linkBuilder
import io.nekohasekai.sagernet.ktx.toLink
import io.nekohasekai.sagernet.ktx.urlSafe
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.proxy.anytls.parseAnytls
import moe.matsuri.nb4a.proxy.snell.parseSnell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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
            .host("2001:db8::4514")
            .port(443)
            .toLink("vless")
        assertEquals("vless://uuid-14514@[2001:db8::4514]:443/", ipv6Built)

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

    @Test
    fun nestedChainsPreserveForwardHopOrderAndFailClosedOnCyclesAndMissingGroupProxies() {
        fun socksEntity(id: Long, label: String) = ProxyEntity(id = id, type = ProxyEntity.TYPE_SOCKS).apply {
            putBean(SOCKSBean().apply {
                name = label
                serverAddress = "10.10.0.$id"
                serverPort = 1080
                initializeDefaultValues()
            })
        }

        fun chainEntity(id: Long, label: String, hops: List<Long>) = ProxyEntity(id = id, type = ProxyEntity.TYPE_CHAIN).apply {
            putBean(ChainBean().apply {
                name = label
                proxies = hops.toMutableList()
                initializeDefaultValues()
            })
        }

        val a = socksEntity(1L, "A")
        val b = socksEntity(2L, "B")
        val c = socksEntity(3L, "C")
        val d = socksEntity(4L, "D")
        val f1 = socksEntity(11L, "F1")
        val f2 = socksEntity(12L, "F2")
        val l1 = socksEntity(21L, "L1")
        val l2 = socksEntity(22L, "L2")

        // 1. 2-level nested chain: [Inner(A -> B), C] -> forward [A, B, C] -> buildChain [C, B, A]
        val innerAB = chainEntity(100L, "Inner-AB", listOf(1L, 2L))
        val outerLeft = chainEntity(101L, "Outer-Left", listOf(100L, 3L))
        // 2. 2-level nested chain: [A, Inner(B -> C)] -> forward [A, B, C] -> buildChain [C, B, A]
        val innerBC = chainEntity(102L, "Inner-BC", listOf(2L, 3L))
        val outerRight = chainEntity(103L, "Outer-Right", listOf(1L, 102L))

        // 3. 3-level nested chain combined with chain frontProxy and chain landingProxy:
        // FrontChain(F1->F2) -> Root(D -> L2(InnerAB(A->B) -> C)) -> LandingChain(L1->L2)
        // Full forward: [F1, F2, D, A, B, C, L1, L2]
        // Single-reversed buildChain order: [L2, L1, C, B, A, D, F2, F1]
        val level2ABC = chainEntity(200L, "Level2-ABC", listOf(100L, 3L))
        val root3Level = chainEntity(201L, "Root-DABC", listOf(4L, 200L))
        val frontChain = chainEntity(300L, "Front-Chain", listOf(11L, 12L))
        val landingChain = chainEntity(301L, "Landing-Chain", listOf(21L, 22L))

        val db = listOf(
            a, b, c, d, f1, f2, l1, l2,
            innerAB, outerLeft, innerBC, outerRight,
            level2ABC, root3Level, frontChain, landingChain,
        ).associateBy { it.id }
        val lookup: (List<Long>) -> Map<Long, ProxyEntity> = { ids ->
            ids.mapNotNull { id -> db[id]?.let { id to it } }.toMap()
        }

        assertEquals(
            listOf(3L, 2L, 1L),
            resolveChainHops(root = outerLeft, lookupEntities = lookup, onWarning = {}).map { it.id },
        )
        assertEquals(
            listOf(3L, 2L, 1L),
            resolveChainHops(root = outerRight, lookupEntities = lookup, onWarning = {}).map { it.id },
        )
        assertEquals(
            listOf(22L, 21L, 3L, 2L, 1L, 4L, 12L, 11L),
            resolveChainHops(
                root = root3Level,
                lookupEntities = lookup,
                frontProxyId = 300L,
                landingProxyId = 301L,
                onWarning = {},
            ).map { it.id },
        )

        // 4. Self-id frontProxyId == root.id and landingProxyId == root.id are skipped cleanly
        assertEquals(
            listOf(1L),
            resolveChainHops(
                root = a,
                lookupEntities = lookup,
                frontProxyId = a.id,
                landingProxyId = a.id,
                onWarning = {},
            ).map { it.id },
        )

        // 5. Missing configured frontProxyId throws IllegalStateException (fail-closed)
        val missingFrontErr = runCatching {
            resolveChainHops(
                root = a,
                lookupEntities = lookup,
                frontProxyId = 9999L,
                onWarning = {},
            )
        }.exceptionOrNull()
        assertTrue("Expected missing frontProxy error, got $missingFrontErr", missingFrontErr is IllegalStateException)
        assertTrue(missingFrontErr!!.message!!.contains("frontProxy #9999"))

        // 6. Missing configured landingProxyId throws IllegalStateException (fail-closed)
        val missingLandingErr = runCatching {
            resolveChainHops(
                root = a,
                lookupEntities = lookup,
                landingProxyId = 8888L,
                onWarning = {},
            )
        }.exceptionOrNull()
        assertTrue("Expected missing landingProxy error, got $missingLandingErr", missingLandingErr is IllegalStateException)
        assertTrue(missingLandingErr!!.message!!.contains("landingProxy #8888"))

        // 7. Nested cycle throws IllegalStateException (fail-closed)
        val cycleA = chainEntity(900L, "Cycle-A", listOf(1L, 901L))
        val cycleB = chainEntity(901L, "Cycle-B", listOf(2L, 900L))
        val cycleDb = db + (900L to cycleA) + (901L to cycleB)
        val cycleErr = runCatching {
            resolveChainHops(
                root = cycleA,
                lookupEntities = { ids -> ids.mapNotNull { id -> cycleDb[id]?.let { id to it } }.toMap() },
                onWarning = {},
            )
        }.exceptionOrNull()
        assertTrue("Expected cycle IllegalStateException, got $cycleErr", cycleErr is IllegalStateException)
        assertTrue(cycleErr!!.message!!.contains("Detected proxy chain cycle"))
    }

    @Test
    fun vlessXhttpEmitsPacketEncodingNoneWhileNativeSingBoxVlessAndVmessKeepEmptyString() {
        val xhttpNone = VMessBean().apply {
            alterId = -1 // VLESS
            serverAddress = "xhttp.example.test"
            serverPort = 443
            uuid = "00000000-0000-4000-8000-000000000001"
            type = "xhttp"
            security = "tls"
            packetEncoding = 0
            initializeDefaultValues()
        }
        val xhttpNoneOut = buildSingBoxOutboundStandardV2RayBean(
            xhttpNone,
            globalAllowInsecure = false,
        ) as SingBoxOptions.Outbound_VLESSXHTTPOptions
        assertEquals("none", xhttpNoneOut.packet_encoding)

        val xhttpXudp = xhttpNone.clone().apply { packetEncoding = 2 }
        val xhttpXudpOut = buildSingBoxOutboundStandardV2RayBean(
            xhttpXudp,
            globalAllowInsecure = false,
        ) as SingBoxOptions.Outbound_VLESSXHTTPOptions
        assertEquals("xudp", xhttpXudpOut.packet_encoding)

        // VLESS Encryption over TCP also bridges to Mihomo Outbound_VLESSXHTTPOptions -> "none"
        val tcpEncryptedNone = VMessBean().apply {
            alterId = -1
            serverAddress = "enc.example.test"
            serverPort = 443
            uuid = "00000000-0000-4000-8000-000000000001"
            type = "tcp"
            vlessEncryption = "mlkem768x25519plus.native.0rtt.testkey"
            packetEncoding = 0
            initializeDefaultValues()
        }
        val tcpEncryptedOut = buildSingBoxOutboundStandardV2RayBean(
            tcpEncryptedNone,
            globalAllowInsecure = false,
        ) as SingBoxOptions.Outbound_VLESSXHTTPOptions
        assertEquals("none", tcpEncryptedOut.packet_encoding)

        // Native sing-box Outbound_VLESSOptions rejects "none" and MUST keep "" for disabled packet encoding
        val nativeVlessNone = VMessBean().apply {
            alterId = -1
            serverAddress = "ws.example.test"
            serverPort = 443
            uuid = "00000000-0000-4000-8000-000000000001"
            type = "ws"
            security = "tls"
            packetEncoding = 0
            initializeDefaultValues()
        }
        val nativeVlessOut = buildSingBoxOutboundStandardV2RayBean(
            nativeVlessNone,
            globalAllowInsecure = false,
        ) as SingBoxOptions.Outbound_VLESSOptions
        assertEquals("", nativeVlessOut.packet_encoding)

        // Native sing-box Outbound_VMessOptions also keeps "" for disabled packet encoding
        val nativeVmessNone = VMessBean().apply {
            alterId = 0
            serverAddress = "vmess.example.test"
            serverPort = 443
            uuid = "00000000-0000-4000-8000-000000000001"
            type = "ws"
            security = "tls"
            packetEncoding = 0
            initializeDefaultValues()
        }
        val nativeVmessOut = buildSingBoxOutboundStandardV2RayBean(
            nativeVmessNone,
            globalAllowInsecure = false,
        ) as SingBoxOptions.Outbound_VMessOptions
        assertEquals("", nativeVmessOut.packet_encoding)
    }

    @Test
    fun sshAuthTypeNoneOmitsPreviouslySavedPasswordAndPrivateKey() {
        val noneWithStaleCredentials = SSHBean().apply {
            serverAddress = "ssh.example.test"
            serverPort = 22
            username = "ubuntu"
            authType = SSHBean.AUTH_TYPE_NONE
            publicKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            password = "stale-saved-password"
            privateKey = "-----BEGIN OPENSSH PRIVATE KEY-----\nstale\n-----END OPENSSH PRIVATE KEY-----"
            privateKeyPassphrase = "stale-passphrase"
            initializeDefaultValues()
        }
        val noneOut = buildSingBoxOutboundSSHBean(noneWithStaleCredentials)
        assertNull(noneOut.password)
        assertNull(noneOut.private_key)
        assertNull(noneOut.private_key_passphrase)

        val passwordBean = noneWithStaleCredentials.clone().apply {
            authType = SSHBean.AUTH_TYPE_PASSWORD
            publicKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        }
        val passwordOut = buildSingBoxOutboundSSHBean(passwordBean)
        assertEquals("stale-saved-password", passwordOut.password)
        assertNull(passwordOut.private_key)
        assertNull(passwordOut.private_key_passphrase)

        val keyBean = noneWithStaleCredentials.clone().apply {
            authType = SSHBean.AUTH_TYPE_PRIVATE_KEY
        }
        val keyOut = buildSingBoxOutboundSSHBean(keyBean)
        assertNull(keyOut.password)
        assertEquals(keyBean.privateKey, keyOut.private_key)
        assertEquals("stale-passphrase", keyOut.private_key_passphrase)
    }

    @Test
    fun preservedGroupFrontAndLandingProxyIdsFailClosedAfterReferencedProfileDeletion() {
        fun socksEntity(id: Long, label: String) = ProxyEntity(id = id, groupId = 1L, type = ProxyEntity.TYPE_SOCKS).apply {
            putBean(SOCKSBean().apply {
                name = label
                serverAddress = "10.20.0.$id"
                serverPort = 1080
                initializeDefaultValues()
            })
        }

        val nodeMain = socksEntity(10L, "Main-Node")
        val nodeFront = socksEntity(20L, "Front-Entry")
        val nodeLanding = socksEntity(30L, "Landing-Exit")
        val group = ProxyGroup(
            id = 1L,
            frontProxy = nodeFront.id,
            landingProxy = nodeLanding.id,
        )

        val initialDb = mapOf(
            nodeMain.id to nodeMain,
            nodeFront.id to nodeFront,
            nodeLanding.id to nodeLanding,
        )
        assertEquals(
            listOf(30L, 10L, 20L),
            resolveChainHops(
                root = nodeMain,
                lookupEntities = { ids -> ids.mapNotNull { id -> initialDb[id]?.let { id to it } }.toMap() },
                frontProxyId = group.frontProxy,
                landingProxyId = group.landingProxy,
                onWarning = {},
            ).map { it.id },
        )

        // Delete Front-Entry (20L): group.frontProxy stays 20L (NOT reset to -1L!) -> MUST fail closed
        val dbWithoutFront = initialDb - nodeFront.id
        assertEquals(20L, group.frontProxy)
        val frontDeletedErr = runCatching {
            resolveChainHops(
                root = nodeMain,
                lookupEntities = { ids -> ids.mapNotNull { id -> dbWithoutFront[id]?.let { id to it } }.toMap() },
                frontProxyId = group.frontProxy,
                landingProxyId = group.landingProxy,
                onWarning = {},
            )
        }.exceptionOrNull()
        assertTrue(frontDeletedErr is IllegalStateException)
        assertTrue(frontDeletedErr!!.message!!.contains("frontProxy #20"))

        // Delete Landing-Exit (30L): group.landingProxy stays 30L (NOT reset to -1L!) -> MUST fail closed
        val dbWithoutLanding = initialDb - nodeLanding.id
        assertEquals(30L, group.landingProxy)
        val landingDeletedErr = runCatching {
            resolveChainHops(
                root = nodeMain,
                lookupEntities = { ids -> ids.mapNotNull { id -> dbWithoutLanding[id]?.let { id to it } }.toMap() },
                frontProxyId = group.frontProxy,
                landingProxyId = group.landingProxy,
                onWarning = {},
            )
        }.exceptionOrNull()
        assertTrue(landingDeletedErr is IllegalStateException)
        assertTrue(landingDeletedErr!!.message!!.contains("landingProxy #30"))
    }

    @Test
    fun selectorGroupWithStandaloneNodeAndSingleHopChainsAllocatesDistinctOutboundTags() {
        val allocator = SelectorTagAllocator()
        val globalOutbounds = HashMap<Long, String>()
        val tagMap = LinkedHashMap<Long, String>()

        // 1. Standalone profile A (id = 10L, name = "HK-01") builds first in selector group
        val decisionA = resolveChainHopOutboundTag(
            chainId = 10L,
            index = 0,
            lastIndex = 0,
            hopEntityId = 10L,
            hopDisplayName = "HK-01",
            rootEntityDisplayName = "HK-01",
            buildSelector = true,
            globalOutbounds = globalOutbounds,
            selectorCandidateTags = tagMap.values,
            allocator = allocator,
        )
        assertEquals("HK-01", decisionA.tagOut)
        assertFalse(decisionA.reusedExistingGlobal)
        assertTrue(decisionA.recordInGlobalOutbounds)
        globalOutbounds[10L] = decisionA.tagOut
        tagMap[10L] = decisionA.tagOut

        // 2. Single-hop Chain[A] (id = 20L, name = "Chain-HK") in the SAME selector group:
        // MUST NOT reuse "HK-01" (which is already in tagMap.values) and MUST NOT overwrite globalOutbounds[10L]!
        val decisionChain1 = resolveChainHopOutboundTag(
            chainId = 20L,
            index = 0,
            lastIndex = 0,
            hopEntityId = 10L,
            hopDisplayName = "HK-01",
            rootEntityDisplayName = "Chain-HK",
            buildSelector = true,
            globalOutbounds = globalOutbounds,
            selectorCandidateTags = tagMap.values,
            allocator = allocator,
        )
        assertEquals("Chain-HK", decisionChain1.tagOut)
        assertFalse(decisionChain1.reusedExistingGlobal)
        assertFalse(decisionChain1.recordInGlobalOutbounds)
        assertEquals("HK-01", globalOutbounds[10L])
        tagMap[20L] = decisionChain1.tagOut

        // 3. Another single-hop Chain[A] (id = 21L) whose displayName even collides with "HK-01":
        // still gets a distinct deduplicated selector tag "HK-01-1"!
        val decisionChain2 = resolveChainHopOutboundTag(
            chainId = 21L,
            index = 0,
            lastIndex = 0,
            hopEntityId = 10L,
            hopDisplayName = "HK-01",
            rootEntityDisplayName = "HK-01",
            buildSelector = true,
            globalOutbounds = globalOutbounds,
            selectorCandidateTags = tagMap.values,
            allocator = allocator,
        )
        assertEquals("HK-01-1", decisionChain2.tagOut)
        assertFalse(decisionChain2.reusedExistingGlobal)
        assertFalse(decisionChain2.recordInGlobalOutbounds)
        tagMap[21L] = decisionChain2.tagOut

        // 4. Two-hop Chain[A -> B] (id = 30L, index 0 = exit B, index 1 = entry A):
        // exit B gets selector tag from chain's rootEntityDisplayName "HK-to-JP", while entry A (index = 1 != 0) cleanly reuses "HK-01" as detour!
        val decisionTwoHopExit = resolveChainHopOutboundTag(
            chainId = 30L,
            index = 0,
            lastIndex = 1,
            hopEntityId = 11L,
            hopDisplayName = "JP-Exit",
            rootEntityDisplayName = "HK-to-JP",
            buildSelector = true,
            globalOutbounds = globalOutbounds,
            selectorCandidateTags = tagMap.values,
            allocator = allocator,
        )
        val decisionTwoHopEntry = resolveChainHopOutboundTag(
            chainId = 30L,
            index = 1,
            lastIndex = 1,
            hopEntityId = 10L,
            hopDisplayName = "HK-01",
            rootEntityDisplayName = "HK-to-JP",
            buildSelector = true,
            globalOutbounds = globalOutbounds,
            selectorCandidateTags = tagMap.values,
            allocator = allocator,
        )
        assertEquals("HK-to-JP", decisionTwoHopExit.tagOut)
        assertFalse(decisionTwoHopExit.reusedExistingGlobal)
        assertEquals("HK-01", decisionTwoHopEntry.tagOut)
        assertTrue(decisionTwoHopEntry.reusedExistingGlobal)
        tagMap[30L] = decisionTwoHopExit.tagOut

        // All selector outbounds in TAG_PROXY are strictly unique and tagToProfileId preserves every member!
        val selectorOutbounds = tagMap.values.toList()
        assertEquals(selectorOutbounds.size, selectorOutbounds.distinct().size)
        val tagToProfileId = tagMap.entries.associate { (id, tag) -> tag to id }
        assertEquals(4, tagToProfileId.size)
        assertEquals(10L, tagToProfileId["HK-01"])
        assertEquals(20L, tagToProfileId["Chain-HK"])
        assertEquals(21L, tagToProfileId["HK-01-1"])
        assertEquals(30L, tagToProfileId["HK-to-JP"])
    }

    @Test
    fun computeGroupMetaDigestChangesWhenIsSelectorToggles() {
        val groupSelectorOn = ProxyGroup(
            id = 1L,
            isSelector = true,
            frontProxy = 10L,
            landingProxy = 20L,
        ).apply {
            saveManualNodeDns("https://doh.example/dns-query")
        }
        val groupSelectorOff = groupSelectorOn.copy(isSelector = false)

        val digestOn = computeGroupMetaDigest(groupSelectorOn)
        val digestOff = computeGroupMetaDigest(groupSelectorOff)
        assertTrue(digestOn.isNotEmpty())
        assertTrue(digestOff.isNotEmpty())
        assertNotEquals(digestOn, digestOff)
    }
}
