package io.nekohasekai.sagernet.fmt.shadowsocks

import io.nekohasekai.sagernet.ktx.*
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.Util
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

fun ShadowsocksBean.fixPluginName() {
    if (plugin!!.startsWith("simple-obfs")) {
        plugin = plugin!!.replaceFirst("simple-obfs", "obfs-local")
    }
}

private val SS_SCHEME_REGEX = Regex("^ss://", RegexOption.IGNORE_CASE)

/**
 * Percent-encodes raw `/` characters inside the userinfo segment (`ss://<userinfo>@<host>:<port>`)
 * before OkHttp parses the URL, so SIP002 / Shadowsocks-2022 standard Base64 keys containing `/`
 * do not prematurely terminate the authority section.
 */
internal fun escapeShadowsocksUserInfoSlashes(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    val schemeSep = trimmed.indexOf("://")
    if (schemeSep <= 0) return trimmed
    val afterSchemeStart = schemeSep + 3
    val hashIdx = trimmed.indexOf('#', afterSchemeStart)
    val queryIdx = trimmed.indexOf('?', afterSchemeStart)
    val authorityAndPathEnd = when {
        hashIdx >= 0 && queryIdx >= 0 -> minOf(hashIdx, queryIdx)
        hashIdx >= 0 -> hashIdx
        queryIdx >= 0 -> queryIdx
        else -> trimmed.length
    }
    val authorityAndPath = trimmed.substring(afterSchemeStart, authorityAndPathEnd)
    val atIdx = authorityAndPath.lastIndexOf('@')
    if (atIdx <= 0) return trimmed
    val userInfo = authorityAndPath.substring(0, atIdx)
    if ('/' !in userInfo) return trimmed
    val escapedUserInfo = userInfo.replace("/", "%2F")
    return buildString(trimmed.length + 8) {
        append(trimmed, 0, afterSchemeStart)
        append(escapedUserInfo)
        append(authorityAndPath, atIdx, authorityAndPath.length)
        append(trimmed, authorityAndPathEnd, trimmed.length)
    }
}

fun parseShadowsocks(url: String): ShadowsocksBean {

    if (url.substringBefore("#").contains("@")) {
        val sanitizedUrl = escapeShadowsocksUserInfoSlashes(url)
        var link = SS_SCHEME_REGEX.replaceFirst(sanitizedUrl, "https://").toHttpUrlOrNull() ?: error(
            "invalid ss-android link ${url.redactLink()}"
        )

        if (link.username.isBlank()) { // fix justmysocks's shit link
            link = (("https://" + url.substringAfter("://")
                .substringBefore("#")
                .decodeBase64UrlSafe()).toHttpUrlOrNull()
                ?: error("invalid jms link ${url.redactLink()}")
                    ).newBuilder().fragment(url.substringAfter("#", "")).build()
        }

        // ss-android style

        if (link.password.isNotBlank()) {
            return ShadowsocksBean().apply {
                serverAddress = link.host
                serverPort = link.port
                method = link.username
                password = link.password
                plugin = link.queryParameter("plugin") ?: ""
                name = link.fragment
                fixPluginName()
            }
        }

        val methodAndPswd = if (link.username.contains(':')) {
            link.username
        } else {
            link.username.decodeBase64UrlSafe()
        }

        return ShadowsocksBean().apply {
            serverAddress = link.host
            serverPort = link.port
            method = methodAndPswd.substringBefore(":")
            password = methodAndPswd.substringAfter(":")
            plugin = link.queryParameter("plugin") ?: ""
            name = link.fragment
            fixPluginName()
        }
    } else {
        // v2rayN style
        var v2Url = url

        if (v2Url.contains("#")) v2Url = v2Url.substringBefore("#")

        val link = ("https://" + v2Url.substringAfter("://")
            .decodeBase64UrlSafe()).toHttpUrlOrNull() ?: error("invalid v2rayN link ${url.redactLink()}")

        return ShadowsocksBean().apply {
            serverAddress = link.host
            serverPort = link.port
            method = link.username
            password = link.password
            plugin = ""
            val remarks = url.substringAfter("#", "").unUrlSafe()
            if (remarks.isNotBlank()) name = remarks
        }
    }

}

fun ShadowsocksBean.toUri(): String {

    val builder = linkBuilder().username(Util.b64EncodeUrlSafe("$method:$password"))
        .host(serverAddress!!)
        .port(serverPort!!)

    if (plugin!!.isNotBlank()) {
        builder.addQueryParameter("plugin", plugin)
    }

    if (name!!.isNotBlank()) {
        builder.encodedFragment(name!!.urlSafe())
    }

    return builder.toLink("ss").replaceFirst(":$serverPort/", ":$serverPort")

}

fun JSONObject.parseShadowsocks(): ShadowsocksBean {
    return ShadowsocksBean().apply {
        serverAddress = getStr("server")
        serverPort = getIntNya("server_port")
        password = getStr("password")
        method = getStr("method")
        name = optString("remarks", "")

        val pId = getStr("plugin")
        if (!pId.isNullOrBlank()) {
            val pOpts = optString("plugin_opts", "")
            plugin = if (pOpts.isNotBlank()) "$pId;$pOpts" else pId
            fixPluginName()
        } else {
            plugin = ""
        }
    }
}

fun buildSingBoxOutboundShadowsocksBean(bean: ShadowsocksBean): SingBoxOptions.Outbound_ShadowsocksOptions {
    return SingBoxOptions.Outbound_ShadowsocksOptions().apply {
        type = "shadowsocks"
        server = bean.serverAddress
        server_port = bean.serverPort
        password = bean.password
        method = bean.method
        if (!bean.plugin.isNullOrBlank()) {
            val rawPlugin = bean.plugin!!
            plugin = rawPlugin.substringBefore(";").trim()
            plugin_opts = rawPlugin.substringAfter(";", "").takeIf { it.isNotBlank() }
            if (plugin == "none" || plugin.isNullOrBlank()) {
                plugin = null
                plugin_opts = null
            }
        }
    }
}
