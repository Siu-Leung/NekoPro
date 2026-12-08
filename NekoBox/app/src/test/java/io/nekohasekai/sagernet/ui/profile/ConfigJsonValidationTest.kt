package io.nekohasekai.sagernet.ui.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ConfigJsonValidationTest {
    @Test
    fun malformedAndTrailingInputAreRejected() {
        assertEquals(2, ConfigJsonValidation.parse("{\n  \"route\": x\n}").syntaxError?.line)
        assertNotNull(ConfigJsonValidation.parse("{}{}").syntaxError)
        assertNotNull(ConfigJsonValidation.parse("[]").syntaxError)
    }

    @Test
    fun endpointTagsResolveAndNestedRuleErrorsPointToTheField() {
        val json = """
            {
              "endpoints": [{"tag":"tunnel"}],
              "outbounds": [{"tag":"direct","type":"direct"}],
              "route": {"final":"tunnel","rules":[{"rules":[{"outbound":"missing"}]}]}
            }
        """.trimIndent()
        assertEquals("route.rules[0].rules[0].outbound", firstUnknownOutbound(ConfigJsonValidation.parse(json).config!!))
        assertNull(firstUnknownOutbound(ConfigJsonValidation.parse(json.replace("missing", "direct")).config!!))
        assertNull(firstUnknownOutbound(ConfigJsonValidation.parse("""{"route":{"final":"generated"}}""").config!!))
    }
}
