package io.nekohasekai.sagernet.fmt

import com.esotericsoftware.kryo.io.ByteBufferOutput
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.http.parseHttp
import io.nekohasekai.sagernet.fmt.http.toUri
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1Json
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.hysteria.toUri
import io.nekohasekai.sagernet.fmt.juicity.parseJuicity
import io.nekohasekai.sagernet.fmt.masque.MASQUEBean
import io.nekohasekai.sagernet.fmt.masque.buildSingBoxOutboundMasqueBean
import io.nekohasekai.sagernet.fmt.masque.parseMasque
import io.nekohasekai.sagernet.fmt.masque.toUri
import io.nekohasekai.sagernet.fmt.naive.NaiveBean
import io.nekohasekai.sagernet.fmt.naive.toUri
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.socks.buildSingBoxOutboundSocksBean
import io.nekohasekai.sagernet.fmt.socks.toUri
import io.nekohasekai.sagernet.fmt.socks.toV2rayN
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.ssh.buildSingBoxOutboundSSHBean
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGo
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGoJson
import io.nekohasekai.sagernet.fmt.trojan_go.toUri
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.tuic.buildSingBoxOutboundTuicBean
import io.nekohasekai.sagernet.fmt.tuic.parseTuic
import io.nekohasekai.sagernet.fmt.tuic.toUri
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.isTLS
import io.nekohasekai.sagernet.fmt.v2ray.isVlessVisionFlowCompatible
import io.nekohasekai.sagernet.fmt.v2ray.parseV2RayN
import io.nekohasekai.sagernet.fmt.v2ray.toV2rayN
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.parseProxies
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.buildSingBoxOutboundAnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.canExportStandardUri
import moe.matsuri.nb4a.proxy.anytls.parseAnytls
import moe.matsuri.nb4a.proxy.anytls.toUri
import moe.matsuri.nb4a.utils.Util
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class V154ProtocolAndConfigRegressionTest {

    private val sha256PinHex = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"

    @Test
    fun masqueBeanKryoBackwardCompatibilityAndDnsImportExportOutbound() = runBlocking {
        // Legacy Kryo v1 payload (no udp, no dns)
        val v1Bytes = ByteBufferOutput(256).apply {
            writeInt(1) // MASQUE version 1
            // AbstractBean.serialize
            writeString("162.159.198.1")
            writeInt(443)
            // MASQUE v1 fields
            writeString("priv1")
            writeString("pub1")
            writeString("172.16.0.2/32")
            writeString("")
            writeString("")
            writeString("warp.example")
            writeInt(1280)
            writeString("h3")
            writeString("bbr")
            writeBoolean(false)
            writeBoolean(true) // remoteDnsResolve
            // AbstractBean.serializeToBuffer trailer
            writeInt(1)
            writeString("v1-masque")
            writeString("")
            writeString("")
        }.toBytes()
        val fromV1 = KryoConverters.deserializeStrict(MASQUEBean(), v1Bytes)
        assertEquals("162.159.198.1", fromV1.serverAddress)
        assertEquals("v1-masque", fromV1.name)
        assertEquals(true, fromV1.remoteDnsResolve)
        assertEquals(true, fromV1.udp)
        assertEquals("", fromV1.dns)

        // Legacy Kryo v2 payload (udp = false, no dns)
        val v2Bytes = ByteBufferOutput(256).apply {
            writeInt(2) // MASQUE version 2
            // AbstractBean.serialize
            writeString("162.159.198.2")
            writeInt(443)
            // MASQUE v2 fields
            writeString("priv2")
            writeString("pub2")
            writeString("172.16.0.2/32")
            writeString("")
            writeString("")
            writeString("warp2.example")
            writeInt(1280)
            writeString("h3")
            writeString("bbr")
            writeBoolean(false)
            writeBoolean(false)
            writeBoolean(false) // udp = false
            // AbstractBean.serializeToBuffer trailer
            writeInt(1)
            writeString("v2-masque")
            writeString("")
            writeString("")
        }.toBytes()
        val fromV2 = KryoConverters.deserializeStrict(MASQUEBean(), v2Bytes)
        assertEquals("v2-masque", fromV2.name)
        assertEquals(false, fromV2.udp)
        assertEquals("", fromV2.dns)

        // URI import -> export -> Kryo v3 round-trip -> sing-box outbound
        val parsed = parseMasque(
            "masque://privKey@162.159.198.1:443?public_key=pubKey&dns=1.1.1.1,8.8.8.8&udp=0&remote_dns_resolve=1#M-DNS"
        ).apply { initializeDefaultValues() }
        assertEquals("1.1.1.1\n8.8.8.8", parsed.dns)
        assertEquals(false, parsed.udp)
        val uri = parsed.toUri()
        assertTrue(uri.contains("dns=1.1.1.1"))
        val reparsed = parseMasque(uri).apply { initializeDefaultValues() }
        assertEquals("1.1.1.1\n8.8.8.8", reparsed.dns)

        val cloned = parsed.clone().apply { initializeDefaultValues() }
        assertEquals("1.1.1.1\n8.8.8.8", cloned.dns)
        assertEquals(false, cloned.udp)

        val outboundMap = buildSingBoxOutboundMasqueBean(parsed, globalAllowInsecure = false).asMap()
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), outboundMap["dns"])

        // Clash YAML masque dns as list and as string
        val clashYaml = """
            proxies:
              - name: MasqueList
                type: masque
                server: "[2606:4700:d0::a29f:c001]"
                port: 443
                private-key: privA
                public-key: pubA
                dns:
                  - 1.1.1.1
                  - 2606:4700:4700::1111
              - name: MasqueStr
                type: masque
                server: 162.159.198.1
                port: 443
                private-key: privB
                public-key: pubB
                dns: "9.9.9.9, 8.8.8.8"
        """.trimIndent()
        val yamlBeans = RawUpdater.parseSubscription(clashYaml)!!
        assertEquals(2, yamlBeans.size)
        val mList = yamlBeans[0] as MASQUEBean
        val mStr = yamlBeans[1] as MASQUEBean
        assertEquals("2606:4700:d0::a29f:c001", mList.serverAddress)
        assertEquals("1.1.1.1\n2606:4700:4700::1111", mList.dns)
        assertEquals("9.9.9.9\n8.8.8.8", mStr.dns)
    }

    @Test
    fun universalFmtStripsInactiveCredentialsAndRejectsCorruptPayloads() {
        // SSH password mode strips privateKey + passphrase on export & outbound while keeping clone() lossless
        val sshPw = SSHBean().apply {
            serverAddress = "ssh.example"
            serverPort = 22
            username = "root"
            authType = SSHBean.AUTH_TYPE_PASSWORD
            publicKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            password = "real-password"
            privateKey = "STALE-PRIVATE-KEY"
            privateKeyPassphrase = "STALE-PASSPHRASE"
            initializeDefaultValues()
        }
        val clonedSshPw = sshPw.clone()
        assertEquals("STALE-PRIVATE-KEY", clonedSshPw.privateKey)
        assertEquals("STALE-PASSPHRASE", clonedSshPw.privateKeyPassphrase)
        val sshPwOutbound = buildSingBoxOutboundSSHBean(sshPw)
        assertEquals("real-password", sshPwOutbound.password)
        assertNull(sshPwOutbound.private_key)
        assertNull(sshPwOutbound.private_key_passphrase)
        val decodedSshPw = parseUniversal(sshPw.toUniversalLink()) as SSHBean
        assertEquals("real-password", decodedSshPw.password)
        assertEquals("", decodedSshPw.privateKey)
        assertEquals("", decodedSshPw.privateKeyPassphrase)

        // SSH private-key mode strips password on export & outbound
        val sshKey = SSHBean().apply {
            serverAddress = "ssh.example"
            serverPort = 22
            username = "root"
            authType = SSHBean.AUTH_TYPE_PRIVATE_KEY
            publicKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            password = "STALE-PASSWORD"
            privateKey = "-----BEGIN OPENSSH PRIVATE KEY-----"
            privateKeyPassphrase = "real-passphrase"
            initializeDefaultValues()
        }
        val sshKeyOutbound = buildSingBoxOutboundSSHBean(sshKey)
        assertNull(sshKeyOutbound.password)
        assertEquals("-----BEGIN OPENSSH PRIVATE KEY-----", sshKeyOutbound.private_key)
        assertEquals("real-passphrase", sshKeyOutbound.private_key_passphrase)
        val decodedSshKey = parseUniversal(sshKey.toUniversalLink()) as SSHBean
        assertEquals("", decodedSshKey.password)
        assertEquals("-----BEGIN OPENSSH PRIVATE KEY-----", decodedSshKey.privateKey)
        assertEquals("real-passphrase", decodedSshKey.privateKeyPassphrase)

        // SSH none mode strips all credentials on export
        val sshNone = sshKey.clone().apply { authType = SSHBean.AUTH_TYPE_NONE }
        val decodedSshNone = parseUniversal(sshNone.toUniversalLink()) as SSHBean
        assertEquals("", decodedSshNone.password)
        assertEquals("", decodedSshNone.privateKey)
        assertEquals("", decodedSshNone.privateKeyPassphrase)

        // Hysteria v1 TYPE_NONE strips stale authPayload
        val hy1 = HysteriaBean().apply {
            protocolVersion = 1
            serverAddress = "hy1.example"
            serverPorts = "443"
            authPayloadType = HysteriaBean.TYPE_NONE
            authPayload = "STALE-HY-AUTH"
            initializeDefaultValues()
        }
        val decodedHy1 = parseUniversal(hy1.toUniversalLink()) as HysteriaBean
        assertEquals("", decodedHy1.authPayload)
        assertFalse(hy1.toUri().contains("STALE-HY-AUTH"))

        // SOCKS4 strips stale password in universal link, standard URI, v2rayN URI, and sing-box outbound
        val socks4 = SOCKSBean().apply {
            protocol = SOCKSBean.PROTOCOL_SOCKS4
            serverAddress = "socks4.example"
            serverPort = 1080
            username = "user1"
            password = "STALE-SOCKS-PASSWORD"
            initializeDefaultValues()
        }
        val decodedSocks4 = parseUniversal(socks4.toUniversalLink()) as SOCKSBean
        assertEquals("", decodedSocks4.password)
        assertFalse(socks4.toUri().contains("STALE-SOCKS-PASSWORD"))
        val decodedV2rayN = String(Util.b64Decode(socks4.toV2rayN().removePrefix("socks://").substringBefore("#")))
        assertFalse(decodedV2rayN.contains("STALE-SOCKS-PASSWORD"))
        assertNull(buildSingBoxOutboundSocksBean(socks4).password)

        // Plaintext V2Ray strips disabled TLS/Reality/ECH fields on export
        val plainVless = VMessBean().apply {
            alterId = -1
            serverAddress = "plain.example"
            serverPort = 80
            uuid = "00000000-0000-4000-8000-000000000001"
            security = ""
            sni = "stale.sni"
            realityPubKey = "STALE-PBK"
            realityShortId = "abcd"
            enableECH = true
            echConfig = "STALE-ECH"
            utlsFingerprint = "chrome"
            allowInsecure = true
            initializeDefaultValues()
        }
        val decodedPlain = parseUniversal(plainVless.toUniversalLink()) as VMessBean
        assertEquals("", decodedPlain.sni)
        assertEquals("", decodedPlain.realityPubKey)
        assertEquals("", decodedPlain.realityShortId)
        assertEquals(false, decodedPlain.enableECH)
        assertEquals("", decodedPlain.echConfig)
        assertEquals("", decodedPlain.utlsFingerprint)
        assertEquals(false, decodedPlain.allowInsecure)

        // Legacy extraVersion == 0 sn:// links MUST still deserialize cleanly under strict UniversalFmt
        val legacyExtraV0Bytes = ByteBufferOutput(128).apply {
            writeInt(1) // SOCKSBean version 1 (no sUoT)
            writeString("legacy.socks.example")
            writeInt(1080)
            writeInt(SOCKSBean.PROTOCOL_SOCKS5)
            writeString("legacy-user")
            writeString("legacy-pass")
            // AbstractBean legacy trailer: extraVersion == 0 (no customOutboundJson / customConfigJson)
            writeInt(0)
            writeString("Legacy-V0-Socks")
        }.toBytes()
        val legacyV0Compressed = parseUniversal(
            "sn://socks?${Util.b64EncodeUrlSafe(Util.zlibCompress(legacyExtraV0Bytes, 9))}"
        ) as SOCKSBean
        assertEquals("legacy.socks.example", legacyV0Compressed.serverAddress)
        assertEquals(1080, legacyV0Compressed.serverPort)
        assertEquals("legacy-user", legacyV0Compressed.username)
        assertEquals("legacy-pass", legacyV0Compressed.password)
        assertEquals("Legacy-V0-Socks", legacyV0Compressed.name)
        assertEquals("", legacyV0Compressed.customOutboundJson)
        assertEquals("", legacyV0Compressed.customConfigJson)

        val legacyV0Uncompressed = parseUniversal(
            "sn://socks:${Util.b64EncodeUrlSafe(legacyExtraV0Bytes)}"
        ) as SOCKSBean
        assertEquals("Legacy-V0-Socks", legacyV0Uncompressed.name)
        assertEquals("legacy.socks.example", legacyV0Uncompressed.serverAddress)

        // Strict corrupt/truncated sn:// payloads MUST throw rather than returning half-initialized beans
        val truncatedCompressed = Util.b64EncodeUrlSafe(Util.zlibCompress(byteArrayOf(0, 0, 0, 1), 9))
        assertThrows(Throwable::class.java) {
            parseUniversal("sn://socks?$truncatedCompressed")
        }
        val truncatedLegacy = Util.b64EncodeUrlSafe(byteArrayOf(0, 0, 0, 1))
        assertThrows(Throwable::class.java) {
            parseUniversal("sn://socks:$truncatedLegacy")
        }
        val truncatedExtraV1Bytes = ByteBufferOutput(128).apply {
            writeInt(2)
            writeString("trunc.socks.example")
            writeInt(1080)
            writeInt(SOCKSBean.PROTOCOL_SOCKS5)
            writeString("u")
            writeString("p")
            writeBoolean(false)
            writeInt(1) // extraVersion == 1 requires customOutboundJson + customConfigJson
            writeString("Truncated-V1")
            writeString("{}") // missing customConfigJson
        }.toBytes()
        assertThrows(Throwable::class.java) {
            parseUniversal("sn://socks?${Util.b64EncodeUrlSafe(Util.zlibCompress(truncatedExtraV1Bytes, 9))}")
        }
    }

    @Test
    fun vlessXhttpBlankSecurityDoesNotEmitRealityOrEchAndV2RayNValidatesPort() {
        val plainXhttp = VMessBean().apply {
            alterId = -1
            serverAddress = "xhttp.example"
            serverPort = 80
            uuid = "00000000-0000-4000-8000-000000000001"
            type = "xhttp"
            path = "/x"
            host = "xhttp.example"
            security = ""
            sni = "stale.sni"
            realityPubKey = "stale-pbk"
            realityShortId = "deadbeef"
            utlsFingerprint = "chrome"
            enableECH = true
            echConfig = "-----BEGIN ECH CONFIGS-----\nAAAA\n-----END ECH CONFIGS-----"
            allowInsecure = true
            initializeDefaultValues()
        }
        val outbound = buildSingBoxOutboundStandardV2RayBean(
            bean = plainXhttp,
            globalAllowInsecure = true,
        ) as SingBoxOptions.Outbound_VLESSXHTTPOptions
        assertEquals(false, outbound.tls)
        assertNull(outbound.server_name)
        assertNull(outbound.reality_public_key)
        assertNull(outbound.reality_short_id)
        assertNull(outbound.client_fingerprint)
        assertNull(outbound.ech_enabled)
        assertNull(outbound.ech_config)
        assertNull(outbound.skip_cert_verify)

        // parseV2RayN rejects out-of-range or non-numeric ports
        for (badPort in listOf("0", "70000", "not-a-port")) {
            val json = """{"v":"2","ps":"bad","add":"1.1.1.1","port":"$badPort","id":"00000000-0000-4000-8000-000000000001","aid":"0","net":"tcp","type":"none","tls":""}"""
            assertThrows(Throwable::class.java) {
                parseV2RayN("vmess://" + Util.b64EncodeOneLine(json.toByteArray(Charsets.UTF_8)))
            }
        }

        // VMessBean.toV2rayN omits sni/alpn/fp when TLS is disabled
        val plainVmess = VMessBean().apply {
            serverAddress = "vmess.example"
            serverPort = 80
            uuid = "00000000-0000-4000-8000-000000000001"
            security = ""
            sni = "stale.sni"
            alpn = "h2"
            utlsFingerprint = "chrome"
            initializeDefaultValues()
        }
        val exportedJson = JsonParser.parseString(
            String(Util.b64Decode(plainVmess.toV2rayN().removePrefix("vmess://")), Charsets.UTF_8)
        ).asJsonObject
        assertEquals("", exportedJson.get("tls")?.asString.orEmpty())
        assertEquals("", exportedJson.get("sni")?.asString.orEmpty())
        assertEquals("", exportedJson.get("alpn")?.asString.orEmpty())
        assertEquals("", exportedJson.get("fp")?.asString.orEmpty())
    }

    @Test
    fun clashYamlHardeningCoversSocks5TlsCertPinHysteriaV1ClientFpNetworksBracketsAndAnyTls() = runBlocking {
        val yaml = """
            global-client-fingerprint: firefox
            proxies:
              - name: SocksTlsSkip
                type: socks5
                server: tls-socks.example
                port: 1080
                tls: true
              - name: SocksIpv6
                type: socks5
                server: " [2001:db8::1] "
                port: 1080
              - name: HttpPinned
                type: http
                server: "[2001:db8::2]"
                port: 443
                tls: true
                skip-cert-verify: true
                fingerprint: "$sha256PinHex"
              - name: SsIpv6
                type: ss
                server: " [2001:db8::3] "
                port: 8388
                cipher: aes-256-gcm
                password: secret
              - name: VmessPinnedExplicitNone
                type: vmess
                server: vmess.example
                port: 443
                uuid: 00000000-0000-4000-8000-000000000001
                alterId: 0
                cipher: auto
                tls: true
                skip-cert-verify: true
                fingerprint: "$sha256PinHex"
                client-fingerprint: none
              - name: VmessInheritGlobalFp
                type: vmess
                server: vmess2.example
                port: 443
                uuid: 00000000-0000-4000-8000-000000000002
                alterId: 0
                cipher: auto
                tls: true
              - name: VmessXhttpSkip
                type: vmess
                server: vmess-x.example
                port: 443
                uuid: 00000000-0000-4000-8000-000000000003
                network: xhttp
              - name: TrojanSplitHttpSkip
                type: trojan
                server: trojan-x.example
                port: 443
                password: pw
                network: splithttp
              - name: VlessMkcpSkip
                type: vless
                server: vless-kcp.example
                port: 443
                uuid: 00000000-0000-4000-8000-000000000004
                network: mkcp
              - name: VlessXhttpSupported
                type: vless
                server: vless-x.example
                port: 443
                uuid: 00000000-0000-4000-8000-000000000005
                network: xhttp
                tls: true
                skip-cert-verify: true
                fingerprint: "$sha256PinHex"
              - name: TrojanPinnedExplicitNone
                type: trojan
                server: trojan.example
                port: 443
                password: pw
                skip-cert-verify: true
                fingerprint: "$sha256PinHex"
                client-fingerprint: none
              - name: Hy1Base64Wechat
                type: hysteria
                server: "[2001:db8::4]"
                port: 443
                auth: c2VjcmV0
                protocol: wechat-video
                up: 50Mbps
                down: 100Mbps
                skip-cert-verify: true
                fingerprint: "$sha256PinHex"
              - name: Hy1FakeTcp
                type: hysteria
                server: hy1-ft.example
                port: 443
                auth-str: plain-secret
                protocol: faketcp
                up: 50
                down: 100
              - name: Hy2Pinned
                type: hysteria2
                server: " [2001:db8::5] "
                port: 443
                password: pw
                skip-cert-verify: true
                fingerprint: "$sha256PinHex"
              - name: TuicPinnedIpv6
                type: tuic
                server: tuic.example
                ip: " [2001:db8::6] "
                port: 443
                uuid: 00000000-0000-4000-8000-000000000006
                password: pw
                skip-cert-verify: true
                fingerprint: "$sha256PinHex"
              - name: AnyTlsDynamicEchAndMeta
                type: anytls
                server: any.example
                port: 443
                password: pw
                client-metadata: "NekoPro/1.5.4"
                ech-opts:
                  enable: true
        """.trimIndent()

        val parsed = RawUpdater.parseSubscription(yaml)!!
        // 4 unsupported entries skipped: SocksTlsSkip, VmessXhttpSkip, TrojanSplitHttpSkip, VlessMkcpSkip
        val byName = parsed.associateBy { it.name }
        assertEquals(12, parsed.size)
        assertNull(byName["SocksTlsSkip"])
        assertNull(byName["VmessXhttpSkip"])
        assertNull(byName["TrojanSplitHttpSkip"])
        assertNull(byName["VlessMkcpSkip"])

        assertEquals("2001:db8::1", (byName["SocksIpv6"] as SOCKSBean).serverAddress)

        val httpPinned = byName["HttpPinned"] as HttpBean
        assertEquals("2001:db8::2", httpPinned.serverAddress)
        assertEquals(false, httpPinned.allowInsecure)

        assertEquals("2001:db8::3", (byName["SsIpv6"] as ShadowsocksBean).serverAddress)

        val vmessNone = byName["VmessPinnedExplicitNone"] as VMessBean
        assertEquals(false, vmessNone.allowInsecure)
        assertEquals("", vmessNone.utlsFingerprint)

        val vmessInherited = byName["VmessInheritGlobalFp"] as VMessBean
        assertEquals("firefox", vmessInherited.utlsFingerprint)

        val vlessXhttp = byName["VlessXhttpSupported"] as VMessBean
        assertEquals("xhttp", vlessXhttp.type)
        assertEquals(false, vlessXhttp.allowInsecure)

        val trojanNone = byName["TrojanPinnedExplicitNone"] as TrojanBean
        assertEquals(false, trojanNone.allowInsecure)
        assertEquals("", trojanNone.utlsFingerprint)

        val hy1Wechat = byName["Hy1Base64Wechat"] as HysteriaBean
        assertEquals("2001:db8::4", hy1Wechat.serverAddress)
        assertEquals(HysteriaBean.TYPE_BASE64, hy1Wechat.authPayloadType)
        assertEquals("c2VjcmV0", hy1Wechat.authPayload)
        assertEquals(HysteriaBean.PROTOCOL_WECHAT_VIDEO, hy1Wechat.protocol)
        assertEquals(false, hy1Wechat.allowInsecure)

        val hy1FakeTcp = byName["Hy1FakeTcp"] as HysteriaBean
        assertEquals(HysteriaBean.TYPE_STRING, hy1FakeTcp.authPayloadType)
        assertEquals("plain-secret", hy1FakeTcp.authPayload)
        assertEquals(HysteriaBean.PROTOCOL_FAKETCP, hy1FakeTcp.protocol)

        val hy2Pinned = byName["Hy2Pinned"] as HysteriaBean
        assertEquals("2001:db8::5", hy2Pinned.serverAddress)
        assertEquals(false, hy2Pinned.allowInsecure)

        val tuicPinned = byName["TuicPinnedIpv6"] as TuicBean
        assertEquals("2001:db8::6", tuicPinned.serverAddress)
        assertEquals("tuic.example", tuicPinned.sni)
        assertEquals(false, tuicPinned.allowInsecure)

        val anyTls = byName["AnyTlsDynamicEchAndMeta"] as AnyTLSBean
        assertEquals("NekoPro/1.5.4", anyTls.clientMetadata)
        assertEquals(true, anyTls.enableECH)
        assertEquals("", anyTls.echConfig)
        assertFalse(anyTls.canExportStandardUri())
        assertTrue(anyTls.toUri().startsWith("sn://"))
        val anyTlsOutbound = buildSingBoxOutboundAnyTLSBean(anyTls, globalAllowInsecure = false)
        assertEquals("NekoPro/1.5.4", anyTlsOutbound.client_metadata)
        assertNotNull(anyTlsOutbound.tls.ech)
        assertEquals(true, anyTlsOutbound.tls.ech.enabled)
        assertNull(anyTlsOutbound.tls.ech.config)
    }

    @Test
    fun mixedUriAndBase64SubscriptionsSkipSsrAndBrookCleanly() = runBlocking {
        val validSocks = "socks5://user:pass@socks.example.com:1080#SG-Socks"
        val validVless = "vless://00000000-0000-4000-8000-000000000001@vless.example.com:443?security=tls&sni=vless.example.com#HK-VLESS"
        val ssrLine = "ssr://c3NyLmV4YW1wbGUuY29tOjQ0MzpvcmlnaW46YWVzLTI1Ni1jZmI6cGxhaW46cGFzcw"
        val brookLine = "brook://server?server=1.2.3.4%3A9999&password=hello"

        val mixedText = listOf(brookLine, ssrLine, validVless, validSocks).joinToString("\n")
        val direct = parseProxies(mixedText, forSubscription = true)
        assertEquals(listOf("HK-VLESS", "SG-Socks"), direct.map { it.name })

        val plainSub = RawUpdater.parseSubscription(mixedText)!!
        assertEquals(listOf("HK-VLESS", "SG-Socks"), plainSub.map { it.name })

        val b64Mixed = Util.b64EncodeUrlSafe(mixedText.toByteArray(Charsets.UTF_8))
        val b64Sub = RawUpdater.parseSubscription(b64Mixed)!!
        assertEquals(listOf("HK-VLESS", "SG-Socks"), b64Sub.map { it.name })

        // Subscription containing ONLY unsupported ssr/brook yields empty/null
        val onlyUnsupported = "$ssrLine\n$brookLine"
        assertTrue(parseProxies(onlyUnsupported, forSubscription = true).isEmpty())
        assertNull(RawUpdater.parseSubscription(Util.b64EncodeUrlSafe(onlyUnsupported.toByteArray(Charsets.UTF_8))))
    }

    @Test
    fun protocolFmtRegressionsAndConfigBuilderMulticastOrder() {
        // JuicityFmt preserves '+' decoded as space in query parameter (normalized to URL-safe '-'),
        // suppresses insecure=true when pinned (matching AnyTLS below), and parses insecure=true when unpinned.
        val base64PinWithPlus = "ab+cd/ef0123456789+/0123456789+/01234567890="
        val juicity = parseJuicity(
            "juicity://00000000-0000-4000-8000-000000000001:pw@j.example:443?pinned_certchain_sha256=$base64PinWithPlus&insecure=true"
        )
        assertEquals(base64PinWithPlus.replace('/', '_').replace('+', '-'), juicity.pinnedCertchainSha256)
        assertFalse(juicity.pinnedCertchainSha256!!.contains(' '))
        assertFalse(juicity.allowInsecure == true)
        val juicityUnpinned = parseJuicity(
            "juicity://00000000-0000-4000-8000-000000000001:pw@j.example:443?insecure=true"
        )
        assertEquals(true, juicityUnpinned.allowInsecure)

        // AnyTLS URI with 64-hex cert pin in fp clears insecure=1
        val anyTlsPinned = parseAnytls("anytls://pw@any.example:443?fp=$sha256PinHex&insecure=1")
        assertEquals(false, anyTlsPinned.allowInsecure)
        assertEquals("", anyTlsPinned.utlsFingerprint)

        // HttpFmt preserves allowInsecure on HTTPS only
        val httpsBean = parseHttp("https://u:p@h.example:443?sni=h.example&allowInsecure=1#H1").apply {
            initializeDefaultValues()
        }
        assertTrue(httpsBean.isTLS())
        assertEquals(true, httpsBean.allowInsecure)
        assertTrue(httpsBean.toUri().contains("allowInsecure=1"))
        val httpPlain = parseHttp("http://u:p@h.example:80?allowInsecure=1").apply {
            initializeDefaultValues()
        }
        assertFalse(httpPlain.isTLS())
        assertEquals(false, httpPlain.allowInsecure)

        // TuicFmt normalizes udp_relay_mode case and round-trips reduce_rtt
        val tuic = parseTuic(
            "tuic://00000000-0000-4000-8000-000000000001:tok@t.example:443?udp_relay_mode=QUIC&reduce_rtt=true&insecure=true"
        ).apply { initializeDefaultValues() }
        assertEquals("quic", tuic.udpRelayMode)
        assertEquals(true, tuic.reduceRTT)
        assertEquals(true, tuic.allowInsecure)
        assertTrue(tuic.toUri().contains("reduce_rtt=1"))
        assertEquals("quic", buildSingBoxOutboundTuicBean(tuic, globalAllowInsecure = false).udp_relay_mode)

        // TrojanGoFmt preserves allowInsecure in URI and JSON
        val tgo = parseTrojanGo("trojan-go://pw@tg.example:443?allowInsecure=1#TG").apply {
            initializeDefaultValues()
        }
        assertEquals(true, tgo.allowInsecure)
        assertTrue(tgo.toUri().contains("allowInsecure=1"))
        val tgoJson = parseTrojanGoJson(
            JsonParser.parseString(
                """{"remote_addr":"tg.example","remote_port":443,"password":["pw"],"ssl":{"sni":"tg.example","verify":false}}"""
            ).asJsonObject
        )
        assertEquals(true, tgoJson.allowInsecure)

        // HysteriaFmt v1 auth_type=base64 round-trip, v2 trailing ':' auth, and JSON IPv6/multi-port
        val hy1B64 = parseHysteria1("hysteria://hy1.example:443?auth=c2VjcmV0&auth_type=base64&upmbps=10&downmbps=20").apply {
            initializeDefaultValues()
        }
        assertEquals(HysteriaBean.TYPE_BASE64, hy1B64.authPayloadType)
        assertTrue(hy1B64.toUri().contains("auth_type=base64"))
        val hy2Colon = parseHysteria2("hy2://user:@hy2.example:443").apply { initializeDefaultValues() }
        assertEquals("user:", hy2Colon.authPayload)
        assertEquals("user:", parseHysteria2(hy2Colon.toUri()).authPayload)
        val hy1JsonIpv6 = parseHysteria1Json(
            JsonParser.parseString(
                """{"server":"[2001:db8::9]:20000-20100","up_mbps":10,"down_mbps":20}"""
            ).asJsonObject
        )
        assertEquals("2001:db8::9", hy1JsonIpv6.serverAddress)
        assertEquals("20000-20100", hy1JsonIpv6.serverPorts)

        // NaiveFmt toUri(proxyOnly = false) exports serverAddress/serverPort rather than runtime finalAddress/finalPort
        val naive = NaiveBean().apply {
            serverAddress = "naive.example"
            serverPort = 4443
            username = "u"
            password = "p"
            initializeDefaultValues()
            finalAddress = "198.51.100.2"
            finalPort = 8443
        }
        val exportedNaiveUri = naive.toUri(proxyOnly = false)
        assertTrue("Expected naive.example:4443 in $exportedNaiveUri", exportedNaiveUri.contains("naive.example:4443"))
        assertFalse("Must not leak finalAddress in $exportedNaiveUri", exportedNaiveUri.contains("198.51.100.2"))
        assertTrue(naive.toUri(proxyOnly = true).contains("198.51.100.2:8443"))

        // ConfigBuilder places multicast reject rules BEFORE bypassLanInCore (ip_is_private = true)
        val rulesWithBypass = buildLanAndMulticastRouteRules(bypassLanInCore = true)
        assertEquals(3, rulesWithBypass.size)
        assertEquals("reject", rulesWithBypass[0].action)
        assertEquals(listOf("224.0.0.0/3", "ff00::/8"), rulesWithBypass[0].ip_cidr)
        assertEquals("reject", rulesWithBypass[1].action)
        assertEquals(listOf("224.0.0.0/3", "ff00::/8"), rulesWithBypass[1].source_ip_cidr)
        assertEquals(TAG_BYPASS, rulesWithBypass[2].outbound)
        assertEquals(true, rulesWithBypass[2].ip_is_private)

        val rulesWithoutBypass = buildLanAndMulticastRouteRules(bypassLanInCore = false)
        assertEquals(2, rulesWithoutBypass.size)
        assertTrue(rulesWithoutBypass.all { it.action == "reject" })
    }

    @Test
    fun wireGuardIpcErrorRedactionStripsPrivateAndPresharedKeys() {
        val raw = """
            setup wireguard:
            private_key=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
            listen_port=51820
            public_key=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
            preshared_key=fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210
            endpoint=198.51.100.10:51820
        """.trimIndent()
        val sanitized = Protocols.sanitizeErrorMessage(raw)
        assertFalse(sanitized.contains("0123456789abcdef"))
        assertFalse(sanitized.contains("fedcba9876543210"))
        assertTrue(sanitized.contains("private_key=[REDACTED]"))
        assertTrue(sanitized.contains("preshared_key=[REDACTED]"))
        assertTrue(sanitized.contains("public_key=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))
    }

    @Test
    fun vlessXhttpOmitsVisionFlowUnlessVlessEncryptionIsEnabled() {
        assertFalse(isVlessVisionFlowCompatible("xhttp", ""))
        assertFalse(isVlessVisionFlowCompatible("splithttp", "none"))
        assertTrue(isVlessVisionFlowCompatible("tcp", ""))
        assertTrue(isVlessVisionFlowCompatible("xhttp", "mlkem768x25519plus.native.0rtt.client-key"))

        val xhttpVisionNoEnc = VMessBean().apply {
            alterId = -1
            serverAddress = "xhttp.example"
            serverPort = 443
            uuid = "00000000-0000-4000-8000-000000000001"
            type = "xhttp"
            security = "tls"
            encryption = "xtls-rprx-vision"
            vlessEncryption = ""
            initializeDefaultValues()
        }
        val outNoEnc = buildSingBoxOutboundStandardV2RayBean(
            xhttpVisionNoEnc,
            globalAllowInsecure = false,
        ) as SingBoxOptions.Outbound_VLESSXHTTPOptions
        assertEquals(null, outNoEnc.flow)

        val xhttpVisionWithEnc = (xhttpVisionNoEnc.clone() as VMessBean).apply {
            vlessEncryption = "mlkem768x25519plus.native.0rtt.client-key"
        }
        val outWithEnc = buildSingBoxOutboundStandardV2RayBean(
            xhttpVisionWithEnc,
            globalAllowInsecure = false,
        ) as SingBoxOptions.Outbound_VLESSXHTTPOptions
        assertEquals("xtls-rprx-vision", outWithEnc.flow)
        assertEquals("mlkem768x25519plus.native.0rtt.client-key", outWithEnc.encryption)
    }
}
