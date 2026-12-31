package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildSingBoxOutboundHysteriaBean
import io.nekohasekai.sagernet.fmt.juicity.JuicityBean
import io.nekohasekai.sagernet.fmt.juicity.buildSingBoxOutboundJuicityBean
import io.nekohasekai.sagernet.fmt.juicity.parseJuicity
import io.nekohasekai.sagernet.fmt.juicity.toUri
import io.nekohasekai.sagernet.fmt.ssh.MissingSshHostKeyException
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.ssh.buildSingBoxOutboundSSHBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.tuic.buildSingBoxOutboundTuicBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundTLS
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.buildSingBoxOutboundAnyTLSBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SshHostKeyAndTlsTrustInvariantTest {

    private val samplePem = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"
    private val sampleHexPin = "ab".repeat(32)

    @Test
    fun sshRequiresHostKeyAcrossAllAuthModes() {
        for (mode in listOf(SSHBean.AUTH_TYPE_NONE, SSHBean.AUTH_TYPE_PASSWORD, SSHBean.AUTH_TYPE_PRIVATE_KEY)) {
            val bean = SSHBean().apply {
                serverAddress = "ssh.example"
                serverPort = 22
                username = "user"
                authType = mode
                password = "pw"
                privateKey = "-----BEGIN OPENSSH PRIVATE KEY-----\ntest\n-----END OPENSSH PRIVATE KEY-----"
                publicKey = ""
                initializeDefaultValues()
            }
            assertThrows(MissingSshHostKeyException::class.java) {
                buildSingBoxOutboundSSHBean(bean)
            }
        }
    }

    @Test
    fun customCaSuppressesPerProfileAllowInsecureAcrossAllProtocols() {
        // V2Ray native TLS
        val vless = VMessBean().apply {
            serverAddress = "vless.example"
            serverPort = 443
            uuid = "11111111-1111-4111-8111-111111111111"
            security = "tls"
            certificates = samplePem
            allowInsecure = true
            alterId = -1
            initializeDefaultValues()
        }
        assertEquals(false, buildSingBoxOutboundTLS(vless, globalAllowInsecure = false)!!.insecure)
        assertEquals(true, buildSingBoxOutboundTLS(vless, globalAllowInsecure = true)!!.insecure)

        // VLESS XHTTP
        val xhttp = vless.clone().apply { type = "xhttp"; path = "/x" }
        val xhttpOut = buildSingBoxOutboundStandardV2RayBean(xhttp, globalAllowInsecure = false)
            as SingBoxOptions.Outbound_VLESSXHTTPOptions
        assertEquals(false, xhttpOut.skip_cert_verify)
        val xhttpGlobal = buildSingBoxOutboundStandardV2RayBean(xhttp, globalAllowInsecure = true)
            as SingBoxOptions.Outbound_VLESSXHTTPOptions
        assertEquals(true, xhttpGlobal.skip_cert_verify)

        // Hysteria v1 & v2
        for (version in listOf(1, 2)) {
            val hy = HysteriaBean().apply {
                protocolVersion = version
                serverAddress = "hy.example"
                serverPorts = "443"
                authPayload = "secret"
                caText = samplePem
                allowInsecure = true
                initializeDefaultValues()
            }
            val hyOut = buildSingBoxOutboundHysteriaBean(hy, globalAllowInsecure = false)
            val insecure = when (hyOut) {
                is SingBoxOptions.Outbound_HysteriaOptions -> hyOut.tls.insecure
                is SingBoxOptions.Outbound_Hysteria2Options -> hyOut.tls.insecure
                else -> error("unexpected outbound $hyOut")
            }
            assertEquals(false, insecure)
        }

        // TUIC v5
        val tuic = TuicBean().apply {
            protocolVersion = 5
            serverAddress = "tuic.example"
            serverPort = 443
            uuid = "11111111-1111-4111-8111-111111111111"
            token = "tok"
            caText = samplePem
            allowInsecure = true
            initializeDefaultValues()
        }
        assertEquals(false, buildSingBoxOutboundTuicBean(tuic, globalAllowInsecure = false).tls.insecure)

        // AnyTLS
        val anytls = AnyTLSBean().apply {
            serverAddress = "anytls.example"
            serverPort = 443
            password = "pw"
            certificates = samplePem
            allowInsecure = true
            initializeDefaultValues()
        }
        assertNull(buildSingBoxOutboundAnyTLSBean(anytls, globalAllowInsecure = false).tls.insecure)
        assertEquals(true, buildSingBoxOutboundAnyTLSBean(anytls, globalAllowInsecure = true).tls.insecure)
    }

    @Test
    fun juicityPinSuppressesAllowInsecureOnParseExportAndBuild() {
        val parsed = parseJuicity(
            "juicity://11111111-1111-4111-8111-111111111111:pw@j.example:443?pinned_certchain_sha256=$sampleHexPin&allow_insecure=1"
        ).apply { initializeDefaultValues() }
        assertFalse(parsed.allowInsecure == true)
        assertFalse(parsed.toUri().contains("allow_insecure"))

        // Even if a stored bean has both allowInsecure and pin, build suppresses per-profile allowInsecure.
        parsed.allowInsecure = true
        val built = buildSingBoxOutboundJuicityBean(parsed, globalAllowInsecure = false)
        assertEquals(false, built.tls.insecure)
        assertTrue(!built.pin_cert_sha256.isNullOrBlank())
        assertEquals(true, buildSingBoxOutboundJuicityBean(parsed, globalAllowInsecure = true).tls.insecure)
    }
}
