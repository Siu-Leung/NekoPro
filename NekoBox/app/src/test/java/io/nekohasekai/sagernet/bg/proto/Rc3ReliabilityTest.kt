package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.fmt.sanitizeForExport
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Rc3ReliabilityTest {
    @Test fun testBudgetFollowsDetoursAndTerminatesOnCycles() {
        val config = """{"outbounds":[
            {"tag":"a","type":"selector","outbounds":["b"]},
            {"tag":"b","type":"direct","detour":"a"},
            {"tag":"c","type":"direct","detour":"d"},
            {"tag":"d","type":"mieru"}
        ]}"""
        assertFalse(usesMieru(config, "a"))
        assertTrue(usesMieru(config, "c"))
        assertTrue(usesMieru("""{"type":"mieru"}""", "proxy"))
        assertFalse(usesMieru("null", "proxy"))
    }

    @Test fun nonTlsExportDoesNotCarryOldCertificatePins() {
        val original = VMessBean().apply {
            initializeDefaultValues()
            security = "none"
            pinnedPeerCertificateSha256 = "old"
        }
        val exported = original.sanitizeForExport() as VMessBean
        assertEquals("", exported.pinnedPeerCertificateSha256)
        assertEquals("old", original.pinnedPeerCertificateSha256)
    }

    @Test fun invalidJsonShapesDoNotCrashProfileOrTunPreview() {
        val tun = AndroidTunSettings(1400, 0)
        for (raw in listOf("null", "[]", """{"type":null}""", """{"type":42}""",
                """{"inbounds":[null,{"type":null},{"type":{}}]}""")) {
            assertEquals(raw, tun.align(raw))
            val bean = ConfigBean().apply { type = 1; config = raw }
            assertEquals("sing-box outbound", bean.displayType())
        }
    }
}
