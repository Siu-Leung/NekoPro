package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.bg.ProxyService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.fmt.TAG_BLOCK
import io.nekohasekai.sagernet.fmt.TAG_PROXY
import io.nekohasekai.sagernet.fmt.reconcileUserRouteRule
import io.nekohasekai.sagernet.ui.validBackupProxyGraphReferences
import io.nekohasekai.sagernet.ui.validateDnsPreferenceEntries
import io.nekohasekai.sagernet.utils.CrashHandler
import moe.matsuri.nb4a.SingBoxOptions.Rule_DefaultOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ConfigAndBackupHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sagerConnectionServiceClassFallsBackSafelyOnUnknownMode() {
        assertEquals(ProxyService::class.java, SagerConnection.resolveServiceClassForMode(Key.MODE_PROXY))
        assertEquals(VpnService::class.java, SagerConnection.resolveServiceClassForMode(Key.MODE_VPN))
        assertEquals(VpnService::class.java, SagerConnection.resolveServiceClassForMode("corrupted_mode"))
        assertEquals(VpnService::class.java, SagerConnection.resolveServiceClassForMode(null))
    }

    @Test
    fun crashHandlerLoopBreakerSuppressesRapidRebirthAndRecoversAfterWindow() {
        val marker = File(tempFolder.root, "crash_timestamps.txt")
        // First crash allows rebirth
        assertTrue(CrashHandler.shouldTriggerRebirth(marker, nowMs = 10_000L))
        // Second crash within 10s window suppresses rebirth
        assertFalse(CrashHandler.shouldTriggerRebirth(marker, nowMs = 15_000L))
        // Crash after window expires allows rebirth again
        assertTrue(CrashHandler.shouldTriggerRebirth(marker, nowMs = 30_000L))
    }

    @Test
    fun brokenPinnedRouteTargetDoesNotFallbackToProxyAndEmptyCustomJsonKeepsDnsProjection() {
        // Broken pinned profile (ruleOutboundId > 0, resolvedOutboundTag == "") with empty route-options
        // must fail closed (warnMissingOutbound = true) rather than silently routing to TAG_PROXY.
        val brokenPinned = reconcileUserRouteRule(
            ruleObj = Rule_DefaultOptions().apply { domain = listOf("pinned.example") },
            ruleOutboundId = 42L,
            resolvedOutboundTag = "",
            rawCustomConfig = """{"action":"route-options"}""",
        )
        assertNull(brokenPinned.rule)
        assertTrue(brokenPinned.warnMissingOutbound)

        // GUI Block with explicit custom route still honors TAG_PROXY.
        val blockOverride = reconcileUserRouteRule(
            ruleObj = Rule_DefaultOptions().apply { domain = listOf("override.example") },
            ruleOutboundId = -2L,
            resolvedOutboundTag = TAG_BLOCK,
            rawCustomConfig = """{"action":"route"}""",
        )
        assertEquals(TAG_PROXY, blockOverride.rule?.outbound)
        assertFalse(blockOverride.warnMissingOutbound)

        // Empty custom JSON "{}" behaves identically to blank for DNS rule projection.
        val emptyCustom = reconcileUserRouteRule(
            ruleObj = Rule_DefaultOptions().apply { domain = listOf("dns.example") },
            ruleOutboundId = 0L,
            resolvedOutboundTag = TAG_PROXY,
            rawCustomConfig = "{}",
        )
        assertNotNull(emptyCustom.rule)
        assertTrue(emptyCustom.emitDnsRules)
    }

    @Test
    fun backupProxyGraphValidatorRejectsDanglingChainAndGroupProxyIds() {
        val validIds = setOf(1L, 2L, 3L)
        assertTrue(
            validBackupProxyGraphReferences(
                chainHopIds = listOf(listOf(1L, 2L)),
                groupFrontLandingIds = listOf(1L to 3L, -1L to -1L),
                profileIds = validIds,
            )
        )
        assertFalse(
            validBackupProxyGraphReferences(
                chainHopIds = listOf(listOf(1L, 99L)),
                groupFrontLandingIds = emptyList(),
                profileIds = validIds,
            )
        )
        assertFalse(
            validBackupProxyGraphReferences(
                chainHopIds = emptyList(),
                groupFrontLandingIds = listOf(99L to -1L),
                profileIds = validIds,
            )
        )
        assertFalse(
            validBackupProxyGraphReferences(
                chainHopIds = emptyList(),
                groupFrontLandingIds = listOf(-1L to 99L),
                profileIds = validIds,
            )
        )
    }

    @Test
    fun validateDnsPreferenceEntriesAcceptsValidAndRejectsInvalid() {
        assertNull(validateDnsPreferenceEntries("https://dns.google/dns-query\n8.8.8.8", "dns-remote"))
        assertNull(validateDnsPreferenceEntries("223.5.5.5\n[2001:4860:4860::8888]:53", "dns-direct"))
        assertNotNull(validateDnsPreferenceEntries("   \n  ", "dns-remote"))
        assertNotNull(validateDnsPreferenceEntries("ftp://invalid.example", "dns-remote"))
    }
}
