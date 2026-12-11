package io.nekohasekai.sagernet.fmt.trojan_go

import com.google.gson.JsonObject
import com.google.gson.JsonParser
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
        (link.queryParameter("allowInsecure")
            ?: link.queryParameter("allow_insecure")
            ?: link.queryParameter("insecure"))?.let {
            if (it == "1" || it.equals("true", ignoreCase = true)) {
                allowInsecure = true
            }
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
    if (allowInsecure == true) {
        builder.addQueryParameter("allowInsecure", "1")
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

private fun JsonObject.optTrojanGoString(key: String, default: String): String {
    val elem = get(key) ?: return default
    return if (elem.isJsonPrimitive) elem.asString else default
}

private fun JsonObject.optTrojanGoInt(key: String, default: Int): Int {
    val elem = get(key) ?: return default
    if (!elem.isJsonPrimitive) return default
    val prim = elem.asJsonPrimitive
    return when {
        prim.isNumber -> runCatching { prim.asInt }.getOrDefault(default)
        prim.isString -> prim.asString.toIntOrNull() ?: default
        else -> default
    }
}

private fun JsonObject.optTrojanGoBoolean(key: String, default: Boolean): Boolean {
    val elem = get(key) ?: return default
    if (!elem.isJsonPrimitive) return default
    val prim = elem.asJsonPrimitive
    return when {
        prim.isBoolean -> prim.asBoolean
        prim.isString -> when {
            prim.asString.equals("true", ignoreCase = true) -> true
            prim.asString.equals("false", ignoreCase = true) -> false
            else -> default
        }
        else -> default
    }
}

internal fun parseTrojanGoJson(json: JsonObject): TrojanGoBean {
    return TrojanGoBean().applyDefaultValues().apply {
        serverAddress = json.optTrojanGoString("remote_addr", serverAddress!!)
        serverPort = json.optTrojanGoInt("remote_port", serverPort!!)
        val pass = json.get("password")
        when {
            pass != null && pass.isJsonPrimitive -> {
                password = pass.asString
            }
            pass != null && pass.isJsonArray && pass.asJsonArray.size() > 0 -> {
                val first = pass.asJsonArray[0]
                if (first != null && first.isJsonPrimitive) {
                    password = first.asString
                }
            }
        }
        json.get("ssl")?.takeIf { it.isJsonObject }?.asJsonObject?.apply {
            sni = optTrojanGoString("sni", sni!!)
            if (has("verify") && !optTrojanGoBoolean("verify", true)) {
                allowInsecure = true
            }
        }
        json.get("websocket")?.takeIf { it.isJsonObject }?.asJsonObject?.apply {
            if (optTrojanGoBoolean("enabled", false)) {
                type = "ws"
                host = optTrojanGoString("host", host!!)
                path = optTrojanGoString("path", path!!)
            }
        }
        json.get("shadowsocks")?.takeIf { it.isJsonObject }?.asJsonObject?.apply {
            if (optTrojanGoBoolean("enabled", false)) {
                encryption = "ss;${optTrojanGoString("method", "")}:${optTrojanGoString("password", "")}"
            }
        }
    }
}

fun JSONObject.parseTrojanGo(): TrojanGoBean {
    return parseTrojanGoJson(JsonParser.parseString(toString()).asJsonObject)
}