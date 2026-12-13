package io.nekohasekai.sagernet.fmt.mieru

import com.google.gson.Gson
import io.nekohasekai.sagernet.fmt.LOCALHOST

// A mapped inbound has one destination. Keep range selection, custom transports
// and advanced overrides on the embedded client where they can be preserved.
internal fun MieruBean.supportsStandaloneClient(): Boolean =
    portRange.isNullOrBlank() && trafficPattern.isNullOrBlank() &&
        customOutboundJson.isNullOrBlank() && customConfigJson.isNullOrBlank() &&
        protocol.orEmpty().trim().uppercase() in setOf("TCP", "UDP") &&
        !username.isNullOrEmpty() && !password.isNullOrEmpty()

internal fun MieruBean.processConfig(port: Int, mappingPort: Int, localPassword: String): String {
    require(supportsStandaloneClient())
    require(port in 1..65535 && mappingPort in 1..65535 && port != mappingPort)
    require(localPassword.isNotBlank())
    val node = buildSingBoxOutboundMieruBean(this)
    val profile = mutableMapOf<String, Any>(
        "profileName" to "default",
        "user" to mapOf("name" to node.username, "password" to node.password),
        "servers" to listOf(mapOf(
            "ipAddress" to LOCALHOST,
            "portBindings" to listOf(mapOf("port" to mappingPort, "protocol" to node.transport))
        )),
        "mtu" to (node.mtu ?: 1400),
        // Match Husi's standard handshake for both transports (enfein/mieru#254).
        "handshakeMode" to "HANDSHAKE_STANDARD",
    )
    node.multiplexing?.let { profile["multiplexing"] = mapOf("level" to it) }
    return Gson().toJson(mapOf(
        "activeProfile" to "default",
        "profiles" to listOf(profile),
        "socks5Port" to port,
        "socks5ListenLAN" to false,
        "socks5Authentication" to listOf(mapOf("user" to "local", "password" to localPassword)),
        "loggingLevel" to "WARN",
        "advancedSettings" to mapOf("noCheckUpdate" to true),
    ))
}
