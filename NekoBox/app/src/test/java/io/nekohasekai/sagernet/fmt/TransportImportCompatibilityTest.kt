package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.fmt.mieru.buildSingBoxOutboundMieruBean
import io.nekohasekai.sagernet.fmt.mieru.parseMieru
import io.nekohasekai.sagernet.fmt.mieru.parseMieruLinks
import io.nekohasekai.sagernet.fmt.mieru.toUri
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStreamSettings
import io.nekohasekai.sagernet.fmt.v2ray.normalizeUtlsFingerprint
import io.nekohasekai.sagernet.fmt.v2ray.normalizeVlessEncryption
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.fmt.v2ray.resolveSingBoxAlpn
import io.nekohasekai.sagernet.fmt.v2ray.toUriVMessVLESSTrojan
import moe.matsuri.nb4a.SingBoxOptions.V2RayTransportOptions_HTTPOptions
import moe.matsuri.nb4a.SingBoxOptions.V2RayTransportOptions_WebsocketOptions
import moe.matsuri.nb4a.proxy.snell.buildSingBoxOutboundSnellBean
import moe.matsuri.nb4a.proxy.snell.parseSnell
import moe.matsuri.nb4a.proxy.snell.toUri as snellToUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportImportCompatibilityTest {
    @Test
    fun mieruLinkRetainsTrafficPatternThroughStorageAndExport() {
        val bean = parseMieru("mieru://user:pass@example.test:443?transport=UDP&traffic-pattern=Ab+Cd%3D").apply {
            initializeDefaultValues()
        }
        val stored = bean.clone()
        assertEquals("Ab+Cd=", buildSingBoxOutboundMieruBean(stored).traffic_pattern)
        val exported = stored.toUri()
        assertTrue(exported.startsWith("mierus://"))
        assertEquals("Ab+Cd=", parseMieru(exported).trafficPattern)
        assertFalse(stored.canTCPing())
    }

    @Test
    fun mierusMultiBindingAndValidationMatchMihomo() {
        val beans = parseMieruLinks(
            "mierus://alice:secret@example.test?profile=hk&port=2010&protocol=TCP&port=2020-2030&protocol=UDP&multiplexing=low&handshake-mode=no_wait",
        )
        assertEquals(2, beans.size)
        assertEquals("TCP", beans[0].protocol)
        assertEquals(2010, beans[0].serverPort)
        assertTrue(beans[0].canTCPing())
        assertEquals("MULTIPLEXING_LOW", beans[0].multiplexing)
        assertEquals("HANDSHAKE_NO_WAIT", beans[0].handshakeMode)

        assertEquals("UDP", beans[1].protocol)
        assertEquals("2020-2030", beans[1].portRange)
        assertFalse(beans[1].canTCPing())

        // Base64 protobuf mieru:// links without userinfo must fail cleanly instead of building a broken node.
        assertTrue(runCatching { parseMieruLinks("mieru://CgR0ZXN0") }.isFailure)
    }

    @Test
    fun snellReuseDefaultsOffAndRoundTripsWhenEnabled() {
        val defaultNode = parseSnell("snell://secret@snell.example.test:8443?version=4#s4").apply {
            initializeDefaultValues()
        }
        assertEquals(false, defaultNode.reuse)
        assertEquals(false, buildSingBoxOutboundSnellBean(defaultNode).reuse)
        assertFalse(defaultNode.snellToUri().contains("reuse="))

        val reuseNode = parseSnell("snell://secret@snell.example.test:8443?version=4&reuse=1#s4r").apply {
            initializeDefaultValues()
        }
        val stored = reuseNode.clone()
        assertEquals(true, stored.reuse)
        assertEquals(true, buildSingBoxOutboundSnellBean(stored).reuse)
        assertEquals(true, parseSnell(stored.snellToUri()).reuse)
    }

    @Test
    fun vlessHttpMethodSurvivesStorageAndLinkExport() {
        val bean = parseV2Ray(
            "vless://00000000-0000-0000-0000-000000000001@example.test:443?type=http&security=tls&method=POST",
        ).apply { initializeDefaultValues() }
        val stored = bean.clone() as io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
        val transport = buildSingBoxOutboundStreamSettings(stored) as V2RayTransportOptions_HTTPOptions
        assertEquals("POST", transport.method)
        assertEquals("POST", parseV2Ray(stored.toUriVMessVLESSTrojan(false)).httpMethod)
    }

    @Test
    fun vlessEncryptionSurvivesStorageAndLinkExport() {
        val key = "mlkem768x25519plus.native.0rtt.AAAA"
        val bean = parseV2Ray(
            "vless://00000000-0000-0000-0000-000000000001@example.test:443?type=tcp&encryption=$key&flow=xtls-rprx-vision",
        ).apply { initializeDefaultValues() }
        val stored = bean.clone() as io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
        assertEquals(key, stored.vlessEncryption)
        assertEquals("xtls-rprx-vision", stored.encryption)
        assertEquals(key, parseV2Ray(stored.toUriVMessVLESSTrojan(false)).vlessEncryption)
    }

    @Test
    fun vlessEncryptionNoneIsTreatedAsDisabled() {
        val bean = parseV2Ray(
            "vless://00000000-0000-0000-0000-000000000001@example.test:443?type=ws&encryption=none",
        ).apply { initializeDefaultValues() }
        assertEquals("", bean.vlessEncryption)
        assertEquals("", normalizeVlessEncryption(" None "))
    }

    @Test
    fun vlessInsecureParamEnablesSkipCertVerify() {
        val bean = parseV2Ray(
            "vless://00000000-0000-0000-0000-000000000001@example.test:443?type=tcp&security=tls&insecure=1",
        ).apply { initializeDefaultValues() }
        assertTrue(bean.allowInsecure == true)
    }

    @Test
    fun vlessFingerprintAlpnEarlyDataAndXudpMatchMihomo() {
        assertEquals("", normalizeUtlsFingerprint("none"))
        assertEquals("", normalizeUtlsFingerprint("unknown-browser"))
        assertEquals("chrome", normalizeUtlsFingerprint("chrome120"))
        assertEquals("firefox", normalizeUtlsFingerprint("Firefox120"))
        assertEquals("safari", normalizeUtlsFingerprint("safari16"))

        val wsBean = parseV2Ray(
            "vless://00000000-0000-0000-0000-000000000001@example.test:443?type=ws&security=tls&alpn=h2,http/1.1&ed=2048&fp=none",
        ).apply { initializeDefaultValues() }
        assertEquals("", wsBean.utlsFingerprint)
        assertEquals(2, wsBean.packetEncoding)
        assertEquals(listOf("http/1.1"), resolveSingBoxAlpn(wsBean))
        val wsTransport = buildSingBoxOutboundStreamSettings(wsBean) as V2RayTransportOptions_WebsocketOptions
        assertEquals(2048, wsTransport.max_early_data)
        assertEquals("Sec-WebSocket-Protocol", wsTransport.early_data_header_name)

        val grpcBean = parseV2Ray(
            "vless://00000000-0000-0000-0000-000000000001@example.test:443?type=grpc&security=tls&alpn=http/1.1&packetEncoding=none",
        ).apply { initializeDefaultValues() }
        assertEquals(0, grpcBean.packetEncoding)
        assertEquals(listOf("h2"), resolveSingBoxAlpn(grpcBean))

        val tcpBean = parseV2Ray(
            "vless://00000000-0000-0000-0000-000000000001@example.test:443?type=tcp&security=tls&alpn=h2,http/1.1",
        ).apply { initializeDefaultValues() }
        assertEquals(listOf("h2", "http/1.1"), resolveSingBoxAlpn(tcpBean))
    }

    @Test
    fun wrappedAndHtmlEscapedVlessRealityLinksRetainAllParameters() {
        val wrapped = """
            vless://00000000-0000-0000-0000-000000000001@216.23.80.204:28443?type=tcp&encryption=none&security=reality&pbk=PubKey123
            &flow=xtls-rprx-vision&sni=www.apple.com
            &fp=chrome&sid=2800f99682fd630c#ZT-SG-Vision
        """.trimIndent()
        val stitched = io.nekohasekai.sagernet.ktx.joinWrappedProxyLines(wrapped)
        assertEquals(1, stitched.size)
        val bean = parseV2Ray(stitched.single()).apply { initializeDefaultValues() }
        assertEquals("ZT-SG-Vision", bean.name)
        assertEquals("xtls-rprx-vision", bean.encryption)
        assertEquals("www.apple.com", bean.sni)
        assertEquals("chrome", bean.utlsFingerprint)
        assertEquals("PubKey123", bean.realityPubKey)
        assertEquals("2800f99682fd630c", bean.realityShortId)

        val escaped = "vless://00000000-0000-0000-0000-000000000001@216.23.80.204:28443?security=reality&amp;pbk=PubKey123&amp;peer=www.apple.com&amp;fp=chrome&amp;sid=abcd#Escaped"
        val unescaped = io.nekohasekai.sagernet.ktx.joinWrappedProxyLines(escaped).single()
        val parsedEscaped = parseV2Ray(unescaped).apply { initializeDefaultValues() }
        assertEquals("www.apple.com", parsedEscaped.sni)
        assertEquals("abcd", parsedEscaped.realityShortId)

        val noFlowExport = parsedEscaped.toUriVMessVLESSTrojan(false)
        assertFalse(noFlowExport.contains("flow="))
    }
}
