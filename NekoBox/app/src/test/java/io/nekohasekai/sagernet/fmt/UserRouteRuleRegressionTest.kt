package io.nekohasekai.sagernet.fmt

import moe.matsuri.nb4a.SingBoxOptions.DNSRule_DefaultOptions
import moe.matsuri.nb4a.SingBoxOptions.Rule_DefaultOptions
import moe.matsuri.nb4a.makeSingBoxRule
import org.junit.Assert.*
import org.junit.Test

class UserRouteRuleRegressionTest {
    @Test
    fun clearedGuiRulesDoNotBecomeCatchAllRules() {
        for ((id, tag) in listOf(-2L to TAG_BLOCK, -1L to TAG_BYPASS, 0L to TAG_PROXY)) {
            for (custom in listOf(null, "  ", "{}")) {
                val result = reconcileUserRouteRule(Rule_DefaultOptions().apply {
                    makeSingBoxRule(listOf("full:"), false)
                    source_ip_cidr = emptyList()
                }, id, tag, custom)
                assertNull(result.rule)
                assertFalse(result.warnMissingOutbound)
                assertFalse(result.recordReferencedOutbound)
                assertFalse(result.emitDnsRules)
            }
        }
    }

    @Test
    fun invalidCustomFieldCannotTurnAnEditedRuleIntoABroaderRule() {
        for (gui in listOf(Rule_DefaultOptions(), Rule_DefaultOptions().apply { domain = listOf("news.example") })) {
            for (json in listOf(
                """{"domian":["news.example"]}""",
                """{"action":"reject","domain_suffix":["example"],"weekday":["mon"]}""",
                """{"action":"route","rules":[{"domain":["news.example"]}]}""",
                """{"type":"logical","mode":"or","rules":[{"network":"tcp"}],"port":[80]}""",
                """{"weekday+":["mon"]}""",
                """{"domain":""",
                """[]""",
            )) {
                val error = assertThrows(IllegalArgumentException::class.java) {
                    reconcileUserRouteRule(gui, -1L, TAG_BYPASS, json, ruleId = 72)
                }
                assertTrue(error.message!!.contains("#72"))
                assertFalse(error.message!!.contains("news.example"))
            }
        }
    }

    @Test
    fun customConditionMustSurviveNormalizationUnlessCatchAllWasExplicit() {
        fun reconcile(raw: String) = reconcileUserRouteRule(Rule_DefaultOptions(), 0L, TAG_PROXY, raw)
        for (json in listOf(
            """{"action":"reject","domain":[]}""",
            """{"rule_set_ip_cidr_match_source":true}""",
            """{"type":"logical","mode":"and","rules":[]}""",
            """{"type":"default"}""",
            """{"outbound":""}""",
        )) {
            assertThrows(IllegalArgumentException::class.java) { reconcile(json) }
        }
        assertEquals(mapOf("action" to "reject"), reconcile("""{"action":"reject"}""").rule!!.asMap())
        assertEquals(mapOf("outbound" to "chosen"), reconcile("""{"outbound":"chosen"}""").rule!!.asMap())
        assertFalse(reconcile("""{"action":"reject"}""").emitDnsRules)
        assertEquals(0L, reconcile("""{"user_id":0}""").rule!!.asMap()["user_id"])
        val result = reconcileUserRouteRule(
            Rule_DefaultOptions().apply { domain = listOf("old.example") },
            -2L, TAG_BLOCK, """{"+domain":["first.example"],"domain+":["last.example"]}""",
        )
        assertEquals(listOf("first.example", "old.example", "last.example"), result.rule!!.asMap()["domain"])
        assertFalse(result.emitDnsRules)
    }

    @Test
    fun customRejectKeepsMatchFieldsAndDropsOtherActionsOptions() {
        val result = reconcileUserRouteRule(
            Rule_DefaultOptions(), 0L, TAG_PROXY,
            """{
                "action":"reject", "outbound":"proxy", "method":"drop",
                "network_type":["wifi"], "wifi_ssid":["Home"], "wifi_bssid":["00:11:22:33:44:55"],
                "client":["chrome"], "network_is_expensive":true,
                "package_name_regex":["^com[.]example"], "sniff_override_destination":true,
                "server":"dns-direct", "override_port":443
            }""",
        )
        assertEquals(mapOf(
            "action" to "reject", "method" to "drop", "network_type" to listOf("wifi"),
            "wifi_ssid" to listOf("Home"), "wifi_bssid" to listOf("00:11:22:33:44:55"),
            "client" to listOf("chrome"), "network_is_expensive" to true,
            "package_name_regex" to listOf("^com[.]example"),
        ), result.rule!!.asMap())
        assertFalse(result.emitDnsRules)
    }

    @Test
    fun logicalRuleRetainsNestedMatchTreeWithoutLeakingGuiFields() {
        for (action in listOf("reject", "route")) {
            val result = reconcileUserRouteRule(Rule_DefaultOptions().apply {
                domain = listOf("old.example")
                port = listOf(53)
            }, 0L, TAG_PROXY, """{
                "type":"logical", "mode":"or", "action":"$action", "outbound":"direct",
                "rules":[{"domain":["news.example"]},
                    {"type":"logical","mode":"and","invert":true,"rules":[{"network":"tcp"}]}]
            }""")
            val expected = mutableMapOf<String, Any>(
                "type" to "logical", "mode" to "or",
                "rules" to listOf(
                    mapOf("domain" to listOf("news.example")),
                    mapOf("type" to "logical", "mode" to "and", "invert" to true,
                        "rules" to listOf(mapOf("network" to "tcp"))),
                ),
            )
            if (action == "reject") expected["action"] = "reject" else expected["outbound"] = "direct"
            assertEquals(expected, result.rule!!.asMap())
            assertFalse(result.emitDnsRules)
        }
    }

    @Test
    fun routeAndNonterminalActionsKeepOnlyTheirOwnOptions() {
        fun options(json: String) = reconcileUserRouteRule(
            Rule_DefaultOptions().apply { domain = listOf("news.example") }, 0L, TAG_PROXY, json,
        ).rule!!.asMap()

        val route = options("""{"override_port":443,"method":"drop","server":"dns-direct","sniffer":["tls"]}""")
        assertEquals(setOf("domain", "outbound", "override_port"), route.keys)
        assertEquals(443L, route["override_port"])
        val sniff = options("""{"action":"sniff","sniffer":["tls"],"timeout":"5s","sniff_override_destination":true,"server":"dns-direct"}""")
        assertEquals(setOf("domain", "action", "sniffer", "timeout", "sniff_override_destination"), sniff.keys)
        assertEquals("5s", sniff["timeout"])
        val resolve = options("""{"action":"resolve","server":"dns-direct","strategy":"ipv4_only","timeout":"5s","sniff_override_destination":true}""")
        assertEquals(setOf("domain", "action", "server", "strategy", "timeout"), resolve.keys)
        assertEquals("ipv4_only", resolve["strategy"])
        val routeOptions = options("""{"action":"route-options","fallback_delay":1000,"outbound":"direct"}""")
        assertEquals(setOf("domain", "action", "fallback_delay"), routeOptions.keys)
        assertEquals(1000L, routeOptions["fallback_delay"])
    }

    @Test
    fun bypassUsesGuiTargetUnlessCustomOutboundOverridesIt() {
        val customBypass = """{"action":"bypass","override_port":443,"method":"drop"}"""
        val explicitBypass = """{"action":"bypass","outbound":"direct"}"""
        assertFalse(parseCustomRuleDirectives(customBypass).overridesGuiOutbound)
        assertTrue(parseCustomRuleDirectives(explicitBypass).overridesGuiOutbound)

        fun reconcile(id: Long, tag: String, custom: String) = reconcileUserRouteRule(
            Rule_DefaultOptions().apply { domain = listOf("news.example") }, id, tag, custom,
        )
        for ((id, tag) in listOf(0L to TAG_PROXY, -1L to TAG_BYPASS, 7L to "selected-node")) {
            val result = reconcile(id, tag, customBypass)
            val map = result.rule!!.asMap()
            assertEquals("bypass", map["action"])
            assertEquals(tag, map["outbound"])
            assertEquals(443L, map["override_port"])
            assertFalse(map.containsKey("method"))
            assertEquals(id > 0, result.recordReferencedOutbound)
            assertFalse(result.emitDnsRules)
        }
        val overridden = reconcile(7L, "selected-node", explicitBypass)
        assertEquals(TAG_DIRECT, overridden.rule!!.asMap()["outbound"])
        assertFalse(overridden.recordReferencedOutbound)
        val missing = reconcile(7L, "", customBypass)
        assertNull(missing.rule)
        assertTrue(missing.warnMissingOutbound)
    }

    @Test
    fun domainBlockDerivesScopedNoerrorWithOrWithoutFakeDns() {
        val domains = listOf("full:news.example", "domain:example.net")
        fun block(portFilter: List<Int>? = null, custom: String? = null) = reconcileUserRouteRule(
            Rule_DefaultOptions().apply {
                makeSingBoxRule(domains, false)
                port = portFilter
            }, -2L, TAG_BLOCK, custom,
        )
        val domainOnly = block()
        assertEquals(mapOf(
            "action" to "reject", "domain" to listOf("news.example"), "domain_suffix" to listOf("example.net"),
        ), domainOnly.rule!!.asMap())
        assertTrue(domainOnly.emitDnsRules)
        assertFalse(block(portFilter = listOf(443)).emitDnsRules)
        assertFalse(block(custom = """{"action":"reject"}""").emitDnsRules)
        assertFalse(block(custom = """{"outbound":"direct"}""").emitDnsRules)

        for (fakeDns in listOf(false, true)) {
            val userRules = buildUserRuleDnsRules(-2L, TAG_BLOCK, fakeDns) {
                DNSRule_DefaultOptions().apply { makeSingBoxRule(domains) }
            }
            val enabled = assembleRuntimeDnsRules(emptyList(), emptyList(), userRules, true, false, fakeDns)
            assertEquals(mapOf(
                "action" to "predefined", "rcode" to "NOERROR",
                "domain" to listOf("news.example"), "domain_suffix" to listOf("example.net"),
            ), enabled.first().asMap())
            val disabled = assembleRuntimeDnsRules(emptyList(), emptyList(), userRules, false, false, fakeDns)
            assertTrue(disabled.none { it.domain == listOf("news.example") })
        }
    }
}
