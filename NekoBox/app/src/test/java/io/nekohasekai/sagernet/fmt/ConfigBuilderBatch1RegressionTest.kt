package io.nekohasekai.sagernet.fmt

import moe.matsuri.nb4a.SingBoxOptions.CustomSingBoxOption
import moe.matsuri.nb4a.SingBoxOptions.DNSRule_DefaultOptions
import moe.matsuri.nb4a.SingBoxOptions.Outbound_VLESSOptions
import moe.matsuri.nb4a.SingBoxOptions.Outbound_VLESSXHTTPOptions
import moe.matsuri.nb4a.makeSingBoxRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigBuilderBatch1RegressionTest {

    @Test
    fun fixedNodeRuleResolvesExplicitMemberTagUnderSelectorInsteadOfDynamicProxyTag() {
        val selectorTags = mapOf(10L to "HK-01", 20L to "JP-02")

        // Under buildSelector = true, outId == mainProxyId (10L) MUST resolve to "HK-01", not TAG_PROXY ("proxy")
        assertEquals(TAG_PROXY, resolveRuleOutboundTag(0L, mainProxyId = 10L, buildSelector = true, tagMap = selectorTags))
        assertEquals(TAG_BYPASS, resolveRuleOutboundTag(-1L, mainProxyId = 10L, buildSelector = true, tagMap = selectorTags))
        assertEquals(TAG_BLOCK, resolveRuleOutboundTag(-2L, mainProxyId = 10L, buildSelector = true, tagMap = selectorTags))
        assertEquals("HK-01", resolveRuleOutboundTag(10L, mainProxyId = 10L, buildSelector = true, tagMap = selectorTags))
        assertEquals("JP-02", resolveRuleOutboundTag(20L, mainProxyId = 10L, buildSelector = true, tagMap = selectorTags))
        assertEquals("", resolveRuleOutboundTag(999L, mainProxyId = 10L, buildSelector = true, tagMap = selectorTags))

        // Under buildSelector = false, outId == mainProxyId (10L) maps to TAG_PROXY ("proxy")
        val singleTags = mapOf(20L to "c-20-20")
        assertEquals(TAG_PROXY, resolveRuleOutboundTag(10L, mainProxyId = 10L, buildSelector = false, tagMap = singleTags))
        assertEquals("c-20-20", resolveRuleOutboundTag(20L, mainProxyId = 10L, buildSelector = false, tagMap = singleTags))
        assertEquals("", resolveRuleOutboundTag(999L, mainProxyId = 10L, buildSelector = false, tagMap = singleTags))
    }

    @Test
    fun selectorTagAllocatorDeduplicatesBuiltInAndCustomReservedTags() {
        val customConfig = """
            {
              "outbounds": [{"type": "socks", "tag": "custom-socks"}],
              "endpoints": [{"type": "wireguard", "tag": "custom-wg"}]
            }
        """.trimIndent()
        val extraReserved = extractCustomOutboundTags(customConfig)
        assertEquals(setOf("custom-socks", "custom-wg"), extraReserved)

        val allocator = SelectorTagAllocator(extraReserved)
        allocator.reserve("g-7")

        assertEquals("proxy-1", allocator.allocate("proxy"))
        assertEquals("proxy-2", allocator.allocate("proxy"))
        assertEquals("direct-1", allocator.allocate("direct"))
        assertEquals("bypass-1", allocator.allocate("bypass"))
        assertEquals("block-1", allocator.allocate("block"))
        assertEquals("dns-out-1", allocator.allocate("dns-out"))
        assertEquals("custom-socks-1", allocator.allocate("custom-socks"))
        assertEquals("custom-wg-1", allocator.allocate("custom-wg"))
        assertEquals("g-7-1", allocator.allocate("g-7"))
        assertEquals("node", allocator.allocate("   "))
        assertEquals("Tokyo-01", allocator.allocate("Tokyo-01"))
        assertEquals("Tokyo-01-1", allocator.allocate("Tokyo-01"))
    }

    @Test
    fun extraProxiesReuseExistingSelectorChainTagInsteadOfRebuildingDuplicateHops() {
        val tagMap = linkedMapOf(
            1L to "HK-01",
            2L to "MultiHop-Chain",
        )
        val builtIds = mutableListOf<Long>()

        populateExtraProxyTags(listOf(2L, 3L), tagMap) { id ->
            builtIds += id
            "c-$id-$id"
        }

        // Chain 2L was already built in the selector group and MUST NOT be built a second time
        assertEquals(listOf(3L), builtIds)
        assertEquals("MultiHop-Chain", tagMap[2L])
        assertEquals("c-3-3", tagMap[3L])
    }

    @Test
    fun packageScopedRuleSkipsWhenAllAppsUninstalledOrInNonVpnMode() {
        val uninstalledPackages = setOf("com.example.removed")
        val emptyUids = resolvePackageUids(uninstalledPackages) { null }
        assertTrue(emptyUids.isEmpty())
        assertTrue(shouldSkipPackageScopedRule(uninstalledPackages, isVPN = true, resolvedUids = emptyUids))

        val mixedPackages = setOf("com.example.removed", "com.example.installed", "com.example.root")
        val resolvedUids = resolvePackageUids(mixedPackages) { pkg ->
            when (pkg) {
                "com.example.installed" -> 10142
                "com.example.root" -> 0 // below 1000 must be filtered out
                else -> null
            }
        }
        assertEquals(listOf(10142), resolvedUids)
        assertFalse(shouldSkipPackageScopedRule(mixedPackages, isVPN = true, resolvedUids = resolvedUids))
        assertTrue(shouldSkipPackageScopedRule(mixedPackages, isVPN = false, resolvedUids = resolvedUids))

        // Global rules without packages are never skipped by the package guard
        assertFalse(shouldSkipPackageScopedRule(emptySet(), isVPN = false, resolvedUids = emptyList()))
    }

    @Test
    fun fakeIpUserProxyRulesSuppressHttpsSvcbBeforeRemoteAndPlacePtrAfterUserRules() {
        fun baseRuleFor(domainSpec: String): DNSRule_DefaultOptions = DNSRule_DefaultOptions().apply {
            makeSingBoxRule(listOf(domainSpec))
        }

        // 1. User proxy rule (outId == 0L) under FakeIP emits [dns-fake, NOERROR HTTPS/SVCB, dns-remote]
        val defaultProxyRules = buildUserRuleDnsRules(
            outId = 0L,
            resolvedOutboundTag = TAG_PROXY,
            useFakeDns = true,
            makeBaseRule = { baseRuleFor("full:app.example.com") },
        )
        assertEquals(3, defaultProxyRules.size)
        assertEquals("dns-fake", defaultProxyRules[0].server)
        assertEquals(listOf("tun-in"), defaultProxyRules[0].inbound)
        assertEquals(listOf("A", "AAAA"), defaultProxyRules[0].query_type)

        assertNull(defaultProxyRules[1].server)
        assertEquals("predefined", defaultProxyRules[1].action)
        assertEquals("NOERROR", defaultProxyRules[1].rcode)
        assertEquals(listOf("tun-in"), defaultProxyRules[1].inbound)
        assertEquals(listOf("HTTPS", "SVCB"), defaultProxyRules[1].query_type)

        assertEquals("dns-remote", defaultProxyRules[2].server)

        // 2. Fixed-node rule (outId > 0L) under FakeIP emits the same 3 ordered rules when valid
        val fixedNodeRules = buildUserRuleDnsRules(
            outId = 10L,
            resolvedOutboundTag = "HK-01",
            useFakeDns = true,
            makeBaseRule = { baseRuleFor("full:pinned.example.com") },
        )
        assertEquals(3, fixedNodeRules.size)
        assertEquals("dns-fake", fixedNodeRules[0].server)
        assertEquals("predefined", fixedNodeRules[1].action)
        assertEquals(listOf("HTTPS", "SVCB"), fixedNodeRules[1].query_type)
        assertEquals("dns-remote", fixedNodeRules[2].server)

        // Missing/deleted target outbound produces no DNS rules
        assertTrue(
            buildUserRuleDnsRules(
                outId = 999L,
                resolvedOutboundTag = "",
                useFakeDns = true,
                makeBaseRule = { baseRuleFor("full:dead.example.com") },
            ).isEmpty()
        )

        // 3. Runtime DNS rule assembly places user LAN PTR rules BEFORE built-in private PTR NXDOMAIN
        val groupRule = DNSRule_DefaultOptions().apply {
            domain = listOf("node.entry.example")
            server = "dns-group-1"
        }
        val userLanPtrRule = buildUserRuleDnsRules(
            outId = -1L,
            resolvedOutboundTag = TAG_BYPASS,
            useFakeDns = true,
            makeBaseRule = { baseRuleFor("domain:168.192.in-addr.arpa") },
        )
        val assembled = assembleRuntimeDnsRules(
            groupNodeDnsRules = listOf(groupRule),
            directForceDomains = listOf("full:bootstrap.example.com"),
            userDnsRules = userLanPtrRule + defaultProxyRules,
            enableDnsRouting = true,
            isGlobalMode = false,
            useFakeDns = true,
        )

        // Expected order:
        // [0] groupNodeDnsRules ("dns-group-1")
        // [1] directForceDomains ("dns-direct")
        // [2] userLanPtrRule ("dns-direct" for 168.192.in-addr.arpa)
        // [3..5] defaultProxyRules (dns-fake, HTTPS/SVCB NOERROR, dns-remote)
        // [6] built-in private/FakeIP PTR NXDOMAIN rule (with query_type = ["PTR"])
        // [7..8] global FakeIP catch-all (dns-fake, HTTPS/SVCB NOERROR)
        assertEquals(9, assembled.size)
        assertEquals("dns-group-1", assembled[0].server)
        assertEquals("dns-direct", assembled[1].server)
        assertEquals("dns-direct", assembled[2].server)
        assertEquals(listOf("168.192.in-addr.arpa"), assembled[2].domain_suffix)

        val ptrRule = assembled[6]
        assertEquals(listOf("PTR"), ptrRule.query_type)
        assertEquals("predefined", ptrRule.action)
        assertEquals("NXDOMAIN", ptrRule.rcode)
        assertTrue(ptrRule.domain_suffix.contains("168.192.in-addr.arpa"))
        assertTrue(ptrRule.domain_suffix.contains("18.198.in-addr.arpa"))

        assertEquals("dns-fake", assembled[7].server)
        assertEquals("predefined", assembled[8].action)
        assertEquals(listOf("HTTPS", "SVCB"), assembled[8].query_type)
    }

    @Test
    fun exportModeOmitsForkOnlySniffOverrideDestinationField() {
        val runtimeMap = buildSniffRouteRule(needSniffOverride = true, forExport = false).asMap()
        assertEquals("sniff", runtimeMap["action"])
        assertEquals(true, runtimeMap["sniff_override_destination"])

        val exportedMap = buildSniffRouteRule(needSniffOverride = true, forExport = true).asMap()
        assertEquals("sniff", exportedMap["action"])
        assertFalse(exportedMap.containsKey("sniff_override_destination"))
    }

    @Test
    fun vlessXhttpOutboundSkipsSingBoxMultiplex() {
        assertFalse(shouldAttachMultiplex(Outbound_VLESSXHTTPOptions()))
        assertFalse(
            shouldAttachMultiplex(
                CustomSingBoxOption("""{"type":"vless_xhttp"}"""),
                customType = "vless_xhttp",
            )
        )
        assertTrue(shouldAttachMultiplex(Outbound_VLESSOptions()))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun clashApiCorsAllowsLoopbackOnlyByDefaultAndEnablesPnaOnlyForCustomHttpsPanel() {
        val localClash = buildClashApiOptions(
            secretValue = "sec-1",
            externalUiPath = "/data/files/metacubexd",
            yacdUrl = "http://127.0.0.1:9090/panel/metacubexd/",
        )
        val localMap = localClash.asMap()
        assertEquals(
            listOf("http://127.0.0.1:9090", "http://localhost:9090"),
            localMap["access_control_allow_origin"] as List<String>,
        )
        assertEquals(false, localMap["access_control_allow_private_network"])

        val customClash = buildClashApiOptions(
            secretValue = "sec-2",
            externalUiPath = "/data/files/metacubexd",
            yacdUrl = "https://Panel.Example.com:8443/#/proxies",
        )
        val customMap = customClash.asMap()
        assertEquals(
            listOf("http://127.0.0.1:9090", "http://localhost:9090", "https://panel.example.com:8443"),
            customMap["access_control_allow_origin"] as List<String>,
        )
        assertEquals(true, customMap["access_control_allow_private_network"])

        assertEquals("https://panel.example.com", customHttpsOriginOrNull("https://panel.example.com:443/ui"))
        assertNull(customHttpsOriginOrNull("http://evil.example.com/ui"))
    }

    @Test
    fun encryptedDirectDnsDoesNotSilentlyAppendCleartextLocalFallback() {
        // Single encrypted DoH server -> single direct server, no fallback to dns-local
        val singleDoH = buildDirectDnsServers(
            directDNS = listOf("https://223.5.5.5/dns-query"),
            forExport = false,
            allowSystemFallbackForEncrypted = false,
        )
        assertEquals(1, singleDoH.size)
        assertEquals("https", singleDoH.single().type)
        assertEquals("dns-direct", singleDoH.single().tag)

        // Multiple encrypted servers -> fallback strictly across encrypted members
        val dualEncrypted = buildDirectDnsServers(
            directDNS = listOf("https://223.5.5.5/dns-query", "tls://1.12.12.12"),
            forExport = false,
            allowSystemFallbackForEncrypted = false,
        )
        assertEquals(3, dualEncrypted.size)
        assertEquals("fallback", dualEncrypted.last().type)
        assertEquals(listOf("dns-direct-1", "dns-direct-2"), dualEncrypted.last().servers)

        // Explicit opt-in flag appends dns-local after encrypted server
        val optInFallback = buildDirectDnsServers(
            directDNS = listOf("https://223.5.5.5/dns-query"),
            forExport = false,
            allowSystemFallbackForEncrypted = true,
        )
        assertEquals(2, optInFallback.size)
        assertEquals(listOf("dns-direct-1", "dns-local"), optInFallback.last().servers)

        // Explicit "local" entry in directDNS also includes dns-local
        val explicitLocal = buildDirectDnsServers(
            directDNS = listOf("https://223.5.5.5/dns-query", "local"),
            forExport = false,
            allowSystemFallbackForEncrypted = false,
        )
        assertEquals(2, explicitLocal.size)
        assertEquals(listOf("dns-direct-1", "dns-local"), explicitLocal.last().servers)

        // Cleartext UDP direct DNS preserves automatic dns-local fallback
        val cleartextUdp = buildDirectDnsServers(
            directDNS = listOf("223.5.5.5"),
            forExport = false,
            allowSystemFallbackForEncrypted = false,
        )
        assertEquals(2, cleartextUdp.size)
        assertEquals("udp", cleartextUdp.first().type)
        assertEquals(listOf("dns-direct-1", "dns-local"), cleartextUdp.last().servers)
    }
}
