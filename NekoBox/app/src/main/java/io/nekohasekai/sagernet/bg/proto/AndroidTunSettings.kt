package io.nekohasekai.sagernet.bg.proto

import com.google.gson.JsonArray
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.IPv6Mode
import io.nekohasekai.sagernet.bg.VpnService

/** One immutable snapshot for the native stack and Android VPN builder. */
internal data class AndroidTunSettings(val mtu: Int, val ipv6Mode: Int) {
    fun align(config: String): String {
        val root = JsonParser.parseString(config).takeIf { it.isJsonObject }?.asJsonObject ?: return config
        val inbounds = root.get("inbounds")?.takeIf { it.isJsonArray } ?: return config
        var changed = false
        for (entry in inbounds.asJsonArray) {
            if (!entry.isJsonObject) continue
            val inbound = entry.asJsonObject
            if (inbound.get("type")?.takeIf { it.isJsonPrimitive }?.asString != "tun") continue
            inbound.addProperty("mtu", mtu)
            inbound.remove("inet4_address")
            inbound.remove("inet6_address")
            inbound.add("address", JsonArray().apply {
                if (ipv6Mode != IPv6Mode.ONLY) add(VpnService.PRIVATE_VLAN4_CLIENT + "/30")
                if (ipv6Mode != IPv6Mode.DISABLE) add(VpnService.PRIVATE_VLAN6_CLIENT + "/126")
            })
            changed = true
        }
        return if (changed) root.toString() else config
    }
}
