package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.Executable
import io.nekohasekai.sagernet.bg.FGS_START_NOT_ALLOWED_CLASS_NAME
import io.nekohasekai.sagernet.bg.isForegroundServiceStartNotAllowedClassName
import io.nekohasekai.sagernet.bg.proto.SpeedTestQueueRunner
import io.nekohasekai.sagernet.bg.proto.SpeedTestSnapshot
import io.nekohasekai.sagernet.bg.shouldIgnoreReload
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.TAG_BLOCK
import io.nekohasekai.sagernet.fmt.TAG_PROXY
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.parseCustomRuleDirectives
import io.nekohasekai.sagernet.fmt.reconcileUserRouteRule
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.validateExternalChainHopMapping
import io.nekohasekai.sagernet.group.reconcileSubscriptionProxies
import io.nekohasekai.sagernet.ui.filterOrderedProfileIds
import io.nekohasekai.sagernet.ui.formatBranchVersionTitle
import io.nekohasekai.sagernet.ui.shouldAutoTriggerSingleSpeedTestIpProbe
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.SingBoxOptions.Rule_DefaultOptions
import moe.matsuri.nb4a.makeSingBoxRule
import moe.matsuri.nb4a.net.LocalResolverImpl
import moe.matsuri.nb4a.proxy.neko.NekoBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class V1510Rc2AuditRegressionTest {

    private fun socksEntity(
        id: Long,
        name: String,
        host: String = "node$id.example.com",
        port: Int = 1080,
    ): ProxyEntity = ProxyEntity(id = id, groupId = 1L, type = ProxyEntity.TYPE_SOCKS).apply {
        putBean(
            SOCKSBean().apply {
                this.name = name
                this.serverAddress = host
                this.serverPort = port
                initializeDefaultValues()
            }
        )
    }

    @Test
    fun a01CustomRuleConfigActionsAndOutboundsSerializeCleanlyForSingBox114() {
        // 1. Default outbound (Proxy, 0L) + {"action": "route-options", "tls_fragment": true} -> NO "outbound" key
        val routeOptsRule = Rule_DefaultOptions().apply {
            makeSingBoxRule(listOf("full:fragment.example.com"), false)
        }
        val r1 = reconcileUserRouteRule(
            ruleObj = routeOptsRule,
            ruleOutboundId = 0L,
            resolvedOutboundTag = TAG_PROXY,
            rawCustomConfig = """{"action": "route-options", "tls_fragment": true}""",
        )
        assertNotNull(r1.rule)
        assertFalse(r1.warnMissingOutbound)
        assertFalse(r1.recordReferencedOutbound)
        assertFalse(r1.emitDnsRules)
        val map1 = r1.rule!!.asMap()
        assertFalse("Unexpected outbound in $map1", map1.containsKey("outbound"))
        assertEquals("route-options", map1["action"])
        assertEquals(true, map1["tls_fragment"])

        // 2. Default outbound (Proxy, 0L) + {"action": "reject", "method": "drop"} -> NO "outbound" key
        val rejectDropRule = Rule_DefaultOptions().apply {
            makeSingBoxRule(listOf("ads.example.com"), false)
        }
        val r2 = reconcileUserRouteRule(
            ruleObj = rejectDropRule,
            ruleOutboundId = 0L,
            resolvedOutboundTag = TAG_PROXY,
            rawCustomConfig = """{"action": "reject", "method": "drop"}""",
        )
        assertNotNull(r2.rule)
        val map2 = r2.rule!!.asMap()
        assertFalse("Unexpected outbound in $map2", map2.containsKey("outbound"))
        assertEquals("reject", map2["action"])
        assertEquals("drop", map2["method"])

        // 3. Block outbound (-2L) + {"outbound": "custom-out"} -> NO "action": "reject" key
        val customOutRule = Rule_DefaultOptions().apply {
            makeSingBoxRule(listOf("custom.example.com"), false)
        }
        val r3 = reconcileUserRouteRule(
            ruleObj = customOutRule,
            ruleOutboundId = -2L,
            resolvedOutboundTag = TAG_BLOCK,
            rawCustomConfig = """{"outbound": "custom-out"}""",
        )
        assertNotNull(r3.rule)
        assertFalse(r3.warnMissingOutbound)
        assertFalse(r3.recordReferencedOutbound)
        val map3 = r3.rule!!.asMap()
        assertFalse("Unexpected action=reject in $map3", map3.containsKey("action"))
        assertEquals("custom-out", map3["outbound"])

        // 4. Deleted profile outbound (9999L, resolvedOutboundTag = "") + {"action": "hijack-dns"} -> rule kept, no "outbound"
        val hijackRule = Rule_DefaultOptions().apply {
            port = mutableListOf(53)
        }
        val r4 = reconcileUserRouteRule(
            ruleObj = hijackRule,
            ruleOutboundId = 9999L,
            resolvedOutboundTag = "",
            rawCustomConfig = """{"action": "hijack-dns"}""",
        )
        assertNotNull(r4.rule)
        assertFalse(r4.warnMissingOutbound)
        assertFalse(r4.recordReferencedOutbound)
        val map4 = r4.rule!!.asMap()
        assertFalse("Unexpected outbound in $map4", map4.containsKey("outbound"))
        assertEquals("hijack-dns", map4["action"])

        // 5. Bypass action with explicit outbound in custom JSON preserves custom outbound without stray "proxy"
        val bypassRule = Rule_DefaultOptions().apply {
            makeSingBoxRule(listOf("lan.local"), false)
        }
        val r5 = reconcileUserRouteRule(
            ruleObj = bypassRule,
            ruleOutboundId = 0L,
            resolvedOutboundTag = TAG_PROXY,
            rawCustomConfig = """{"action": "bypass", "outbound": "direct"}""",
        )
        val map5 = r5.rule!!.asMap()
        assertEquals("bypass", map5["action"])
        assertEquals("direct", map5["outbound"])

        // 6. Deleted profile outbound WITHOUT custom override still drops rule and warns
        val missingOutRule = Rule_DefaultOptions().apply {
            makeSingBoxRule(listOf("broken.example.com"), false)
        }
        val r6 = reconcileUserRouteRule(
            ruleObj = missingOutRule,
            ruleOutboundId = 9999L,
            resolvedOutboundTag = "",
            rawCustomConfig = "",
        )
        assertNull(r6.rule)
        assertTrue(r6.warnMissingOutbound)

        assertTrue(parseCustomRuleDirectives("""{"action":"sniff"}""").usesNonRouteAction)
        assertFalse(parseCustomRuleDirectives("""{"action":"route","outbound":"custom"}""").usesNonRouteAction)
        assertTrue(parseCustomRuleDirectives("""{"action":"route","outbound":"custom"}""").hasCustomOutbound)
    }

    @Test
    fun a05ReloadIgnorePolicyAndFgsRefusalDetection() {
        // Never start service from reload() when Stopped or Idle
        assertTrue(shouldIgnoreReload(BaseService.State.Stopped, stoppingForShutdown = false))
        assertTrue(shouldIgnoreReload(BaseService.State.Stopped, stoppingForShutdown = true))
        assertTrue(shouldIgnoreReload(BaseService.State.Idle, stoppingForShutdown = false))

        // Ignore reload() when Stopping for explicit user shutdown, allow during in-flight reload restart
        assertTrue(shouldIgnoreReload(BaseService.State.Stopping, stoppingForShutdown = true))
        assertFalse(shouldIgnoreReload(BaseService.State.Stopping, stoppingForShutdown = false))

        // Normal active states accept reload()
        assertFalse(shouldIgnoreReload(BaseService.State.Connecting, stoppingForShutdown = false))
        assertFalse(shouldIgnoreReload(BaseService.State.Connected, stoppingForShutdown = false))

        assertTrue(isForegroundServiceStartNotAllowedClassName(FGS_START_NOT_ALLOWED_CLASS_NAME))
        assertFalse(isForegroundServiceStartNotAllowedClassName(SecurityException::class.java.name))
    }

    @Test
    fun a08LocalResolverUnifiedVpnGuardAcrossBgAndUi() {
        // 1. :bg VPN active -> vpnActive = true -> sentinel -1L when physical network missing
        val bgVpn = LocalResolverImpl.computeIsVpnActive(
            hasVpnServiceInstance = true,
            isBgProcess = true,
            serviceMode = Key.MODE_VPN,
            serviceState = BaseService.State.Connected,
            hasSystemVpnTransport = true,
        )
        assertTrue(bgVpn)
        assertEquals(
            LocalResolverImpl.MISSING_PHYSICAL_NETWORK_HANDLE,
            LocalResolverImpl.selectRawNetworkHandle(vpnActive = bgVpn, physicalNetworkHandle = null),
        )
        assertEquals(
            777L,
            LocalResolverImpl.selectRawNetworkHandle(vpnActive = bgVpn, physicalNetworkHandle = 777L),
        )

        // 2. :bg Proxy-only with 3rd-party VPN running (vpnService == null, even if prefs say MODE_VPN) -> false -> 0L
        val bgProxyWith3rdPartyVpn = LocalResolverImpl.computeIsVpnActive(
            hasVpnServiceInstance = false,
            isBgProcess = true,
            serviceMode = Key.MODE_VPN,
            serviceState = BaseService.State.Connected,
            hasSystemVpnTransport = true,
        )
        assertFalse(bgProxyWith3rdPartyVpn)
        assertEquals(
            0L,
            LocalResolverImpl.selectRawNetworkHandle(vpnActive = bgProxyWith3rdPartyVpn, physicalNetworkHandle = null),
        )

        // 3. UI process with active NekoPro VPN -> true -> -1L when physical network missing
        val uiActiveVpn = LocalResolverImpl.computeIsVpnActive(
            hasVpnServiceInstance = false,
            isBgProcess = false,
            serviceMode = Key.MODE_VPN,
            serviceState = BaseService.State.Connected,
            hasSystemVpnTransport = true,
        )
        assertTrue(uiActiveVpn)
        assertEquals(
            LocalResolverImpl.MISSING_PHYSICAL_NETWORK_HANDLE,
            LocalResolverImpl.selectRawNetworkHandle(vpnActive = uiActiveVpn, physicalNetworkHandle = 0L),
        )

        // 4. UI cold-start Idle with active system VPN transport -> fail-closed true -> -1L
        val uiColdStartWithVpn = LocalResolverImpl.computeIsVpnActive(
            hasVpnServiceInstance = false,
            isBgProcess = false,
            serviceMode = Key.MODE_VPN,
            serviceState = BaseService.State.Idle,
            hasSystemVpnTransport = true,
        )
        assertTrue(uiColdStartWithVpn)
        assertEquals(
            LocalResolverImpl.MISSING_PHYSICAL_NETWORK_HANDLE,
            LocalResolverImpl.selectRawNetworkHandle(vpnActive = uiColdStartWithVpn, physicalNetworkHandle = null),
        )

        // 5. UI cold-start Idle without VPN transport -> false -> 0L
        val uiColdStartNoVpn = LocalResolverImpl.computeIsVpnActive(
            hasVpnServiceInstance = false,
            isBgProcess = false,
            serviceMode = Key.MODE_VPN,
            serviceState = BaseService.State.Idle,
            hasSystemVpnTransport = false,
        )
        assertFalse(uiColdStartNoVpn)
        assertEquals(0L, LocalResolverImpl.selectRawNetworkHandle(vpnActive = uiColdStartNoVpn, physicalNetworkHandle = null))

        // 6. UI confirmed Stopped with 3rd-party VPN running -> false -> 0L
        val uiStoppedWith3rdPartyVpn = LocalResolverImpl.computeIsVpnActive(
            hasVpnServiceInstance = false,
            isBgProcess = false,
            serviceMode = Key.MODE_VPN,
            serviceState = BaseService.State.Stopped,
            hasSystemVpnTransport = true,
        )
        assertFalse(uiStoppedWith3rdPartyVpn)
        assertEquals(
            0L,
            LocalResolverImpl.selectRawNetworkHandle(vpnActive = uiStoppedWith3rdPartyVpn, physicalNetworkHandle = null),
        )
    }

    @Test
    fun a11SubscriptionPureRenameUpdatesNamePreservesTestsAndMatchesWithCustomJson() {
        // (a) Pure provider rename preserves ID and test/topology metrics while updating name
        val existing = socksEntity(id = 101L, name = "HK-01", host = "hk1.example.com", port = 443).apply {
            userOrder = 1L
            status = 1
            ping = 38
            speedTestMode = "download_upload"
            speedTestDownloadBitsPerSecond = 250_000_000L
            speedTestUploadBitsPerSecond = 120_000_000L
            entryIp = "203.0.113.10"
            entryProvider = "HKIX"
            exitIp = "198.51.100.20"
            exitProvider = "Cloudflare"
            ipInfoUpdatedAt = 1_700_000_000_000L
        }
        val renamedIncoming = SOCKSBean().apply {
            name = "HK-01-IEPL"
            serverAddress = "hk1.example.com"
            serverPort = 443
            initializeDefaultValues()
        }

        val diffA = reconcileSubscriptionProxies(
            groupId = 1L,
            exists = listOf(existing),
            proxies = listOf(renamedIncoming),
        )
        assertTrue(diffA.toAdd.isEmpty())
        assertTrue(diffA.toDelete.isEmpty())
        assertEquals(1, diffA.changed)
        assertEquals(setOf(101L), diffA.modifiedBeanIds)
        assertEquals(mapOf("HK-01" to "HK-01-IEPL"), diffA.updated)
        val updatedEntA = diffA.toUpdate.single()
        assertEquals(101L, updatedEntA.id)
        assertEquals("HK-01-IEPL", updatedEntA.requireBean().name)
        assertEquals(1, updatedEntA.status)
        assertEquals(38, updatedEntA.ping)
        assertEquals(250_000_000L, updatedEntA.speedTestDownloadBitsPerSecond)
        assertEquals("198.51.100.20", updatedEntA.exitIp)

        // (b) Provider rename on a profile with user customOutboundJson still matches by subscription fingerprint
        val customJson = """{"tcp_fast_open":true}"""
        val existingWithCustom = socksEntity(id = 202L, name = "JP-01", host = "jp1.example.com", port = 8443).apply {
            requireBean().customOutboundJson = customJson
            status = 1
            ping = 52
        }
        val renamedJp = SOCKSBean().apply {
            name = "JP-01-Tokyo"
            serverAddress = "jp1.example.com"
            serverPort = 8443
            initializeDefaultValues()
        }
        // Verify regular Deduplication.hash() still distinguishes customOutboundJson edits
        assertNotEquals(
            Protocols.Deduplication(existingWithCustom.requireBean(), "SOCKS5").hash(),
            Protocols.Deduplication(renamedJp, "SOCKS5").hash(),
        )
        assertEquals(
            Protocols.Deduplication(existingWithCustom.requireBean(), "SOCKS5").subscriptionHash(),
            Protocols.Deduplication(renamedJp, "SOCKS5").subscriptionHash(),
        )

        val diffB = reconcileSubscriptionProxies(
            groupId = 1L,
            exists = listOf(existingWithCustom),
            proxies = listOf(renamedJp),
        )
        assertTrue(diffB.toAdd.isEmpty())
        assertTrue(diffB.toDelete.isEmpty())
        val updatedEntB = diffB.toUpdate.single()
        assertEquals(202L, updatedEntB.id)
        assertEquals("JP-01-Tokyo", updatedEntB.requireBean().name)
        assertEquals(customJson, updatedEntB.requireBean().customOutboundJson)
        assertEquals(1, updatedEntB.status)
        assertEquals(52, updatedEntB.ping)
    }

    @Test
    fun a12NonMappableExternalHopInChainThrowsCleanIllegalStateException() {
        val fakeTcpExit = ProxyEntity(id = 10L, type = ProxyEntity.TYPE_HYSTERIA).apply {
            putBean(
                HysteriaBean().apply {
                    name = "Hy1-FakeTCP"
                    protocolVersion = 1
                    protocol = HysteriaBean.PROTOCOL_FAKETCP
                    serverAddress = "hy.example.com"
                    serverPorts = "443"
                    initializeDefaultValues()
                }
            )
        }
        val nekoExit = ProxyEntity(id = 11L, type = ProxyEntity.TYPE_NEKO).apply {
            putBean(
                NekoBean().apply {
                    name = "Legacy-Neko"
                    serverAddress = "neko.example.com"
                    serverPort = 443
                    initializeDefaultValues()
                }
            )
        }
        val socksEntry = socksEntity(id = 20L, name = "Entry-Socks")

        // Reverse chain order: index 0 = exit hop, index 1 = entry hop
        val hyErr = assertThrows(IllegalStateException::class.java) {
            validateExternalChainHopMapping(listOf(fakeTcpExit, socksEntry))
        }
        assertTrue("Unexpected message: ${hyErr.message}", hyErr.message!!.contains("Hy1-FakeTCP"))

        val nekoErr = assertThrows(IllegalStateException::class.java) {
            validateExternalChainHopMapping(listOf(nekoExit, socksEntry))
        }
        assertTrue("Unexpected message: ${nekoErr.message}", nekoErr.message!!.contains("Legacy-Neko"))

        // Unmappable external proxy as the outermost entry hop (index == lastIndex) does not need mapping
        validateExternalChainHopMapping(listOf(socksEntry, fakeTcpExit))
    }

    @Test
    fun a21ExecutableKillAllSparesUiTestPluginProcessesUnlessAlsoKillBg() {
        val uiTrojanGo = Executable.parseCmdlineTokens(
            "/data/app/lib/arm64/libtrojan-go.so\u0000-config\u0000/data/user/0/io.nekohasekai.sagernet/cache/tmpcfg_ui/pid-111/ui_trojan_go_500_1.json\u0000"
        )
        val uiNaive = Executable.parseCmdlineTokens(
            "/data/app/lib/arm64/libnaive.so\u0000/data/user/0/io.nekohasekai.sagernet/cache/tmpcfg_ui/pid-111/ui_naive_500_2.json\u0000"
        )
        val uiHysteria = Executable.parseCmdlineTokens(
            "/data/app/lib/arm64/libhysteria.so\u0000--no-check\u0000--config\u0000/data/user/0/io.nekohasekai.sagernet/cache/ui_hysteria_500_3.json\u0000--log-level\u0000warn\u0000client\u0000"
        )
        val bgHysteria = Executable.parseCmdlineTokens(
            "/data/app/lib/arm64/libhysteria.so\u0000--no-check\u0000--config\u0000/data/user/0/io.nekohasekai.sagernet/cache/tmpcfg/pid-222/bg_hysteria_500_1.json\u0000--log-level\u0000warn\u0000client\u0000"
        )
        val bgProcess = Executable.parseCmdlineTokens("io.nekohasekai.sagernet:bg\u0000")
        val unrelated = Executable.parseCmdlineTokens("/system/bin/sh\u0000-c\u0000echo\u0000")

        assertFalse(Executable.shouldKillProcess(uiTrojanGo, alsoKillBg = false))
        assertFalse(Executable.shouldKillProcess(uiNaive, alsoKillBg = false))
        assertFalse(Executable.shouldKillProcess(uiHysteria, alsoKillBg = false))
        assertTrue(Executable.shouldKillProcess(bgHysteria, alsoKillBg = false))
        assertFalse(Executable.shouldKillProcess(bgProcess, alsoKillBg = false))
        assertFalse(Executable.shouldKillProcess(unrelated, alsoKillBg = false))

        assertTrue(Executable.shouldKillProcess(uiTrojanGo, alsoKillBg = true))
        assertTrue(Executable.shouldKillProcess(uiNaive, alsoKillBg = true))
        assertTrue(Executable.shouldKillProcess(uiHysteria, alsoKillBg = true))
        assertTrue(Executable.shouldKillProcess(bgHysteria, alsoKillBg = true))
        assertTrue(Executable.shouldKillProcess(bgProcess, alsoKillBg = true))
        assertFalse(Executable.shouldKillProcess(unrelated, alsoKillBg = true))
    }

    @Test
    fun a22a23a30InlineSearchOrderingSpeedTestAutoProbeGuardAndAboutTitle() {
        // A-22: Pre-sorted order (e.g. BY_DELAY: 30 -> 10 -> 40 -> 20) is preserved during filtering & clearing
        val p10 = socksEntity(10L, "HK-Alpha", host = "10.0.0.10")
        val p20 = socksEntity(20L, "US-Beta", host = "10.0.0.20")
        val p30 = socksEntity(30L, "HK-Fastest", host = "10.0.0.30")
        val p40 = socksEntity(40L, "HK-Backup", host = "198.51.100.40")
        val profilesById = hashMapOf(10L to p10, 20L to p20, 30L to p30, 40L to p40)
        val sortedByDelayIds = listOf(30L, 10L, 40L, 20L)

        assertEquals(
            listOf(30L, 10L, 40L),
            filterOrderedProfileIds(sortedByDelayIds, profilesById, query = "hk", hideAddress = false),
        )
        assertEquals(
            sortedByDelayIds,
            filterOrderedProfileIds(sortedByDelayIds, profilesById, query = "", hideAddress = false),
        )
        // When hideAddress = true, searching by raw IP address does not leak/match hidden host
        assertEquals(
            listOf(40L),
            filterOrderedProfileIds(sortedByDelayIds, profilesById, query = "198.51.100.40", hideAddress = false),
        )
        assertTrue(
            filterOrderedProfileIds(sortedByDelayIds, profilesById, query = "198.51.100.40", hideAddress = true).isEmpty(),
        )

        // A-23: Auto-trigger single speedTest IP probe ONLY when clean, completed, uncancelled, and error-free
        val okSnap = SpeedTestSnapshot(
            profileId = 10L,
            profileName = "HK-Alpha",
            mode = "download_upload",
            stage = SpeedTestQueueRunner.STAGE_COMPLETE,
            downloadBitsPerSecond = 100_000_000L,
            done = true,
        )
        assertTrue(
            shouldAutoTriggerSingleSpeedTestIpProbe(
                isSingle = true,
                hasTargetProfile = true,
                consentGranted = true,
                hasFailures = false,
                hasTestFailure = false,
                singleResult = okSnap,
            )
        )
        assertFalse(
            shouldAutoTriggerSingleSpeedTestIpProbe(
                isSingle = true,
                hasTargetProfile = true,
                consentGranted = true,
                hasFailures = true,
                hasTestFailure = false,
                singleResult = okSnap,
            )
        )
        assertFalse(
            shouldAutoTriggerSingleSpeedTestIpProbe(
                isSingle = true,
                hasTargetProfile = true,
                consentGranted = true,
                hasFailures = false,
                hasTestFailure = true,
                singleResult = okSnap,
            )
        )
        assertFalse(
            shouldAutoTriggerSingleSpeedTestIpProbe(
                isSingle = true,
                hasTargetProfile = true,
                consentGranted = true,
                hasFailures = false,
                hasTestFailure = false,
                singleResult = okSnap.copy(error = "timeout", stage = SpeedTestQueueRunner.STAGE_ERROR),
            )
        )
        assertFalse(
            shouldAutoTriggerSingleSpeedTestIpProbe(
                isSingle = true,
                hasTargetProfile = true,
                consentGranted = true,
                hasFailures = false,
                hasTestFailure = false,
                singleResult = okSnap.copy(cancelled = true, stage = SpeedTestQueueRunner.STAGE_CANCELLED),
            )
        )
        assertFalse(
            shouldAutoTriggerSingleSpeedTestIpProbe(
                isSingle = true,
                hasTargetProfile = true,
                consentGranted = true,
                hasFailures = false,
                hasTestFailure = false,
                singleResult = null,
            )
        )

        // A-30b: formatBranchVersionTitle avoids double "Neko-Pro-Neko-Pro-" prefix
        assertEquals("Neko-Pro-1.5.10-rc2", formatBranchVersionTitle("1.5.10-rc2"))
        assertEquals("Neko-Pro-1.5.10-rc2", formatBranchVersionTitle("Neko-Pro-1.5.10-rc2"))
        assertEquals("neko-pro-1.5.10-rc2 DEBUG", formatBranchVersionTitle("neko-pro-1.5.10-rc2 DEBUG"))
    }
}
