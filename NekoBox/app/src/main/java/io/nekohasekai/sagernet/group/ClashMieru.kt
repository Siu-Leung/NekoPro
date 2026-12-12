package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.fmt.mieru.MieruBean
import io.nekohasekai.sagernet.fmt.mieru.normalizeMieruHandshakeMode
import io.nekohasekai.sagernet.fmt.mieru.normalizeMieruMultiplexing
import io.nekohasekai.sagernet.fmt.mieru.normalizeMieruPortRange
import io.nekohasekai.sagernet.ktx.app

// Bound one-to-many expansion, not the number of ports covered by a single range.
private const val MAX_MIERU_BINDINGS = 256

internal class InvalidMieruPortsException : IllegalArgumentException(
    "Invalid Mieru port list. Specify up to $MAX_MIERU_BINDINGS ports or ranges (1-65535)."
) {
    override fun getLocalizedMessage(): String =
        app.getString(R.string.mieru_invalid_ports, MAX_MIERU_BINDINGS)
}

private fun mieruBindings(proxy: Map<*, *>): Set<String> {
    val bindings = linkedSetOf<String>()
    fun range(token: String): String = try {
        normalizeMieruPortRange(token)
    } catch (_: IllegalArgumentException) {
        // Do not display arbitrary YAML values in the error.
        throw InvalidMieruPortsException()
    }
    fun add(value: Any?) {
        if (value !is String && value !is Number) throw InvalidMieruPortsException()
        for (item in value.toString().splitToSequence(',')) {
            val token = item.trim()
            val binding = if ('-' in token || ':' in token) {
                range(token)
            } else {
                token.toIntOrNull()?.takeIf { it in 1..65535 }?.toString()
                    ?: throw InvalidMieruPortsException()
            }
            bindings.add(binding)
            if (bindings.size > MAX_MIERU_BINDINGS) throw InvalidMieruPortsException()
        }
    }

    // As in the outbound builder, an explicit range takes precedence over its display port.
    val explicitRange = (proxy["port-range"] ?: proxy["port_range"])?.toString()?.trim()
    val port = proxy["port"]
    if (!explicitRange.isNullOrEmpty()) {
        bindings.add(range(explicitRange))
    } else if (port != null && port.toString().trim() != "0") {
        add(port)
    }
    when (val ports = proxy["ports"]) {
        null -> Unit
        is List<*> -> ports.forEach(::add)
        else -> add(ports)
    }
    if (bindings.isEmpty()) throw InvalidMieruPortsException()
    return bindings
}

/** One native outbound accepts one port OR one range. Keep ranges intact, as for mierus://. */
internal fun parseClashMieru(proxy: Map<*, *>, reservedNames: MutableSet<String>): List<MieruBean> {
    val server = proxy["server"]?.toString()?.trim()?.removeSurrounding("[", "]")
    val user = proxy["username"]?.toString()
    val pass = proxy["password"]?.toString()
    if (server.isNullOrBlank() || user.isNullOrBlank() || pass.isNullOrBlank()) return emptyList()
    val sourceName = proxy["name"]?.toString()
    val transport = proxy["transport"]?.toString()?.trim()?.uppercase() ?: "TCP"
    val baseName = sourceName?.ifBlank { server } ?: server
    fun bindingName(binding: String): String {
        val base = "$baseName:$binding/$transport"
        var candidate = base
        var n = 1
        while (!reservedNames.add(candidate)) candidate = "$base (${n++})"
        return candidate
    }
    return mieruBindings(proxy).mapIndexed { index, binding ->
        MieruBean().apply {
            serverAddress = server
            serverPort = binding.substringBefore('-').toInt()
            portRange = if ('-' in binding) binding else ""
            // Refresh matches existing rows by name: do not rename the original first binding.
            name = if (index == 0) sourceName else bindingName(binding)
            protocol = transport
            username = user
            password = pass
            mtu = (proxy["mtu"]?.toString()?.toIntOrNull() ?: 1400).coerceIn(1280, 1500)
            multiplexing = normalizeMieruMultiplexing(proxy["multiplexing"]?.toString())
            handshakeMode = normalizeMieruHandshakeMode((proxy["handshake-mode"] ?: proxy["handshake_mode"])?.toString())
            trafficPattern = (proxy["traffic-pattern"] ?: proxy["traffic_pattern"])?.toString()?.trim()
        }
    }
}
