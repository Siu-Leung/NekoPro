package io.nekohasekai.sagernet

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildSingBoxOutboundHysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.hysteria.toUri as hysteriaToUri
import io.nekohasekai.sagernet.fmt.mieru.MieruBean
import io.nekohasekai.sagernet.fmt.mieru.buildSingBoxOutboundMieruBean
import io.nekohasekai.sagernet.fmt.mieru.parseMieruLinks
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.tuic.buildSingBoxOutboundTuicBean
import io.nekohasekai.sagernet.fmt.tuic.parseTuic
import io.nekohasekai.sagernet.fmt.tuic.toUri as tuicToUri
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStreamSettings
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundTLS
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.fmt.v2ray.toUriVMessVLESSTrojan
import io.nekohasekai.sagernet.group.ClashDnsCandidates
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import io.nekohasekai.sagernet.ui.AppUpdatePolicy
import io.nekohasekai.sagernet.ui.computeFileSha256Hex
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.parseAnytls
import moe.matsuri.nb4a.proxy.anytls.toUri as anyTlsToUri
import moe.matsuri.nb4a.utils.Util
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class V156FullAuditRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun cdnOutboundTlsFallsBackServerNameToHostAndStripsPortFromSni() = runBlocking {
        // 1. Manually created/edited VLESS+WS+TLS node over Alibaba Cloud CDN with blank SNI and host:port
        val manualWs = VMessBean().apply {
            alterId = -1 // VLESS
            serverAddress = "cos-cdn-u.alicdn.win"
            serverPort = 443
            uuid = "11111111-1111-1111-1111-111111111111"
            type = "ws"
            security = "tls"
            host = "origin.cdn.example:2053"
            sni = ""
            path = "/vless"
            applyDefaultValues()
        }
        val tlsOpts = buildSingBoxOutboundTLS(manualWs, globalAllowInsecure = false)!!
        assertEquals("origin.cdn.example", tlsOpts.server_name)
        val wsTransport = buildSingBoxOutboundStreamSettings(manualWs) as SingBoxOptions.V2RayTransportOptions_WebsocketOptions
        assertEquals("origin.cdn.example:2053", wsTransport.headers["Host"])

        // 2. H2 ("http" + TLS) with explicit SNI and blank host populates transport.host instead of www.example.com
        val manualH2 = VMessBean().apply {
            alterId = -1
            serverAddress = "cos-cdn-u.alicdn.win"
            serverPort = 443
            uuid = "11111111-1111-1111-1111-111111111111"
            type = "http"
            security = "tls"
            sni = "h2.origin.example:443"
            host = ""
            applyDefaultValues()
        }
        val h2Tls = buildSingBoxOutboundTLS(manualH2, globalAllowInsecure = false)!!
        assertEquals("h2.origin.example", h2Tls.server_name)
        val h2Transport = buildSingBoxOutboundStreamSettings(manualH2) as SingBoxOptions.V2RayTransportOptions_HTTPOptions
        assertEquals(listOf("h2.origin.example"), h2Transport.host)

        // 3. Clash YAML import with host: origin.cdn.example:8443 and no servername strips :8443 from bean.sni
        val yaml = """
            proxies:
              - name: "HK-AlibabaCDN"
                type: vless
                server: cos-cdn-u.alicdn.win
                port: 443
                uuid: 11111111-1111-1111-1111-111111111111
                tls: true
                network: ws
                ws-opts:
                  path: /ws
                  headers:
                    Host: origin.cdn.example:8443
        """.trimIndent()
        val imported = (RawUpdater.parseSubscription(yaml)!!.single() as VMessBean).applyDefaultValues()
        assertEquals("origin.cdn.example", imported.sni)
        assertEquals("origin.cdn.example:8443", imported.host)
    }

    @Test
    fun mieruSubscriptionUaYamlPortRangesAndProtobufShareLinksWorkEndToEnd() = runBlocking {
        // 1. Default primary subscription UA advertises mihomo + clash.meta while preserving FlClash
        val primaryUa = ClashDnsCandidates.CLIENT_USER_AGENTS.first()
        assertTrue(primaryUa.contains("FlClash", ignoreCase = true))
        assertTrue(primaryUa.contains("mihomo/", ignoreCase = true))
        assertTrue(primaryUa.contains("clash.meta", ignoreCase = true))

        // 2. Clash YAML Mieru with `ports` list and `port` range string
        val yaml = """
            proxies:
              - name: "Mieru-PortsList"
                type: mieru
                server: mieru1.example.com
                ports:
                  - "20000-20100"
                transport: UDP
                username: alice
                password: secret
              - name: "Mieru-PortRangeString"
                type: mieru
                server: mieru2.example.com
                port: "30000:30050"
                transport: TCP
                username: bob
                password: secret2
        """.trimIndent()
        val yamlBeans = RawUpdater.parseSubscription(yaml)!!.map { (it as MieruBean).applyDefaultValues() }
        assertEquals(2, yamlBeans.size)
        assertEquals("20000-20100", yamlBeans[0].portRange)
        assertEquals(20000, yamlBeans[0].serverPort)
        assertEquals("UDP", yamlBeans[0].protocol)
        assertEquals("30000-30050", yamlBeans[1].portRange)
        assertEquals(30000, yamlBeans[1].serverPort)
        assertEquals("TCP", yamlBeans[1].protocol)

        // 3. Upstream enfein/mieru `mieru://<base64 ClientConfig protobuf>` share link
        fun writeVarint(out: ByteArrayOutputStream, value: Int) {
            var v = value
            while ((v and 0x7F.inv()) != 0) {
                out.write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            out.write(v)
        }
        fun protoBytes(field: Int, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            writeVarint(out, (field shl 3) or 2)
            writeVarint(out, payload.size)
            out.write(payload)
            return out.toByteArray()
        }
        fun protoStr(field: Int, s: String) = protoBytes(field, s.toByteArray(Charsets.UTF_8))
        fun protoVarint(field: Int, v: Int): ByteArray {
            val out = ByteArrayOutputStream()
            writeVarint(out, (field shl 3) or 0)
            writeVarint(out, v)
            return out.toByteArray()
        }

        val userMsg = protoStr(1, "alice") + protoStr(2, "mieru-pass")
        val bindingMsg = protoVarint(2, 1 /* UDP */) + protoStr(3, "20500-20510")
        val serverMsg = protoStr(2, "hk.mieru.example") + protoBytes(3, bindingMsg)
        val muxMsg = protoVarint(1, 3 /* MULTIPLEXING_MIDDLE */)
        val profileMsg = protoStr(1, "HK-Mieru-Proto") +
            protoBytes(2, userMsg) +
            protoBytes(3, serverMsg) +
            protoVarint(4, 1380) +
            protoBytes(5, muxMsg) +
            protoVarint(6, 2 /* HANDSHAKE_NO_WAIT */)
        val clientCfg = protoBytes(1, profileMsg) + protoStr(2, "HK-Mieru-Proto")
        val shareLink = "mieru://" + Util.b64EncodeUrlSafe(clientCfg)

        val parsedProto = parseMieruLinks(shareLink).single().applyDefaultValues()
        assertEquals("HK-Mieru-Proto", parsedProto.name)
        assertEquals("hk.mieru.example", parsedProto.serverAddress)
        assertEquals("alice", parsedProto.username)
        assertEquals("mieru-pass", parsedProto.password)
        assertEquals("UDP", parsedProto.protocol)
        assertEquals("20500-20510", parsedProto.portRange)
        assertEquals(20500, parsedProto.serverPort)
        assertEquals(1380, parsedProto.mtu)
        assertEquals("MULTIPLEXING_MIDDLE", parsedProto.multiplexing)
        assertEquals("HANDSHAKE_NO_WAIT", parsedProto.handshakeMode)

        val outbound = buildSingBoxOutboundMieruBean(parsedProto)
        assertEquals("20500-20510", outbound.port_range)
        assertEquals("UDP", outbound.transport)
        assertEquals(Integer.valueOf(1380), outbound.mtu)
    }

    @Test
    fun certificateSha256PinningWiresIntoSingBoxOutboundsAndSurvivesKryoAndUriRoundTrip() = runBlocking {
        val hexPin = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        val expectedB64 = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="

        val yaml = """
            proxies:
              - name: "VLESS-Pinned"
                type: vless
                server: vless.example
                port: 443
                uuid: 11111111-1111-1111-1111-111111111111
                tls: true
                skip-cert-verify: true
                fingerprint: $hexPin
                client-fingerprint: chrome
              - name: "Trojan-Pinned"
                type: trojan
                server: trojan.example
                port: 443
                password: secret
                skip-cert-verify: true
                fingerprint: $hexPin
              - name: "HTTP-Pinned"
                type: http
                server: http.example
                port: 443
                tls: true
                skip-cert-verify: true
                fingerprint: $hexPin
              - name: "HY2-Pinned"
                type: hysteria2
                server: hy2.example
                port: 443
                password: secret
                skip-cert-verify: true
                fingerprint: $hexPin
              - name: "TUIC-Pinned"
                type: tuic
                server: tuic.example
                port: 443
                uuid: 11111111-1111-1111-1111-111111111111
                password: secret
                skip-cert-verify: true
                fingerprint: $hexPin
        """.trimIndent()

        val beans = RawUpdater.parseSubscription(yaml)!!.map { it.clone().applyDefaultValues() }
        assertEquals(5, beans.size)

        val vless = beans[0] as VMessBean
        assertFalse(vless.allowInsecure == true)
        val vlessTls = buildSingBoxOutboundTLS(vless, globalAllowInsecure = false)!!
        assertEquals(listOf(expectedB64), vlessTls.certificate_sha256)
        assertEquals("chrome", vlessTls.utls?.fingerprint)
        assertFalse(vlessTls.insecure == true)
        val vlessReloaded = (parseV2Ray(vless.toUriVMessVLESSTrojan(false)) as VMessBean).applyDefaultValues()
        assertEquals(listOf(expectedB64), buildSingBoxOutboundTLS(vlessReloaded, false)!!.certificate_sha256)

        val trojan = beans[1] as TrojanBean
        assertEquals(listOf(expectedB64), buildSingBoxOutboundTLS(trojan, false)!!.certificate_sha256)
        val trojanReloaded = parseTrojan(trojan.toUriVMessVLESSTrojan(true)).applyDefaultValues()
        assertEquals(listOf(expectedB64), buildSingBoxOutboundTLS(trojanReloaded, false)!!.certificate_sha256)

        val httpBean = beans[2] as HttpBean
        assertEquals(listOf(expectedB64), buildSingBoxOutboundTLS(httpBean, false)!!.certificate_sha256)

        val hy2 = beans[3] as HysteriaBean
        val hy2Out = buildSingBoxOutboundHysteriaBean(hy2, globalAllowInsecure = false) as SingBoxOptions.Outbound_Hysteria2Options
        assertEquals(listOf(expectedB64), hy2Out.tls.certificate_sha256)
        assertFalse(hy2Out.tls.insecure == true)
        val hy2Reloaded = parseHysteria2(hy2.hysteriaToUri()).applyDefaultValues()
        val hy2ReloadedOut = buildSingBoxOutboundHysteriaBean(hy2Reloaded, false) as SingBoxOptions.Outbound_Hysteria2Options
        assertEquals(listOf(expectedB64), hy2ReloadedOut.tls.certificate_sha256)

        val tuic = beans[4] as TuicBean
        val tuicOut = buildSingBoxOutboundTuicBean(tuic, globalAllowInsecure = false)
        assertEquals(listOf(expectedB64), tuicOut.tls.certificate_sha256)
        assertFalse(tuicOut.tls.insecure == true)
        val tuicReloaded = parseTuic(tuic.tuicToUri()).applyDefaultValues()
        assertEquals(listOf(expectedB64), buildSingBoxOutboundTuicBean(tuicReloaded, false).tls.certificate_sha256)
    }

    @Test
    fun mihomoXhttpTopLevelOptionsAndCustomHeadersArePreserved() = runBlocking {
        val yaml = """
            proxies:
              - name: "VLESS-XHTTP-Mihomo"
                type: vless
                server: cos-cdn-u.alicdn.win
                port: 443
                uuid: 11111111-1111-1111-1111-111111111111
                tls: true
                network: xhttp
                xhttp-opts:
                  path: /xhttp
                  host: origin.xhttp.example:2053
                  mode: packet-up
                  no-grpc-header: true
                  x-padding-bytes: "100-500"
                  headers:
                    X-Custom-Auth: token-123
                  reuse-settings:
                    max-concurrency: "16-32"
                  download-settings:
                    server: dl.cdn.example
                    port: 8443
        """.trimIndent()
        val vless = (RawUpdater.parseSubscription(yaml)!!.single() as VMessBean).clone().applyDefaultValues()
        val out = buildSingBoxOutboundStandardV2RayBean(vless, globalAllowInsecure = false)
            as SingBoxOptions.Outbound_VLESSXHTTPOptions
        assertEquals("origin.xhttp.example", out.server_name)
        assertEquals("origin.xhttp.example:2053", out.xhttp_host)
        assertEquals("token-123", out.xhttp_headers["X-Custom-Auth"])
        val extraJson = JsonParser.parseString(out.xhttp_extra).asJsonObject
        assertTrue(extraJson.get("no-grpc-header").asBoolean)
        assertEquals("100-500", extraJson.get("x-padding-bytes").asString)
        assertEquals("16-32", extraJson.getAsJsonObject("reuse-settings").get("max-concurrency").asString)
        assertEquals("dl.cdn.example", extraJson.getAsJsonObject("download-settings").get("server").asString)
    }

    @Test
    fun shadowsocks2022Base64KeyWithSlashParsesInUriAndSubscription() = runBlocking {
        val ss2022Key = "YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXoxMjM0NTY=/+abc="
        val link = "ss://2022-blake3-aes-256-gcm:$ss2022Key@198.51.100.8:8388?plugin=obfs-local%3Bobfs%3Dhttp#SS2022-Slash"
        val bean = parseShadowsocks(link).applyDefaultValues()
        assertEquals("2022-blake3-aes-256-gcm", bean.method)
        assertEquals(ss2022Key, bean.password)
        assertEquals("198.51.100.8", bean.serverAddress)
        assertEquals(8388, bean.serverPort)
        assertEquals("SS2022-Slash", bean.name)

        // Standard Base64 single-token userinfo containing '/'
        val singleToken = Util.b64EncodeOneLine("aes-256-gcm:pa/ss?word".toByteArray(Charsets.UTF_8))
        assertTrue(singleToken.contains("/"))
        val bean2 = parseShadowsocks("ss://$singleToken@198.51.100.9:8388#SS-SlashToken").applyDefaultValues()
        assertEquals("aes-256-gcm", bean2.method)
        assertEquals("pa/ss?word", bean2.password)
    }

    @Test
    fun githubWebRedirectFallbackAndSha256SidecarVerificationWorkSafely() {
        assertTrue(AppUpdatePolicy.isGitHubApiRateLimitedError(RuntimeException("HTTP 403 Forbidden: API rate limit exceeded")))
        assertTrue(AppUpdatePolicy.isGitHubApiRateLimitedError(RuntimeException("HTTP 429 Too Many Requests")))
        assertFalse(AppUpdatePolicy.isGitHubApiRateLimitedError(RuntimeException("connection refused")))

        val rel = AppUpdatePolicy.parseLatestReleaseFromWebRedirect(
            "https://github.com/Siu-Leung/NekoPro/releases/tag/v1.5.6"
        )
        assertEquals("v1.5.6", rel.tagName)
        assertEquals("https://github.com/Siu-Leung/NekoPro/releases/tag/v1.5.6", rel.releaseUrl)
        assertTrue(AppUpdatePolicy.isUpdateAvailable("Neko-Pro-1.5.5", rel.version))

        // Foreign repo redirect must be rejected
        assertNull(
            AppUpdatePolicy.extractReleaseTagForRepo(
                "Siu-Leung/NekoPro",
                "https://github.com/evil/NekoPro/releases/tag/v9.9.9",
            )
        )

        val geoTag = AppUpdatePolicy.extractReleaseTagForRepo(
            "SagerNet/sing-geosite",
            "https://github.com/SagerNet/sing-geosite/releases/tag/20261212010203",
        )
        assertEquals("20261212010203", geoTag)
        assertEquals(
            "https://github.com/SagerNet/sing-geosite/releases/download/20261212010203/geosite.db",
            AppUpdatePolicy.buildDirectReleaseAssetDownloadUrl("SagerNet/sing-geosite", geoTag!!, "geosite.db"),
        )

        val f = tempFolder.newFile("geosite.db")
        f.writeBytes("test-geosite-payload".toByteArray(Charsets.UTF_8))
        val actualHash = computeFileSha256Hex(f)
        val sidecar = "$actualHash  geosite.db\n"
        assertEquals(actualHash, AppUpdatePolicy.parseSha256Sidecar(sidecar, "geosite.db"))
        assertNull(AppUpdatePolicy.parseSha256Sidecar(sidecar, "geoip.db"))
    }

    @Test
    fun anyTlsNullSafeUriExportAndIdleSessionRoundTrip() {
        // Uninitialized AnyTLSBean must not throw NullPointerException on toUri()
        val uninitUri = AnyTLSBean().anyTlsToUri()
        assertTrue(uninitUri.startsWith("anytls://"))

        val full = parseAnytls(
            "anytls://my:pass@any.example.com:8443?sni=sni.example&alpn=h2&fp=chrome&idle_session_check_interval=30&idle_session_timeout=60s&min_idle_session=3#Any1"
        ).applyDefaultValues()
        assertEquals("my:pass", full.password)
        assertEquals("30s", full.idleSessionCheckInterval)
        assertEquals("60s", full.idleSessionTimeout)
        assertEquals(3, full.minIdleSession)

        val exported = full.anyTlsToUri()
        val reparsed = parseAnytls(exported).applyDefaultValues()
        assertEquals("30s", reparsed.idleSessionCheckInterval)
        assertEquals("60s", reparsed.idleSessionTimeout)
        assertEquals(3, reparsed.minIdleSession)
        assertEquals("chrome", reparsed.utlsFingerprint)

        assertThrows(IllegalStateException::class.java) {
            parseAnytls("not-a-url")
        }
    }
}
