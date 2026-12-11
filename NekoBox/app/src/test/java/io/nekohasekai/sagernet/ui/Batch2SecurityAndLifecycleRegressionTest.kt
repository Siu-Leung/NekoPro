package io.nekohasekai.sagernet.ui

import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.bg.VpnRouteSpec
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.bg.computeVpnRoutes
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.SubscriptionParseException
import io.nekohasekai.sagernet.ktx.parseProxies
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.formatWifiState
import moe.matsuri.nb4a.utils.SendLog
import moe.matsuri.nb4a.utils.Util
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Batch2SecurityAndLifecycleRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun uriSubscriptionRejectsCorruptRecognizedProxyEntriesWhileManualImportStaysPermissive() = runBlocking {
        val validVless = "vless://00000000-0000-0000-0000-000000000001@node1.example.com:443?type=tcp&security=tls#HK 01 VIP"
        val validSocks = "socks5://alice:secret-pw@node2.example.com:1080#SG-02"

        // Metadata, comments, blank lines, and bare informational https:// links are ignored cleanly
        val cleanPayload = """
            # profile-title: Example Subscription
            // comment line
            STATUS=Remaining 100GB
            REMARKS=ExampleProvider
            https://portal.example.com/account

            $validVless
            $validSocks
        """.trimIndent()
        val parsedSub = parseProxies(cleanPayload, forSubscription = true)
        assertEquals(listOf("HK 01 VIP", "SG-02"), parsedSub.map { it.name })
        val b64Clean = Util.b64EncodeUrlSafe(cleanPayload.toByteArray(Charsets.UTF_8))
        assertEquals(listOf("HK 01 VIP", "SG-02"), RawUpdater.parseSubscription(b64Clean)?.map { it.name })

        // Known unsupported legacy URI schemes (ssr://, brook://) are cleanly skipped in mixed subscriptions
        for (unsupported in listOf(
            "ssr://c3NyLmV4YW1wbGUuY29tOjQ0MzpvcmlnaW46YWVzLTI1Ni1jZmI6cGxhaW46cGFzcw",
            "brook://server?server=1.2.3.4:9999&password=secret",
        )) {
            val mixed = "$validVless\n$unsupported\n$validSocks"
            val parsedMixed = parseProxies(mixed, forSubscription = true)
            assertEquals("Expected $unsupported to be skipped cleanly", listOf("HK 01 VIP", "SG-02"), parsedMixed.map { it.name })
            val b64Mixed = Util.b64EncodeUrlSafe(mixed.toByteArray(Charsets.UTF_8))
            assertEquals(listOf("HK 01 VIP", "SG-02"), RawUpdater.parseSubscription(b64Mixed)?.map { it.name })
        }

        // Any corrupt or unparseable recognized proxy URI scheme MUST abort subscription parsing
        val corruptLines = listOf(
            "vless://not-a-valid-vless-uri-without-port-or-host",
            "mieru://CgR0ZXN0",
            "snell://secret-token-xyz@snell.example.com:8443?version=3#legacy",
            "wg://private-secret@wg.example.com:51820",
            "http://proxyuser:proxypass@:99999",
        )
        for (corrupt in corruptLines) {
            val mixed = "$validVless\n$corrupt\n$validSocks"
            val directErr = runCatching { parseProxies(mixed, forSubscription = true) }.exceptionOrNull()
            assertTrue("Expected SubscriptionParseException for $corrupt", directErr is SubscriptionParseException)
            assertFalse(directErr!!.message.orEmpty().contains("secret-token-xyz"))
            assertFalse(directErr.message.orEmpty().contains("proxypass"))

            val b64Mixed = Util.b64EncodeUrlSafe(mixed.toByteArray(Charsets.UTF_8))
            val subErr = runCatching { RawUpdater.parseSubscription(b64Mixed) }.exceptionOrNull()
            assertNotNull("Expected RawUpdater.parseSubscription to abort for $corrupt", subErr)

            // Manual clipboard/raw import remains permissive and imports the 2 valid nodes
            val permissive = parseProxies(mixed, forSubscription = false)
            assertEquals(2, permissive.size)
        }
    }

    @Test
    fun vpnRoutesIncludeIpv6FakeDnsAndRouterSubnetsWhenBypassLanIsEnabled() {
        val sampleIpv4Subnets = listOf(VpnRouteSpec("1.0.0.0", 8))

        // IPv4-only + bypassLan
        val v4Bypass = computeVpnRoutes(
            ipv6Mode = IPv6Mode.DISABLE,
            bypassLan = true,
            ipv4BypassSubnets = sampleIpv4Subnets,
        )
        assertEquals(
            listOf(
                VpnRouteSpec("1.0.0.0", 8),
                VpnRouteSpec(VpnService.PRIVATE_VLAN4_ROUTER, 32),
                VpnRouteSpec(VpnService.FAKEDNS_VLAN4_CLIENT, 15),
            ),
            v4Bypass,
        )

        // Dual-stack + bypassLan MUST include 2000::/3, PRIVATE_VLAN6_ROUTER/128, and fc00::/18
        for (mode in listOf(IPv6Mode.ENABLE, IPv6Mode.PREFER)) {
            val dualBypass = computeVpnRoutes(
                ipv6Mode = mode,
                bypassLan = true,
                ipv4BypassSubnets = sampleIpv4Subnets,
            )
            assertTrue(dualBypass.contains(VpnRouteSpec("2000::", 3)))
            assertTrue(dualBypass.contains(VpnRouteSpec(VpnService.PRIVATE_VLAN6_ROUTER, 128)))
            assertTrue(dualBypass.contains(VpnRouteSpec("fc00::", 18)))
            assertTrue(dualBypass.contains(VpnRouteSpec(VpnService.FAKEDNS_VLAN4_CLIENT, 15)))
        }

        // IPv6-only + bypassLan
        val v6OnlyBypass = computeVpnRoutes(
            ipv6Mode = IPv6Mode.ONLY,
            bypassLan = true,
            ipv4BypassSubnets = sampleIpv4Subnets,
        )
        assertEquals(
            listOf(
                VpnRouteSpec("2000::", 3),
                VpnRouteSpec(VpnService.PRIVATE_VLAN6_ROUTER, 128),
                VpnRouteSpec("fc00::", 18),
            ),
            v6OnlyBypass,
        )

        // Full-route mode (bypassLan = false)
        assertEquals(
            listOf(VpnRouteSpec("0.0.0.0", 0), VpnRouteSpec("::", 0)),
            computeVpnRoutes(ipv6Mode = IPv6Mode.ENABLE, bypassLan = false),
        )
    }

    @Test
    fun subscriptionDeepLinkRejectsNonHttpSchemesAndAlwaysDisclosesTargetUrl() {
        assertNull(validateAndFormatSubscriptionDeepLink("Local", "content://io.nekohasekai.sagernet.cache/sub.yaml"))
        assertNull(validateAndFormatSubscriptionDeepLink("File", "file:///data/data/io.nekohasekai.sagernet/files/ca.pem"))
        assertNull(validateAndFormatSubscriptionDeepLink("XSS", "javascript:alert(1)"))
        assertNull(validateAndFormatSubscriptionDeepLink("FTP", "ftp://files.example.com/sub"))
        assertNull(validateAndFormatSubscriptionDeepLink("EmptyHost", "https:///path"))
        assertNull(validateAndFormatSubscriptionDeepLink("Blank", "   "))

        // Anti-phishing: friendly ?name=TrustedProvider MUST still disclose https://evil.example:8443/api/v1/sub
        val formatted = validateAndFormatSubscriptionDeepLink(
            groupName = "Trusted Official Airport",
            rawLink = "https://evil-phish.example:8443/api/v1/sub?token=secret123",
        )
        assertEquals(
            "Trusted Official Airport\nhttps://evil-phish.example:8443/api/v1/sub",
            formatted,
        )

        // Without custom name, shows normalized scheme://host[:port]/path directly
        assertEquals(
            "https://sub.example.com/plan",
            validateAndFormatSubscriptionDeepLink(null, "https://sub.example.com/plan?key=abc"),
        )
    }

    @Test
    fun logSanitizerRedactsAllProxyUrisBearerHeadersAndQuerySecretsAndCleansOldLogExports() {
        val rawLog = """
            import vless://11111111-2222-3333-4444-555555555555@entry.example:443?pbk=secretPub#Node1
            import hy2://my-hy2-pass@hy2.example:8443/?sni=s.example#HY2
            import mierus://alice:mieru-pw@m.example?port=2010&protocol=UDP
            import snell://snell-psk@s.example:8443?version=5
            import anytls://any-secret@a.example:443
            import socks5://user1:pass1@192.0.2.10:1080
            doh https://doh.private.example/dns-query/secret-path-token
            header Authorization: Bearer clash-secret-999
            ws://127.0.0.1:9090/connections?token=ws-token-888&foo=1
            config {"secret": "json-secret-777"}
        """.trimIndent()

        val sanitized = Protocols.sanitizeLogText(rawLog)
        for (leaked in listOf(
            "11111111-2222-3333-4444-555555555555",
            "secretPub",
            "my-hy2-pass",
            "mieru-pw",
            "snell-psk",
            "any-secret",
            "pass1",
            "secret-path-token",
            "clash-secret-999",
            "ws-token-888",
            "json-secret-777",
        )) {
            assertFalse("Leaked credential '$leaked' in sanitized log:\n$sanitized", sanitized.contains(leaked))
        }
        assertTrue(sanitized.contains("vless://[REDACTED]"))
        assertTrue(sanitized.contains("hy2://[REDACTED]"))
        assertTrue(sanitized.contains("mierus://[REDACTED]"))
        assertTrue(sanitized.contains("Authorization: Bearer [REDACTED]"))
        assertTrue(sanitized.contains("?token=[REDACTED]"))
        assertTrue(sanitized.contains("\"secret\": \"[REDACTED]\""))

        // 24h cache/log cleanup
        val logDir = tempFolder.newFolder("cache_log")
        val staleFile = logDir.resolve("old.log").apply {
            writeText("old")
            setLastModified(1_000_000L)
        }
        val freshFile = logDir.resolve("fresh.log").apply {
            writeText("fresh")
            setLastModified(100_000_000L)
        }
        SendLog.cleanupStaleLogFiles(logDir, nowMs = 100_000_000L + 1000L)
        assertFalse(staleFile.exists())
        assertTrue(freshFile.exists())
    }

    @Test
    fun wifiStateProtectionAndBoundedProbeCacheHandleEdgeCases() {
        assertEquals("OfficeWiFi,aa:bb:cc:dd:ee:ff", formatWifiState("\"OfficeWiFi\"", "aa:bb:cc:dd:ee:ff"))
        assertEquals(",", formatWifiState("<unknown ssid>", "02:00:00:00:00:00"))
        assertEquals(",", formatWifiState(null, null))

        assertTrue(isProtectedActiveProfile(10L, serviceCanStop = true, selectedProxyId = 10L, currentProfileId = 10L))
        assertTrue(isProtectedActiveProfile(20L, serviceCanStop = true, selectedProxyId = 10L, currentProfileId = 20L))
        assertFalse(isProtectedActiveProfile(30L, serviceCanStop = true, selectedProxyId = 10L, currentProfileId = 20L))
        assertFalse(isProtectedActiveProfile(10L, serviceCanStop = false, selectedProxyId = 10L, currentProfileId = 10L))

        val cache = HashMap<Long, Long>()
        for (i in 1L..5L) {
            recordBoundedProbeFailure(cache, profileId = i, nowMs = i * 1000L, cooldownMs = 10_000L, maxEntries = 3)
        }
        assertEquals(3, cache.size)
        assertEquals(setOf(3L, 4L, 5L), cache.keys)
    }
}
