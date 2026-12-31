package moe.matsuri.nb4a.proxy.anytls

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.parseCertSha256PinListStrict
import io.nekohasekai.sagernet.fmt.resolveEffectiveTlsInsecure
import io.nekohasekai.sagernet.fmt.toUniversalLink
import io.nekohasekai.sagernet.fmt.v2ray.isCertSha256Fingerprint
import io.nekohasekai.sagernet.fmt.v2ray.normalizeUtlsFingerprint
import io.nekohasekai.sagernet.fmt.v2ray.stripPortFromHostAuthority
import io.nekohasekai.sagernet.ktx.blankAsNull
import io.nekohasekai.sagernet.ktx.linkBuilder
import io.nekohasekai.sagernet.ktx.redactLink
import io.nekohasekai.sagernet.ktx.toLink
import io.nekohasekai.sagernet.ktx.urlSafe
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun buildSingBoxOutboundAnyTLSBean(bean: AnyTLSBean): SingBoxOptions.Outbound_AnyTLSOptions =
    buildSingBoxOutboundAnyTLSBean(bean, DataStore.globalAllowInsecure)

internal fun buildSingBoxOutboundAnyTLSBean(
    bean: AnyTLSBean,
    globalAllowInsecure: Boolean,
): SingBoxOptions.Outbound_AnyTLSOptions {
    return SingBoxOptions.Outbound_AnyTLSOptions().apply {
        type = "anytls"
        server = bean.serverAddress
        server_port = bean.serverPort
        password = bean.password

        tls = SingBoxOptions.OutboundTLSOptions().apply {
            enabled = true
            server_name = stripPortFromHostAuthority(bean.sni).blankAsNull()
            val parsedPins = parseAnyTLSCertificatePins(bean.certificateSha256)
            val customPem = bean.certificates.blankAsNull()
            if (resolveEffectiveTlsInsecure(
                    allowInsecure = bean.allowInsecure,
                    globalAllowInsecure = globalAllowInsecure,
                    hasCertPin = parsedPins.isNotEmpty(),
                    hasCustomCa = customPem != null,
                )
            ) {
                insecure = true
            }
            // Fail fast before core start: sing-box rejects combining PEM CA certs with leaf SHA-256 pins.
            require(parsedPins.isEmpty() || customPem == null) {
                "AnyTLS cannot combine custom PEM certificates with certificate SHA-256 pins"
            }
            certificate_sha256 = parsedPins.takeIf { it.isNotEmpty() }
            alpn = bean.alpn.blankAsNull()?.listByLineOrComma()
            customPem?.let {
                certificate = it
            }
            normalizeUtlsFingerprint(bean.utlsFingerprint).takeIf { it.isNotEmpty() }?.let {
                utls = SingBoxOptions.OutboundUTLSOptions().apply {
                    enabled = true
                    fingerprint = it
                }
            }
            val echPem = bean.echConfig.blankAsNull()
            if (bean.enableECH == true || (bean.enableECH != false && echPem != null)) {
                // In new version, some complex options will be deprecated, so we just do this.
                ech = SingBoxOptions.OutboundECHOptions().apply {
                    enabled = true
                    if (echPem != null) {
                        config = listOf(echPem)
                    }
                }
            }
        }

        // idle session management
        bean.idleSessionCheckInterval.blankAsNull()?.let {
            idle_session_check_interval = it
        }
        bean.idleSessionTimeout.blankAsNull()?.let {
            idle_session_timeout = it
        }
        if (bean.minIdleSession != null && bean.minIdleSession!! > 0) {
            min_idle_session = bean.minIdleSession!!
        }
        bean.clientMetadata.blankAsNull()?.let {
            client_metadata = it
        }
    }
}

fun AnyTLSBean.canExportStandardUri(): Boolean =
    certificateSha256.isNullOrBlank() &&
        certificates.isNullOrBlank() &&
        echConfig.isNullOrBlank() &&
        enableECH != true &&
        clientMetadata.isNullOrBlank()

fun AnyTLSBean.toUri(): String {
    // The standard AnyTLS URI cannot carry certificate pins, custom PEM certs, ECH configs, or custom metadata.
    if (!canExportStandardUri()) return toUniversalLink()
    val hostVal = serverAddress?.trim()?.removeSurrounding("[", "]")?.takeIf { it.isNotEmpty() }
        ?: "127.0.0.1"
    val portVal = serverPort?.takeIf { it in 1..65535 } ?: 443
    val builder = linkBuilder()
        .host(hostVal)
        .port(portVal)
        .username(password.orEmpty())
    val beanName = name
    if (!beanName.isNullOrBlank()) {
        builder.encodedFragment(beanName.urlSafe())
    }
    if (allowInsecure == true) {
        builder.addQueryParameter("insecure", "1")
    }
    val cleanSni = stripPortFromHostAuthority(sni)
    if (cleanSni.isNotBlank()) {
        builder.addQueryParameter("sni", cleanSni)
    }
    val alpnList = alpn.blankAsNull()?.listByLineOrComma().orEmpty()
    if (alpnList.isNotEmpty()) {
        builder.addQueryParameter("alpn", alpnList.joinToString(","))
    }
    normalizeUtlsFingerprint(utlsFingerprint).takeIf { it.isNotEmpty() }?.let {
        builder.addQueryParameter("fp", it)
    }
    idleSessionCheckInterval.blankAsNull()?.let {
        builder.addQueryParameter("idle_session_check_interval", it)
    }
    idleSessionTimeout.blankAsNull()?.let {
        builder.addQueryParameter("idle_session_timeout", it)
    }
    minIdleSession?.takeIf { it > 0 }?.let {
        builder.addQueryParameter("min_idle_session", it.toString())
    }
    return builder.toLink("anytls")
}

private val ANYTLS_SCHEME_REGEX = Regex("^anytls://", RegexOption.IGNORE_CASE)

private fun normalizeAnyTlsDurationParam(raw: String?): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return ""
    return if (trimmed.all { it.isDigit() }) "${trimmed}s" else trimmed
}

fun parseAnytls(url: String): AnyTLSBean {
    // https://github.com/anytls/anytls-go/blob/main/docs/uri_scheme.md
    val trimmed = url.trim()
    val replaced = ANYTLS_SCHEME_REGEX.replaceFirst(trimmed, "https://")
    val link = replaced.toHttpUrlOrNull() ?: error(
        "invalid anytls link ${url.redactLink()}"
    )
    // Preserve passwords containing ':' (OkHttp splits userinfo on the first ':').
    val rawAuthority = replaced.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    val hasUserInfoColon = rawAuthority.contains('@') && rawAuthority.substringBeforeLast('@').contains(':')
    return AnyTLSBean().apply {
        serverAddress = link.host
        serverPort = link.port
        name = link.fragment
        password = if (hasUserInfoColon || link.encodedPassword.isNotEmpty()) {
            "${link.username}:${link.password}"
        } else {
            link.username
        }
        sni = stripPortFromHostAuthority(link.queryParameter("sni") ?: link.queryParameter("peer"))
        alpn = link.queryParameter("alpn") ?: ""
        val rawFp = link.queryParameter("fp")
        val rawPin = link.queryParameter("pinSHA256") ?: link.queryParameter("pcs")
        val hasCertPinParam = isCertSha256Fingerprint(rawFp) || !rawPin.isNullOrBlank()
        val parsedPins = buildList {
            addAll(parseCertSha256PinListStrict(rawPin))
            if (isCertSha256Fingerprint(rawFp)) addAll(parseCertSha256PinListStrict(rawFp))
        }.distinct()
        if (parsedPins.isNotEmpty()) {
            certificateSha256 = parsedPins.joinToString("\n")
        }
        allowInsecure = !hasCertPinParam && (link.queryParameter("insecure")?.let {
            it == "1" || it.equals("true", ignoreCase = true)
        } ?: false)
        rawFp?.let {
            utlsFingerprint = normalizeUtlsFingerprint(it)
        }
        idleSessionCheckInterval = normalizeAnyTlsDurationParam(
            link.queryParameter("idle_session_check_interval")
                ?: link.queryParameter("idle-session-check-interval")
        )
        idleSessionTimeout = normalizeAnyTlsDurationParam(
            link.queryParameter("idle_session_timeout")
                ?: link.queryParameter("idle-session-timeout")
        )
        minIdleSession = (link.queryParameter("min_idle_session")
            ?: link.queryParameter("min-idle-session"))
            ?.trim()?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
    }
}
