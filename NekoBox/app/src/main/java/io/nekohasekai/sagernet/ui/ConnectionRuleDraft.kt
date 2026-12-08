package io.nekohasekai.sagernet.ui

import com.google.common.net.InetAddresses
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.database.RuleEntity
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.IDN
import java.net.Proxy
import java.net.URL

internal data class ConnectionRuleDraft(
    val domain: String?,
    val ip: String?,
    val port: Int,
) {
    val displayName: String
        get() = domain ?: requireNotNull(ip).let { if (':' in it) "[$it]" else it }

    /**
     * Prefills a [RuleEntity] draft without combining `domains` with `ip` or `port`.
     *
     * WHY: In `sing-box`, setting `domains` alongside `ip` or `port` requires all conditions to
     * match (AND semantics) and disables DNS rule mirroring (`hasNonDnsConditions = true` in
     * `ConfigBuilder`), breaking FakeIP / direct DNS routing as well as alternate ports or
     * multi-IP CDNs for that domain. Only pure-IP drafts prefill `ip` and `port` by default.
     */
    fun toRuleEntity(): RuleEntity = RuleEntity().apply {
        name = displayName
        if (domain != null) {
            domains = "full:$domain"
            ip = ""
            port = ""
        } else {
            domains = ""
            ip = this@ConnectionRuleDraft.ip?.let { if (':' in it) "$it/128" else "$it/32" }.orEmpty()
            port = if (this@ConnectionRuleDraft.port > 0) this@ConnectionRuleDraft.port.toString() else ""
        }
    }

    companion object {
        private val domainLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")

        fun fromTarget(host: String?, address: String?, port: Int): ConnectionRuleDraft? {
            if (port !in 1..65535) return null
            val hostname = host?.trim()?.trimEnd('.')?.takeIf { it.length in 1..253 }
            val domain = hostname?.takeUnless(InetAddresses::isInetAddress)?.let {
                runCatching { IDN.toASCII(it, IDN.USE_STD3_ASCII_RULES) }.getOrNull()
            }?.takeIf { it.length <= 253 && it.split('.').all(domainLabel::matches) }
            if (domain != null) return ConnectionRuleDraft(domain.lowercase(), null, port)

            val ip = sequenceOf(address, hostname).mapNotNull { it?.trim()?.removeSurrounding("[", "]") }
                .firstOrNull(InetAddresses::isInetAddress) ?: return null
            val normalized = InetAddresses.toAddrString(InetAddresses.forString(ip))
            return ConnectionRuleDraft(null, normalized, port)
        }
    }
}

internal data class PostRuleSaveUiAction(
    val notifyRequiresRuleMode: Boolean,
    val promptServiceReload: Boolean,
)

internal fun evaluatePostRuleSaveAction(
    routeMode: Int,
    canStopService: Boolean,
): PostRuleSaveUiAction = PostRuleSaveUiAction(
    notifyRequiresRuleMode = routeMode != 0,
    promptServiceReload = canStopService,
)

internal fun parseConnectionRuleDrafts(json: String): List<ConnectionRuleDraft> {
    val snapshot = JsonParser.parseString(json)
    if (!snapshot.isJsonObject) throw IOException("Invalid connection snapshot")
    val connections = snapshot.asJsonObject.get("connections")
    if (connections == null || connections.isJsonNull) return emptyList()
    if (!connections.isJsonArray) throw IOException("Invalid connection list")
    return connections.asJsonArray.asSequence().mapNotNull { entry ->
        if (!entry.isJsonObject) return@mapNotNull null
        val metadata = entry.asJsonObject.get("metadata")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return@mapNotNull null
        val port = metadata.get("destinationPort").textOrNull()?.toIntOrNull()
            ?: return@mapNotNull null
        ConnectionRuleDraft.fromTarget(
            metadata.get("host").textOrNull(), metadata.get("destinationIP").textOrNull(), port,
        )
    }.distinct().take(48).toList()
}

private fun JsonElement?.textOrNull(): String? = this?.takeIf { it.isJsonPrimitive }?.asString

internal fun fetchConnectionRuleDrafts(secret: String): List<ConnectionRuleDraft> {
    val connection = URL("$LOCAL_DASHBOARD_BASE_URL/connections").openConnection(Proxy.NO_PROXY) as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 1_000
        connection.readTimeout = 2_000
        connection.setRequestProperty("Authorization", "Bearer $secret")
        if (connection.responseCode != HttpURLConnection.HTTP_OK) {
            throw IOException("Local connection snapshot unavailable")
        }
        val body = connection.inputStream.use { input ->
            val buffer = ByteArray(8192)
            val bytes = ByteArrayOutputStream()
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                if (bytes.size() + count > 1024 * 1024) throw IOException("Connection snapshot too large")
                bytes.write(buffer, 0, count)
            }
            bytes.toString(Charsets.UTF_8.name())
        }
        return parseConnectionRuleDrafts(body)
    } finally {
        connection.disconnect()
    }
}
