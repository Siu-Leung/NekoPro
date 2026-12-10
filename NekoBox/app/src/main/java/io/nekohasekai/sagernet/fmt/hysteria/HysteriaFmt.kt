package io.nekohasekai.sagernet.fmt.hysteria

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.LOCALHOST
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
            sni = it
        }
        link.queryParameter("auth")?.takeIf { it.isNotBlank() }?.also {
            authPayloadType = HysteriaBean.TYPE_STRING
            authPayload = it
        }
        link.queryParameter("insecure")?.also {
            allowInsecure = it == "1" || it.equals("true", ignoreCase = true)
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
    val link = HYSTERIA2_SCHEME_REGEX.replaceFirst(url.trim(), "https://")
        .toHttpUrlOrNull() ?: error("invalid hysteria link ${url.redactLink()}")
    return HysteriaBean().apply {
        protocolVersion = 2
        serverAddress = link.host
        serverPorts = link.port.toString()
        authPayload = if (link.password.isNotBlank()) {
            link.username + ":" + link.password
        } else {
            link.username
        }
        name = link.fragment

        link.queryParameter("mport")?.also {
            serverPorts = it
        }
        link.queryParameter("sni")?.also {
            sni = it
        }
        val hasUnsupportedPin = !link.queryParameter("pinSHA256").isNullOrBlank()
        link.queryParameter("insecure")?.also {
            allowInsecure = !hasUnsupportedPin && (it == "1" || it.equals("true", ignoreCase = true))
        }
        link.queryParameter("obfs-password")?.also {
            obfuscation = it
        }
        serverPort = getFirstPort(serverPorts!!)
    }
}

fun HysteriaBean.toUri(): String {
    var un = ""
    var pw = ""
    if (protocolVersion == 2) {
        if (authPayload!!.contains(":")) {
            un = authPayload!!.substringBefore(":")
            pw = authPayload!!.substringAfter(":")
        } else {
            un = authPayload!!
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
    if (allowInsecure == true) {
        builder.addQueryParameter("insecure", "1")
    }
    if (protocolVersion == 1) {
        if (sni!!.isNotBlank()) {
            builder.addQueryParameter("peer", sni)
        }
        if (authPayload!!.isNotBlank()) {
            builder.addQueryParameter("auth", authPayload)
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
        if (sni!!.isNotBlank()) {
            builder.addQueryParameter("sni", sni)
        }
        if (obfuscation!!.isNotBlank()) {
            builder.addQueryParameter("obfs", "salamander")
            builder.addQueryParameter("obfs-password", obfuscation)
        }
    }
    return builder.toLink(if (protocolVersion == 2) "hy2" else "hysteria")
}

fun JSONObject.parseHysteria1Json(): HysteriaBean {
    // TODO parse HY2 JSON+YAML
    return HysteriaBean().apply {
        protocolVersion = 1
        serverAddress = optString("server").substringBeforeLast(":")
        serverPorts = optString("server").substringAfterLast(":")
        uploadMbps = getIntNya("up_mbps")
        downloadMbps = getIntNya("down_mbps")
        obfuscation = getStr("obfs")
        getStr("auth")?.also {
            authPayloadType = HysteriaBean.TYPE_BASE64
            authPayload = it
        }
        getStr("auth_str")?.also {
            authPayloadType = HysteriaBean.TYPE_STRING
            authPayload = it
        }
        getStr("protocol")?.also {
            when (it) {
                "faketcp" -> {
                    protocol = HysteriaBean.PROTOCOL_FAKETCP
                }

                "wechat-video" -> {
                    protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
                }
            }
        }
        sni = getStr("server_name")
        alpn = getStr("alpn")
        allowInsecure = getBool("insecure")

        streamReceiveWindow = getIntNya("recv_window_conn")
        connectionReceiveWindow = getIntNya("recv_window")
        disableMtuDiscovery = getBool("disable_mtu_discovery")
        serverPort = getFirstPort(serverPorts.orEmpty())
    }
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

fun HysteriaBean.buildHysteria1Config(port: Int, cacheFile: (() -> File)?): String {
    if (protocolVersion != 1) {
        throw Exception("error version: $protocolVersion")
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
        if (sni!!.isBlank() && finalAddress == LOCALHOST && !serverAddress!!.isIpAddress()) {
            sni = serverAddress
        }
        if (sni!!.isNotBlank()) {
            put("server_name", sni)
        }
        if (alpn!!.isNotBlank()) put("alpn", alpn)
        if (caText!!.isNotBlank() && cacheFile != null) {
            val caFile = cacheFile()
            caFile.writeText(caText!!)
            put("ca", caFile.absolutePath)
        }

        if (allowInsecure == true) put("insecure", true)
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
                if (bean.sni!!.isNotBlank()) {
                    server_name = bean.sni
                }
                if (bean.alpn!!.isNotBlank()) {
                    alpn = bean.alpn!!.listByLineOrComma()
                }
                if (bean.caText!!.isNotBlank()) {
                    certificate = bean.caText
                }
                insecure = bean.allowInsecure == true || globalAllowInsecure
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
//            disable_mtu_discovery = bean.disableMtuDiscovery
            password = bean.authPayload
//            if (bean.streamReceiveWindow > 0) {
//                recv_window_conn = bean.streamReceiveWindow.toLong()
//            }
//            if (bean.connectionReceiveWindow > 0) {
//                recv_window_conn = bean.connectionReceiveWindow.toLong()
//            }
            tls = SingBoxOptions.OutboundTLSOptions().apply {
                if (bean.sni!!.isNotBlank()) {
                    server_name = bean.sni
                }
                alpn = listOf("h3")
                if (bean.caText!!.isNotBlank()) {
                    certificate = bean.caText
                }
                insecure = bean.allowInsecure == true || globalAllowInsecure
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
