package io.nekohasekai.sagernet.fmt.naive

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.LOCALHOST
import io.nekohasekai.sagernet.ktx.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.net.URLDecoder

private fun HttpUrl.rawQueryParameterPreservingPlus(name: String): String? {
    val rawQuery = encodedQuery ?: return null
    for (part in rawQuery.split('&')) {
        if (part.isEmpty()) continue
        val eq = part.indexOf('=')
        val rawKey = if (eq >= 0) part.substring(0, eq) else part
        if (URLDecoder.decode(rawKey.replace("+", "%2B"), "UTF-8") == name) {
            if (eq < 0) return ""
            val rawValue = part.substring(eq + 1)
            return URLDecoder.decode(rawValue.replace("+", "%2B"), "UTF-8")
        }
    }
    return null
}

private val VALID_NAIVE_PROTOS = setOf("https", "quic")

private fun validateNaiveResolverHost(host: String): String {
    val trimmed = host.trim()
    require(trimmed.isNotEmpty() && trimmed.none { it.isWhitespace() || it == ',' || it.code < 0x20 || it.code == 0x7f }) {
        "Invalid NaiveProxy host for host-resolver-rules"
    }
    return trimmed
}

fun parseNaive(link: String): NaiveBean {
    val trimmed = link.trim()
    val proto = trimmed.substringAfter("+").substringBefore("://").lowercase()
    require(proto in VALID_NAIVE_PROTOS) {
        "Unsupported NaiveProxy protocol: $proto (expected https or quic)"
    }
    val url = ("https://" + trimmed.substringAfter("://")).toHttpUrlOrNull()
        ?: error("Invalid naive link: ${link.redactLink()}")
    return NaiveBean().also {
        it.proto = proto
    }.apply {
        serverAddress = url.host
        serverPort = url.port
        username = url.username
        password = url.password
        sni = url.queryParameter("sni")
        certificates = url.queryParameter("cert")
        extraHeaders = url.rawQueryParameterPreservingPlus("extra-headers")?.replace("\r\n", "\n")
        insecureConcurrency = url.queryParameter("insecure-concurrency")?.toIntOrNull()
        name = url.fragment
        initializeDefaultValues()
    }
}

fun NaiveBean.toUri(proxyOnly: Boolean = false, hostOverride: String? = null): String {
    val host = hostOverride ?: if (proxyOnly) (finalAddress ?: serverAddress!!) else (serverAddress ?: finalAddress!!)
    val port = if (proxyOnly) finalPort else (serverPort ?: finalPort)
    val builder = linkBuilder().host(host).port(port)
    if (username!!.isNotBlank()) {
        builder.username(username!!)
        if (password!!.isNotBlank()) {
            builder.password(password!!)
        }
    }
    if (!proxyOnly) {
        if (sni!!.isNotBlank()) {
            builder.addQueryParameter("sni", sni)
        }
        if (certificates!!.isNotBlank()) {
            builder.addQueryParameter("cert", certificates)
        }
        if (extraHeaders!!.isNotBlank()) {
            builder.addQueryParameter("extra-headers", extraHeaders)
        }
        if (name!!.isNotBlank()) {
            builder.encodedFragment(name!!.urlSafe())
        }
        if (insecureConcurrency!! > 0) {
            builder.addQueryParameter("insecure-concurrency", "$insecureConcurrency")
        }
    }
    val safeProto = proto?.lowercase()?.takeIf { it in VALID_NAIVE_PROTOS } ?: "https"
    return builder.toLink(if (proxyOnly) safeProto else "naive+$safeProto", false)
}

fun NaiveBean.buildNaiveConfig(port: Int): String {
    return JSONObject().apply {
        // process ipv6 using local variables without mutating the bean
        val resolvedFinalAddress = validateNaiveResolverHost(finalAddress!!.wrapIPV6Host())
        val rawServerAddress = serverAddress!!
        var proxyHost = resolvedFinalAddress

        // process sni
        if (sni!!.isNotBlank()) {
            val safeSni = validateNaiveResolverHost(sni!!)
            put("host-resolver-rules", "MAP $safeSni $resolvedFinalAddress")
            proxyHost = safeSni
        } else {
            if (rawServerAddress.isIpAddress()) {
                // for naive, using IP as SNI name hardly happens
                // and host-resolver-rules cannot resolve the SNI problem
                // so do nothing
            } else {
                val safeServer = validateNaiveResolverHost(rawServerAddress)
                put("host-resolver-rules", "MAP $safeServer $resolvedFinalAddress")
                proxyHost = safeServer
            }
        }

        put("listen", "socks://$LOCALHOST:$port")
        put("proxy", toUri(proxyOnly = true, hostOverride = proxyHost))
        if (extraHeaders!!.isNotBlank()) {
            put("extra-headers", extraHeaders!!.split("\n").joinToString("\r\n"))
        }
        if (DataStore.logLevel > 0) {
            put("log", "")
        }
        if (insecureConcurrency!! > 0) {
            put("insecure-concurrency", insecureConcurrency)
        }
    }.toStringPretty()
}