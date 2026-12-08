package io.nekohasekai.sagernet.fmt.trojan_go

import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.LOCALHOST
import io.nekohasekai.sagernet.ktx.*
import moe.matsuri.nb4a.Protocols
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

private val TROJAN_GO_SCHEME_REGEX = Regex("^trojan-go://", RegexOption.IGNORE_CASE)

fun parseTrojanGo(server: String): TrojanGoBean {
    val replaced = TROJAN_GO_SCHEME_REGEX.replaceFirst(server.trim(), "https://")
    val link = replaced.toHttpUrlOrNull() ?: error(
        "invalid trojan-go link ${server.redactLink()}"
    )
    val rawAuthority = replaced.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    val hasUserInfoColon = rawAuthority.contains('@') && rawAuthority.substringBeforeLast('@').contains(':')
    return TrojanGoBean().apply {
        serverAddress = link.host
        serverPort = link.port
        password = if (hasUserInfoColon || link.encodedPassword.isNotEmpty()) {
            "${link.username}:${link.password}"
        } else {
            link.username
        }
        link.queryParameter("sni")?.let {
            sni = it
        }
        link.queryParameter("type")?.let { lType ->
            type = lType

            when (type) {
                "ws" -> {
                    link.queryParameter("host")?.let {
                        host = it
                    }
                    link.queryParameter("path")?.let {
                        path = it
                    }
                }
                else -> {
                }
            }
        }
        link.queryParameter("encryption")?.let {
            encryption = it
        }
        link.queryParameter("plugin")?.let {
            plugin = it
        }
        link.fragment.takeIf { !it.isNullOrBlank() }?.let {
            name = it
        }
    }
}

fun TrojanGoBean.toUri(): String {
    val builder = linkBuilder().username(password!!).host(serverAddress!!).port(serverPort!!)
    if (sni!!.isNotBlank()) {
        builder.addQueryParameter("sni", sni)
    }
    if (type!!.isNotBlank() && type != "original") {
        builder.addQueryParameter("type", type)

        when (type) {
            "ws" -> {
                if (host!!.isNotBlank()) {
                    builder.addQueryParameter("host", host)
                }
                if (path!!.isNotBlank()) {
                    builder.addQueryParameter("path", path)
                }
            }
        }
    }
    if (!encryption.isNullOrBlank() && encryption != "none") {
        builder.addQueryParameter("encryption", encryption)
    }
    if (plugin!!.isNotBlank()) {
        builder.addQueryParameter("plugin", plugin)
    }

    if (name!!.isNotBlank()) {
        builder.encodedFragment(name!!.urlSafe())
    }

    return builder.toLink("trojan-go")
}

fun TrojanGoBean.buildTrojanGoConfig(port: Int): String {
    return JSONObject().apply {
        put("run_type", "client")
        put("local_addr", LOCALHOST)
        put("local_port", port)
        put("remote_addr", finalAddress!!)
        put("remote_port", finalPort)
        put("password", JSONArray().apply {
            put(password)
        })
        put("log_level", if (DataStore.logLevel > 0) 0 else 2)
//        if (Protocols.shouldEnableMux("trojan-go")) put("mux", JSONObject().apply {
//            put("enabled", true)
//            put("concurrency", DataStore.muxConcurrency)
//        })
        put("tcp", JSONObject().apply {
            put("prefer_ipv4", DataStore.ipv6Mode <= IPv6Mode.ENABLE)
        })

        when (type) {
            "original" -> {
            }
            "ws" -> put("websocket", JSONObject().apply {
                put("enabled", true)
                put("host", host!!)
                put("path", path!!)
            })
        }

        if (sni!!.isBlank() && finalAddress == LOCALHOST && !serverAddress!!.isIpAddress()) {
            sni = serverAddress
        }

        put("ssl", JSONObject().apply {
            if (sni!!.isNotBlank()) put("sni", sni)
            if (allowInsecure!!) put("verify", false)
        })

        when {
            encryption == "none" -> {
            }
            encryption!!.startsWith("ss;") -> put("shadowsocks", JSONObject().apply {
                put("enabled", true)
                put("method", encryption!!.substringAfter(";").substringBefore(":"))
                put("password", encryption!!.substringAfter(":"))
            })
        }
    }.toStringPretty()
}

fun JSONObject.parseTrojanGo(): TrojanGoBean {
    return TrojanGoBean().applyDefaultValues().apply {
        serverAddress = optString("remote_addr", serverAddress!!)
        serverPort = optInt("remote_port", serverPort!!)
        when (val pass = opt("password")) {
            is String -> {
                password = pass
            }
            is JSONArray -> {
                if (pass.length() > 0) {
                    password = pass.optString(0, password ?: "")
                }
            }
            is List<*> -> {
                password = pass.firstOrNull()?.toString() ?: password
            }
        }
        optJSONObject("ssl")?.apply {
            sni = optString("sni", sni!!)
        }
        optJSONObject("websocket")?.apply {
            if (optBoolean("enabled", false)) {
                type = "ws"
                host = optString("host", host!!)
                path = optString("path", path!!)
            }
        }
        optJSONObject("shadowsocks")?.apply {
            if (optBoolean("enabled", false)) {
                encryption = "ss;${optString("method", "")}:${optString("password", "")}"
            }
        }
    }
}