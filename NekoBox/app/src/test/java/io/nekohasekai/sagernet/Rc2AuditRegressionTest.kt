package io.nekohasekai.sagernet

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SubscriptionBean
import io.nekohasekai.sagernet.fmt.checkAndroidEndpointSupport
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildHysteria1Config
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.group.SubscriptionFetchPlan
import io.nekohasekai.sagernet.ipinfo.IpInfoStore
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import io.nekohasekai.sagernet.ui.BackupFragment
import io.nekohasekai.sagernet.ui.VpnRequestActivity
import io.nekohasekai.sagernet.ui.profile.SSHSettingsActivity
import io.nekohasekai.sagernet.ui.requiresSubscriptionFetchConfirmation
import io.nekohasekai.sagernet.ui.validateDnsPreferenceEntries
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.neko.NekoBean
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Rc2AuditRegressionTest {

    @Test
    fun untrustedConfigBeanSanitizerBlocksCaseFoldedKeysUnicodeFoldsTorAndHostKeylessSsh() {
        // 1. Mixed-case & Unicode-folded keys must all be stripped (Go contextjson folds A-Z, U+212A, U+017F).
        val mixedCaseBean = ConfigBean().apply {
            applyDefaultValues()
            type = 1
            config = """
                {
                  "type": "trojan",
                  "server": "1.2.3.4",
                  "server_port": 443,
                  "password": "p",
                  "Detour": "direct",
                  "Domain_Resolver": "dns-local",
                  "Bind_Interface": "wlan0",
                  "NetNs": "/proc/1/ns/net",
                  "tls": {
                    "enabled": true,
                    "Certificate_Path": "clash_api.secret",
                    "\u212Aey_path": "private.key",
                    "\u017Fecret_path": "topsecret"
                  }
                }
            """.trimIndent()
        }
        val sanitized = RawUpdater.sanitizeUntrustedBeans(listOf(mixedCaseBean))
        assertEquals(1, sanitized.size)
        val out = (sanitized.single() as ConfigBean).config.orEmpty()
        assertFalse("Detour survived: $out", out.contains("Detour", ignoreCase = true))
        assertFalse("Domain_Resolver survived: $out", out.contains("Domain_Resolver", ignoreCase = true))
        assertFalse("Bind_Interface survived: $out", out.contains("Bind_Interface", ignoreCase = true))
        assertFalse("NetNs survived: $out", out.contains("NetNs", ignoreCase = true))
        assertFalse("Certificate_Path survived: $out", out.contains("Certificate_Path", ignoreCase = true))
        assertFalse("Unicode Kelvin key_path survived: $out", out.contains("private.key"))
        assertFalse("Unicode long-s secret_path survived: $out", out.contains("topsecret"))

        // 2. Duplicate keys colliding under Go case-folding must be rejected outright.
        val dupFoldedBean = ConfigBean().apply {
            applyDefaultValues()
            type = 1
            config = """{"type":"socks","Type":"tor","server":"1.2.3.4","server_port":1080}"""
        }
        assertTrue(RawUpdater.sanitizeUntrustedBeans(listOf(dupFoldedBean)).isEmpty())

        // 3. "tor" (any casing) and non-allowlisted types must be rejected outright; portable
        // "tailscale" endpoint must have filesystem directories stripped and stay blocked on Android.
        val torBean = ConfigBean().apply {
            applyDefaultValues()
            type = 1
            config = """{"type":"tor","Executable_Path":"/bin/sh","Extra_Args":["-c","id"]}"""
        }
        val torMixedCaseBean = ConfigBean().apply {
            applyDefaultValues()
            type = 1
            config = """{"Type":"TOR","Executable_Path":"/bin/sh"}"""
        }
        val directBean = ConfigBean().apply {
            applyDefaultValues()
            type = 1
            config = """{"type":"direct"}"""
        }
        assertTrue(RawUpdater.sanitizeUntrustedBeans(listOf(torBean, torMixedCaseBean, directBean)).isEmpty())

        val tailscaleBean = ConfigBean().apply {
            applyDefaultValues()
            type = 1
            config = """{"type":"tailscale","State_Directory":"/tmp/ts","taildrop_directory":"/data/local"}"""
        }
        val sanitizedTailscale = RawUpdater.sanitizeUntrustedBeans(listOf(tailscaleBean))
        assertEquals(1, sanitizedTailscale.size)
        val tsJson = (sanitizedTailscale[0] as ConfigBean).config.orEmpty()
        assertFalse("State_Directory survived: $tsJson", tsJson.contains("state_directory", ignoreCase = true))
        assertFalse("taildrop_directory survived: $tsJson", tsJson.contains("taildrop_directory", ignoreCase = true))
        assertThrows(IllegalStateException::class.java) {
            checkAndroidEndpointSupport("tailscale", forExport = false)
        }

        // 4. Host-keyless SSH ConfigBean must be rejected; SSH with non-empty host_key must pass.
        val sshNoHostKey = ConfigBean().apply {
            applyDefaultValues()
            type = 1
            config = """{"type":"ssh","server":"1.2.3.4","server_port":22,"user":"root","password":"p"}"""
        }
        val sshEmptyHostKey = ConfigBean().apply {
            applyDefaultValues()
            type = 1
            config = """{"type":"ssh","server":"1.2.3.4","server_port":22,"user":"root","host_key":[]}"""
        }
        val sshValidHostKey = ConfigBean().apply {
            applyDefaultValues()
            type = 1
            config = """{"type":"ssh","server":"1.2.3.4","server_port":22,"user":"root","host_key":["ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITestKey"]}"""
        }
        val sshResults = RawUpdater.sanitizeUntrustedBeans(listOf(sshNoHostKey, sshEmptyHostKey, sshValidHostKey))
        assertEquals(1, sshResults.size)

        // 5. ConfigBuilder build-time Android guard also rejects Tor when !forExport.
        assertThrows(IllegalStateException::class.java) {
            checkAndroidEndpointSupport("tor", forExport = false)
        }
        checkAndroidEndpointSupport("tor", forExport = true)
    }

    @Test
    fun ipInfoStoreExitProbeRejectsMixedCaseDetourAndTor() {
        val mixedDetour = """
            {
              "dns": {"servers": []},
              "outbounds": [
                {"type":"socks","tag":"proxy","server":"1.2.3.4","server_port":1080,"Detour":"direct"},
                {"type":"direct","tag":"direct"},
                {"type":"block","tag":"block"}
              ]
            }
        """.trimIndent()
        assertNull(IpInfoStore.exitProbeConfig(mixedDetour, 18080, "pwd"))

        val torProbe = """
            {
              "dns": {"servers": []},
              "outbounds": [
                {"type":"tor","tag":"proxy","server":"1.2.3.4","server_port":1080},
                {"type":"direct","tag":"direct"},
                {"type":"block","tag":"block"}
              ]
            }
        """.trimIndent()
        assertNull(IpInfoStore.exitProbeConfig(torProbe, 18080, "pwd"))
    }

    @Test
    fun backupFragmentExcludesCustomJsonByDefaultAndSanitizesProfiles() {
        assertTrue(BackupFragment.isExcludedBackupSettingKey(Key.GLOBAL_CUSTOM_CONFIG))
        assertFalse(BackupFragment.isExcludedBackupSettingKey(Key.GLOBAL_CUSTOM_CONFIG, allowCustomJson = true))
        // Core security exclusions remain excluded even when allowCustomJson = true.
        assertTrue(BackupFragment.isExcludedBackupSettingKey(Key.ALLOW_ACCESS, allowCustomJson = true))
        assertTrue(BackupFragment.isExcludedBackupSettingKey(Key.GLOBAL_ALLOW_INSECURE, allowCustomJson = true))
        assertTrue(BackupFragment.isExcludedBackupSettingKey("pluginCertPin:com.example", allowCustomJson = true))

        // Normal profile has customConfigJson/customOutboundJson stripped when allowCustomJson = false.
        val socksEntity = ProxyEntity().apply {
            type = ProxyEntity.TYPE_SOCKS
            socksBean = SOCKSBean().apply {
                applyDefaultValues()
                serverAddress = "1.2.3.4"
                serverPort = 1080
                customConfigJson = """{"experimental":{"clash_api":{"secret":""}}}"""
                customOutboundJson = """{"detour":"direct"}"""
            }
        }
        BackupFragment.sanitizeBackupProfile(socksEntity, allowCustomJson = false)
        assertEquals("", socksEntity.requireBean().customConfigJson)
        assertEquals("", socksEntity.requireBean().customOutboundJson)

        // Full root ConfigBean(type=0) and NekoBean require explicit opt-in.
        val fullConfigEntity = ProxyEntity().apply {
            type = ProxyEntity.TYPE_CONFIG
            configBean = ConfigBean().apply {
                applyDefaultValues()
                type = 0
                config = """{"inbounds":[]}"""
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            BackupFragment.sanitizeBackupProfile(fullConfigEntity, allowCustomJson = false)
        }
        // Opting in permits trusted personal backup restore.
        BackupFragment.sanitizeBackupProfile(fullConfigEntity, allowCustomJson = true)

        val nekoEntity = ProxyEntity().apply {
            type = ProxyEntity.TYPE_NEKO
            nekoBean = NekoBean().apply { applyDefaultValues() }
        }
        assertThrows(IllegalArgumentException::class.java) {
            BackupFragment.sanitizeBackupProfile(nekoEntity, allowCustomJson = false)
        }

        // Single-outbound ConfigBean(type=1) with mixed-case Detour is sanitized when allowCustomJson = false.
        val singleOutboundEntity = ProxyEntity().apply {
            type = ProxyEntity.TYPE_CONFIG
            configBean = ConfigBean().apply {
                applyDefaultValues()
                type = 1
                config = """{"type":"socks","server":"1.2.3.4","server_port":1080,"Detour":"direct"}"""
            }
        }
        BackupFragment.sanitizeBackupProfile(singleOutboundEntity, allowCustomJson = false)
        assertFalse(singleOutboundEntity.configBean!!.config!!.contains("Detour", ignoreCase = true))
    }

    @Test
    fun dnsPreferenceValidatorSupportsCommentLinesAndRedactsCredentials() {
        assertNull(
            validateDnsPreferenceEntries(
                "# Primary DNS\nhttps://dns.google/dns-query\n  # Backup\n8.8.8.8",
                "dns-remote",
            )
        )
        assertNotNull(validateDnsPreferenceEntries("# Only comments\n   ", "dns-remote"))
        val err = validateDnsPreferenceEntries("ftp://user:supersecret@bad.example/dns?token=leaked123", "dns-remote")
        assertNotNull(err)
        assertFalse("Secret leaked in DNS error message: $err", err!!.contains("supersecret"))
        assertFalse("Token leaked in DNS error message: $err", err.contains("leaked123"))
    }

    @Test
    fun hysteria1ExternalPluginRespectsCustomCaTrustAnchor() {
        val beanWithCa = HysteriaBean().apply {
            applyDefaultValues()
            protocolVersion = 1
            protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
            serverAddress = "hy1.example"
            serverPorts = "443"
            caText = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"
            allowInsecure = true
        }
        val cfgWithCa = JSONObject(beanWithCa.buildHysteria1Config(10808, null, globalAllowInsecure = false))
        assertFalse("Custom CA must suppress insecure=true", cfgWithCa.optBoolean("insecure", false))

        val beanWithoutCa = HysteriaBean().apply {
            applyDefaultValues()
            protocolVersion = 1
            protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
            serverAddress = "hy1.example"
            serverPorts = "443"
            caText = ""
            allowInsecure = true
        }
        val cfgWithoutCa = JSONObject(beanWithoutCa.buildHysteria1Config(10808, null, globalAllowInsecure = false))
        assertTrue("Unpinned insecure=true without CA should still emit insecure=true", cfgWithoutCa.optBoolean("insecure", false))
    }

    @Test
    fun vpnRequestActivitySshSettingsAndSubscriptionShareGuards() {
        assertFalse(VpnRequestActivity.shouldSkipLaunchOnCreate(promptAlreadyLaunched = false))
        assertTrue(VpnRequestActivity.shouldSkipLaunchOnCreate(promptAlreadyLaunched = true))

        assertFalse(SSHSettingsActivity.hasValidSshHostKey(""))
        assertFalse(SSHSettingsActivity.hasValidSshHostKey("   \n  "))
        assertTrue(SSHSettingsActivity.hasValidSshHostKey("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITestKey"))

        // SubscriptionFetchPlan trims whitespace on content:// and http:// URLs.
        runBlocking {
            val contentPlan = SubscriptionFetchPlan.forEditor("  content://provider/sub.yaml  ", true) { true }
            assertFalse(contentPlan.startedWithProxy)
            assertFalse(contentPlan.forceProxyForDownload { error("should not query service for content://") })
        }
        assertTrue(requiresSubscriptionFetchConfirmation("  http://plain.example/sub", false, true))

        // SubscriptionBean.deserializeFromShare and deserializeFromBuffer reject unsupported versions.
        val out = ByteBufferOutput(64)
        out.writeInt(99)
        val bean = SubscriptionBean()
        assertThrows(IllegalArgumentException::class.java) {
            bean.deserializeFromShare(ByteBufferInput(out.toBytes()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            bean.deserializeFromBuffer(ByteBufferInput(out.toBytes()))
        }
    }

    @Test
    fun round2AdversarialRegressionsAreBlocked() {
        // 1. Nested Hysteria2 realm.http_client.{detour,domain_resolver,bind_interface} stripped recursively.
        val hy2Nested = ConfigBean().apply {
            applyDefaultValues()
            type = 1
            config = """
                {
                  "type": "hysteria2",
                  "server": "hy2.example",
                  "server_port": 443,
                  "realm": {
                    "http_client": {
                      "detour": "direct",
                      "domain_resolver": "dns-local",
                      "bind_interface": "eth0"
                    }
                  },
                  "tls": {
                    "enabled": true,
                    "Detour": "direct"
                  }
                }
            """.trimIndent()
        }
        val hy2Sanitized = RawUpdater.sanitizeUntrustedBeans(listOf(hy2Nested))
        assertEquals(1, hy2Sanitized.size)
        val hy2Out = (hy2Sanitized[0] as ConfigBean).config.orEmpty()
        assertFalse("Nested realm survived: $hy2Out", hy2Out.contains("realm", ignoreCase = true))
        assertFalse("Nested http_client survived: $hy2Out", hy2Out.contains("http_client", ignoreCase = true))
        assertFalse("Nested Detour survived: $hy2Out", hy2Out.contains("detour", ignoreCase = true))

        // 2. Comma-only SSHBean publicKey must be rejected by sanitizeUntrustedBeans.
        val commaOnlySsh = io.nekohasekai.sagernet.fmt.ssh.SSHBean().apply {
            applyDefaultValues()
            serverAddress = "ssh.example"
            publicKey = " , \n , "
        }
        assertTrue(RawUpdater.sanitizeUntrustedBeans(listOf(commaOnlySsh)).isEmpty())

        // 3. IpInfoStore.exitProbeConfig rejects duplicate folded keys and nested detour/realm.
        val dupKeyGenerated = """
            {
              "dns": {"servers": []},
              "outbounds": [
                {"Tag": "proxy", "Type": "socks", "type": "direct", "server": "1.2.3.4", "server_port": 1080},
                {"tag": "direct", "type": "direct"},
                {"tag": "bypass", "type": "direct"}
              ]
            }
        """.trimIndent()
        assertNull(IpInfoStore.exitProbeConfig(dupKeyGenerated, 12345, "pw"))

        val nestedRealmGenerated = """
            {
              "dns": {"servers": []},
              "outbounds": [
                {"tag": "proxy", "type": "hysteria2", "server": "1.2.3.4", "server_port": 443, "realm": {"http_client": {"detour": "direct"}}},
                {"tag": "direct", "type": "direct"},
                {"tag": "bypass", "type": "direct"}
              ]
            }
        """.trimIndent()
        assertNull(IpInfoStore.exitProbeConfig(nestedRealmGenerated, 12345, "pw"))

        // 4. Duplicate folded keys in CustomSingBoxOption maps are detected.
        assertTrue(RawUpdater.hasDuplicateFoldedMapKeys(mapOf("Type" to "socks", "type" to "tor")))
        assertFalse(RawUpdater.hasDuplicateFoldedMapKeys(mapOf("type" to "socks", "server" to "1.2.3.4")))

        // 5. SubscriptionFetchPlan latches proxy requirement upward once proxy is observed ready.
        runBlocking {
            val plan = SubscriptionFetchPlan.forEditor("https://sub.example/list", connectedOnly = true) { false }
            assertFalse(plan.startedWithProxy)
            assertTrue(plan.forceProxyForDownload { true })
            assertThrows(IllegalStateException::class.java) {
                runBlocking { plan.forceProxyForDownload { false } }
            }
        }

        // 6. BackupFragment rejects custom JSON rules when allowCustomJson=false and excludes yacdURL.
        val customRule = io.nekohasekai.sagernet.database.RuleEntity(
            name = "block-rule",
            config = """{"action":"reject"}""",
        )
        assertThrows(IllegalArgumentException::class.java) {
            BackupFragment.sanitizeBackupRule(customRule, allowCustomJson = false)
        }
        BackupFragment.sanitizeBackupRule(customRule, allowCustomJson = true)
        assertTrue(BackupFragment.isExcludedBackupSettingKey("yacdURL", allowCustomJson = false))
        assertFalse(BackupFragment.isExcludedBackupSettingKey("yacdURL", allowCustomJson = true))

        // 7. Custom-scheme DNS error messages redact secret path tokens.
        val customErr = validateDnsPreferenceEntries("doh://dns.example/secret-token-999", "dns-remote")
        assertNotNull(customErr)
        assertFalse("Custom-scheme DNS token leaked: $customErr", customErr!!.contains("secret-token-999"))
    }
}

