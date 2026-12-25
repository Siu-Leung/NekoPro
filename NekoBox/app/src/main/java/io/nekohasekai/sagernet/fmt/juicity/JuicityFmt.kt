package io.nekohasekai.sagernet.fmt.juicity

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.resolveEffectiveTlsInsecure
import io.nekohasekai.sagernet.fmt.v2ray.stripPortFromHostAuthority
import io.nekohasekai.sagernet.ktx.linkBuilder
import io.nekohasekai.sagernet.ktx.redactLink
import io.nekohasekai.sagernet.ktx.toLink
import io.nekohasekai.sagernet.ktx.urlSafe
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.SingBoxOptions.Outbound_JuicityOptions
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.toByteString

private val JUICITY_SCHEME_REGEX = Regex("^juicity://", RegexOption.IGNORE_CASE)

fun parseJuicity(url: String): JuicityBean {
    val link = JUICITY_SCHEME_REGEX.replaceFirst(url.trim(), "https://").toHttpUrlOrNull() ?: error(
        "invalid juicity link ${url.redactLink()}"
    )
    return JuicityBean().apply {
        name = link.fragment
        uuid = link.username
        password = link.password
        serverAddress = link.host
        serverPort = link.port

        link.queryParameter("sni")?.let {
            sni = stripPortFromHostAuthority(it)
        }
        link.queryParameter("pinned_certchain_sha256")?.takeIf { it.isNotBlank() }?.let { rawPin ->
            pinnedCertchainSha256 = normalizePinnedCertChainHash(rawPin.replace(' ', '+'))
                ?: throw IllegalArgumentException("Invalid Juicity pinned_certchain_sha256")
        }
        if (pinnedCertchainSha256.isNullOrBlank()) {
            (link.queryParameter("allow_insecure") ?: link.queryParameter("insecure"))?.let {
                if (it == "1" || it.equals("true", ignoreCase = true)) allowInsecure = true
            }
        }
        link.queryParameter("congestion_control")?.takeIf { it.isNotBlank() }?.let {
            congestionControl = it
        }
    }
}

fun JuicityBean.toUri(): String {
    val builder = linkBuilder()
        .username(uuid ?: "")
        .password(password ?: "")
        .host(serverAddress ?: "")
        .port(serverPort ?: 443)

    if (!congestionControl.isNullOrBlank()) {
        builder.addQueryParameter("congestion_control", congestionControl)
    }
    val cleanSni = stripPortFromHostAuthority(sni)
    if (cleanSni.isNotBlank()) {
        builder.addQueryParameter("sni", cleanSni)
    }
    val hash = pinnedCertchainSha56OrNull()
    if (!hash.isNullOrBlank()) {
        builder.addQueryParameter("pinned_certchain_sha256", hash)
    } else if (java.lang.Boolean.TRUE == allowInsecure) {
        builder.addQueryParameter("allow_insecure", "1")
    }
    if (!name.isNullOrBlank()) {
        builder.encodedFragment(name!!.urlSafe())
    }

    return builder.toLink("juicity")
}

private fun JuicityBean.pinnedCertchainSha56OrNull(): String? {
    val hash = pinnedCertchainSha256
    if (hash.isNullOrBlank()) return null
    return normalizePinnedCertChainHash(hash.listByLineOrComma().firstOrNull())
}

fun buildSingBoxOutboundJuicityBean(
    bean: JuicityBean,
    globalAllowInsecure: Boolean = DataStore.globalAllowInsecure,
): Outbound_JuicityOptions {
    return Outbound_JuicityOptions().apply {
        type = "juicity"
        server = bean.serverAddress
        server_port = bean.serverPort
        uuid = bean.uuid
        password = bean.password
        bean.congestionControl?.trim()?.takeIf { it.isNotEmpty() }?.let {
            congestion_control = it
        }

        val rawPin = bean.pinnedCertchainSha256?.takeIf { it.isNotBlank() }?.listByLineOrComma()?.firstOrNull()
        val normalizedPin = rawPin?.let {
            normalizePinnedCertChainHash(it)
                ?: throw IllegalArgumentException("Invalid Juicity pinned_certchain_sha256")
        }

        tls = SingBoxOptions.OutboundTLSOptions().apply {
            enabled = true
            val effectiveSni = stripPortFromHostAuthority(bean.sni)
            if (effectiveSni.isNotBlank()) {
                server_name = effectiveSni
            }
            val hasHash = !normalizedPin.isNullOrBlank()
            insecure = resolveEffectiveTlsInsecure(
                allowInsecure = bean.allowInsecure,
                globalAllowInsecure = globalAllowInsecure,
                hasCertPin = hasHash,
                hasCustomCa = false,
            )
        }

        if (!normalizedPin.isNullOrBlank()) {
            pin_cert_sha256 = normalizedPin
        }
    }
}

private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")

internal fun normalizePinnedCertChainHash(rawHash: String?): String? {
    val certChainHash = rawHash?.trim()?.replace(":", "")?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        certChainHash.length == 64 && HEX_64_REGEX.matches(certChainHash) -> runCatching {
            // java.util.Base64 is unavailable on API < 26; okio is portable.
            certChainHash.chunked(2).map { chunk -> chunk.toInt(16).toByte() }.toByteArray()
                .toByteString().base64Url()
        }.getOrNull()
        certChainHash.length == 64 -> null
        else -> {
            // Validate standard Base64 or Base64URL decodes to an exact 32-byte SHA-256 digest.
            val stdB64 = certChainHash.replace('-', '+').replace('_', '/').let { s ->
                when (s.length % 4) {
                    0 -> s
                    2 -> "$s=="
                    3 -> "$s="
                    else -> return null
                }
            }
            val decoded = okio.ByteString.Companion.run { stdB64.decodeBase64() } ?: return null
            if (decoded.size != 32) return null
            decoded.base64Url()
        }
    }
}
