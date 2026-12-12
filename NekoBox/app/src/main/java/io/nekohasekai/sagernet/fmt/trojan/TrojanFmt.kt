package io.nekohasekai.sagernet.fmt.trojan

import io.nekohasekai.sagernet.fmt.parseCertSha256PinListStrict
import io.nekohasekai.sagernet.fmt.v2ray.isCertSha256Fingerprint
import io.nekohasekai.sagernet.fmt.v2ray.parseDuckSoft
import io.nekohasekai.sagernet.fmt.v2ray.stripPortFromHostAuthority
import io.nekohasekai.sagernet.ktx.redactLink
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val TROJAN_SCHEME_REGEX = Regex("^trojan://", RegexOption.IGNORE_CASE)

fun parseTrojan(server: String): TrojanBean {
    val replaced = TROJAN_SCHEME_REGEX.replaceFirst(server.trim(), "https://")
    val link = replaced.toHttpUrlOrNull()
        ?: error("invalid trojan link ${server.redactLink()}")
    val rawAuthority = replaced.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    val hasUserInfoColon = rawAuthority.contains('@') && rawAuthority.substringBeforeLast('@').contains(':')

    return TrojanBean().apply {
        parseDuckSoft(link)
        if (hasUserInfoColon && link.encodedPassword.isEmpty()) {
            password = "${link.username}:"
        }
        val rawPin = link.queryParameter("pcs") ?: link.queryParameter("pinSHA256")
        val rawFp = link.queryParameter("fp")
        val hasCertPinParam = !rawPin.isNullOrBlank() || isCertSha256Fingerprint(rawFp)
        val parsedPins = buildList {
            addAll(parseCertSha256PinListStrict(rawPin))
            if (isCertSha256Fingerprint(rawFp)) addAll(parseCertSha256PinListStrict(rawFp))
        }.distinct()
        if (parsedPins.isNotEmpty()) {
            pinnedPeerCertificateSha256 = parsedPins.joinToString("\n")
        }
        link.queryParameter("allowInsecure")?.apply {
            if (!hasCertPinParam && (this == "1" || this.equals("true", ignoreCase = true))) {
                allowInsecure = true
            }
        }
        if (sni.isNullOrBlank()) {
            link.queryParameter("peer")?.apply {
                val cleaned = stripPortFromHostAuthority(this)
                if (cleaned.isNotEmpty()) sni = cleaned
            }
        }
    }

}
