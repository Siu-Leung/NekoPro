package io.nekohasekai.sagernet.fmt.http

import io.nekohasekai.sagernet.fmt.parseCertSha256PinList
import io.nekohasekai.sagernet.fmt.parseCertSha256PinListStrict
import io.nekohasekai.sagernet.fmt.v2ray.isTLS
import io.nekohasekai.sagernet.fmt.v2ray.setTLS
import io.nekohasekai.sagernet.fmt.v2ray.stripPortFromHostAuthority
import io.nekohasekai.sagernet.ktx.redactLink
import io.nekohasekai.sagernet.ktx.urlSafe
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun parseHttp(link: String): HttpBean {
    val httpUrl = link.toHttpUrlOrNull() ?: error("Invalid http(s) link: ${link.redactLink()}")

    if (httpUrl.encodedPath != "/") error("Not http proxy")

    return HttpBean().apply {
        serverAddress = httpUrl.host
        serverPort = httpUrl.port
        username = httpUrl.username
        password = httpUrl.password
        name = httpUrl.fragment
        setTLS(httpUrl.scheme == "https")
        if (isTLS()) {
            sni = httpUrl.queryParameter("sni")?.let(::stripPortFromHostAuthority)
            val rawPin = httpUrl.queryParameter("pcs") ?: httpUrl.queryParameter("pinSHA256")
            val hasPinParam = !rawPin.isNullOrBlank()
            val parsedPins = parseCertSha256PinListStrict(rawPin)
            if (parsedPins.isNotEmpty()) {
                pinnedPeerCertificateSha256 = parsedPins.joinToString("\n")
            }
            (httpUrl.queryParameter("allowInsecure")
                ?: httpUrl.queryParameter("allow_insecure")
                ?: httpUrl.queryParameter("insecure"))?.let {
                if (!hasPinParam && (it == "1" || it.equals("true", ignoreCase = true))) {
                    allowInsecure = true
                }
            }
        }
    }
}

fun HttpBean.toUri(): String {
    val builder = HttpUrl.Builder().scheme(if (isTLS()) "https" else "http").host(serverAddress!!)

    if (serverPort!! in 1..65535) {
        builder.port(serverPort!!)
    }

    if (username!!.isNotBlank()) {
        builder.username(username!!)
    }
    if (password!!.isNotBlank()) {
        builder.password(password!!)
    }
    if (isTLS()) {
        val cleanSni = stripPortFromHostAuthority(sni)
        if (cleanSni.isNotBlank()) {
            builder.addQueryParameter("sni", cleanSni)
        }
        val pins = parseCertSha256PinList(pinnedPeerCertificateSha256)
        if (pins.isNotEmpty()) {
            builder.addQueryParameter("pcs", pins.joinToString(";"))
        }
        if (allowInsecure == true && pins.isEmpty() && pinnedPeerCertificateSha256.isNullOrBlank()) {
            builder.addQueryParameter("allowInsecure", "1")
        }
    }
    if (name!!.isNotBlank()) {
        builder.encodedFragment(name!!.urlSafe())
    }

    return builder.toString()
}