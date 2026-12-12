package io.nekohasekai.sagernet

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import io.nekohasekai.sagernet.database.preference.KeyValuePair
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.juicity.parseJuicity
import io.nekohasekai.sagernet.fmt.naive.NaiveBean
import io.nekohasekai.sagernet.fmt.naive.buildNaiveConfig
import io.nekohasekai.sagernet.fmt.naive.parseNaive
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.toUri
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.tuic.parseTuic
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStreamSettings
import io.nekohasekai.sagernet.fmt.v2ray.isTLS
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.fmt.v2ray.toUriVMessVLESSTrojan
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import io.nekohasekai.sagernet.ktx.isJsonObjectValid
import io.nekohasekai.sagernet.ui.BackupFragment
import io.nekohasekai.sagernet.ui.hasDisallowedLocalBootstrapParams
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import javax.xml.parsers.DocumentBuilderFactory

class V155AuditRegressionTest {

    @Test
    fun isJsonObjectValidRejectsNonStringInput() {
        assertFalse(isJsonObjectValid(123))
        assertFalse(isJsonObjectValid(mapOf("a" to 1)))
        assertFalse(isJsonObjectValid(true))
        assertTrue(isJsonObjectValid("""{"ok":true}"""))
    }

    @Test
    fun trojanCannotBeDowngradedToPlaintextViaSecurityNone() {
        val bean = parseTrojan("trojan://secret@example.com:443?security=none#t1").applyDefaultValues()
        assertTrue("Trojan must stay TLS even if ?security=none is supplied", bean.isTLS())
        assertEquals("tls", bean.security)
    }

    @Test
    fun vlessPreservesEchConfigAndRejectsDisabledFlagsOnUriRoundTrip() {
        val echVal = "AAAA1234ECHCONFIG"
        val vless = (parseV2Ray(
            "vless://11111111-1111-1111-1111-111111111111@example.com:443?security=tls&ech=$echVal#v1"
        ) as VMessBean).applyDefaultValues()
        assertEquals(true, vless.enableECH)
        assertEquals(echVal, vless.echConfig)
        val exported = vless.toUriVMessVLESSTrojan(isTrojan = false)
        assertTrue("Expected ech param in $exported", exported.contains("ech=$echVal"))

        val vlessDisabled = (parseV2Ray(
            "vless://11111111-1111-1111-1111-111111111111@example.com:443?security=tls&ech=false#v2"
        ) as VMessBean).applyDefaultValues()
        assertEquals(false, vlessDisabled.enableECH)
        assertEquals("", vlessDisabled.echConfig)
    }

    @Test
    fun juicityRejectsMalformedPinFailClosed() {
        assertThrows(IllegalArgumentException::class.java) {
            parseJuicity("juicity://uuid:pass@example.com:443?pinned_certchain_sha256=not-valid-pin&allow_insecure=1")
        }
    }

    @Test
    fun naiveRejectsUnsupportedSchemeAndResolverRuleInjection() {
        assertThrows(IllegalArgumentException::class.java) {
            parseNaive("naive+http://user:pass@example.com:443")
        }
        val badBean = NaiveBean().apply {
            serverAddress = "1.2.3.4,MAP * 5.6.7.8"
            serverPort = 443
            sni = "good.example"
            proto = "https"
            applyDefaultValues()
        }
        assertThrows(IllegalArgumentException::class.java) {
            badBean.buildNaiveConfig(1080)
        }
    }

    @Test
    fun hysteria2ValidatesObfsType() {
        assertThrows(IllegalStateException::class.java) {
            parseHysteria2("hy2://auth@example.com:443?obfs=unknown&obfs-password=secret")
        }
        val none = parseHysteria2("hy2://auth@example.com:443?obfs=none&obfs-password=secret").applyDefaultValues()
        assertEquals("", none.obfuscation)
        val ok = parseHysteria2("hy2://auth@example.com:443?obfs=salamander&obfs-password=secret").applyDefaultValues()
        assertEquals("secret", ok.obfuscation)
    }

    @Test
    fun tuicRejectsMalformedPinFailClosedAndDisablesAllowInsecureOnValidPin() {
        assertThrows(IllegalArgumentException::class.java) {
            parseTuic("tuic://11111111-1111-1111-1111-111111111111:pass@example.com:443?allow_insecure=1&pinSHA256=abcdef")
        }
        val validHex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        val bean = parseTuic(
            "tuic://11111111-1111-1111-1111-111111111111:pass@example.com:443?allow_insecure=1&pinSHA256=$validHex"
        ).applyDefaultValues()
        assertEquals(false, bean.allowInsecure)
        assertTrue(!bean.pinnedPeerCertificateSha256.isNullOrBlank())
    }

    @Test
    fun standardV2RayBeanKryoV0DeserializesEnableEchAndEchConfigAligned() {
        val out = ByteBufferOutput(512)
        out.writeInt(0) // StandardV2RayBean Kryo version 0
        // AbstractBean.deserialize: serverAddress + serverPort only
        out.writeString("example.com")
        out.writeInt(443)
        // StandardV2RayBean v0 layout:
        out.writeString("11111111-1111-1111-1111-111111111111") // uuid
        out.writeString("auto") // encryption
        out.writeInt(0) // alterId (VMessBean)
        out.writeString("tcp") // type (tcp writes no extra transport fields)
        out.writeString("tls") // security
        out.writeString("sni.example") // sni
        out.writeString("h2") // alpn
        out.writeString("") // certificates
        out.writeBoolean(false) // allowInsecure
        out.writeString("chrome") // utlsFingerprint
        out.writeString("") // realityPubKey
        out.writeString("") // realityShortId
        // v0 ECH block: enableECH + 2 legacy bools + echConfig
        out.writeBoolean(true)
        out.writeBoolean(false)
        out.writeBoolean(false)
        out.writeString("ech-payload-v0")
        out.writeInt(0) // packetEncoding

        val parsed = VMessBean()
        parsed.deserialize(ByteBufferInput(out.toBytes()))
        assertEquals(true, parsed.enableECH)
        assertEquals("ech-payload-v0", parsed.echConfig)
        assertEquals("auto", parsed.encryption)
        assertEquals(0, parsed.packetEncoding)
    }

    @Test
    fun shadowsocksToUriDoesNotCorruptPortSubstringInHost() {
        val bean = ShadowsocksBean().apply {
            name = "ss-test"
            serverAddress = "8080.example.com"
            serverPort = 8080
            method = "aes-256-gcm"
            password = "secret"
            plugin = "v2ray-plugin;host=example.com"
            applyDefaultValues()
        }
        val uri = bean.toUri()
        assertTrue("Host should remain intact in $uri", uri.contains("@8080.example.com:8080"))
    }

    @Test
    fun subscriptionSanitizerBlocksFullConfigAndStripsDangerousFields() {
        runBlocking {
            // 1. Outbound JSON strips detour/domain_resolver/bind_interface
            val subJson = """{"outbounds":[{"type":"vless","tag":"p","server":"1.2.3.4","server_port":443,"uuid":"11111111-1111-1111-1111-111111111111","detour":"direct","domain_resolver":"dns-local","bind_interface":"eth0"}]}"""
            val subBeans = RawUpdater.parseRaw(subJson, "", forSubscription = true)
            assertTrue("Subscription should keep safe outbound bean", subBeans != null && subBeans.size == 1)
            val bean = subBeans!!.first() as ConfigBean
            assertEquals(1, bean.type)
            val cfg = bean.config.orEmpty()
            assertFalse(cfg.contains("detour"))
            assertFalse(cfg.contains("domain_resolver"))
            assertFalse(cfg.contains("bind_interface"))

            // 2. Direct sanitizeSubscriptionBeans rejects ConfigBean(type=0), type=null, and excluded outbound types,
            // and strips dangerous fields from ConfigBean(type=1) (e.g. sn://config).
            val rootCfg = ConfigBean().apply { type = 0; config = """{"route":{}}""" }
            val nullTypeCfg = ConfigBean().apply { type = null; config = """{"route":{}}""" }
            val directTypeCfg = ConfigBean().apply { type = 1; config = """{"type":"direct"}""" }
            val outboundCfg = ConfigBean().apply {
                type = 1
                config = """{"type":"vless","server":"1.2.3.4","server_port":443,"detour":"direct","domain_resolver":"dns-local"}"""
            }
            val kept = RawUpdater.sanitizeSubscriptionBeans(listOf(rootCfg, nullTypeCfg, directTypeCfg, outboundCfg))
            assertEquals(1, kept.size)
            val sanitizedOutbound = kept.first() as ConfigBean
            assertFalse(sanitizedOutbound.config.orEmpty().contains("detour"))
            assertFalse(sanitizedOutbound.config.orEmpty().contains("domain_resolver"))

            // 3. Deeply nested JSON must fail gracefully without StackOverflowError.
            val deep = "{".repeat(120) + "}".repeat(120)
            assertThrows(Exception::class.java) {
                runBlocking { RawUpdater.parseRaw(deep, "", forSubscription = true) }
            }
        }
    }

    @Test
    fun boundedWireGuardIniParserHandlesInlineCommentsWithoutIni4j() {
        runBlocking {
            val wgConf = """
                [Interface] # local interface
                PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA= # priv
                Address = 10.0.0.2/32, fd00::2/128
                MTU = 1280 ; mtu comment

                [Peer] ; node 1
                PublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
                Endpoint = 198.51.100.10:51820 # primary
            """.trimIndent()
            val parsed = RawUpdater.parseRaw(wgConf, "", forSubscription = true)
            assertTrue(parsed != null && parsed.size == 1)
            val wg = parsed!!.first() as WireGuardBean
            assertEquals("198.51.100.10", wg.serverAddress)
            assertEquals(51820, wg.serverPort)
            assertEquals(1280, wg.mtu)
        }
    }

    @Test
    fun vlessWsPreservesCustomHeadersAndFallsBackHostToSniForCdn() {
        runBlocking {
            val clashYaml = """
                proxies:
                  - name: "HK-CDN"
                    type: vless
                    server: cos-cdn-u.alicdn.win
                    port: 443
                    uuid: 11111111-1111-1111-1111-111111111111
                    tls: true
                    servername: edge.cdn.example
                    network: ws
                    ws-opts:
                      path: /ws
                      headers:
                        Referer: https://edge.cdn.example/
                        User-Agent: CustomAgent/1.0
            """.trimIndent()
            val parsed = RawUpdater.parseRaw(clashYaml, "", forSubscription = true)
            assertTrue(parsed != null && parsed.size == 1)
            val vless = (parsed!!.first() as VMessBean).applyDefaultValues()
            val transport = buildSingBoxOutboundStreamSettings(vless) as SingBoxOptions.V2RayTransportOptions_WebsocketOptions
            assertEquals("edge.cdn.example", transport.headers["Host"])
            assertEquals("https://edge.cdn.example/", transport.headers["Referer"])
            assertEquals("CustomAgent/1.0", transport.headers["User-Agent"])
        }
    }

    @Test
    fun backupExcludesSecuritySensitiveSettingsAndValidatesKeyValuePayload() {
        assertTrue(BackupFragment.isExcludedBackupSettingKey("pluginCertPin:moe.matsuri.plugin.naive"))
        assertTrue(BackupFragment.isExcludedBackupSettingKey(Key.ALLOW_FAKETCP_ROOT))
        assertTrue(BackupFragment.isExcludedBackupSettingKey(Key.GLOBAL_ALLOW_INSECURE))
        assertTrue(BackupFragment.isExcludedBackupSettingKey(Key.ALLOW_INSECURE_ON_REQUEST))
        assertTrue(BackupFragment.isExcludedBackupSettingKey(Key.ALLOW_ACCESS))
        assertFalse(BackupFragment.isExcludedBackupSettingKey(Key.NIGHT_THEME))

        val truncatedLong = KeyValuePair("test_long").apply {
            valueType = KeyValuePair.TYPE_LONG
            value = byteArrayOf(1, 2, 3, 4)
        }
        assertFalse(truncatedLong.isPayloadValid())
        assertNull(truncatedLong.long)

        val validLong = KeyValuePair("test_long").put(42L)
        assertTrue(validLong.isPayloadValid())
        assertEquals(42L, validLong.long)
    }

    @Test
    fun webviewFragmentDetectsHashFragmentBootstrapHijackParams() {
        assertTrue(
            hasDisallowedLocalBootstrapParams(
                "http://127.0.0.1:9090/panel/metacubexd/#/setup?hostname=evil.example&port=443"
            )
        )
        assertFalse(
            hasDisallowedLocalBootstrapParams(
                "http://127.0.0.1:9090/panel/metacubexd/#/proxies?hostname=127.0.0.1&port=9090"
            )
        )
    }

    @Test
    fun bypassPrivateRouteIncludes112_124_47And114_114_114AndExcludesPrivateRanges() {
        val arraysFile = File("src/main/res/values/arrays.xml").takeIf { it.isFile }
            ?: File("app/src/main/res/values/arrays.xml")
        assertTrue("arrays.xml should exist at ${arraysFile.absolutePath}", arraysFile.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(arraysFile)
        val arrays = doc.getElementsByTagName("string-array")
        val cidrs = mutableListOf<Pair<Long, Int>>()
        for (i in 0 until arrays.length) {
            val el = arrays.item(i)
            val nameAttr = el.attributes?.getNamedItem("name")?.nodeValue
            if (nameAttr == "bypass_private_route") {
                val children = el.childNodes
                for (j in 0 until children.length) {
                    val child = children.item(j)
                    if (child.nodeName == "item") {
                        val parts = child.textContent.trim().split("/")
                        if (parts.size == 2) {
                            val bytes = InetAddress.getByName(parts[0]).address
                            if (bytes.size == 4) {
                                var ip = 0L
                                for (b in bytes) ip = (ip shl 8) or (b.toLong() and 0xFFL)
                                cidrs.add(ip to parts[1].toInt())
                            }
                        }
                    }
                }
            }
        }
        assertTrue(cidrs.isNotEmpty())
        fun isRouted(ipStr: String): Boolean {
            val bytes = InetAddress.getByName(ipStr).address
            var ip = 0L
            for (b in bytes) ip = (ip shl 8) or (b.toLong() and 0xFFL)
            return cidrs.any { (net, prefix) ->
                val mask = if (prefix == 0) 0L else (-1L shl (32 - prefix)) and 0xFFFFFFFFL
                (ip and mask) == (net and mask)
            }
        }
        assertTrue("112.124.47.1 must be routed via VPN", isRouted("112.124.47.1"))
        assertTrue("114.114.114.114 must be routed via VPN", isRouted("114.114.114.114"))
        assertFalse("10.0.0.1 must be bypassed", isRouted("10.0.0.1"))
        assertFalse("127.0.0.1 must be bypassed", isRouted("127.0.0.1"))
        assertFalse("192.168.1.1 must be bypassed", isRouted("192.168.1.1"))
    }
}
