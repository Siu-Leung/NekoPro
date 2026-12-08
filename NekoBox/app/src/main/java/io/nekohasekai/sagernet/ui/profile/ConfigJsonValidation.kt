package io.nekohasekai.sagernet.ui.profile

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader

internal data class ConfigSyntaxError(val line: Int, val column: Int)

internal class ConfigJsonValidation private constructor(
    val config: JsonObject?,
    val syntaxError: ConfigSyntaxError?,
) {
    companion object {
        private val location = Regex("line (\\d+) column (\\d+)")

        fun parse(text: String): ConfigJsonValidation {
            return try {
                JsonReader(StringReader(text)).use { reader ->
                    reader.strictness = Strictness.STRICT
                    val parsed = JsonParser.parseReader(reader)
                    if (!parsed.isJsonObject || reader.peek() != JsonToken.END_DOCUMENT) {
                        ConfigJsonValidation(null, locate(reader.toString()))
                    } else {
                        ConfigJsonValidation(parsed.asJsonObject, null)
                    }
                }
            } catch (e: Exception) {
                ConfigJsonValidation(null, locate(e.message.orEmpty()))
            }
        }

        private fun locate(message: String): ConfigSyntaxError {
            val match = location.find(message)
            return ConfigSyntaxError(
                match?.groupValues?.get(1)?.toIntOrNull() ?: 1,
                match?.groupValues?.get(2)?.toIntOrNull() ?: 1,
            )
        }
    }
}

// Only inspect fields that reference an outbound in the sing-box schema. A custom
// override can refer to tags from the generated config, so these findings are warnings.
internal fun firstUnknownOutbound(config: JsonObject): String? {
    if (!config.has("outbounds") && !config.has("endpoints")) return null
    val tags = setOf("outbounds", "endpoints").flatMap { section ->
        config.get(section).asArrayOrEmpty().mapNotNull { entry ->
            entry.objectOrNull()?.get("tag").stringOrNull()
        }
    }.toSet()
    fun missing(tag: JsonElement?): Boolean = tag.stringOrNull()?.let { it.isNotBlank() && it !in tags } ?: false

    for (section in listOf("outbounds", "endpoints")) {
        for ((index, entry) in config.get(section).asArrayOrEmpty().withIndex()) {
            val item = entry.objectOrNull() ?: continue
            if (missing(item.get("detour"))) return "$section[$index].detour"
            if (item.get("type").stringOrNull() in setOf("selector", "urltest")) {
                for ((i, tag) in item.get("outbounds").asArrayOrEmpty().withIndex()) {
                    if (missing(tag)) return "$section[$index].outbounds[$i]"
                }
            }
        }
    }

    val route = config.get("route").objectOrNull() ?: return null
    if (missing(route.get("final"))) return "route.final"
    val rules = ArrayDeque<Pair<String, JsonElement>>()
    route.get("rules").asArrayOrEmpty().forEachIndexed { i, rule -> rules.addLast("route.rules[$i]" to rule) }
    while (rules.isNotEmpty()) {
        val (path, rule) = rules.removeFirst()
        val item = rule.objectOrNull() ?: continue
        if (missing(item.get("outbound"))) return "$path.outbound"
        item.get("rules").asArrayOrEmpty().forEachIndexed { i, nested ->
            rules.addLast("$path.rules[$i]" to nested)
        }
    }
    return null
}

private fun JsonElement?.stringOrNull() =
    this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
private fun JsonElement?.objectOrNull() = this?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonElement?.asArrayOrEmpty(): Iterable<JsonElement> =
    this?.takeIf { it.isJsonArray }?.asJsonArray ?: emptyList()
