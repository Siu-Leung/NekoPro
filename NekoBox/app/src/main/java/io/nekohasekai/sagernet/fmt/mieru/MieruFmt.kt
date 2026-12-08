package io.nekohasekai.sagernet.fmt.mieru

import io.nekohasekai.sagernet.ktx.linkBuilder
import io.nekohasekai.sagernet.ktx.redactLink
import io.nekohasekai.sagernet.ktx.toLink
import io.nekohasekai.sagernet.ktx.urlSafe
import moe.matsuri.nb4a.SingBoxOptions
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val MIERU_SCHEME_REGEX = Regex("^mierus?://", RegexOption.IGNORE_CASE)

private val VALID_MIERU_MULTIPLEXING = setOf(
    "MULTIPLEXING_OFF",
    "MULTIPLEXING_LOW",
    "MULTIPLEXING_MIDDLE",
    "MULTIPLEXING_HIGH",
)

private val VALID_MIERU_HANDSHAKE = setOf(
    "HANDSHAKE_STANDARD",
    "HANDSHAKE_NO_WAIT",
)

internal fun normalizeMieruMultiplexing(raw: String?): String {
    val upper = raw?.trim()?.uppercase().orEmpty()
    if (upper.isEmpty()) return ""
    val normalized = when (upper) {
        "OFF", "LOW", "MIDDLE", "HIGH" -> "MULTIPLEXING_$upper"
        else -> upper
    }
    return normalized.takeIf { it in VALID_MIERU_MULTIPLEXING }.orEmpty()
}

internal fun normalizeMieruHandshakeMode(raw: String?): String {
    val upper = raw?.trim()?.uppercase().orEmpty()
    if (upper.isEmpty()) return ""
    val normalized = when (upper) {
        "STANDARD", "NO_WAIT" -> "HANDSHAKE_$upper"
        else -> upper
    }
    return normalized.takeIf { it in VALID_MIERU_HANDSHAKE }.orEmpty()
}

/**
 * Normalizes a Mieru port-range string by converting colon separators (`20000:20100`)
 * into the hyphen format (`20000-20100`) required by mihomo's Mieru client.
 *
 * @param raw User-entered or imported port-range string.
 * @return Normalized `"begin-end"` string (or empty string if blank).
 * @throws IllegalArgumentException if [raw] is non-blank and does not form a valid `1..65535` range.
 */
internal fun normalizeMieruPortRange(raw: String?): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return ""
    val normalized = trimmed.replace(':', '-')
    val parts = normalized.split('-').map { it.trim() }
    require(parts.size == 2) { "Invalid Mieru port range '$raw': expected start-end" }
    val startPort = parts[0].toIntOrNull()
    val endPort = parts[1].toIntOrNull()
    require(startPort != null && endPort != null && startPort in 1..65535 && endPort in startPort..65535) {
        "Invalid Mieru port range '$raw': ports must satisfy 1 <= start <= end <= 65535"
    }
    return "$startPort-$endPort"
}

fun buildSingBoxOutboundMieruBean(bean: MieruBean): SingBoxOptions.Outbound_MieruOptions {
    return SingBoxOptions.Outbound_MieruOptions().apply {
        type = "mieru"
        server = bean.serverAddress?.trim()?.removeSurrounding("[", "]")
        val range = bean.portRange?.trim().orEmpty()
        if (range.isNotEmpty()) {
            port_range = normalizeMieruPortRange(range)
        } else {
            server_port = bean.serverPort
        }
        transport = (bean.protocol?.trim()?.uppercase()).takeUnless { it.isNullOrEmpty() } ?: "TCP"
        if (transport == "UDP") mtu = (bean.mtu ?: 1400).coerceIn(1280, 1500)
        udp = true
        username = bean.username ?: ""
        password = bean.password ?: ""
        normalizeMieruMultiplexing(bean.multiplexing).takeIf { it.isNotEmpty() }?.let { multiplexing = it }
        normalizeMieruHandshakeMode(bean.handshakeMode).takeIf { it.isNotEmpty() }?.let { handshake_mode = it }
        traffic_pattern = bean.trafficPattern?.trim()?.takeIf { it.isNotEmpty() }
    }
}

/**
 * Exports a [MieruBean] in the upstream/mihomo `mierus://` simple share-link format.
 */
fun MieruBean.toUri(): String {
    val cleanHost = (serverAddress ?: "").trim().removeSurrounding("[", "]")
    val normalizedRange = runCatching { normalizeMieruPortRange(portRange) }.getOrDefault(portRange?.trim().orEmpty())
    val effectivePort = serverPort?.takeIf { it in 1..65535 }
        ?: normalizedRange.substringBefore('-').trim().toIntOrNull()?.takeIf { it in 1..65535 }
        ?: 443
    val builder = linkBuilder()
        .host(cleanHost)
        .username(username ?: "")
        .password(password ?: "")
    if (!name.isNullOrBlank()) {
        builder.addQueryParameter("profile", name!!.trim())
        builder.encodedFragment(name!!.urlSafe())
    }
    val proto = (protocol?.trim()?.uppercase()).takeUnless { it.isNullOrEmpty() } ?: "TCP"
    builder.addQueryParameter("port", normalizedRange.ifEmpty { effectivePort.toString() })
    builder.addQueryParameter("protocol", proto)
    if (proto == "UDP" && (mtu ?: 1400) != 1400) {
        builder.addQueryParameter("mtu", (mtu ?: 1400).coerceIn(1280, 1500).toString())
    }
    normalizeMieruMultiplexing(multiplexing).takeIf { it.isNotEmpty() }?.let {
        builder.addQueryParameter("multiplexing", it)
    }
    normalizeMieruHandshakeMode(handshakeMode).takeIf { it.isNotEmpty() }?.let {
        builder.addQueryParameter("handshake-mode", it)
    }
    trafficPattern?.trim()?.takeIf { it.isNotEmpty() }?.let {
        builder.addQueryParameter("traffic-pattern", it)
    }
    return builder.toLink("mierus", appendDefaultPort = false)
}

/**
 * Parses a `mierus://` (upstream/mihomo simple format, including multi-port bindings) or legacy
 * `mieru://user:pass@host...` share link into one or more [MieruBean] instances.
 */
fun parseMieruLinks(url: String): List<MieruBean> {
    val trimmed = url.trim()
    require(MIERU_SCHEME_REGEX.containsMatchIn(trimmed)) {
        "invalid mieru link ${url.redactLink()}"
    }
    val replaced = MIERU_SCHEME_REGEX.replaceFirst(trimmed, "https://")
    val link = replaced.toHttpUrlOrNull()
        ?: error("invalid mieru link ${url.redactLink()}")
    // Detect whether the authority explicitly specified a port (to avoid OkHttp's default 443
    // overriding upstream `mieru get share-link` `?port=` query parameter).
    val authority = replaced.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    val hostPortPart = authority.substringAfterLast('@')
    val hasExplicitAuthorityPort = if (hostPortPart.startsWith('[')) {
        hostPortPart.substringAfter(']', "").startsWith(':')
    } else {
        ':' in hostPortPart
    }

    // Upstream `mieru://<base64 protobuf>` links have no userinfo (`@`), so username/password are blank.
    if (link.username.isBlank() || link.password.isBlank()) {
        throw IllegalArgumentException(
            "Mieru link requires username and password (use mierus:// or Clash YAML; base64 mieru:// protobuf links are not supported)"
        )
    }
    require(link.password.toByteArray().size <= 64) {
        "Mieru password exceeds 64 bytes"
    }

    val baseName = link.fragment?.takeIf { it.isNotBlank() }
        ?: link.queryParameter("profile")?.trim().orEmpty()
    val parsedMtu = (link.queryParameter("mtu")?.toIntOrNull() ?: 1400).coerceIn(1280, 1500)
    val parsedMultiplexing = normalizeMieruMultiplexing(link.queryParameter("multiplexing"))
    val parsedHandshake = normalizeMieruHandshakeMode(
        link.queryParameter("handshake-mode") ?: link.queryParameter("handshakeMode")
    )
    // OkHttp decodes unescaped '+' in query parameters as space; restore '+' for base64 traffic patterns.
    val parsedTrafficPattern = (link.queryParameter("traffic-pattern") ?: link.queryParameter("traffic_pattern"))
        ?.trim()?.replace(' ', '+').orEmpty()

    val portValues = link.queryParameterValues("port").mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
    val protocolValues = link.queryParameterValues("protocol").mapNotNull { it?.trim()?.uppercase()?.takeIf { s -> s.isNotEmpty() } }

    if (portValues.size > 1) {
        val cleanHost = link.host.trim().removeSurrounding("[", "]")
        val beans = mutableListOf<MieruBean>()
        for (i in portValues.indices) {
            val rawPort = portValues[i]
            val proto = protocolValues.getOrElse(i) { protocolValues.firstOrNull() ?: "TCP" }
            val normalizedProto = if (proto == "UDP") "UDP" else "TCP"
            val isRange = '-' in rawPort || ':' in rawPort
            val range = if (isRange) normalizeMieruPortRange(rawPort) else ""
            val singlePort = if (isRange) {
                range.substringBefore('-').toInt()
            } else {
                rawPort.toIntOrNull()?.takeIf { it in 1..65535 }
                    ?: throw IllegalArgumentException("Invalid Mieru port '$rawPort'")
            }
            beans.add(MieruBean().apply {
                serverAddress = cleanHost
                serverPort = singlePort
                username = link.username
                password = link.password
                name = if (baseName.isNotBlank()) "$baseName:$rawPort/$normalizedProto" else "$cleanHost:$rawPort/$normalizedProto"
                protocol = normalizedProto
                mtu = parsedMtu
                portRange = range
                multiplexing = parsedMultiplexing
                handshakeMode = parsedHandshake
                trafficPattern = parsedTrafficPattern
            })
        }
        return beans
    }

    val rawQueryPort = portValues.firstOrNull().orEmpty()
    val rawPortRange = (link.queryParameter("port-range") ?: link.queryParameter("portRange"))
        ?.trim().orEmpty()

    var parsedPort = if (hasExplicitAuthorityPort) link.port else 0
    var parsedRange = rawPortRange
    if (rawQueryPort.isNotEmpty()) {
        if ('-' in rawQueryPort || ':' in rawQueryPort) {
            if (parsedRange.isEmpty()) parsedRange = rawQueryPort
        } else {
            val singlePort = rawQueryPort.toIntOrNull()
            if (singlePort != null && singlePort in 1..65535 && !hasExplicitAuthorityPort) {
                parsedPort = singlePort
            }
        }
    }
    val normalizedRange = if (parsedRange.isNotEmpty()) normalizeMieruPortRange(parsedRange) else ""
    if (parsedPort !in 1..65535) {
        parsedPort = normalizedRange.substringBefore('-').toIntOrNull()?.takeIf { it in 1..65535 }
            ?: link.port
    }

    val proto = (link.queryParameter("transport") ?: protocolValues.firstOrNull())
        ?.trim()?.uppercase()

    return listOf(MieruBean().apply {
        serverAddress = link.host.trim().removeSurrounding("[", "]")
        serverPort = parsedPort
        username = link.username
        password = link.password
        name = baseName
        protocol = if (proto == "UDP") "UDP" else "TCP"
        mtu = parsedMtu
        portRange = normalizedRange
        multiplexing = parsedMultiplexing
        handshakeMode = parsedHandshake
        trafficPattern = parsedTrafficPattern
    })
}

/**
 * Parses a `mierus://` or `mieru://` share link into a single [MieruBean].
 */
fun parseMieru(url: String): MieruBean = parseMieruLinks(url).first()
