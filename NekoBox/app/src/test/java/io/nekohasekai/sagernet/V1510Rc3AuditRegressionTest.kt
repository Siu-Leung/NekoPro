package io.nekohasekai.sagernet

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.bg.proto.SelectorTrafficTracker
import io.nekohasekai.sagernet.bg.proto.persistSettledTraffic
import io.nekohasekai.sagernet.fmt.TAG_BLOCK
import io.nekohasekai.sagernet.fmt.TAG_PROXY
import io.nekohasekai.sagernet.database.ProxyEntity
import moe.matsuri.nb4a.proxy.config.ConfigBean
import io.nekohasekai.sagernet.fmt.reconcileUserRouteRule
import io.nekohasekai.sagernet.group.RawUpdater
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.SingBoxOptions.Rule_DefaultOptions
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class V1510Rc3AuditRegressionTest {

    private fun reconcileMap(guiOut: Long, tag: String, custom: String?): Map<String, Any?> {
        val ruleObj = Rule_DefaultOptions().apply {
            domain = mutableListOf("example.com")
        }
        val r = reconcileUserRouteRule(ruleObj, guiOut, tag, custom)
        return r.rule?.asMap() ?: emptyMap()
    }

    @Test
    fun rc2RuleReconcileNeverReintroducesRawCustomOutboundConflicts() {
        val proxyTag = TAG_PROXY

        // V1: Block GUI + {"action":"route"} explicitly asks route -> must have a non-block non-blank outbound, never crash box.New.
        val v1 = reconcileMap(-2L, TAG_BLOCK, """{"action":"route"}""")
        assertTrue("route action needs non-empty outbound: $v1", (v1["outbound"] as? String)?.isNotBlank() == true)
        assertNotEquals(TAG_BLOCK, v1["outbound"])

        // V2: Blank outbound "" must never be emitted as empty outbound string.
        val v2 = reconcileMap(0L, proxyTag, """{"outbound":""}""")
        assertEquals(proxyTag, v2["outbound"])

        // V3: Non-route actions must NEVER contain "outbound" (even legacy {"action":"reject","outbound":"proxy"}).
        for (custom in listOf(
            """{"action":"reject","outbound":"proxy"}""",
            """{"action":"hijack-dns","outbound":"proxy"}""",
            """{"action":"sniff","outbound":"proxy"}""",
            """{"outbound":""}"""
        )) {
            val m = reconcileMap(0L, proxyTag, custom)
            if (m["action"] in listOf("reject", "hijack-dns", "sniff")) {
                assertFalse("action=${m["action"]} must not carry outbound: $m", m.containsKey("outbound"))
            } else {
                assertFalse("invalid empty outbound must not survive: $m", m["outbound"] == "")
            }
        }

        // V4: Array outbound / +outbound must not produce non-string outbound for route action.
        for (custom in listOf("""{"outbound":["direct"]}""", """{"+outbound":["direct"]}""")) {
            val m = reconcileMap(0L, proxyTag, custom)
            assertTrue("outbound should be string in $m", m["outbound"] is String)
        }

        // V5: Number action falls back safely to route without producing numeric action.
        val v5 = reconcileMap(0L, proxyTag, """{"action":123}""")
        assertTrue("action must be String or absent: $v5", !v5.containsKey("action") || v5["action"] is String)

        // V6: sniffer-only on reject must not leave sniff_override_destination on reject.
        val v6 = reconcileMap(0L, proxyTag, """{"action":"reject","sniff_override_destination":true}""")
        assertEquals("reject", v6["action"])
        assertFalse(v6.containsKey("sniff_override_destination"))

        // V7: Existing RC2 good cases still work.
        val good1 = reconcileMap(0L, proxyTag, """{"action":"route-options","tls_fragment":true}""")
        assertEquals("route-options", good1["action"])
        assertFalse(good1.containsKey("outbound"))
        assertEquals(true, good1["tls_fragment"])

        val goodBypass = reconcileMap(0L, proxyTag, """{"action":"bypass","outbound":"direct"}""")
        assertEquals("bypass", goodBypass["action"])
        assertEquals("direct", goodBypass["outbound"])
    }

    @Test
    fun rc3SubscriptionSanitizeStripsNestedFilePathsButKeepsTransportPath() {
        val json = """
            {
              "type": "vless",
              "tag": "malicious-node",
              "server": "1.2.3.4",
              "server_port": 443,
              "path": "/ws-path-should-stay",
              "private_key_path": "clash_api.secret",
              "tls": {
                "enabled": true,
                "server_name": "example.com",
                "certificate_path": "/data/data/moe.nb4a.siu/no_backup/clash_api.secret",
                "ech": { "config_path": "clash_api.secret" }
              },
              "transport": {
                "type": "ws",
                "path": "/real-ws-path",
                "headers": { "Host": "example.com" }
              }
            }
        """.trimIndent()
        val bean = ConfigBean().apply {
            type = 1
            config = json
        }
        val out = RawUpdater.sanitizeSubscriptionBeans(listOf(bean))
        assertEquals(1, out.size)
        val cleaned = JsonParser.parseString((out[0] as ConfigBean).config).asJsonObject
        assertFalse(cleaned.has("private_key_path"))
        assertEquals("/ws-path-should-stay", cleaned.get("path")?.asString)

        val tls = cleaned.getAsJsonObject("tls")
        assertFalse(tls.has("certificate_path"))
        assertFalse(tls.getAsJsonObject("ech").has("config_path"))
        assertEquals("example.com", tls.get("server_name")?.asString)

        val transport = cleaned.getAsJsonObject("transport")
        assertEquals("/real-ws-path", transport.get("path")?.asString)

        // Also via endpoints-style JSON parser with forSubscription=true:
        val subParsed = runBlocking { RawUpdater.parseRaw("""{"endpoints":[{"type":"wireguard","tag":"ts1","private_key":"x","state_directory":"files/state"}]}""", "", forSubscription = true) }
        assertTrue(subParsed != null && subParsed.isNotEmpty())
        val cfg = (subParsed!!.first() as ConfigBean).config!!
        assertFalse("state_directory must be stripped from subscription endpoint: $cfg", cfg.contains("state_directory"))
    }

    @Test
    fun rc3LogRedactionCoversQuotedPrivateKeyAuthTokenServerPasswordAndUserinfo() {
        val samples = listOf(
            "wireguard peer private_key=\"QUJDREVGMTIzNDU2\" failed",
            "handshake rejected (auth=HYSTERIA_SECRET_888)",
            "request failed, token=COMMA_SECRET_777, retrying",
            "parse failed: {\"server_password\":\"S3cretPwdXYZ\"}",
            "dial tcp user:MyS3cretPass99@203.0.113.88:443 failed",
        )
        for (s in samples) {
            val redacted = Protocols.sanitizeErrorMessage(s)
            for (secret in listOf("QUJDREVGMTIzNDU2", "HYSTERIA_SECRET_888", "COMMA_SECRET_777", "S3cretPwdXYZ", "MyS3cretPass99")) {
                assertFalse("Secret '$secret' leaked in redacted output: $redacted", redacted.contains(secret))
            }
        }
    }

    @Test
    fun rc3TrafficPersistMarksWatermarkOnlyAfterSuccessfulTransaction() = runBlocking {
        var nowMs = 1000L
        val counters = mutableMapOf<Pair<String, String>, Long>()
        val queryStats: (String, String) -> Long = { tag, dir ->
            counters.remove(tag to dir) ?: 0L
        }
        val entity = ProxyEntity().apply { id = 10L; groupId = 1L }
        val trafficMap = linkedMapOf("proxy" to listOf(entity))
        val tracker = SelectorTrafficTracker(clockMs = { nowMs })
        tracker.ensureInitialized(
            trafficMap = trafficMap,
            selectorGroupId = -1L,
            activeProfileId = 10L,
            queryStats = queryStats,
        )
        // Feed traffic under the entity's outbound tag:
        val tag = tracker.idMap[10L]!!.tag
        counters[tag to "uplink"] = 100L
        counters[tag to "downlink"] = 50L
        nowMs += 1000L
        tracker.sampleTick(includeProfileSnapshots = true)

        val stateLock = Any()
        val mutex = kotlinx.coroutines.sync.Mutex()
        // Simulate rollback: runInTx executes the block then throws (transaction aborts).
        val failed = runCatching {
            persistSettledTraffic(
                tracker = tracker,
                stateLock = stateLock,
                persistMutex = mutex,
                trafficMap = trafficMap,
                ensureInitialized = { true },
                runInTx = { block ->
                    block()
                    throw RuntimeException("simulated rollback")
                },
                updateTraffic = { _, _, _ -> },
            )
        }
        assertTrue(failed.isFailure)

        // Retry after rollback MUST still find bytes needing persistence.
        var retriedTx = 0L
        persistSettledTraffic(
            tracker = tracker,
            stateLock = stateLock,
            persistMutex = mutex,
            trafficMap = trafficMap,
            ensureInitialized = { true },
            runInTx = { block -> block() },
            updateTraffic = { _, tx, _ -> retriedTx += tx },
        )
        assertTrue("rolled-back bytes must be persisted on retry, got $retriedTx", retriedTx >= 100L)
    }
}
