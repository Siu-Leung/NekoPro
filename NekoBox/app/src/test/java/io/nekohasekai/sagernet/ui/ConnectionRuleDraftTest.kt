package io.nekohasekai.sagernet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
