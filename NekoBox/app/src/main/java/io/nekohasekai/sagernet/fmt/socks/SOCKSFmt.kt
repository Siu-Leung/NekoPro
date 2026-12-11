package io.nekohasekai.sagernet.fmt.socks

import io.nekohasekai.sagernet.ktx.decodeBase64UrlSafe
import io.nekohasekai.sagernet.ktx.redactLink
import io.nekohasekai.sagernet.ktx.toLink
import io.nekohasekai.sagernet.ktx.urlSafe
import io.nekohasekai.sagernet.ktx.wrapIPV6Host
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.Util
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private fun hasExplicitPortInAuthority(rawAuthority: String): Boolean {
    val hostPort = rawAuthority.substringAfterLast('@')
    return if (hostPort.startsWith('[')) {
        val closeIdx = hostPort.indexOf(']')
        closeIdx >= 0 && closeIdx + 1 < hostPort.length && hostPort[closeIdx + 1] == ':'
    } else {
        hostPort.contains(':')
    }
}

fun parseSOCKS(link: String): SOCKSBean {
    val trimmed = link.trim()
    val afterScheme = trimmed.substringAfter("://")
    val splitIdx = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
    val rawAuthority = if (splitIdx >= 0) afterScheme.substring(0, splitIdx) else afterScheme
    val rest = if (splitIdx >= 0) afterScheme.substring(splitIdx) else ""

    // v2rayN full-authority Base64 format: socks://<base64(user:pass@host:port)>#remark
    val effectiveAfterScheme = if (
        trimmed.startsWith("socks://", ignoreCase = true) &&
        !rawAuthority.contains('@') &&
        !rawAuthority.contains(':')
    ) {
        val decodedAuthority = runCatching {
            rawAuthority.decodeBase64UrlSafe()
        }.getOrNull()?.takeIf { decoded ->
            decoded.contains(':') && !decoded.contains('\uFFFD') && decoded.all { it >= ' ' }
        }
        if (decodedAuthority != null) "$decodedAuthority$rest" else afterScheme
    } else {
        afterScheme
    }

    val effectiveAuthority = effectiveAfterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    val url = ("http://$effectiveAfterScheme").toHttpUrlOrNull()
        ?: error("Not supported: ${link.redactLink()}")

    return SOCKSBean().apply {
        protocol = when {
            trimmed.startsWith("socks4://", ignoreCase = true) -> SOCKSBean.PROTOCOL_SOCKS4
            trimmed.startsWith("socks4a://", ignoreCase = true) -> SOCKSBean.PROTOCOL_SOCKS4A
            else -> SOCKSBean.PROTOCOL_SOCKS5
        }
        name = url.fragment
        serverAddress = url.host
        serverPort = if (hasExplicitPortInAuthority(effectiveAuthority)) url.port else 1080
        username = url.username
        password = url.password
        // v2rayN userinfo fmt: only decode when username is valid Base64 of "user:pass"
        if (password.isNullOrBlank() && !username.isNullOrBlank()) {
            try {
                val n = username!!.decodeBase64UrlSafe()
                if (n.contains(":") && !n.contains('\uFFFD') && n.all { it >= ' ' }) {
                    username = n.substringBefore(":")
                    password = n.substringAfter(":")
                }
            } catch (_: Exception) {
            }
        }
    }
}

fun SOCKSBean.toUri(): String {

    val isSocks5 = (protocol ?: SOCKSBean.PROTOCOL_SOCKS5) == SOCKSBean.PROTOCOL_SOCKS5
    val builder = HttpUrl.Builder().scheme("http").host(serverAddress!!).port(serverPort!!)
    if (!username.isNullOrBlank()) builder.username(username!!)
    if (isSocks5 && !password.isNullOrBlank()) builder.password(password!!)
    if (!name.isNullOrBlank()) builder.encodedFragment(name!!.urlSafe())
    return builder.toLink("socks${protocolVersionName()}")

}

fun SOCKSBean.toV2rayN(): String {

    val isSocks5 = (protocol ?: SOCKSBean.PROTOCOL_SOCKS5) == SOCKSBean.PROTOCOL_SOCKS5
    var link = ""
    if (!username.isNullOrBlank()) {
        link += if (isSocks5) {
            username!!.urlSafe() + ":" + password.orEmpty().urlSafe() + "@"
        } else {
            username!!.urlSafe() + "@"
        }
    }
    link += "${serverAddress!!.wrapIPV6Host()}:${serverPort ?: 1080}"
    link = "socks://" + Util.b64EncodeOneLine(link.toByteArray(Charsets.UTF_8))
    if (!name.isNullOrBlank()) {
        link += "#" + name!!.urlSafe()
    }

    return link

}

fun buildSingBoxOutboundSocksBean(bean: SOCKSBean): SingBoxOptions.Outbound_SocksOptions {
    val isSocks5 = (bean.protocol ?: SOCKSBean.PROTOCOL_SOCKS5) == SOCKSBean.PROTOCOL_SOCKS5
    return SingBoxOptions.Outbound_SocksOptions().apply {
        type = "socks"
        server = bean.serverAddress!!
        server_port = bean.serverPort!!
        username = bean.username
        password = if (isSocks5) bean.password else null
        version = bean.protocolVersionName()
    }
}
