package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.computeNetworkResetDelayMs
import io.nekohasekai.sagernet.ui.profile.ConfigEditActivity
import moe.matsuri.nb4a.net.LocalResolverImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress

class LifecycleAndStorageHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun networkResetDelaySchedulesTrailingResetForRapidHandovers() {
        // First reset or reset after loss runs immediately.
        assertEquals(0L, computeNetworkResetDelayMs(hadLoss = false, lastResetAtMs = 0L, nowMs = 1000L, debounceMs = 500L))
        assertEquals(0L, computeNetworkResetDelayMs(hadLoss = true, lastResetAtMs = 900L, nowMs = 1000L, debounceMs = 500L))
        // Rapid second handover within 500ms schedules trailing delay for remaining window instead of dropping.
        assertEquals(350L, computeNetworkResetDelayMs(hadLoss = false, lastResetAtMs = 1000L, nowMs = 1150L, debounceMs = 500L))
        // Once debounce window elapses, runs immediately.
        assertEquals(0L, computeNetworkResetDelayMs(hadLoss = false, lastResetAtMs = 1000L, nowMs = 1500L, debounceMs = 500L))
    }

    @Test
    fun localResolverTreatsStoppingAsVpnActiveAndFiltersFamilies() {
        assertTrue(
            LocalResolverImpl.computeIsVpnActive(
                hasVpnServiceInstance = false,
                isBgProcess = false,
                serviceMode = Key.MODE_VPN,
                serviceState = BaseService.State.Stopping,
                hasSystemVpnTransport = false,
            )
        )

        val v4 = InetAddress.getByName("1.1.1.1")
        val v6 = InetAddress.getByName("2606:4700:4700::1111")
        val mixed = arrayOf(v4, v6)
        assertEquals(listOf(v4), LocalResolverImpl.filterAddressesForNetwork(mixed, "ip4"))
        assertEquals(listOf(v6), LocalResolverImpl.filterAddressesForNetwork(mixed, "ip6"))
        assertEquals(listOf(v4, v6), LocalResolverImpl.filterAddressesForNetwork(mixed, "ip"))
    }

    @Test
    fun configEditDraftValidatorRejectsPathsOutsideDraftDir() {
        val draftDir = File(tempFolder.root, ConfigEditActivity.DRAFT_DIR_NAME).apply { mkdirs() }
        val inside = File(draftDir, "draft_1.json").apply { writeText("{}") }
        val outside = File(tempFolder.root, "clash_api.secret").apply { writeText("secret") }
        val traversal = File(draftDir, "../clash_api.secret").path

        assertNotNull(ConfigEditActivity.resolveValidatedDraftFile(inside.absolutePath, draftDir))
        assertNull(ConfigEditActivity.resolveValidatedDraftFile(outside.absolutePath, draftDir))
        assertNull(ConfigEditActivity.resolveValidatedDraftFile(traversal, draftDir))
        assertNull(ConfigEditActivity.resolveValidatedDraftFile(File(draftDir, "missing.json").absolutePath, draftDir))
    }
}
