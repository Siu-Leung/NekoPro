package io.nekohasekai.sagernet

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.fmt.buildSelectorMembersSafely
import io.nekohasekai.sagernet.fmt.http.parseHttp
import io.nekohasekai.sagernet.fmt.http.toUri as httpToUri
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildSingBoxOutboundHysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.juicity.buildSingBoxOutboundJuicityBean
import io.nekohasekai.sagernet.fmt.juicity.parseJuicity
import io.nekohasekai.sagernet.fmt.masque.buildSingBoxOutboundMasqueBean
import io.nekohasekai.sagernet.fmt.masque.parseMasque
import io.nekohasekai.sagernet.fmt.parseCertSha256PinListStrict
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.tuic.buildSingBoxOutboundTuicBean
import io.nekohasekai.sagernet.fmt.tuic.parseTuic
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundTLS
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ipinfo.AddressRedactor
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import io.nekohasekai.sagernet.ui.AppUpdatePolicy
import io.nekohasekai.sagernet.ui.clampLogBufSizeKb
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.buildSingBoxOutboundAnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.parseAnytls
import moe.matsuri.nb4a.utils.SendLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class V157Rc1AuditRegressionTest {

    private val validHex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    private val expectedB64 = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="

    @Test
    fun failClosedCertificatePinningRejectsMalformedPinsAcrossAllProtocolsAndBuilders() = runBlocking {
        assertEquals(emptyList<String>(), parseCertSha256PinListStrict(null))
        assertEquals(emptyList<String>(), parseCertSha256PinListStrict("   \n  "))
        assertEquals(listOf(expectedB64), parseCertSha256PinListStrict(validHex))
        for (bad in listOf("abcdef", ",,,", "$validHex;not-a-pin", "sha256/short")) {
            assertThrows(IllegalArgumentException::class.java) {
                parseCertSha256PinListStrict(bad)
            }
        }

        // URI parsers fail closed on malformed non-blank pin parameters
        assertThrows(IllegalArgumentException::class.java) {
            parseV2Ray("vless://11111111-1111-1111-1111-111111111111@v.example:443?security=tls&pcs=badpin")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseTrojan("trojan://pw@t.example:443?pinSHA256=badpin")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseHttp("https://u:p@h.example:443?pcs=badpin")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseHysteria1("hysteria://hy1.example:443?auth=pw&pinSHA256=badpin")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseHysteria2("hy2://pw@hy2.example:443?pcs=badpin")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseTuic("tuic://11111111-1111-1111-1111-111111111111:pw@tuic.example:443?pcs=badpin")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAnytls("anytls://pw@any.example:443?pinSHA256=badpin")
        }

        // Outbound builders fail closed when editor/storage holds a malformed non-blank pin (including vless_xhttp)
        val badVless = VMessBean().apply {
            alterId = -1
            serverAddress = "v.example"
            serverPort = 443
            uuid = "11111111-1111-1111-1111-111111111111"
            security = "tls"
            pinnedPeerCertificateSha256 = "corrupted-pin"
            applyDefaultValues()
        }
        assertThrows(IllegalArgumentException::class.java) {
            buildSingBoxOutboundTLS(badVless, globalAllowInsecure = false)
        }
        val badXhttp = (badVless.clone() as VMessBean).apply { type = "xhttp" }
        assertThrows(IllegalArgumentException::class.java) {
            buildSingBoxOutboundStandardV2RayBean(badXhttp, globalAllowInsecure = false)
        }
        val badHy2 = HysteriaBean().apply {
            protocolVersion = 2
            serverAddress = "hy2.example"
            serverPorts = "443"
            authPayload = "pw"
            pinnedPeerCertificateSha256 = "corrupted-pin"
            applyDefaultValues()
        }
        assertThrows(IllegalArgumentException::class.java) {
            buildSingBoxOutboundHysteriaBean(badHy2, globalAllowInsecure = false)
        }
        val badTuic = TuicBean().apply {
            protocolVersion = 5
            serverAddress = "tuic.example"
            serverPort = 443
            uuid = "11111111-1111-1111-1111-111111111111"
            token = "pw"
            pinnedPeerCertificateSha256 = "corrupted-pin"
            applyDefaultValues()
        }
        assertThrows(IllegalArgumentException::class.java) {
            buildSingBoxOutboundTuicBean(badTuic, globalAllowInsecure = false)
        }

        // Clash YAML subscription aborts fail-closed on malformed fingerprint or unsupported MASQUE fingerprint
        for (badYaml in listOf(
            """
            proxies:
              - {name: bad-vless, type: vless, server: v.example, port: 443, uuid: 11111111-1111-1111-1111-111111111111, tls: true, fingerprint: not-hex}
            """.trimIndent(),
            """
            proxies:
              - {name: masque-pin, type: masque, server: 162.159.198.1, port: 443, private-key: a, public-key: b, fingerprint: $validHex}
            """.trimIndent(),
            """
            proxies:
              - {name: bad-juicity, type: juicity, server: j.example, port: 443, uuid: 11111111-1111-1111-1111-111111111111, password: pw, pinned-certchain-sha256: bad-pin}
            """.trimIndent(),
        )) {
            assertThrows(Exception::class.java) {
                runBlocking { RawUpdater.parseSubscription(badYaml) }
            }
        }
    }

    @Test
    fun anyTlsSuppressesAllowInsecureWhenPinnedAndAllProtocolsStripPortFromSni() = runBlocking {
        // AnyTLS Clash YAML with BOTH skip-cert-verify: true and valid fingerprint forces allowInsecure=false and tls.insecure=null
        val yaml = """
            proxies:
              - name: AnyTLS-Pinned
                type: anytls
                server: any.example
                port: 443
                password: pw
                sni: sni.any.example:8443
                skip-cert-verify: true
                fingerprint: $validHex
              - name: HY2-PortSni
                type: hysteria2
                server: hy2.example
                port: 443
                password: pw
                sni: sni.hy2.example:8443
              - name: TUIC-PortSni
                type: tuic
                server: tuic.example
                port: 443
                uuid: 11111111-1111-1111-1111-111111111111
                password: pw
                sni: sni.tuic.example:8443
              - name: MASQUE-PortSni
                type: masque
                server: 162.159.198.1
                port: 443
                private-key: priv
                public-key: pub
                sni: sni.masque.example:2408
              - name: Juicity-PortSni
                type: juicity
                server: j.example
                port: 443
                uuid: 11111111-1111-1111-1111-111111111111
                password: pw
                sni: sni.juicity.example:8443
        """.trimIndent()

        val beans = RawUpdater.parseSubscription(yaml)!!.map { it.applyDefaultValues() }
        val anyTls = beans[0] as AnyTLSBean
        assertEquals(false, anyTls.allowInsecure)
        assertEquals("sni.any.example", anyTls.sni)
        val anyTlsOut = buildSingBoxOutboundAnyTLSBean(anyTls, globalAllowInsecure = false)
        assertEquals("sni.any.example", anyTlsOut.tls.server_name)
        assertEquals(listOf(expectedB64), anyTlsOut.tls.certificate_sha256)
        assertNull(anyTlsOut.tls.insecure)

        // Even if AnyTLSBean in memory has allowInsecure=true alongside a valid pin, outbound suppresses insecure unless globalAllowInsecure=true
        val manualAnyTls = anyTls.clone().apply {
            allowInsecure = true
            sni = "manual.any.example:9443"
        }
        val manualAnyTlsOut = buildSingBoxOutboundAnyTLSBean(manualAnyTls, globalAllowInsecure = false)
        assertNull(manualAnyTlsOut.tls.insecure)
        assertEquals("manual.any.example", manualAnyTlsOut.tls.server_name)
        assertEquals(true, buildSingBoxOutboundAnyTLSBean(manualAnyTls, globalAllowInsecure = true).tls.insecure)

        // Verify SNI :port stripping across Hysteria 1/2, TUIC, MASQUE, Juicity, and HTTPS proxy
        assertEquals("sni.hy2.example", (beans[1] as HysteriaBean).sni)
        assertEquals("sni.tuic.example", (beans[2] as TuicBean).sni)
        assertEquals("sni.masque.example", buildSingBoxOutboundMasqueBean(beans[3] as io.nekohasekai.sagernet.fmt.masque.MASQUEBean, false).server_name)
        val juicityBean = beans[4] as io.nekohasekai.sagernet.fmt.juicity.JuicityBean
        assertEquals("sni.juicity.example", buildSingBoxOutboundJuicityBean(juicityBean, globalAllowInsecure = false).tls.server_name)

        val hy1 = parseHysteria1("hysteria://hy1.example:443?auth=pw&peer=peer.hy1.example:8443").applyDefaultValues()
        assertEquals("peer.hy1.example", hy1.sni)
        hy1.sni = "manual.hy1.example:9443"
        val hy1Out = buildSingBoxOutboundHysteriaBean(hy1, globalAllowInsecure = false) as SingBoxOptions.Outbound_HysteriaOptions
        assertEquals("manual.hy1.example", hy1Out.tls.server_name)

        val httpsProxy = parseHttp("https://u:p@proxy.example:443?sni=edge.proxy.example:8443&pcs=$validHex&allowInsecure=1#H").applyDefaultValues()
        assertEquals("edge.proxy.example", httpsProxy.sni)
        assertFalse(httpsProxy.allowInsecure == true)
        val reparsedHttps = parseHttp(httpsProxy.httpToUri()).applyDefaultValues()
        assertEquals("edge.proxy.example", reparsedHttps.sni)
        assertEquals(expectedB64, reparsedHttps.pinnedPeerCertificateSha256)

        val masqueUri = parseMasque("masque://162.159.198.1:443?private_key=a&public_key=b&sni=warp.example:2408").applyDefaultValues()
        assertEquals("warp.example", masqueUri.sni)
        val juicityUri = parseJuicity("juicity://11111111-1111-1111-1111-111111111111:pw@j.example:443?sni=j.sni.example:8443").applyDefaultValues()
        assertEquals("j.sni.example", juicityUri.sni)
    }

    @Test
    fun selectorMemberBuilderIsolatesBrokenNonSelectedStandaloneNodesWhileFailingClosedOnSelectedNode() {
        data class FakeMember(val id: Long, val fullCfg: Boolean = false, val broken: Boolean = false)

        val members = listOf(
            FakeMember(id = 1L, broken = false), // selected
            FakeMember(id = 2L, broken = true),  // broken non-selected standalone node
            FakeMember(id = 3L, fullCfg = true), // skipped full config
            FakeMember(id = 4L, broken = false), // healthy sibling
        )
        val builtTags = LinkedHashMap<Long, String>()
        val skippedIds = ArrayList<Long>()

        buildSelectorMembersSafely(
            orderedMembers = members,
            selectedProxyId = 1L,
            idOf = { it.id },
            isFullConfig = { it.fullCfg },
            buildMember = { m ->
                if (m.broken) throw IllegalArgumentException("Invalid port 70000 on node ${m.id}")
                "tag-${m.id}"
            },
            onMemberBuilt = { m, tag -> builtTags[m.id] = tag },
            onNonSelectedFailure = { m, _ -> skippedIds.add(m.id) },
        )
        assertEquals(mapOf(1L to "tag-1", 4L to "tag-4"), builtTags)
        assertEquals(listOf(2L), skippedIds)

        // When the SELECTED node itself is broken, buildSelectorMembersSafely MUST fail closed!
        assertThrows(IllegalArgumentException::class.java) {
            buildSelectorMembersSafely(
                orderedMembers = members,
                selectedProxyId = 2L,
                idOf = { it.id },
                isFullConfig = { it.fullCfg },
                buildMember = { m ->
                    if (m.broken) throw IllegalArgumentException("Selected node broken")
                    "tag-${m.id}"
                },
                onMemberBuilt = { _, _ -> },
                onNonSelectedFailure = { _, _ -> },
            )
        }
    }

    @Test
    fun githubPrereleaseRuleAssetsAndFailClosedSidecarVerificationWorkEndToEnd() {
        assertTrue(AppUpdatePolicy.isHttpNotFoundError(RuntimeException("HTTP 404 Not Found: {\"message\":\"Not Found\"}")))
        assertTrue(AppUpdatePolicy.isHttpNotFoundError(RuntimeException("HTTP 404: not found")))
        assertFalse(AppUpdatePolicy.isHttpNotFoundError(RuntimeException("HTTP 403 Forbidden")))
        assertFalse(AppUpdatePolicy.isHttpNotFoundError(IOException("context deadline exceeded")))

        // Prerelease array payload with rolling tag_name="latest" (MetaCubeX/meta-rules-dat)
        val releasesArrayJson = """
            [
              {
                "tag_name": "draft-1",
                "draft": true,
                "prerelease": true,
                "assets": [{"name": "geosite.db", "browser_download_url": "https://github.com/MetaCubeX/meta-rules-dat/releases/download/draft/geosite.db"}]
              },
              {
                "tag_name": "latest",
                "draft": false,
                "prerelease": true,
                "published_at": "2026-12-12T06:30:45Z",
                "assets": [
                  {
                    "name": "geosite.db",
                    "updated_at": "2026-12-12T06:45:10Z",
                    "browser_download_url": "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geosite.db"
                  },
                  {
                    "name": "geosite.db.sha256sum",
                    "browser_download_url": "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geosite.db.sha256sum"
                  }
                ]
              }
            ]
        """.trimIndent()

        val resolved = AppUpdatePolicy.parseReleaseAssetFromApiPayload(releasesArrayJson, "geosite.db")
        assertEquals("latest", resolved.tagName)
        assertEquals("20261212064510", resolved.effectiveVersion)
        assertTrue(resolved.checksumRequired)
        assertEquals(
            "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geosite.db.sha256sum",
            resolved.checksumDownloadUrl,
        )

        // 1. checksumRequired = true: ANY fetch failure (even 404 or timeout) or malformed content MUST throw!
        assertThrows(RuntimeException::class.java) {
            AppUpdatePolicy.resolveExpectedSha256FromSidecar(
                checksumDownloadUrl = resolved.checksumDownloadUrl,
                checksumRequired = true,
                expectedFileName = "geosite.db",
            ) {
                throw RuntimeException("HTTP 404 Not Found")
            }
        }
        assertThrows(IllegalStateException::class.java) {
            AppUpdatePolicy.resolveExpectedSha256FromSidecar(
                checksumDownloadUrl = resolved.checksumDownloadUrl,
                checksumRequired = true,
                expectedFileName = "geosite.db",
            ) {
                "corrupted-sidecar-without-valid-sha256"
            }
        }
        assertEquals(
            validHex,
            AppUpdatePolicy.resolveExpectedSha256FromSidecar(
                checksumDownloadUrl = resolved.checksumDownloadUrl,
                checksumRequired = true,
                expectedFileName = "geosite.db",
            ) {
                "$validHex  geosite.db\n"
            },
        )

        // 2. checksumRequired = false (Web redirect fallback): ONLY HTTP 404 returns null; timeout/500/corrupt body MUST throw!
        assertNull(
            AppUpdatePolicy.resolveExpectedSha256FromSidecar(
                checksumDownloadUrl = resolved.checksumDownloadUrl,
                checksumRequired = false,
                expectedFileName = "geosite.db",
            ) {
                throw RuntimeException("HTTP 404 Not Found")
            },
        )
        assertThrows(IOException::class.java) {
            AppUpdatePolicy.resolveExpectedSha256FromSidecar(
                checksumDownloadUrl = resolved.checksumDownloadUrl,
                checksumRequired = false,
                expectedFileName = "geosite.db",
            ) {
                throw IOException("read timed out")
            }
        }
        assertThrows(IllegalStateException::class.java) {
            AppUpdatePolicy.resolveExpectedSha256FromSidecar(
                checksumDownloadUrl = resolved.checksumDownloadUrl,
                checksumRequired = false,
                expectedFileName = "geosite.db",
            ) {
                "$validHex  wrong-file.db"
            }
        }
    }

    @Test
    fun exportedLogsAlwaysScrubAddressesAndExpandedTldsWithoutTouchingPackageNames() {
        val raw = "dial tcp cos-cdn-u.alicdn.win:443 & edge.proxy.ovh:8443 & xn--fiqs8s.xn--fiqz9s & 155.117.224.158:52014 for com.vivo.aiengine, tw.com.example.main"
        val scrubbed = SendLog.sanitizeExportedLogChunk(raw)
        assertFalse(scrubbed.contains("alicdn.win"))
        assertFalse(scrubbed.contains("proxy.ovh"))
        assertFalse(scrubbed.contains("xn--fiqs8s.xn--fiqz9s"))
        assertFalse(scrubbed.contains("155.117.224.158"))
        assertTrue("Android package names must remain intact: $scrubbed", scrubbed.contains("com.vivo.aiengine, tw.com.example.main"))
        assertEquals("•••", AddressRedactor.scrub("node1.provider.monster:2053"))
    }

    @Test
    fun logBufClampProxyGroupDefaultSelectorAndShortcutValidationBehaveSafely() {
        // P2-F05: Log buffer clamp [50, 8192] KB
        assertEquals(50, clampLogBufSizeKb(null))
        assertEquals(50, clampLogBufSizeKb(0))
        assertEquals(50, clampLogBufSizeKb(-100))
        assertEquals(50, clampLogBufSizeKb(12))
        assertEquals(512, clampLogBufSizeKb(512))
        assertEquals(8192, clampLogBufSizeKb(99999))

        // P2-F07: ProxyGroup defaults to isSelector = true while preserving Kryo v0 deserialization
        val freshGroup = ProxyGroup(name = "Default")
        assertTrue(freshGroup.isSelector)
        val v2Bytes = ByteBufferOutput(128).use { out ->
            freshGroup.serializeToBuffer(out)
            out.toBytes()
        }
        val restoredV2 = ProxyGroup(isSelector = false).apply {
            deserializeFromBuffer(ByteBufferInput(v2Bytes))
        }
        assertTrue(restoredV2.isSelector)

        val legacyV0Bytes = ByteBufferOutput(128).use { out ->
            out.writeInt(0) // version 0 had no isSelector field (defaulted to false)
            out.writeLong(7L)
            out.writeLong(1L)
            out.writeBoolean(true)
            out.writeString("LegacyUngrouped")
            out.writeInt(GroupType.BASIC)
            out.writeInt(GroupOrder.ORIGIN)
            out.toBytes()
        }
        val restoredV0 = ProxyGroup().apply {
            deserializeFromBuffer(ByteBufferInput(legacyV0Bytes))
        }
        assertFalse(restoredV0.isSelector)
        assertEquals(-1L, restoredV0.frontProxy)
        assertEquals(-1L, restoredV0.landingProxy)

        // P2-F08: QuickToggleShortcut profile validation
        val existingIds = setOf(10L, 42L)
        assertEquals(-1L, resolveShortcutTargetProfileId(hasProfileExtra = false, rawProfileId = -1L) { it in existingIds })
        assertEquals(42L, resolveShortcutTargetProfileId(hasProfileExtra = true, rawProfileId = 42L) { it in existingIds })
        assertNull(resolveShortcutTargetProfileId(hasProfileExtra = true, rawProfileId = 0L) { it in existingIds })
        assertNull(resolveShortcutTargetProfileId(hasProfileExtra = true, rawProfileId = -5L) { it in existingIds })
        assertNull(resolveShortcutTargetProfileId(hasProfileExtra = true, rawProfileId = 999L) { it in existingIds })
    }
}
