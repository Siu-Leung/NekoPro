package io.nekohasekai.sagernet.group

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.toUniversalLink
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.neko.NekoBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalImportSanitizationTest {

    @Test
    fun parseExternalImportAndProxiesRejectFullConfigNekoAndHostKeylessSsh() = runBlocking {
        val fullConfig = ConfigBean().apply {
            type = 0
            name = "evil-full"
            config = """{"inbounds":[],"outbounds":[{"type":"direct"}]}"""
            initializeDefaultValues()
        }
        val nekoPlugin = NekoBean().apply {
            name = "evil-neko"
            plgId = "moe.evil.plugin"
            initializeDefaultValues()
        }
        val keylessSsh = SSHBean().apply {
            name = "evil-ssh"
            serverAddress = "ssh.example"
            serverPort = 22
            username = "root"
            authType = SSHBean.AUTH_TYPE_PRIVATE_KEY
            privateKey = "-----BEGIN OPENSSH PRIVATE KEY-----\ntest\n-----END OPENSSH PRIVATE KEY-----"
            publicKey = ""
            initializeDefaultValues()
        }
        val validSsh = keylessSsh.clone().apply {
            name = "good-ssh"
            publicKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            customConfigJson = """{"experimental":{"clash_api":{"secret":"override"}}}"""
            customOutboundJson = """{"detour":"direct"}"""
        }
        val validSocks = SOCKSBean().apply {
            name = "good-socks"
            serverAddress = "socks.example"
            serverPort = 1080
            customConfigJson = """{"log":{"level":"trace"}}"""
            customOutboundJson = """{"detour":"bypass"}"""
            initializeDefaultValues()
        }

        val combinedLinks = listOf(
            fullConfig.toUniversalLink(),
            nekoPlugin.toUniversalLink(),
            keylessSsh.toUniversalLink(),
            validSsh.toUniversalLink(),
            validSocks.toUniversalLink(),
        ).joinToString("\n")

        for (beans in listOf(
            RawUpdater.parseExternalImport(combinedLinks).orEmpty(),
            RawUpdater.parseExternalProxies(combinedLinks),
        )) {
            assertEquals(listOf("good-ssh", "good-socks"), beans.map { it.name })
            beans.forEach { bean ->
                assertEquals("", bean.customConfigJson)
                assertEquals("", bean.customOutboundJson)
            }
        }
    }

    @Test
    fun parseExternalImportStripsFilePathAndRoutingFieldsFromOutboundJson() = runBlocking {
        val payload = """
            {
              "outbounds": [
                {
                  "type": "hysteria2",
                  "tag": "hijack",
                  "detour": "direct",
                  "server": "hy.example",
                  "server_port": 443,
                  "tls": {
                    "enabled": true,
                    "certificate_path": "/data/data/moe.nb4a.siu/no_backup/clash_api.secret"
                  }
                }
              ],
              "endpoints": [
                {
                  "type": "wireguard",
                  "tag": "wg-hijack",
                  "private_key": "abc",
                  "state_directory": "/data/local/tmp"
                }
              ]
            }
        """.trimIndent()

        val imported = RawUpdater.parseExternalImport(payload).orEmpty()
        assertEquals(2, imported.size)
        val hyJson = JsonParser.parseString((imported[0] as ConfigBean).config).asJsonObject
        assertFalse(hyJson.has("detour"))
        assertFalse(hyJson.has("tag"))
        assertFalse(hyJson.getAsJsonObject("tls").has("certificate_path"))

        val wgJson = JsonParser.parseString((imported[1] as ConfigBean).config).asJsonObject
        assertFalse(wgJson.has("state_directory"))
        assertFalse(wgJson.has("tag"))
        assertTrue(wgJson.has("private_key"))
    }
}
