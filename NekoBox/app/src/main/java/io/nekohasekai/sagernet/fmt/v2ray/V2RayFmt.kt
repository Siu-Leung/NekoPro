package io.nekohasekai.sagernet.fmt.v2ray

import com.google.gson.Gson
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.toUniversalLink
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.ktx.*
import moe.matsuri.nb4a.SingBoxOptions.*
import moe.matsuri.nb4a.utils.NGUtil
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

data class VmessQRCode(
    var v: String = "",
    var ps: String = "",
    var add: String = "",
    var port: String = "",
    var id: String = "",
    var aid: String = "0",
    var scy: String = "",
    var net: String = "",
    var type: String = "",
    var host: String = "",
    var path: String = "",
    var tls: String = "",
    var sni: String = "",
    var alpn: String = "",
    var fp: String = "",
)

fun StandardV2RayBean.isTLS(): Boolean {
    return security?.trim().equals("tls", ignoreCase = true)
}

fun StandardV2RayBean.setTLS(boolean: Boolean) {
    security = if (boolean) "tls" else ""
}

/** Returns the VLESS Encryption client string, or "" when the link/YAML says none. */
internal fun normalizeVlessEncryption(value: String?): String {
    val trimmed = value?.trim().orEmpty()
    return if (trimmed.equals("none", ignoreCase = true)) "" else trimmed
}

/** Transports the Mihomo bridge can run VLESS Encryption over. */
internal fun StandardV2RayBean.vlessEncryptionTransportSupported(): Boolean =
    type == "tcp" || type == "xhttp" || type == "splithttp"

/**
 * Vision (`xtls-rprx-vision`) over XHTTP is rejected by Mihomo unless VLESS Encryption wraps the
 * underlying `*xhttp.Conn` in `*encryption.CommonConn`.
 */
internal fun isVlessVisionFlowCompatible(
    transport: String?,
    vlessEncryption: String?,
): Boolean {
    val normalized = transport?.trim()?.lowercase().orEmpty()
    if (normalized == "xhttp" || normalized == "splithttp") {
        return normalizeVlessEncryption(vlessEncryption).isNotEmpty()
    }
    return true
}

private val SING_BOX_UTLS_FINGERPRINTS = setOf(
    "chrome",
    "chrome_psk",
    "chrome_psk_shuffle",
    "chrome_padding_psk_shuffle",
    "chrome_pq",
    "chrome_pq_psk",
    "firefox",
    "edge",
    "safari",
    "360",
    "qq",
    "ios",
    "android",
    "random",
    "randomized",
)

internal fun isCertSha256Fingerprint(value: String?): Boolean {
    val clean = value?.trim()?.replace(":", "").orEmpty()
    return clean.length == 64 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}

/**
 * Maps mihomo/share-link uTLS fingerprints to values accepted by sing-box's `uTLSClientHelloID`.
 * Returns `""` for `"none"`, cert SHA-256 hashes, or unknown names so sing-box falls back to
 * standard TLS instead of rejecting the whole outbound.
 */
internal fun normalizeUtlsFingerprint(value: String?): String {
    val trimmed = value?.trim().orEmpty()
    if (trimmed.isEmpty() || isCertSha256Fingerprint(trimmed)) return ""
    val lower = trimmed.lowercase()
    if (lower == "none") return ""
    if (lower in SING_BOX_UTLS_FINGERPRINTS) return lower
    return when {
        lower.startsWith("chrome") -> "chrome"
        lower.startsWith("firefox") -> "firefox"
        lower.startsWith("safari") -> "safari"
        lower.startsWith("edge") -> "edge"
        lower.startsWith("ios") -> "ios"
        lower.startsWith("android") -> "android"
        else -> ""
    }
}

private val V2RAY_SCHEME_REGEX = Regex("^(?:vmess|vless)://", RegexOption.IGNORE_CASE)

fun parseV2Ray(link: String): StandardV2RayBean {
    val trimmed = link.trim()
    // Legacy v2rayN and Kitsunebi formats encode VMess. VLESS uses the standard URI.
    if (trimmed.startsWith("vmess://", ignoreCase = true)) {
        if (!trimmed.contains("?")) {
            try {
                return parseV2RayN(trimmed)
            } catch (e: Exception) {
                Logs.i("try v2rayN: " + e.readableMessage)
            }
        }

        try {
            return tryResolveVmess4Kitsunebi(trimmed)
        } catch (e: Exception) {
            Logs.i("try Kitsunebi: " + e.readableMessage)
        }
    }

    // "std" format

    val bean = VMessBean().apply { if (trimmed.startsWith("vless://", ignoreCase = true)) alterId = -1 }
    val url = V2RAY_SCHEME_REGEX.replaceFirst(trimmed, "https://").toHttpUrl()

    if (url.password.isNotBlank()) {
        // https://github.com/v2fly/v2fly-github-io/issues/26 (rarely use)
        bean.serverAddress = url.host
        bean.serverPort = url.port
        bean.name = url.fragment

        var protocol = url.username
        bean.alterId = url.password.substringAfterLast('-').toInt()
        bean.uuid = url.password.substringBeforeLast('-')

        if (protocol.endsWith("+tls")) {
            bean.security = "tls"
            protocol = protocol.substring(0, protocol.length - 4)

            url.queryParameter("tlsServerName")?.let {
                if (it.isNotBlank()) {
                    bean.sni = it
                }
            }
        }
        bean.type = protocol

        when (protocol) {
//            "tcp" -> {
//                url.queryParameter("type")?.let { type ->
//                    if (type == "http") {
//                        bean.headerType = "http"
//                        url.queryParameter("host")?.let {
//                            bean.host = it
//                        }
//                    }
//                }
//            }
            "http" -> {
                bean.httpMethod = url.queryParameter("method")
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("host")?.let {
                    bean.host = it.split("|").joinToString(",")
                }
            }

            "ws" -> {
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("host")?.let {
                    bean.host = it
                }
            }

            "grpc" -> {
                url.queryParameter("serviceName")?.let {
                    bean.path = it
                }
            }

            "httpupgrade" -> {
                url.queryParameter("path")?.let {
                    bean.path = it
                }
                url.queryParameter("host")?.let {
                    bean.host = it
                }
            }
        }
    } else {
        // also vless format
        bean.parseDuckSoft(url)
    }

    return bean
}

// https://github.com/XTLS/Xray-core/issues/91
fun StandardV2RayBean.parseDuckSoft(url: HttpUrl) {
    serverAddress = url.host
    serverPort = url.port
    name = url.fragment

    if (this is TrojanBean) {
        password = if (url.encodedPassword.isNotEmpty()) {
            "${url.username}:${url.password}"
        } else {
            url.username
        }
    } else {
        uuid = url.username
        require(!uuid.isNullOrBlank()) {
            "Missing user ID in V2Ray/VLESS link"
        }
    }

    // not ducksoft fmt path
    if (url.pathSegments.size > 1 || url.pathSegments[0].isNotBlank()) {
        path = url.pathSegments.joinToString("/")
    }

    type = url.queryParameter("type")?.lowercase() ?: "tcp"
    if (type == "h2" || url.queryParameter("headerType") == "http") type = "http"
    if (type == "splithttp") type = "xhttp"

    val rawSecurity = url.queryParameter("security")?.trim()?.lowercase()
    security = when {
        this is TrojanBean -> "tls"
        rawSecurity.isNullOrBlank() -> "none"
        rawSecurity == "reality" -> "tls"
        else -> rawSecurity
    }

    when (security) {
        "tls" -> {
            val hasUnsupportedCertPin = !url.queryParameter("pcs").isNullOrBlank() ||
                !url.queryParameter("pinSHA256").isNullOrBlank()
            (url.queryParameter("allowInsecure") ?: url.queryParameter("insecure"))?.let {
                allowInsecure = !hasUnsupportedCertPin && (it == "1" || it.equals("true", ignoreCase = true))
            }
            (url.queryParameter("sni") ?: url.queryParameter("peer") ?: url.queryParameter("servername"))?.let {
                sni = it
            }
            url.queryParameter("host")?.let {
                if (sni.isNullOrBlank()) {
                    sni = it.listByLineOrComma().firstOrNull().orEmpty()
                }
            }
            url.queryParameter("alpn")?.let {
                alpn = it
            }
            url.queryParameter("cert")?.let {
                certificates = it
            }
            url.queryParameter("pbk")?.let {
                realityPubKey = it
            }
            url.queryParameter("sid")?.let {
                realityShortId = it
            }
            url.queryParameter("ech")?.trim()?.takeIf { it.isNotEmpty() }?.let { rawEch ->
                if (rawEch == "0" || rawEch.equals("false", ignoreCase = true)) {
                    enableECH = false
                    echConfig = ""
                } else {
                    enableECH = true
                    echConfig = if (rawEch == "1" || rawEch.equals("true", ignoreCase = true)) "" else rawEch
                }
            }
        }
    }

    when (type) {
        "http" -> {
            httpMethod = url.queryParameter("method")
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
        }

        "ws" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
            url.queryParameter("ed")?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.let { ed ->
                wsMaxEarlyData = ed
                earlyDataHeaderName = url.queryParameter("eh")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "Sec-WebSocket-Protocol"
            }
        }

        "grpc" -> {
            url.queryParameter("serviceName")?.let {
                path = it
            }
        }

        "httpupgrade" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
        }

        "xhttp" -> {
            url.queryParameter("host")?.let {
                host = it
            }
            url.queryParameter("path")?.let {
                path = it
            }
            url.queryParameter("mode")?.let {
                xhttpMode = it
            }
            url.queryParameter("extra")?.let {
                xhttpExtra = it
            }
        }
    }

    // maybe from matsuri vmess exoprt
    if (this is VMessBean && !isVLESS) {
        url.queryParameter("encryption")?.let {
            encryption = it
        }
    }

    if (isVLESS) {
        vlessEncryption = normalizeVlessEncryption(url.queryParameter("encryption"))
        packetEncoding = 2 // match Clash YAML & mihomo default XUDP
    }

    url.queryParameter("packetEncoding")?.let {
        when (it.trim().lowercase()) {
            "none" -> packetEncoding = 0
            "packet", "packetaddr" -> packetEncoding = 1
            "xudp" -> packetEncoding = 2
        }
    }

    url.queryParameter("flow")?.let {
        if (isVLESS) {
            encryption = it.removeSuffix("-udp443")
        }
    }

    url.queryParameter("fp")?.trim()?.let { fp ->
        utlsFingerprint = if (fp.equals("none", ignoreCase = true)) "" else fp
    }
}

// 不确定是谁的格式
private fun tryResolveVmess4Kitsunebi(server: String): VMessBean {
    // vmess://YXV0bzo1YWY1ZDBlYy02ZWEwLTNjNDMtOTNkYi1jYTMwMDg1MDNiZGJAMTgzLjIzMi41Ni4xNjE6MTIwMg
    // ?remarks=*%F0%9F%87%AF%F0%9F%87%B5JP%20-355%20TG@moon365free&obfsParam=%7B%22Host%22:%22183.232.56.161%22%7D&path=/v2ray&obfs=websocket&alterId=0

    var result = server.trim().substringAfter("://")
    val indexSplit = result.indexOf("?")
    if (indexSplit > 0) {
        result = result.substring(0, indexSplit)
    }
    result = NGUtil.decode(result)

    val arr1 = result.split('@')
    if (arr1.count() != 2) {
        throw IllegalStateException("invalid kitsunebi format")
    }
    val arr21 = arr1[0].split(':')
    if (arr21.count() != 2) {
        throw IllegalStateException("invalid kitsunebi format")
    }
    val hostPort = arr1[1]
    val lastColon = hostPort.lastIndexOf(':')
    if (lastColon <= 0 || lastColon == hostPort.lastIndex) {
        throw IllegalStateException("invalid kitsunebi format")
    }
    val parsedHost = hostPort.substring(0, lastColon).removeSurrounding("[", "]")
    val parsedPort = hostPort.substring(lastColon + 1).toIntOrNull()?.takeIf { it in 1..65535 }
        ?: throw IllegalStateException("invalid kitsunebi format")

    return VMessBean().apply {
        serverAddress = parsedHost
        serverPort = parsedPort
        uuid = arr21[1]
        encryption = arr21[0]
        if (indexSplit < 0) return@apply

        val url = ("https://localhost/path?" + server.substringAfter("?")).toHttpUrl()
        url.queryParameter("remarks")?.apply { name = this }
        url.queryParameter("alterId")?.apply { alterId = this.toInt() }
        url.queryParameter("path")?.apply { path = this }
        url.queryParameter("tls")?.apply {
            if (this == "1" || this.equals("true", ignoreCase = true) || this.equals("tls", ignoreCase = true)) {
                security = "tls"
            }
        }
        url.queryParameter("allowInsecure")
            ?.apply { if (this == "1" || this == "true") allowInsecure = true }
        url.queryParameter("obfs")?.apply {
            type = this.replace("websocket", "ws").replace("none", "tcp")
            if (type == "ws") {
                url.queryParameter("obfsParam")?.apply {
                    if (this.startsWith("{")) {
                        host = JSONObject(this).getStr("Host")
                    } else if (security == "tls") {
                        sni = this
                    }
                }
            }
        }
    }
}

// SagerNet's
// Do not support some format and then throw exception
fun parseV2RayN(link: String): VMessBean {
    val result = link.trim().substringAfter("://").decodeBase64UrlSafe()
    if (result.contains("= vmess")) {
        return parseCsvVMess(result)
    }
    val bean = VMessBean()
    val vmessQRCode = Gson().fromJson(result, VmessQRCode::class.java)

    val parsedPort = vmessQRCode.port?.trim()?.toIntOrNull()
    if (vmessQRCode.add.isNullOrEmpty()
        || parsedPort == null
        || parsedPort !in 1..65535
        || vmessQRCode.id.isNullOrEmpty()
        || vmessQRCode.net.isNullOrEmpty()
    ) {
        throw Exception("invalid VmessQRCode")
    }

    bean.name = vmessQRCode.ps
    bean.serverAddress = vmessQRCode.add
    bean.serverPort = parsedPort
    bean.encryption = vmessQRCode.scy
    bean.uuid = vmessQRCode.id
    bean.alterId = vmessQRCode.aid.toIntOrNull()
    bean.type = vmessQRCode.net
    bean.host = vmessQRCode.host
    bean.path = vmessQRCode.path
    val headerType = vmessQRCode.type

    when (bean.type) {
        "tcp" -> {
            if (headerType == "http") {
                bean.type = "http"
            }
        }
    }
    when (vmessQRCode.tls?.trim()?.lowercase()) {
        "tls", "reality" -> {
            bean.security = "tls"
            bean.sni = vmessQRCode.sni
            if (bean.sni.isNullOrBlank()) {
                bean.sni = bean.host?.listByLineOrComma()?.firstOrNull().orEmpty()
            }
            bean.alpn = vmessQRCode.alpn
            bean.utlsFingerprint = vmessQRCode.fp
        }
    }

    return bean
}

private fun parseCsvVMess(csv: String): VMessBean {

    val args = csv.split(",")

    val bean = VMessBean()

    bean.serverAddress = args[1]
    bean.serverPort = args[2].toInt()
    bean.encryption = args[3]
    bean.uuid = args[4].replace("\"", "")

    args.subList(5, args.size).forEach {

        when {
            it == "over-tls=true" -> bean.security = "tls"
            it.startsWith("tls-host=") -> bean.host = it.substringAfter("=")
            it.startsWith("obfs=") -> bean.type = it.substringAfter("=")
            it.startsWith("obfs-path=") || it.contains("Host:") -> {
                runCatching {
                    bean.path = it.substringAfter("obfs-path=\"").substringBefore("\"obfs")
                }
                runCatching {
                    bean.host = it.substringAfter("Host:").substringBefore("[")
                }

            }

        }

    }

    return bean

}

fun VMessBean.toV2rayN(): String {
    val bean = this
    return "vmess://" + VmessQRCode().apply {
        v = "2"
        ps = bean.name!!
        add = bean.serverAddress!!
        port = bean.serverPort.toString()
        id = bean.uuid!!
        aid = bean.alterId.toString()
        net = bean.type!!
        host = bean.host!!
        path = bean.path!!

        when (net) {
            "http" -> {
                if (!isTLS()) {
                    type = "http"
                    net = "tcp"
                }
            }
        }

        scy = bean.encryption!!
        if (isTLS()) {
            tls = "tls"
            if (bean.realityPubKey!!.isNotBlank()) {
                tls = "reality"
            }
            sni = bean.sni!!
            alpn = bean.alpn!!.replace("\n", ",")
            fp = bean.utlsFingerprint!!
        }
    }.let {
        Util.b64EncodeOneLine(Gson().toJson(it).toByteArray(Charsets.UTF_8))
    }
}

fun StandardV2RayBean.toUriVMessVLESSTrojan(isTrojan: Boolean): String {
    // VMess
    if (this is VMessBean && !isVLESS) {
        // v2rayN JSON cannot represent Reality keys or ECH; fall back to universal link to avoid silent downgrade/corruption.
        if (isTLS() && (!realityPubKey.isNullOrBlank() || enableECH == true)) {
            return toUniversalLink()
        }
        return toV2rayN()
    }

    // VLESS & Trojan (ducksoft fmt)
    val normalizedType = if (type == "splithttp") "xhttp" else type
    val builder = linkBuilder()
        .username(if (this is TrojanBean) password!! else uuid!!)
        .host(serverAddress!!)
        .port(serverPort!!)
        .addQueryParameter("type", normalizedType)

    if (isVLESS) {
        builder.addQueryParameter("encryption", vlessEncryption?.trim()?.takeIf { it.isNotEmpty() } ?: "none")
        if (!encryption.isNullOrBlank() && encryption != "auto") builder.addQueryParameter("flow", encryption)
    }

    when (normalizedType) {
        "tcp" -> {}
        "ws", "http", "httpupgrade" -> {
            if (host!!.isNotBlank()) {
                builder.addQueryParameter("host", host!!)
            }
            if (path!!.isNotBlank()) {
                builder.addQueryParameter("path", path!!)
            }
            if (normalizedType == "ws") {
                if (wsMaxEarlyData!! > 0) {
                    builder.addQueryParameter("ed", "$wsMaxEarlyData")
                    if (earlyDataHeaderName!!.isNotBlank()) {
                        builder.addQueryParameter("eh", earlyDataHeaderName!!)
                    }
                }
            } else if (normalizedType == "http") {
                httpMethod?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    builder.addQueryParameter("method", it)
                }
                if (!isTLS()) {
                    builder.setQueryParameter("type", "tcp")
                    builder.addQueryParameter("headerType", "http")
                }
            }
        }

        "grpc" -> {
            if (path!!.isNotBlank()) {
                builder.setQueryParameter("serviceName", path!!)
            }
        }

        "xhttp" -> {
            if (host!!.isNotBlank()) {
                builder.addQueryParameter("host", host!!)
            }
            if (path!!.isNotBlank()) {
                builder.addQueryParameter("path", path!!)
            }
            if (!xhttpMode.isNullOrBlank()) {
                builder.addQueryParameter("mode", xhttpMode!!)
            }
            if (!xhttpExtra.isNullOrBlank()) {
                builder.addQueryParameter("extra", xhttpExtra!!)
            }
        }
    }

    if (security!!.isNotBlank() && security != "none") {
        builder.addQueryParameter("security", security!!)
        when (security) {
            "tls" -> {
                if (sni!!.isNotBlank()) {
                    builder.addQueryParameter("sni", sni!!)
                }
                if (alpn!!.isNotBlank()) {
                    builder.addQueryParameter("alpn", alpn!!.replace("\n", ","))
                }
                if (certificates!!.isNotBlank()) {
                    builder.addQueryParameter("cert", certificates!!)
                }
                if (allowInsecure!!) {
                    builder.addQueryParameter("allowInsecure", "1")
                }
                if (utlsFingerprint!!.isNotBlank()) {
                    builder.addQueryParameter("fp", utlsFingerprint!!)
                }
                if (enableECH == true) {
                    val rawEch = echConfig?.trim().orEmpty()
                    builder.addQueryParameter("ech", if (rawEch.isNotEmpty()) rawEch else "1")
                }
                if (realityPubKey!!.isNotBlank()) {
                    builder.setQueryParameter("security", "reality")
                    builder.addQueryParameter("pbk", realityPubKey!!)
                    if (!realityShortId.isNullOrBlank()) {
                        builder.addQueryParameter("sid", realityShortId)
                    }
                }
            }
        }
    }

    when (packetEncoding) {
        0 -> {
            if (isVLESS) {
                builder.addQueryParameter("packetEncoding", "none")
            }
        }

        1 -> {
            builder.addQueryParameter("packetEncoding", "packetaddr")
        }

        2 -> {
            builder.addQueryParameter("packetEncoding", "xudp")
        }
    }

    if (name!!.isNotBlank()) {
        builder.encodedFragment(name!!.urlSafe())
    }

    return builder.toLink(if (isTrojan) "trojan" else "vless")
}

private val HTTP_HEADER_NAME_REGEX = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")
private val RESERVED_V2RAY_TRANSPORT_HEADERS = setOf(
    "host",
    "connection",
    "upgrade",
    "sec-websocket-key",
    "sec-websocket-version",
    "content-length",
    "transfer-encoding",
)

private fun sanitizeHttpHeaderValue(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    for (ch in trimmed) {
        if ((ch.code < 0x20 && ch != '\t') || ch.code == 0x7F) return null
    }
    return trimmed
}

internal fun parseV2RayCustomHeaders(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    val canonicalKeyByLower = HashMap<String, String>()
    for (line in raw.lineSequence()) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) continue
        val sep = trimmed.indexOf(':')
        if (sep <= 0) continue
        val key = trimmed.substring(0, sep).trim()
        if (!HTTP_HEADER_NAME_REGEX.matches(key)) continue
        val lower = key.lowercase()
        if (lower in RESERVED_V2RAY_TRANSPORT_HEADERS) continue
        val value = sanitizeHttpHeaderValue(trimmed.substring(sep + 1)) ?: continue
        canonicalKeyByLower.remove(lower)?.let { prevKey -> result.remove(prevKey) }
        canonicalKeyByLower[lower] = key
        result[key] = value
    }
    return result
}

fun buildSingBoxOutboundStreamSettings(bean: StandardV2RayBean): V2RayTransportOptions? {
    val customHeaders = parseV2RayCustomHeaders(bean.headers)
    val sniHostFallback = if (bean.isTLS()) sanitizeHttpHeaderValue(bean.sni) else null
    when (bean.type) {
        "tcp" -> {
            return null
        }

        "ws" -> {
            return V2RayTransportOptions_WebsocketOptions().apply {
                type = "ws"
                headers = linkedMapOf()
                for ((k, v) in customHeaders) {
                    headers[k] = v
                }

                val effectiveHost = sanitizeHttpHeaderValue(bean.host) ?: sniHostFallback
                if (!effectiveHost.isNullOrBlank()) {
                    headers["Host"] = effectiveHost
                }

                val rawPath = bean.path.orEmpty()
                val qIdx = rawPath.indexOf('?')
                if (qIdx >= 0) {
                    val basePath = rawPath.substring(0, qIdx).ifBlank { "/" }
                    val queryParts = rawPath.substring(qIdx + 1).split('&').filter { it.isNotEmpty() }
                    val remainingParams = ArrayList<String>(queryParts.size)
                    var parsedEd: Int? = null
                    for (part in queryParts) {
                        val eq = part.indexOf('=')
                        val key = if (eq >= 0) part.substring(0, eq) else part
                        val value = if (eq >= 0) part.substring(eq + 1) else ""
                        val candidateEd = if (key == "ed" && parsedEd == null) {
                            value.toIntOrNull()?.takeIf { it > 0 }
                        } else {
                            null
                        }
                        if (candidateEd != null) {
                            parsedEd = candidateEd
                        } else {
                            remainingParams.add(part)
                        }
                    }
                    path = if (remainingParams.isEmpty()) basePath else "$basePath?${remainingParams.joinToString("&")}"
                    if (parsedEd != null) {
                        max_early_data = parsedEd
                        early_data_header_name = "Sec-WebSocket-Protocol"
                    }
                } else {
                    path = rawPath.takeIf { it.isNotBlank() } ?: "/"
                }

                if (bean.wsMaxEarlyData!! > 0) {
                    max_early_data = bean.wsMaxEarlyData
                    if (early_data_header_name.isNullOrBlank() && bean.earlyDataHeaderName.isNullOrBlank()) {
                        early_data_header_name = "Sec-WebSocket-Protocol"
                    }
                }

                if (bean.earlyDataHeaderName!!.isNotBlank()) {
                    early_data_header_name = bean.earlyDataHeaderName!!
                }
            }
        }

        "http" -> {
            return V2RayTransportOptions_HTTPOptions().apply {
                type = "http"
                method = bean.httpMethod?.trim()?.takeIf { it.isNotEmpty() }
                    ?: if (!bean.isTLS()) "GET" else null // v2ray tcp header
                if (bean.host!!.isNotBlank()) {
                    host = bean.host!!.listByLineOrComma()
                }
                path = bean.path!!.takeIf { it.isNotBlank() } ?: "/"
                if (customHeaders.isNotEmpty()) {
                    headers = linkedMapOf()
                    for ((k, v) in customHeaders) {
                        headers[k] = v
                    }
                }
            }
        }

        "quic" -> {
            return V2RayTransportOptions().apply {
                type = "quic"
            }
        }

        "grpc" -> {
            return V2RayTransportOptions_GRPCOptions().apply {
                type = "grpc"
                service_name = bean.path
            }
        }

        "httpupgrade" -> {
            return V2RayTransportOptions_HTTPUpgradeOptions().apply {
                type = "httpupgrade"
                host = sanitizeHttpHeaderValue(bean.host) ?: sniHostFallback
                path = bean.path
                if (customHeaders.isNotEmpty()) {
                    headers = linkedMapOf()
                    for ((k, v) in customHeaders) {
                        headers[k] = v
                    }
                }
            }
        }
    }

    return null
}

/**
 * Computes the ALPN list for sing-box TLS, matching mihomo by forcing HTTP/1.1 for
 * WebSocket/HTTPUpgrade and H2 for gRPC/HTTP(H2) instead of passing subscription ALPN lists
 * like `[h2, http/1.1]` that break WebSocket upgrade on CDNs.
 */
internal fun resolveSingBoxAlpn(bean: StandardV2RayBean): List<String>? =
    when (bean.type?.lowercase()) {
        "ws", "httpupgrade" -> listOf("http/1.1")
        "grpc", "http", "h2" -> listOf("h2")
        else -> bean.alpn?.takeIf { it.isNotBlank() }?.listByLineOrComma()
    }

fun buildSingBoxOutboundTLS(
    bean: StandardV2RayBean,
    globalAllowInsecure: Boolean = DataStore.globalAllowInsecure,
): OutboundTLSOptions? {
    if (!bean.isTLS()) return null
    return OutboundTLSOptions().apply {
        enabled = true
        val droppedCertPin = isCertSha256Fingerprint(bean.utlsFingerprint) && bean.certificates.isNullOrBlank()
        insecure = (!droppedCertPin && bean.allowInsecure == true) || globalAllowInsecure
        if (bean.sni!!.isNotBlank()) server_name = bean.sni!!
        alpn = resolveSingBoxAlpn(bean)
        if (bean.certificates!!.isNotBlank()) certificate = bean.certificates!!
        var fp = normalizeUtlsFingerprint(bean.utlsFingerprint)
        if (bean.realityPubKey!!.isNotBlank()) {
            reality = OutboundRealityOptions().apply {
                enabled = true
                public_key = bean.realityPubKey!!
                short_id = bean.realityShortId
            }
            if (fp.isEmpty()) fp = "chrome"
        }
        if (fp.isNotEmpty()) {
            utls = OutboundUTLSOptions().apply {
                enabled = true
                fingerprint = fp
            }
        }
        if (bean.enableECH!!) {
            ech = OutboundECHOptions().apply {
                enabled = true
                if (bean.echConfig!!.isNotBlank()) {
                    config = bean.echConfig!!.lines()
                }
            }
        }
    }
}

fun buildSingBoxOutboundStandardV2RayBean(
    bean: StandardV2RayBean,
    globalAllowInsecure: Boolean = DataStore.globalAllowInsecure,
): Outbound {
    when (bean) {
        is HttpBean -> {
            return Outbound_HTTPOptions().apply {
                type = "http"
                server = bean.serverAddress
                server_port = bean.serverPort
                username = bean.username
                password = bean.password
                tls = buildSingBoxOutboundTLS(bean, globalAllowInsecure)
            }
        }

        is VMessBean -> {
            if (bean.isVLESS) {
                val isXHTTP = bean.type == "xhttp" || bean.type == "splithttp"
                val vlessEncryption = normalizeVlessEncryption(bean.vlessEncryption)
                if (vlessEncryption.isNotEmpty() && !bean.vlessEncryptionTransportSupported()) {
                    throw IllegalArgumentException(
                        "VLESS Encryption 仅支持 TCP / XHTTP 传输，当前为 ${bean.type} " +
                            "(VLESS Encryption requires TCP or XHTTP transport)"
                    )
                }
                // sing-box VLESS has no VLESS Encryption; the Mihomo-backed bridge does.
                if (isXHTTP || vlessEncryption.isNotEmpty()) {
                    return Outbound_VLESSXHTTPOptions().apply {
                        type = "vless_xhttp"
                        server = bean.serverAddress
                        server_port = bean.serverPort
                        uuid = bean.uuid
                        if (bean.encryption!!.isNotBlank() &&
                            bean.encryption != "auto" &&
                            isVlessVisionFlowCompatible(bean.type, vlessEncryption)
                        ) {
                            flow = bean.encryption
                        }
                        if (vlessEncryption.isNotEmpty()) {
                            encryption = vlessEncryption
                        }
                        when (bean.packetEncoding) {
                            0 -> packet_encoding = "none"
                            1 -> packet_encoding = "packetaddr"
                            2 -> packet_encoding = "xudp"
                        }
                        tls = bean.isTLS()
                        if (bean.isTLS()) {
                            if (!bean.sni.isNullOrBlank()) {
                                server_name = bean.sni
                            }
                            val rawFp = bean.utlsFingerprint?.trim().orEmpty()
                            if (!bean.realityPubKey.isNullOrBlank()) {
                                reality_public_key = bean.realityPubKey
                                reality_short_id = bean.realityShortId
                            }
                            if (isCertSha256Fingerprint(rawFp)) {
                                fingerprint = rawFp
                                if (!bean.realityPubKey.isNullOrBlank()) {
                                    client_fingerprint = "chrome"
                                }
                            } else {
                                val normalizedFp = normalizeUtlsFingerprint(rawFp)
                                if (normalizedFp.isNotEmpty()) {
                                    client_fingerprint = normalizedFp
                                } else if (!bean.realityPubKey.isNullOrBlank()) {
                                    client_fingerprint = "chrome"
                                }
                            }
                            if (!bean.alpn.isNullOrBlank()) {
                                alpn = bean.alpn!!.listByLineOrComma()
                            }
                            if (!bean.certificates.isNullOrBlank()) {
                                certificate = bean.certificates
                            }
                            if (bean.enableECH == true) {
                                ech_enabled = true
                                if (!bean.echConfig.isNullOrBlank()) {
                                    ech_config = bean.echConfig
                                }
                            }
                            skip_cert_verify = bean.allowInsecure == true || globalAllowInsecure
                        }
                        if (isXHTTP) {
                            xhttp_path = bean.path
                            xhttp_host = bean.host
                            if (!bean.xhttpMode.isNullOrBlank()) {
                                xhttp_mode = bean.xhttpMode
                            }
                            if (!bean.xhttpExtra.isNullOrBlank()) {
                                xhttp_extra = bean.xhttpExtra
                            }
                        } else {
                            network = "tcp"
                        }
                        udp = true
                    }
                }
                return Outbound_VLESSOptions().apply {
                    type = "vless"
                    server = bean.serverAddress
                    server_port = bean.serverPort
                    uuid = bean.uuid
                    if (bean.encryption!!.isNotBlank() && bean.encryption != "auto") {
                        flow = bean.encryption
                    }
                    when (bean.packetEncoding) {
                        0 -> packet_encoding = ""
                        1 -> packet_encoding = "packetaddr"
                        2 -> packet_encoding = "xudp"
                    }
                    tls = buildSingBoxOutboundTLS(bean, globalAllowInsecure)
                    transport = buildSingBoxOutboundStreamSettings(bean)
                }
            }
            if (bean.type.equals("xhttp", ignoreCase = true) || bean.type.equals("splithttp", ignoreCase = true)) {
                throw IllegalArgumentException("xhttp transport is only supported for VLESS")
            }
            return Outbound_VMessOptions().apply {
                type = "vmess"
                server = bean.serverAddress
                server_port = bean.serverPort
                uuid = bean.uuid
                alter_id = bean.alterId
                security = bean.encryption!!.takeIf { it.isNotBlank() } ?: "auto"
                when (bean.packetEncoding) {
                    0 -> packet_encoding = ""
                    1 -> packet_encoding = "packetaddr"
                    2 -> packet_encoding = "xudp"
                }
                tls = buildSingBoxOutboundTLS(bean, globalAllowInsecure)
                transport = buildSingBoxOutboundStreamSettings(bean)
            }
        }

        is TrojanBean -> {
            if (bean.type.equals("xhttp", ignoreCase = true) || bean.type.equals("splithttp", ignoreCase = true)) {
                throw IllegalArgumentException("xhttp transport is only supported for VLESS")
            }
            return Outbound_TrojanOptions().apply {
                type = "trojan"
                server = bean.serverAddress
                server_port = bean.serverPort
                password = bean.password
                tls = buildSingBoxOutboundTLS(bean, globalAllowInsecure)
                transport = buildSingBoxOutboundStreamSettings(bean)
            }
        }

        else -> throw IllegalStateException("can't reach")
    }
}
