package io.nekohasekai.sagernet.bg.proto

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.fmt.ConfigBuildResult
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity

// The standard Mieru handshake alone allows ten seconds for a reply.
internal const val MIERU_URL_TEST_MS = 15000

// Use the built graph, including front/landing hops and raw JSON profiles.
internal fun ConfigBuildResult.testBudget(profileId: Long, fallback: Int): Int {
    val tag = profileTagMap[profileId] ?: "proxy"
    if (trafficMap[tag]?.any { it.mieruBean != null } == true) return MIERU_URL_TEST_MS
    return if (usesMieru(config, tag)) MIERU_URL_TEST_MS else fallback
}

internal fun usesMieru(config: String, tag: String): Boolean = runCatching {
    val root = JsonParser.parseString(config).asJsonObject
    if (root.get("type")?.asString == "mieru") return@runCatching true
    val nodes = root.getAsJsonArray("outbounds") ?: return@runCatching false
    val byTag = nodes.filter { it.isJsonObject }.map { it.asJsonObject }
        .associateBy { it.get("tag")?.asString.orEmpty() }
    val pending = ArrayDeque<String>()
    val seen = mutableSetOf<String>()
    pending.add(if (tag in byTag) tag else byTag.keys.firstOrNull() ?: return@runCatching false)
    while (pending.isNotEmpty()) {
        val next = pending.removeFirst()
        if (!seen.add(next)) continue
        val node = byTag[next] ?: continue
        if (node.get("type")?.asString == "mieru") return@runCatching true
        node.get("detour")?.asString?.let { pending.add(it) }
        node.getAsJsonArray("outbounds")?.forEach { pending.add(it.asString) }
    }
    false
}.getOrDefault(false)

class UrlTest {

    val link = DataStore.connectionTestURL
    // 组内多端点 DNS 需要先做一次解析，留给握手的时间不能太紧。
    private val timeout = 8000

    suspend fun doTest(profile: ProxyEntity): Int {
        return TestInstance(profile, link, timeout).doTest()
    }

}