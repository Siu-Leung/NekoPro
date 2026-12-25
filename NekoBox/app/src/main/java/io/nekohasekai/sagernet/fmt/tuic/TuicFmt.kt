package io.nekohasekai.sagernet.fmt.tuic

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.parseCertSha256PinList
import io.nekohasekai.sagernet.fmt.parseCertSha256PinListStrict
import io.nekohasekai.sagernet.fmt.resolveEffectiveTlsInsecure
import io.nekohasekai.sagernet.fmt.v2ray.stripPortFromHostAuthority
import io.nekohasekai.sagernet.ktx.linkBuilder
import io.nekohasekai.sagernet.ktx.redactLink
import io.nekohasekai.sagernet.ktx.toLink
import io.nekohasekai.sagernet.ktx.urlSafe
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val TUIC_SCHEME_REGEX = Regex("^tuic://", RegexOption.IGNORE_CASE)

fun parseTuic(url: String): TuicBean {
    // https://github.com/daeuniverse/dae/discussions/182
    val link = TUIC_SCHEME_REGEX.replaceFirst(url.trim(), "https://").toHttpUrlOrNull() ?: error(
        "invalid tuic link ${url.redactLink()}"
    )
    return TuicBean().apply {
        protocolVersion = 5

        name = link.fragment
        serverAddress = link.host
        serverPort = link.port

        val rawUser = link.username
        val rawPass = link.password

        if (rawUser.contains(":")) {
            val parts = rawUser.split(":", limit = 2)
            uuid = parts[0]
            token = parts.getOrElse(1) { "" }
        } else {
            uuid = rawUser
            token = rawPass
        }

        link.queryParameter("sni")?.let {
            sni = stripPortFromHostAuthority(it)
        }
        link.queryParameter("congestion_control")?.let {
            congestionController = it
        }
        link.queryParameter("udp_relay_mode")?.let {
            udpRelayMode = it.trim().lowercase()
        }
        link.queryParameter("alpn")?.let {
            alpn = it
        }
        val rawPin = link.queryParameter("pinSHA256") ?: link.queryParameter("pcs")
        val hasCertPinParam = !rawPin.isNullOrBlank()
        val parsedPins = parseCertSha256PinListStrict(rawPin)
        if (parsedPins.isNotEmpty()) {
            pinnedPeerCertificateSha256 = parsedPins.joinToString("\n")
        }
        (link.queryParameter("allow_insecure") ?: link.queryParameter("insecure"))?.let {
            if (!hasCertPinParam && (it == "1" || it.equals("true", ignoreCase = true))) allowInsecure = true
        }
        link.queryParameter("disable_sni")?.let {
            if (it == "1" || it.equals("true", ignoreCase = true)) disableSNI = true
        }
        (link.queryParameter("reduce_rtt") ?: link.queryParameter("zero_rtt_handshake"))?.let {
            if (it == "1" || it.equals("true", ignoreCase = true)) reduceRTT = true
        }
    }
}

fun TuicBean.toUri(): String {
    val builder = linkBuilder().username(uuid!!).password(token!!).host(serverAddress!!).port(serverPort!!)

    builder.addQueryParameter("congestion_control", congestionController!!)
    builder.addQueryParameter("udp_relay_mode", udpRelayMode!!.trim().lowercase())

    val cleanSni = stripPortFromHostAuthority(sni)
    if (cleanSni.isNotBlank()) builder.addQueryParameter("sni", cleanSni)
    if (alpn!!.isNotBlank()) builder.addQueryParameter("alpn", alpn!!.listByLineOrComma().joinToString(","))
    val pins = parseCertSha256PinList(pinnedPeerCertificateSha256)
    if (pins.isNotEmpty()) {
        builder.addQueryParameter("pinSHA256", pins.joinToString(";"))
    }
    if (allowInsecure == true && pins.isEmpty() && pinnedPeerCertificateSha256.isNullOrBlank()) {
        builder.addQueryParameter("allow_insecure", "1")
    }
    if (disableSNI == true) builder.addQueryParameter("disable_sni", "1")
    if (reduceRTT == true) builder.addQueryParameter("reduce_rtt", "1")
    if (name!!.isNotBlank()) builder.encodedFragment(name!!.urlSafe())

    return builder.toLink("tuic")
}

fun buildSingBoxOutboundTuicBean(bean: TuicBean): SingBoxOptions.Outbound_TUICOptions =
    buildSingBoxOutboundTuicBean(bean, DataStore.globalAllowInsecure)

internal fun buildSingBoxOutboundTuicBean(
    bean: TuicBean,
    globalAllowInsecure: Boolean,
): SingBoxOptions.Outbound_TUICOptions {
    if (bean.protocolVersion == 4) throw Exception("TUIC v4 is no longer supported")
    return SingBoxOptions.Outbound_TUICOptions().apply {
        type = "tuic"
        server = bean.serverAddress!!
        server_port = bean.serverPort!!
        uuid = bean.uuid!!
        password = bean.token!!
        congestion_control = bean.congestionController!!
        when (bean.udpRelayMode?.trim()?.lowercase()) {
            "quic" -> udp_relay_mode = "quic"
        }
        zero_rtt_handshake = bean.reduceRTT!!
        tls = SingBoxOptions.OutboundTLSOptions().apply {
            val effectiveSni = stripPortFromHostAuthority(bean.sni)
            if (effectiveSni.isNotBlank()) {
                server_name = effectiveSni
            }
            if (bean.alpn!!.isNotBlank()) {
                alpn = bean.alpn!!.listByLineOrComma()
            }
            val pins = parseCertSha256PinListStrict(bean.pinnedPeerCertificateSha256)
            if (bean.caText!!.isNotBlank()) {
                if (pins.isNotEmpty()) {
                    error("Custom CA certificate and TLS SHA-256 certificate pinning cannot both be configured")
                }
                certificate = bean.caText!!
            } else if (pins.isNotEmpty()) {
                certificate_sha256 = pins
            }
            disable_sni = bean.disableSNI!!
            insecure = resolveEffectiveTlsInsecure(
                allowInsecure = bean.allowInsecure,
                globalAllowInsecure = globalAllowInsecure,
                hasCertPin = pins.isNotEmpty(),
                hasCustomCa = !bean.caText.isNullOrBlank(),
            )
            enabled = true
        }
    }
}
