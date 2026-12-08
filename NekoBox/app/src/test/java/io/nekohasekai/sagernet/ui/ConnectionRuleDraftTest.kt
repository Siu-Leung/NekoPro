package io.nekohasekai.sagernet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionRuleDraftTest {
    @Test
    fun readsDestinationsWithoutCopyingSourceOrConstructingBroadRules() {
        val payload = """
            {"connections":[
              {"metadata":{"host":"example.test","destinationIP":"192.0.2.1","destinationPort":"443"}},
              {"metadata":{"host":"example.test","destinationIP":"192.0.2.2","destinationPort":443}},
              {"metadata":{"destinationIP":"2001:db8::1","destinationPort":"53","sourceIP":"192.0.2.4"}},
              {"metadata":{"host":"example.test://no","destinationPort":"80"}},
              {"metadata":{"host":"example.test","destinationPort":0}}
            ]}
        """.trimIndent()
        assertEquals(
            listOf(ConnectionRuleDraft("example.test", null, 443), ConnectionRuleDraft(null, "2001:db8::1", 53)),
            parseConnectionRuleDrafts(payload),
        )
        assertNull(ConnectionRuleDraft.fromTarget("", "192.0.2.1", -1))
    }

    @Test
    fun domainDraftPrefillsOnlyFullDomainLeavingIpAndPortBlankForDnsMirroring() {
        val draft = requireNotNull(ConnectionRuleDraft.fromTarget("Example.TEST.", "192.0.2.1", 443))
        val rule = draft.toRuleEntity()
        assertEquals("example.test", rule.name)
        assertEquals("full:example.test", rule.domains)
        assertEquals("", rule.ip)
        assertEquals("", rule.port)
    }

    @Test
    fun pureIpDraftPrefillsHostCidrAndPort() {
        val ipv4Rule = requireNotNull(ConnectionRuleDraft.fromTarget("", "192.0.2.9", 8443)).toRuleEntity()
        assertEquals("192.0.2.9", ipv4Rule.name)
        assertEquals("", ipv4Rule.domains)
        assertEquals("192.0.2.9/32", ipv4Rule.ip)
        assertEquals("8443", ipv4Rule.port)

        val ipv6Rule = requireNotNull(ConnectionRuleDraft.fromTarget(null, "2001:db8::1", 53)).toRuleEntity()
        assertEquals("[2001:db8::1]", ipv6Rule.name)
        assertEquals("", ipv6Rule.domains)
        assertEquals("2001:db8::1/128", ipv6Rule.ip)
        assertEquals("53", ipv6Rule.port)
    }

    @Test
    fun postRuleSaveActionWarnsOutsideRuleModeAndPromptsReloadWhenServiceCanStop() {
        val ruleConnected = evaluatePostRuleSaveAction(routeMode = 0, canStopService = true)
        assertFalse(ruleConnected.notifyRequiresRuleMode)
        assertTrue(ruleConnected.promptServiceReload)

        val globalConnected = evaluatePostRuleSaveAction(routeMode = 1, canStopService = true)
        assertTrue(globalConnected.notifyRequiresRuleMode)
        assertTrue(globalConnected.promptServiceReload)

        val globalStopped = evaluatePostRuleSaveAction(routeMode = 1, canStopService = false)
        assertTrue(globalStopped.notifyRequiresRuleMode)
        assertFalse(globalStopped.promptServiceReload)

        val ruleStopped = evaluatePostRuleSaveAction(routeMode = 0, canStopService = false)
        assertFalse(ruleStopped.notifyRequiresRuleMode)
        assertFalse(ruleStopped.promptServiceReload)
    }
}
