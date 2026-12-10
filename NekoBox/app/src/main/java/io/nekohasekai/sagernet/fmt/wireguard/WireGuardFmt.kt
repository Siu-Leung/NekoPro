package io.nekohasekai.sagernet.fmt.wireguard

import com.google.common.net.InetAddresses
import io.nekohasekai.sagernet.ktx.redactLink
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val MAX_KEEPALIVE_SECONDS = 65535
private val WIREGUARD_SCHEME_REGEX = Regex("^(?:wireguard|wg)://", RegexOption.IGNORE_CASE)

fun parseWireGuardLink(url: String): WireGuardBean {
    val trimmed = url.trim()
    require(WIREGUARD_SCHEME_REGEX.containsMatchIn(trimmed)) {
        "invalid wireguard link ${url.redactLink()}"
    }
    val afterScheme = trimmed.substringAfter("://")
    val queryOrFragIdx = afterScheme.indexOfAny(charArrayOf('?', '#'))
    val authoritySection = if (queryOrFragIdx >= 0) afterScheme.substring(0, queryOrFragIdx) else afterScheme
    val restSection = if (queryOrFragIdx >= 0) afterScheme.substring(queryOrFragIdx) else ""
    val atIdx = authoritySection.lastIndexOf('@')
    val safeAuthority = if (atIdx > 0) {
        authoritySection.substring(0, atIdx).replace("/", "%2F") + authoritySection.substring(atIdx)
    } else {
        authoritySection
    }
    val link = "https://$safeAuthority$restSection".toHttpUrlOrNull()
        ?: error("invalid wireguard link ${url.redactLink()}")

    val parsedPrivateKey = (
        link.queryParameter("privatekey")
            ?: link.queryParameter("private_key")
            ?: link.queryParameter("private-key")
            ?: link.username.takeIf { it.isNotBlank() }
        )?.trim()?.replace(' ', '+').orEmpty()
    require(parsedPrivateKey.isNotEmpty()) {
        "missing wireguard private key in ${url.redactLink()}"
    }

    val parsedPublicKey = (
        link.queryParameter("publickey")
            ?: link.queryParameter("public_key")
            ?: link.queryParameter("public-key")
            ?: link.queryParameter("pbk")
            ?: link.queryParameter("peer_public_key")
        )?.trim()?.replace(' ', '+').orEmpty()
    require(parsedPublicKey.isNotEmpty()) {
        "missing wireguard public key in ${url.redactLink()}"
    }

    val addrValues = buildList {
        (link.queryParameter("address")
            ?: link.queryParameter("ip")
            ?: link.queryParameter("local_address")
            ?: link.queryParameter("local-address"))
            ?.listByLineOrComma()
            ?.let { addAll(it) }
        (link.queryParameter("ipv6") ?: link.queryParameter("local_address_v6"))
            ?.listByLineOrComma()
            ?.let { addAll(it) }
    }.ifEmpty { listOf("10.0.0.2/32") }

    return WireGuardBean().apply {
        serverAddress = link.host.trim().removeSurrounding("[", "]")
        serverPort = link.port
        name = link.fragment ?: ""
        privateKey = parsedPrivateKey
        peerPublicKey = parsedPublicKey
        peerPreSharedKey = (
            link.queryParameter("presharedkey")
                ?: link.queryParameter("pre_shared_key")
                ?: link.queryParameter("pre-shared-key")
                ?: link.queryParameter("psk")
            )?.trim()?.replace(' ', '+').orEmpty()
        localAddress = normalizeWireGuardAddresses(addrValues.joinToString("\n")).joinToString("\n")
        reserved = link.queryParameter("reserved")?.trim()?.let { raw ->
            if (',' in raw) raw else raw.replace(' ', '+')
        }.orEmpty()
        mtu = link.queryParameter("mtu")?.trim()?.toIntOrNull()?.takeIf { it in 576..65535 } ?: 1420
        persistentKeepalive = (
            link.queryParameter("keepalive")
                ?: link.queryParameter("persistent_keepalive")
                ?: link.queryParameter("persistent-keepalive")
            )?.trim()?.toIntOrNull()?.takeIf { it in 1..MAX_KEEPALIVE_SECONDS } ?: 0
        val allowed = (
            link.queryParameter("allowedips")
                ?: link.queryParameter("allowed_ips")
                ?: link.queryParameter("allowed-ips")
            )?.trim().orEmpty()
        if (allowed.isNotEmpty()) {
            allowedIps = normalizeWireGuardAddresses(allowed).joinToString(",")
        }
    }
}

fun parseReservedBytes(anyStr: String): List<Int>? {
    val trimmed = anyStr.trim()
    if (trimmed.isEmpty()) return null
    val list = trimmed.listByLineOrComma()
    if (list.size == 3) {
        val parsed = ArrayList<Int>(3)
        var valid = true
        for (s in list) {
            val v = s.replace("[", "").replace("]", "").trim().toIntOrNull()
            if (v == null || v !in 0..255) {
                valid = false
                break
            }
            parsed.add(v)
        }
        if (valid) return parsed
    }
    return runCatching {
        val bytes = Util.b64Decode(trimmed)
        if (bytes.size == 3) bytes.map { it.toInt() and 0xFF } else null
    }.getOrNull()
}

/**
 * Validates and normalizes comma/newline-delimited WireGuard IP or CIDR entries.
 *
 * Bare IPs receive `/32` (IPv4) or `/128` (IPv6); explicit CIDRs are validated
 * against IPv4 (`0..32`) and IPv6 (`0..128`) prefix bounds.
 *
 * @throws IllegalArgumentException if any non-empty item is not a valid IP or CIDR.
 */
fun normalizeWireGuardAddresses(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return raw.listByLineOrComma().mapNotNull { item ->
        val addr = item.trim()
        if (addr.isEmpty()) return@mapNotNull null
        if (addr.contains('/')) {
            val slashIdx = addr.indexOf('/')
            val ipPart = addr.substring(0, slashIdx).trim().removeSurrounding("[", "]")
            val prefixStr = addr.substring(slashIdx + 1).trim()
            val prefix = prefixStr.toIntOrNull()
            require(InetAddresses.isInetAddress(ipPart) && prefix != null) {
                "Invalid WireGuard CIDR: '$addr'"
            }
            val maxPrefix = if (':' in ipPart) 128 else 32
            require(prefix in 0..maxPrefix) {
                "Invalid WireGuard CIDR prefix length in '$addr' (expected 0..$maxPrefix)"
            }
            "$ipPart/$prefix"
        } else {
            val ipPart = addr.removeSurrounding("[", "]")
            require(InetAddresses.isInetAddress(ipPart)) {
                "Invalid WireGuard IP address: '$addr'"
            }
            if (':' in ipPart) "$ipPart/128" else "$ipPart/32"
        }
    }
}

fun buildSingBoxEndpointWireGuardBean(bean: WireGuardBean): SingBoxOptions.Endpoint_WireGuardOptions {
    return SingBoxOptions.Endpoint_WireGuardOptions().apply {
        type = "wireguard"
        address = normalizeWireGuardAddresses(bean.localAddress)
        private_key = bean.privateKey
        mtu = bean.mtu
        peers = listOf(
            SingBoxOptions.WireGuardEndpointPeer().apply {
                address = bean.serverAddress
                port = bean.serverPort
                public_key = bean.peerPublicKey
                if (!bean.peerPreSharedKey.isNullOrBlank()) {
                    pre_shared_key = bean.peerPreSharedKey
                }
                allowed_ips = normalizeWireGuardAddresses(bean.allowedIps).ifEmpty {
                    listOf("0.0.0.0/0", "::/0")
                }
                val keepalive = bean.persistentKeepalive ?: 0
                if (keepalive in 1..MAX_KEEPALIVE_SECONDS) {
                    persistent_keepalive_interval = keepalive
                } else if (keepalive > MAX_KEEPALIVE_SECONDS) {
                    persistent_keepalive_interval = MAX_KEEPALIVE_SECONDS
                }
                val rawReserved = bean.reserved ?: ""
                if (rawReserved.isNotBlank()) {
                    reserved = parseReservedBytes(rawReserved)
                }
            }
        )
    }
}
