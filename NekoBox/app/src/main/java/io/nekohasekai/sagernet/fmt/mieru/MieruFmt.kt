package io.nekohasekai.sagernet.fmt.mieru

import io.nekohasekai.sagernet.ktx.linkBuilder
import io.nekohasekai.sagernet.ktx.redactLink
import io.nekohasekai.sagernet.ktx.toLink
import io.nekohasekai.sagernet.ktx.unUrlSafe
import io.nekohasekai.sagernet.ktx.urlSafe
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.Util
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

private class ProtoWireReader(
    private val data: ByteArray,
    private var pos: Int = 0,
    private val limit: Int = data.size,
) {
    fun hasRemaining(): Boolean = pos < limit

    fun readVarint(): Long {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            if (pos >= limit) throw IllegalArgumentException("Truncated Mieru protobuf varint")
            val b = data[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw IllegalArgumentException("Malformed Mieru protobuf varint")
    }

    fun readBytes(): ProtoWireReader {
        val lenLong = readVarint()
        require(lenLong in 0..(limit - pos).toLong()) { "Truncated Mieru protobuf length-delimited field" }
        val len = lenLong.toInt()
        val sliceStart = pos
        pos += len
        return ProtoWireReader(data, sliceStart, sliceStart + len)
    }

    fun readUtf8(): String {
        val sub = readBytes()
        return String(data, sub.pos, sub.limit - sub.pos, Charsets.UTF_8)
    }

    fun skipField(wireType: Int) {
        when (wireType) {
            0 -> readVarint()
            1 -> {
                require(pos + 8 <= limit) { "Truncated Mieru protobuf fixed64" }
                pos += 8
            }
            2 -> readBytes()
            5 -> {
                require(pos + 4 <= limit) { "Truncated Mieru protobuf fixed32" }
                pos += 4
            }
            else -> throw IllegalArgumentException("Unsupported Mieru protobuf wire type: $wireType")
        }
    }
}

private data class MieruProtoPortBinding(
    var port: Int = 0,
    var protocol: Int = 0, // 1 = UDP, 2 = TCP
    var portRange: String = "",
)

private data class MieruProtoServerEndpoint(
    var ipAddress: String = "",
    var domainName: String = "",
    val portBindings: MutableList<MieruProtoPortBinding> = ArrayList(),
)

private data class MieruProtoClientProfile(
    var profileName: String = "",
    var userName: String = "",
    var password: String = "",
    val servers: MutableList<MieruProtoServerEndpoint> = ArrayList(),
    var mtu: Int = 1400,
    var multiplexingLevel: Int = 0,
    var handshakeMode: Int = 0,
)

/**
 * Decodes an upstream `mieru://<base64 ClientConfig>` protobuf share link (`enfein/mieru/pkg/appctl/proto`)
 * into validated [MieruBean] instances without requiring `protobuf-java` runtime dependencies.
 */
private fun parseMieruBase64ProtobufLink(rawUrl: String): List<MieruBean> {
    val afterScheme = rawUrl.substringAfter("://")
    val fragment = afterScheme.substringAfter('#', "").unUrlSafe().trim()
    val payloadPart = afterScheme.substringBefore('#').substringBefore('?').trim().trimEnd('/')
    require(payloadPart.isNotEmpty() && payloadPart.length <= 32768) {
        "Invalid Mieru protobuf share link"
    }
    val rawBytes = try {
        Util.b64Decode(payloadPart)
    } catch (e: Exception) {
        throw IllegalArgumentException("Invalid Base64 in Mieru share link", e)
    }
    require(rawBytes.isNotEmpty()) { "Empty Mieru protobuf share link" }

    val profiles = ArrayList<MieruProtoClientProfile>()
    var activeProfile = ""
    val root = ProtoWireReader(rawBytes)
    while (root.hasRemaining()) {
        val tag = root.readVarint()
        val fieldNum = (tag ushr 3).toInt()
        val wireType = (tag and 0x07L).toInt()
        require(fieldNum > 0) { "Invalid Mieru protobuf field number" }
        when {
            fieldNum == 1 && wireType == 2 -> {
                val pReader = root.readBytes()
                val profile = MieruProtoClientProfile()
                while (pReader.hasRemaining()) {
                    val pTag = pReader.readVarint()
                    val pField = (pTag ushr 3).toInt()
                    val pWire = (pTag and 0x07L).toInt()
                    require(pField > 0) { "Invalid Mieru ClientProfile field" }
                    when {
                        pField == 1 && pWire == 2 -> profile.profileName = pReader.readUtf8().trim()
                        pField == 2 && pWire == 2 -> {
                            val uReader = pReader.readBytes()
                            while (uReader.hasRemaining()) {
                                val uTag = uReader.readVarint()
                                val uField = (uTag ushr 3).toInt()
                                val uWire = (uTag and 0x07L).toInt()
                                require(uField > 0) { "Invalid Mieru User field" }
                                when {
                                    uField == 1 && uWire == 2 -> profile.userName = uReader.readUtf8()
                                    uField == 2 && uWire == 2 -> profile.password = uReader.readUtf8()
                                    else -> uReader.skipField(uWire)
                                }
                            }
                        }
                        pField == 3 && pWire == 2 -> {
                            val sReader = pReader.readBytes()
                            val srv = MieruProtoServerEndpoint()
                            while (sReader.hasRemaining()) {
                                val sTag = sReader.readVarint()
                                val sField = (sTag ushr 3).toInt()
                                val sWire = (sTag and 0x07L).toInt()
                                require(sField > 0) { "Invalid Mieru ServerEndpoint field" }
                                when {
                                    sField == 1 && sWire == 2 -> srv.ipAddress = sReader.readUtf8().trim()
                                    sField == 2 && sWire == 2 -> srv.domainName = sReader.readUtf8().trim()
                                    sField == 3 && sWire == 2 -> {
                                        val bReader = sReader.readBytes()
                                        val binding = MieruProtoPortBinding()
                                        while (bReader.hasRemaining()) {
                                            val bTag = bReader.readVarint()
                                            val bField = (bTag ushr 3).toInt()
                                            val bWire = (bTag and 0x07L).toInt()
                                            require(bField > 0) { "Invalid Mieru PortBinding field" }
                                            when {
                                                bField == 1 && bWire == 0 -> binding.port = bReader.readVarint().toInt()
                                                bField == 2 && bWire == 0 -> binding.protocol = bReader.readVarint().toInt()
                                                bField == 3 && bWire == 2 -> binding.portRange = bReader.readUtf8().trim()
                                                else -> bReader.skipField(bWire)
                                            }
                                        }
                                        srv.portBindings.add(binding)
                                    }
                                    else -> sReader.skipField(sWire)
                                }
                            }
                            profile.servers.add(srv)
                        }
                        pField == 4 && pWire == 0 -> profile.mtu = pReader.readVarint().toInt()
                        pField == 5 && pWire == 2 -> {
                            val mReader = pReader.readBytes()
                            while (mReader.hasRemaining()) {
                                val mTag = mReader.readVarint()
                                val mField = (mTag ushr 3).toInt()
                                val mWire = (mTag and 0x07L).toInt()
                                require(mField > 0) { "Invalid Mieru MultiplexingConfig field" }
                                if (mField == 1 && mWire == 0) {
                                    profile.multiplexingLevel = mReader.readVarint().toInt()
                                } else {
                                    mReader.skipField(mWire)
                                }
                            }
                        }
                        pField == 6 && pWire == 0 -> profile.handshakeMode = pReader.readVarint().toInt()
                        else -> pReader.skipField(pWire)
                    }
                }
                profiles.add(profile)
            }
            fieldNum == 2 && wireType == 2 -> activeProfile = root.readUtf8().trim()
            else -> root.skipField(wireType)
        }
    }

    require(profiles.isNotEmpty()) { "Mieru protobuf config contains no client profiles" }
    val selectedProfiles = if (activeProfile.isNotEmpty()) {
        profiles.filter { it.profileName == activeProfile }.ifEmpty { profiles }
    } else {
        profiles
    }

    val beans = ArrayList<MieruBean>()
    for (p in selectedProfiles) {
        require(p.userName.isNotBlank() && p.password.isNotBlank()) {
            "Mieru protobuf profile requires non-empty username and plaintext password"
        }
        require(p.password.toByteArray(Charsets.UTF_8).size <= 64) {
            "Mieru password exceeds 64 bytes"
        }
        require(p.servers.isNotEmpty()) {
            "Mieru protobuf profile contains no server endpoints"
        }
        val muxStr = when (p.multiplexingLevel) {
            1 -> "MULTIPLEXING_OFF"
            2 -> "MULTIPLEXING_LOW"
            3 -> "MULTIPLEXING_MIDDLE"
            4 -> "MULTIPLEXING_HIGH"
            else -> ""
        }
        val hsStr = when (p.handshakeMode) {
            1 -> "HANDSHAKE_STANDARD"
            2 -> "HANDSHAKE_NO_WAIT"
            else -> ""
        }
        val effectiveMtu = if (p.mtu in 1280..1500) p.mtu else 1400
        val baseTitle = fragment.ifEmpty { p.profileName }

        val totalBindings = p.servers.sumOf { it.portBindings.size }
        require(totalBindings > 0) { "Mieru protobuf server endpoint has no port bindings" }

        for (srv in p.servers) {
            val cleanHost = srv.domainName.ifBlank { srv.ipAddress }.trim().removeSurrounding("[", "]")
            require(cleanHost.isNotEmpty()) { "Mieru protobuf server endpoint has empty address" }
            require(srv.portBindings.isNotEmpty()) { "Mieru protobuf server endpoint has no port bindings" }
            for (b in srv.portBindings) {
                val protoStr = if (b.protocol == 1) "UDP" else "TCP"
                val normRange = if (b.portRange.isNotEmpty()) normalizeMieruPortRange(b.portRange) else ""
                val singlePort = if (normRange.isNotEmpty()) {
                    normRange.substringBefore('-').toInt()
                } else {
                    require(b.port in 1..65535) { "Invalid Mieru protobuf port: ${b.port}" }
                    b.port
                }
                val portLabel = normRange.ifEmpty { singlePort.toString() }
                val nodeName = when {
                    totalBindings > 1 && baseTitle.isNotEmpty() -> "$baseTitle:$portLabel/$protoStr"
                    totalBindings > 1 -> "$cleanHost:$portLabel/$protoStr"
                    else -> baseTitle
                }
                beans.add(MieruBean().apply {
                    serverAddress = cleanHost
                    serverPort = singlePort
                    username = p.userName
                    password = p.password
                    name = nodeName
                    protocol = protoStr
                    mtu = effectiveMtu
                    portRange = normRange
                    multiplexing = muxStr
                    handshakeMode = hsStr
                    trafficPattern = ""
                })
            }
        }
    }
    require(beans.isNotEmpty()) { "Mieru protobuf link produced no valid endpoints" }
    return beans
}

/**
 * Parses a `mierus://` (upstream/mihomo simple format, including multi-port bindings),
 * upstream `mieru://<base64 ClientConfig protobuf>`, or legacy `mieru://user:pass@host...`
 * share link into one or more [MieruBean] instances.
 */
fun parseMieruLinks(url: String): List<MieruBean> {
    val trimmed = url.trim()
    require(MIERU_SCHEME_REGEX.containsMatchIn(trimmed)) {
        "invalid mieru link ${url.redactLink()}"
    }
    if (trimmed.startsWith("mieru://", ignoreCase = true) &&
        '@' !in trimmed.substringAfter("://").substringBefore('#').substringBefore('?')
    ) {
        return parseMieruBase64ProtobufLink(trimmed)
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

    if (link.username.isBlank() || link.password.isBlank()) {
        throw IllegalArgumentException(
            "Mieru link requires username and password"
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
