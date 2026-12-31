package io.nekohasekai.sagernet.fmt.hysteria

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.LOCALHOST
import io.nekohasekai.sagernet.fmt.parseCertSha256PinList
import io.nekohasekai.sagernet.fmt.parseCertSha256PinListStrict
import io.nekohasekai.sagernet.fmt.resolveEffectiveTlsInsecure
import io.nekohasekai.sagernet.fmt.v2ray.stripPortFromHostAuthority
import io.nekohasekai.sagernet.ktx.*
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.File


private val HYSTERIA1_SCHEME_REGEX = Regex("^hysteria://", RegexOption.IGNORE_CASE)
private val HYSTERIA2_SCHEME_REGEX = Regex("^(?:hysteria2|hy2)://", RegexOption.IGNORE_CASE)

// hysteria://host:port?auth=123456&peer=sni.domain&insecure=1|0&upmbps=100&downmbps=100&alpn=hysteria&obfs=xplus&obfsParam=123456#remarks
fun parseHysteria1(url: String): HysteriaBean {
    val link = HYSTERIA1_SCHEME_REGEX.replaceFirst(url.trim(), "https://").toHttpUrlOrNull() ?: error(
        "invalid hysteria link ${url.redactLink()}"
    )
    return HysteriaBean().apply {
        protocolVersion = 1
        serverAddress = link.host
        serverPorts = link.port.toString()
        name = link.fragment

        link.queryParameter("mport")?.also {
            serverPorts = it
        }
        link.queryParameter("peer")?.also {
            sni = stripPortFromHostAuthority(it)
        }
        link.queryParameter("auth")?.takeIf { it.isNotBlank() }?.also {
            authPayloadType = if (link.queryParameter("auth_type").equals("base64", ignoreCase = true)) {
                HysteriaBean.TYPE_BASE64
            } else {
                HysteriaBean.TYPE_STRING
            }
            authPayload = it
        }
        link.queryParameter("auth_str")?.takeIf { it.isNotBlank() }?.also {
            authPayloadType = HysteriaBean.TYPE_STRING
            authPayload = it
        }
        val rawPin = link.queryParameter("pinSHA256") ?: link.queryParameter("pcs")
        val hasPinParam = !rawPin.isNullOrBlank()
        val parsedPins = parseCertSha256PinListStrict(rawPin)
        if (parsedPins.isNotEmpty()) {
            pinnedPeerCertificateSha256 = parsedPins.joinToString("\n")
        }
        link.queryParameter("insecure")?.also {
            allowInsecure = !hasPinParam && (it == "1" || it.equals("true", ignoreCase = true))
        }
        link.queryParameter("upmbps")?.also {
            uploadMbps = it.toIntOrNull() ?: uploadMbps
        }
        link.queryParameter("downmbps")?.also {
            downloadMbps = it.toIntOrNull() ?: downloadMbps
        }
        link.queryParameter("alpn")?.also {
            alpn = it
        }
        link.queryParameter("obfsParam")?.also {
            obfuscation = it
        }
        link.queryParameter("protocol")?.also {
            when (it) {
                "faketcp" -> {
                    protocol = HysteriaBean.PROTOCOL_FAKETCP
                }

                "wechat-video" -> {
                    protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
                }
            }
        }
        serverPort = getFirstPort(serverPorts!!)
    }
}

// hysteria2://[auth@]hostname[:port]/?[key=value]&[key=value]...
fun parseHysteria2(url: String): HysteriaBean {
    val replaced = HYSTERIA2_SCHEME_REGEX.replaceFirst(url.trim(), "https://")
    val link = replaced.toHttpUrlOrNull() ?: error("invalid hysteria link ${url.redactLink()}")
    val rawAuthority = replaced.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    val hasUserInfoColon = rawAuthority.contains('@') && rawAuthority.substringBeforeLast('@').contains(':')
    return HysteriaBean().apply {
        protocolVersion = 2
        serverAddress = link.host
        serverPorts = link.port.toString()
        authPayload = if (hasUserInfoColon || link.encodedPassword.isNotEmpty()) {
            "${link.username}:${link.password}"
        } else {
            link.username
        }
        name = link.fragment

        link.queryParameter("mport")?.also {
            serverPorts = it
        }
        (link.queryParameter("sni") ?: link.queryParameter("peer"))?.also {
            sni = stripPortFromHostAuthority(it)
        }
        val rawPin = link.queryParameter("pinSHA256") ?: link.queryParameter("pcs")
        val hasPinParam = !rawPin.isNullOrBlank()
        val parsedPins = parseCertSha256PinListStrict(rawPin)
        if (parsedPins.isNotEmpty()) {
            pinnedPeerCertificateSha256 = parsedPins.joinToString("\n")
        }
        link.queryParameter("insecure")?.also {
            allowInsecure = !hasPinParam && (it == "1" || it.equals("true", ignoreCase = true))
        }
        val obfsType = link.queryParameter("obfs")?.trim()?.lowercase()
        val obfsPass = link.queryParameter("obfs-password")
        if (!obfsType.isNullOrEmpty() && obfsType != "none" && obfsType != "salamander") {
            error("Unsupported Hysteria2 obfs type: $obfsType")
        }
        if (obfsType == "salamander" && !obfsPass.isNullOrEmpty()) {
            obfuscation = obfsPass
        }
        serverPort = getFirstPort(serverPorts!!)
    }
}

fun HysteriaBean.toUri(): String {
    var un = ""
    var pw = ""
    if (protocolVersion == 2) {
        val payload = authPayload.orEmpty()
        if (payload.contains(":")) {
            val userPart = payload.substringBefore(":")
            val passPart = payload.substringAfter(":")
            if (passPart.isEmpty()) {
                // Keep trailing ':' encoded in username so OkHttp does not strip it.
                un = payload
            } else {
                un = userPart
                pw = passPart
            }
        } else {
            un = payload
        }
    }
    //
    val builder = linkBuilder()
        .host(serverAddress!!)
        .port(getFirstPort(serverPorts!!))
        .username(un)
        .password(pw)
    val ports = serverPorts.orEmpty()
    if ('-' in ports || ',' in ports || ':' in ports) {
        builder.addQueryParameter("mport", ports)
    }
    if (name!!.isNotBlank()) {
        builder.encodedFragment(name!!.urlSafe())
    }
    val pins = parseCertSha256PinList(pinnedPeerCertificateSha256)
    if (pins.isNotEmpty()) {
        builder.addQueryParameter("pinSHA256", pins.joinToString(";"))
    }
    if (allowInsecure == true && pins.isEmpty() && pinnedPeerCertificateSha256.isNullOrBlank()) {
        builder.addQueryParameter("insecure", "1")
    }
    val cleanSni = stripPortFromHostAuthority(sni)
    if (protocolVersion == 1) {
        if (cleanSni.isNotBlank()) {
            builder.addQueryParameter("peer", cleanSni)
        }
        if (authPayloadType != HysteriaBean.TYPE_NONE && !authPayload.isNullOrBlank()) {
            builder.addQueryParameter("auth", authPayload)
            if (authPayloadType == HysteriaBean.TYPE_BASE64) {
                builder.addQueryParameter("auth_type", "base64")
            }
        }
        builder.addQueryParameter("upmbps", "$uploadMbps")
        builder.addQueryParameter("downmbps", "$downloadMbps")
        if (alpn!!.isNotBlank()) {
            builder.addQueryParameter("alpn", alpn!!.listByLineOrComma().joinToString(","))
        }
        if (obfuscation!!.isNotBlank()) {
            builder.addQueryParameter("obfs", "xplus")
            builder.addQueryParameter("obfsParam", obfuscation)
        }
        when (protocol) {
            HysteriaBean.PROTOCOL_FAKETCP -> {
                builder.addQueryParameter("protocol", "faketcp")
            }

            HysteriaBean.PROTOCOL_WECHAT_VIDEO -> {
                builder.addQueryParameter("protocol", "wechat-video")
            }
        }
    } else {
        if (cleanSni.isNotBlank()) {
            builder.addQueryParameter("sni", cleanSni)
        }
        if (obfuscation!!.isNotBlank()) {
            builder.addQueryParameter("obfs", "salamander")
            builder.addQueryParameter("obfs-password", obfuscation)
        }
    }
    return builder.toLink(if (protocolVersion == 2) "hy2" else "hysteria")
}

private fun JsonObject.optHysteriaString(name: String): String? {
    val elem = get(name) ?: return null
    if (!elem.isJsonPrimitive || !elem.asJsonPrimitive.isString) return null
    return elem.asString.takeIf { it.isNotBlank() }
}

private fun JsonObject.optHysteriaBoolean(name: String): Boolean? {
    val elem = get(name) ?: return null
    if (!elem.isJsonPrimitive) return null
    val prim = elem.asJsonPrimitive
    return when {
        prim.isBoolean -> prim.asBoolean
        prim.isString -> when {
            prim.asString.equals("true", ignoreCase = true) -> true
            prim.asString.equals("false", ignoreCase = true) -> false
            else -> null
        }
        else -> null
    }
}

private fun JsonObject.optHysteriaInt(name: String): Int? {
    val elem = get(name) ?: return null
    if (!elem.isJsonPrimitive) return null
    val prim = elem.asJsonPrimitive
    return when {
        prim.isNumber -> runCatching { prim.asInt }.getOrNull()
        prim.isString -> prim.asString.toIntOrNull()
        else -> null
    }
}

internal fun parseHysteria1Json(json: JsonObject): HysteriaBean {
    // TODO parse HY2 JSON+YAML
    return HysteriaBean().apply {
        protocolVersion = 1
        val rawServer = json.get("server")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        if (rawServer.startsWith("[")) {
            val closeBracket = rawServer.indexOf(']')
            if (closeBracket > 0) {
                serverAddress = rawServer.substring(1, closeBracket)
                serverPorts = rawServer.substring(closeBracket + 1).removePrefix(":").ifBlank { "443" }
            } else {
                serverAddress = rawServer
                serverPorts = "443"
            }
        } else {
            val firstColon = rawServer.indexOf(':')
            if (firstColon > 0) {
                serverAddress = rawServer.substring(0, firstColon)
                serverPorts = rawServer.substring(firstColon + 1).ifBlank { "443" }
            } else {
                serverAddress = rawServer
                serverPorts = "443"
            }
        }
        uploadMbps = json.optHysteriaInt("up_mbps")
        downloadMbps = json.optHysteriaInt("down_mbps")
        obfuscation = json.optHysteriaString("obfs")
        json.optHysteriaString("auth")?.also {
            authPayloadType = HysteriaBean.TYPE_BASE64
            authPayload = it
        }
        json.optHysteriaString("auth_str")?.also {
            authPayloadType = HysteriaBean.TYPE_STRING
            authPayload = it
        }
        json.optHysteriaString("protocol")?.also {
            when (it) {
                "faketcp" -> {
                    protocol = HysteriaBean.PROTOCOL_FAKETCP
                }

                "wechat-video" -> {
                    protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
                }
            }
        }
        sni = json.optHysteriaString("server_name")?.let(::stripPortFromHostAuthority)
        alpn = json.optHysteriaString("alpn")
        allowInsecure = json.optHysteriaBoolean("insecure")

        streamReceiveWindow = json.optHysteriaInt("recv_window_conn")
        connectionReceiveWindow = json.optHysteriaInt("recv_window")
        disableMtuDiscovery = json.optHysteriaBoolean("disable_mtu_discovery")
        serverPort = getFirstPort(serverPorts.orEmpty())
    }
}

fun JSONObject.parseHysteria1Json(): HysteriaBean {
    return parseHysteria1Json(JsonParser.parseString(toString()).asJsonObject)
}

internal fun HysteriaBean.resolveHysteria1ServerEndpoint(): String {
    val isMapped = finalAddress == LOCALHOST && finalPort in 1..65535 &&
        (serverAddress != LOCALHOST || finalPort != getFirstPort(serverPorts.orEmpty()))
    return if (isMapped) {
        "${finalAddress!!.wrapIPV6Host()}:$finalPort"
    } else {
        displayAddress()
    }
}

fun HysteriaBean.buildHysteria1Config(
    port: Int,
    cacheFile: (() -> File)?,
): String = buildHysteria1Config(port, cacheFile, globalAllowInsecure = null)

fun HysteriaBean.buildHysteria1Config(
    port: Int,
    cacheFile: (() -> File)?,
    globalAllowInsecure: Boolean?,
): String {
    if (protocolVersion != 1) {
        throw Exception("error version: $protocolVersion")
    }
    if (!pinnedPeerCertificateSha256.isNullOrBlank()) {
        error("TLS SHA-256 certificate pinning is not supported by the external Hysteria 1 plugin (faketcp/wechat-video)")
    }
    return JSONObject().apply {
        put("server", resolveHysteria1ServerEndpoint())
        when (protocol) {
            HysteriaBean.PROTOCOL_FAKETCP -> {
                put("protocol", "faketcp")
            }

            HysteriaBean.PROTOCOL_WECHAT_VIDEO -> {
                put("protocol", "wechat-video")
            }
        }
        put("up_mbps", uploadMbps)
        put("down_mbps", downloadMbps)
        put(
            "socks5", JSONObject(
                mapOf(
                    "listen" to "$LOCALHOST:$port",
                )
            )
        )
        put("retry", 5)
        put("fast_open", true)
        put("lazy_start", true)
        put("obfs", obfuscation)
        when (authPayloadType) {
            HysteriaBean.TYPE_BASE64 -> put("auth", authPayload)
            HysteriaBean.TYPE_STRING -> put("auth_str", authPayload)
        }
        if (stripPortFromHostAuthority(sni).isBlank() && finalAddress == LOCALHOST && !serverAddress!!.isIpAddress()) {
            sni = serverAddress
        }
        val effectiveSni = stripPortFromHostAuthority(sni)
        if (effectiveSni.isNotBlank()) {
            put("server_name", effectiveSni)
        }
        if (alpn!!.isNotBlank()) put("alpn", alpn)
        val hasCustomCa = !caText.isNullOrBlank()
        if (hasCustomCa && cacheFile != null) {
            val caFile = cacheFile()
            caFile.writeText(caText!!)
            put("ca", caFile.absolutePath)
        }

        if (resolveEffectiveTlsInsecure(
                allowInsecure = allowInsecure == true,
                globalAllowInsecure = globalAllowInsecure ?: DataStore.globalAllowInsecure,
                hasCertPin = false,
                hasCustomCa = hasCustomCa,
            )
        ) {
            put("insecure", true)
        }
        if (streamReceiveWindow!! > 0) put("recv_window_conn", streamReceiveWindow)
        if (connectionReceiveWindow!! > 0) put("recv_window", connectionReceiveWindow)
        if (disableMtuDiscovery == true) put("disable_mtu_discovery", true)

        put("hop_interval", hopInterval)
    }.toStringPretty()
}

fun isMultiPort(hyAddr: String): Boolean {
    if (!hyAddr.contains(":")) return false
    val hostSplit = if (hyAddr.startsWith("[")) hyAddr.substringAfter("]:", "") else hyAddr.substringAfter(":")
    if (hostSplit.isEmpty()) return false
    return hostSplit.contains("-") || hostSplit.contains(",") || hostSplit.contains(":")
}

fun getFirstPort(portStr: String): Int {
    return portStr.substringBefore(",")
        .substringBefore("-")
        .substringBefore(":")
        .trim()
        .toIntOrNull()
        ?.takeIf { it in 1..65535 } ?: 443
}

fun HysteriaBean.canUseSingBox(): Boolean {
    if (protocol != HysteriaBean.PROTOCOL_UDP) return false
    return true
}

fun buildSingBoxOutboundHysteriaBean(
    bean: HysteriaBean,
    globalAllowInsecure: Boolean = DataStore.globalAllowInsecure,
): SingBoxOptions.SingBoxOption {
    val rawPorts = bean.serverPorts?.trim().orEmpty()
    val singlePort = rawPorts.toIntOrNull()
    val hopPorts = if (singlePort != null) {
        require(singlePort in 1..65535) { "Invalid Hysteria server port: $singlePort" }
        null
    } else {
        hopPortsToSingboxList(rawPorts).also {
            require(it.isNotEmpty()) { "Invalid Hysteria server ports: '$rawPorts'" }
        }
    }
    val validHopInterval = (bean.hopInterval ?: 10).takeIf { it > 0 } ?: 10
    val pins = parseCertSha256PinListStrict(bean.pinnedPeerCertificateSha256)
    val effectiveSni = stripPortFromHostAuthority(bean.sni)
    return when (bean.protocolVersion) {
        1 -> SingBoxOptions.Outbound_HysteriaOptions().apply {
            type = "hysteria"
            server = bean.serverAddress
            if (singlePort != null) {
                server_port = singlePort
            } else {
                server_ports = hopPorts
                hop_interval = "${validHopInterval}s"
            }
            up_mbps = bean.uploadMbps
            down_mbps = bean.downloadMbps
            obfs = bean.obfuscation
            disable_mtu_discovery = bean.disableMtuDiscovery
            when (bean.authPayloadType) {
                HysteriaBean.TYPE_BASE64 -> auth = bean.authPayload
                HysteriaBean.TYPE_STRING -> auth_str = bean.authPayload
            }
            if (bean.streamReceiveWindow!! > 0) {
                recv_window_conn = bean.streamReceiveWindow!!.toLong()
            }
            if (bean.connectionReceiveWindow!! > 0) {
                recv_window = bean.connectionReceiveWindow!!.toLong()
            }
            tls = SingBoxOptions.OutboundTLSOptions().apply {
                if (effectiveSni.isNotBlank()) {
                    server_name = effectiveSni
                }
                if (bean.alpn!!.isNotBlank()) {
                    alpn = bean.alpn!!.listByLineOrComma()
                }
                if (bean.caText!!.isNotBlank()) {
                    if (pins.isNotEmpty()) {
                        error("Custom CA certificate and TLS SHA-256 certificate pinning cannot both be configured")
                    }
                    certificate = bean.caText
                } else if (pins.isNotEmpty()) {
                    certificate_sha256 = pins
                }
                insecure = resolveEffectiveTlsInsecure(
                    allowInsecure = bean.allowInsecure,
                    globalAllowInsecure = globalAllowInsecure,
                    hasCertPin = pins.isNotEmpty(),
                    hasCustomCa = !bean.caText.isNullOrBlank(),
                )
                enabled = true
            }
        }

        2 -> SingBoxOptions.Outbound_Hysteria2Options().apply {
            type = "hysteria2"
            server = bean.serverAddress
            if (singlePort != null) {
                server_port = singlePort
            } else {
                server_ports = hopPorts
                hop_interval = "${validHopInterval}s"
            }
            up_mbps = bean.uploadMbps
            down_mbps = bean.downloadMbps
            if (bean.obfuscation!!.isNotBlank()) {
                obfs = SingBoxOptions.Hysteria2Obfs().apply {
                    type = "salamander"
                    password = bean.obfuscation
                }
            }
            password = bean.authPayload
            tls = SingBoxOptions.OutboundTLSOptions().apply {
                if (effectiveSni.isNotBlank()) {
                    server_name = effectiveSni
                }
                alpn = listOf("h3")
                if (bean.caText!!.isNotBlank()) {
                    if (pins.isNotEmpty()) {
                        error("Custom CA certificate and TLS SHA-256 certificate pinning cannot both be configured")
                    }
                    certificate = bean.caText
                } else if (pins.isNotEmpty()) {
                    certificate_sha256 = pins
                }
                insecure = resolveEffectiveTlsInsecure(
                    allowInsecure = bean.allowInsecure,
                    globalAllowInsecure = globalAllowInsecure,
                    hasCertPin = pins.isNotEmpty(),
                    hasCustomCa = !bean.caText.isNullOrBlank(),
                )
                enabled = true
            }
        }

        else -> error("error_version ${bean.protocolVersion}")
    }
}

fun hopPortsToSingboxList(s: String): List<String> {
    return s.split(",").mapNotNull { raw ->
        val token = raw.trim()
        if (token.isEmpty()) return@mapNotNull null
        val singlePort = token.toIntOrNull()
        if (singlePort != null && singlePort in 1..65535) {
            return@mapNotNull "$singlePort:$singlePort"
        }
        val parts = token.replace("-", ":").split(":")
        if (parts.size == 2) {
            val start = parts[0].trim().toIntOrNull()
            val end = parts[1].trim().toIntOrNull()
            if (start != null && end != null && start in 1..65535 && end in start..65535) {
                "$start:$end"
            } else {
                null
            }
        } else {
            null
        }
    }
}
