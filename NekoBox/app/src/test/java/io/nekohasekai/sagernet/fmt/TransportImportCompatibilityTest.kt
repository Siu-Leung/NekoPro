package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.fmt.mieru.buildSingBoxOutboundMieruBean
import io.nekohasekai.sagernet.fmt.mieru.parseMieru
import io.nekohasekai.sagernet.fmt.mieru.toUri
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStreamSettings
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.fmt.v2ray.toUriVMessVLESSTrojan
import moe.matsuri.nb4a.SingBoxOptions.V2RayTransportOptions_HTTPOptions
import org.junit.Assert.assertEquals
import org.junit.Test

class TransportImportCompatibilityTest {
    @Test
    fun mieruLinkRetainsTrafficPatternThroughStorageAndExport() {
        val bean = parseMieru("mieru://user:pass@example.test:443?transport=UDP&traffic-pattern=AbCd%3D").apply {
            initializeDefaultValues()
        }
        val stored = bean.clone()
        assertEquals("AbCd=", buildSingBoxOutboundMieruBean(stored).traffic_pattern)
        assertEquals("AbCd=", parseMieru(stored.toUri()).trafficPattern)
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
}
