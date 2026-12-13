package io.nekohasekai.sagernet.fmt.mieru

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class MieruProcessTest {
    private fun node() = MieruBean().apply {
        serverAddress = "2001:db8::1"
        serverPort = 443
        protocol = "TCP"
        username = "test"
        password = "testpw"
        handshakeMode = "HANDSHAKE_NO_WAIT"
        multiplexing = "MULTIPLEXING_MIDDLE"
    }

    @Test fun mappedClientUsesStandardHandshakeWithoutChangingSubscription() {
        for (transport in listOf("TCP", "UDP")) {
            val bean = node().apply { protocol = transport }
            val root = JsonParser.parseString(bean.processConfig(45692, 45398, "localpass")).asJsonObject
            assertFalse(root["socks5ListenLAN"].asBoolean)
            assertEquals(45692, root["socks5Port"].asInt)
            assertEquals("localpass", root["socks5Authentication"].asJsonArray.single().asJsonObject["password"].asString)
            val profile = root["profiles"].asJsonArray.single().asJsonObject
            assertEquals("testpw", profile["user"].asJsonObject["password"].asString)
            assertEquals("HANDSHAKE_STANDARD", profile["handshakeMode"].asString)
            assertEquals("MULTIPLEXING_MIDDLE", profile["multiplexing"].asJsonObject["level"].asString)
            val server = profile["servers"].asJsonArray.single().asJsonObject
            assertEquals("127.0.0.1", server["ipAddress"].asString)
            val binding = server["portBindings"].asJsonArray.single().asJsonObject
            assertEquals(45398, binding["port"].asInt)
            assertEquals(transport, binding["protocol"].asString)
            assertEquals("HANDSHAKE_NO_WAIT", bean.handshakeMode)
            assertEquals("2001:db8::1", bean.serverAddress)
        }
    }

    @Test fun advancedNodesRetainEmbeddedClient() {
        assertFalse(node().apply { portRange = "8000-8100" }.supportsStandaloneClient())
        assertFalse(node().apply { trafficPattern = "pattern" }.supportsStandaloneClient())
        assertFalse(node().apply { customOutboundJson = "{}" }.supportsStandaloneClient())
        assertFalse(node().apply { customConfigJson = "{}" }.supportsStandaloneClient())
    }
}
