package io.nekohasekai.sagernet.ktx

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.Serializable
import io.nekohasekai.sagernet.fmt.http.parseHttp
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.naive.parseNaive
import io.nekohasekai.sagernet.fmt.parseUniversal
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.socks.parseSOCKS
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.tuic.parseTuic
import io.nekohasekai.sagernet.fmt.juicity.parseJuicity
import io.nekohasekai.sagernet.fmt.masque.parseMasque
import io.nekohasekai.sagernet.fmt.mieru.parseMieruLinks
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGo
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.fmt.wireguard.parseWireGuardLink
import moe.matsuri.nb4a.proxy.anytls.parseAnytls
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.Util
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// JSON & Base64

fun JSONObject.toStringPretty(): String {
    return gson.toJson(JsonParser.parseString(this.toString()))
}

inline fun <reified T : Any> JSONArray.filterIsInstance(): List<T> {
    val list = mutableListOf<T>()
    for (i in 0 until this.length()) {
        if (this[i] is T) list.add(this[i] as T)
    }
    return list
}

inline fun JSONArray.forEach(action: (Int, Any) -> Unit) {
    for (i in 0 until this.length()) {
        action(i, this[i])
    }
}

inline fun JSONObject.forEach(action: (String, Any) -> Unit) {
    for (k in this.keys()) {
        action(k, this.get(k))
    }
}

fun isJsonObjectValid(j: Any): Boolean {
    if (j is JSONObject) return true
    if (j is JSONArray) return true
    if (j !is String) return false
    try {
        JSONObject(j)
    } catch (ex: JSONException) {
        try {
            JSONArray(j)
        } catch (ex1: JSONException) {
            return false
        }
    }
    return true
}

// wtf hutool
fun JSONObject.getStr(name: String): String? {
    val obj = this.opt(name) ?: return null
    if (obj is String) {
        if (obj.isBlank()) {
            return null
        }
        return obj
    } else {
        return null
    }
}

fun JSONObject.getBool(name: String): Boolean? {
    return try {
        getBoolean(name)
    } catch (ignored: Exception) {
        null
    }
}


// 重名了喵
fun JSONObject.getIntNya(name: String): Int? {
    return try {
        getInt(name)
    } catch (ignored: Exception) {
        null
    }
}


fun String.decodeBase64UrlSafe(): String {
    return String(Util.b64Decode(this))
}

fun String.redactLink(): String {
    val trimmed = trim()
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) return "<redacted>"
    val scheme = trimmed.substring(0, schemeEnd)
    val authority = trimmed.substring(schemeEnd + 3)
        .substringBefore('#')
        .substringBefore('?')
        .substringBefore('/')
    val atIndex = authority.lastIndexOf('@')
    return if (atIndex >= 0 && atIndex + 1 < authority.length) {
        "$scheme://<redacted>@${authority.substring(atIndex + 1)}"
    } else {
        "$scheme://<redacted>"
    }
}

// Sub

class SubscriptionFoundException(val link: String) : RuntimeException()

class SubscriptionParseException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

private val PROXY_SCHEME_PREFIX = Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE)
private val VALID_URI_CONTINUATION = Regex("^[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+$")
private val MULTI_URI_SPLIT_REGEX = Regex("""\s+(?=[a-zA-Z][a-zA-Z0-9+.-]*://)""")

private val RECOGNIZED_SUBSCRIPTION_PROXY_SCHEMES = setOf(
    "sn",
    "socks",
    "socks4",
    "socks4a",
    "socks5",
    "vmess",
    "vless",
    "trojan",
    "trojan-go",
    "ss",
    "naive+https",
    "naive+quic",
    "hysteria",
    "hysteria2",
    "hy2",
    "tuic",
    "masque",
    "juicity",
    "anytls",
    "snell",
    "mieru",
    "mierus",
    "wg",
    "wireguard",
)

private val KNOWN_UNSUPPORTED_URI_SCHEMES = setOf(
    "ssr",
    "brook",
)

internal fun isIgnoredSubscriptionMetadataLine(rawLine: String): Boolean {
    val trimmed = rawLine.trim()
    if (trimmed.isEmpty()) return true
    if (trimmed.startsWith("#") || trimmed.startsWith("//") || trimmed.startsWith(";")) return true
    val upper = trimmed.uppercase()
    return upper.startsWith("STATUS=") ||
        upper.startsWith("REMARKS=") ||
        upper.startsWith("SUBSCRIBED=") ||
        upper.startsWith("EXPIRE=")
}

internal fun hasExplicitProxyPortOrCredentials(rawUri: String): Boolean {
    val trimmed = rawUri.trim()
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) return false
    val authority = trimmed.substring(schemeEnd + 3)
        .substringBefore('#')
        .substringBefore('?')
        .substringBefore('/')
    if (authority.isEmpty()) return false
    val atIdx = authority.lastIndexOf('@')
    if (atIdx > 0) return true
    val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
    val portPart = if (hostPort.startsWith("[")) {
        hostPort.substringAfter(']', "").removePrefix(":")
    } else {
        hostPort.substringAfter(':', "")
    }
    return portPart.isNotEmpty()
}

internal fun isRecognizedSubscriptionProxyUri(candidate: String): Boolean {
    val trimmed = candidate.trim()
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) return false
    val lower = trimmed.lowercase()
    if (lower.startsWith("clash://install-config?") || lower.startsWith("sn://subscription?")) {
        return false
    }
    val scheme = lower.substring(0, schemeEnd)
    if (scheme == "http" || scheme == "https") {
        return hasExplicitProxyPortOrCredentials(trimmed)
    }
    return scheme in RECOGNIZED_SUBSCRIPTION_PROXY_SCHEMES || scheme.startsWith("naive+")
}

/**
 * Stitches terminal-wrapped continuation lines back onto a preceding proxy URI (for example
 * a long `vless://...&pbk=...\n&flow=...&sni=...#name` copied from a narrow phone terminal)
 * and unescapes HTML `&amp;` in query strings.
 */
internal fun joinWrappedProxyLines(text: String): List<String> {
    val merged = ArrayList<String>()
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val prev = merged.lastOrNull()
        val isContinuation = prev != null &&
            PROXY_SCHEME_PREFIX.containsMatchIn(prev) &&
            !PROXY_SCHEME_PREFIX.containsMatchIn(line) &&
            !line.any { it.isWhitespace() } &&
            (
                line.startsWith("&") ||
                    line.startsWith("?") ||
                    (line.startsWith("#") && '#' !in prev) ||
                    ('?' in prev && '#' !in prev && VALID_URI_CONTINUATION.matches(line))
                )
        if (isContinuation) {
            merged[merged.lastIndex] = prev + line
        } else {
            merged.add(line)
        }
    }
    return merged.map { candidate ->
        if (PROXY_SCHEME_PREFIX.containsMatchIn(candidate) && candidate.contains("&amp;", ignoreCase = true)) {
            candidate.replace("&amp;", "&", ignoreCase = true)
        } else {
            candidate
        }
    }
}

suspend fun parseProxies(text: String, forSubscription: Boolean = false): List<AbstractBean> {
    val linksByLine = joinWrappedProxyLines(text)
    var pendingSubscriptionLink: String? = null

    fun String.normalizeSchemePrefix(): String {
        val idx = indexOf("://")
        return if (idx > 0) substring(0, idx).lowercase() + substring(idx) else this
    }

    fun String.parseLink(
        entities: ArrayList<AbstractBean>,
        allowHttpSubscription: Boolean,
        strictSubscription: Boolean = false,
    ) {
        val normalized = normalizeSchemePrefix()
        if (!forSubscription && (normalized.startsWith("clash://install-config?") || normalized.startsWith("sn://subscription?"))) {
            throw SubscriptionFoundException(normalized)
        }

        var failure: Throwable? = null
        val beforeSize = entities.size
        val lower = normalized.lowercase()
        val scheme = lower.substringBefore("://", "")
        if (scheme in KNOWN_UNSUPPORTED_URI_SCHEMES) {
            Logs.d("Skipping unsupported proxy URI scheme: $scheme")
            return
        }
        if (lower.startsWith("sn://")) {
            Logs.d("Try parse universal link")
            runCatching {
                entities.add(parseUniversal(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("socks://") || lower.startsWith("socks4://") || lower.startsWith("socks4a://") || lower.startsWith(
                "socks5://"
            )
        ) {
            Logs.d("Try parse socks link")
            runCatching {
                entities.add(parseSOCKS(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("http://") || lower.startsWith("https://")) {
            // In subscription payloads, never treat a bare webpage URL (e.g. https://example.com
            // inside an HTTP 200 maintenance page) as an HTTP proxy node unless it declares an
            // explicit proxy port or credentials.
            if (forSubscription && !hasExplicitProxyPortOrCredentials(normalized)) {
                return
            }
            Logs.d("Try parse http link")
            runCatching {
                entities.add(parseHttp(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
                if (!forSubscription && allowHttpSubscription && pendingSubscriptionLink == null) {
                    pendingSubscriptionLink = HttpUrl.Builder()
                        .scheme("https")
                        .host("install-config")
                        .addQueryParameter("url", normalized)
                        .build()
                        .toString()
                        .replaceFirst("https://", "clash://")
                }
            }
        } else if (lower.startsWith("vmess://")) {
            Logs.d("Try parse v2ray link")
            runCatching {
                entities.add(parseV2Ray(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("vless://")) {
            Logs.d("Try parse vless link")
            runCatching {
                entities.add(parseV2Ray(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("trojan://")) {
            Logs.d("Try parse trojan link")
            runCatching {
                entities.add(parseTrojan(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("trojan-go://")) {
            Logs.d("Try parse trojan-go link")
            runCatching {
                entities.add(parseTrojanGo(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("ss://")) {
            Logs.d("Try parse shadowsocks link")
            runCatching {
                entities.add(parseShadowsocks(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("naive+")) {
            Logs.d("Try parse naive link")
            runCatching {
                entities.add(parseNaive(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("hysteria://")) {
            Logs.d("Try parse hysteria1 link")
            runCatching {
                entities.add(parseHysteria1(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("hysteria2://") || lower.startsWith("hy2://")) {
            Logs.d("Try parse hysteria2 link")
            runCatching {
                entities.add(parseHysteria2(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("tuic://")) {
            Logs.d("Try parse TUIC link")
            runCatching {
                entities.add(parseTuic(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("masque://")) {
            Logs.d("Try parse MASQUE link")
            runCatching {
                entities.add(parseMasque(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("juicity://")) {
            Logs.d("Try parse Juicity link")
            runCatching {
                entities.add(parseJuicity(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("anytls://")) {
            Logs.d("Try parse anytls link")
            runCatching {
                entities.add(parseAnytls(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("snell://")) {
            Logs.d("Try parse snell link")
            runCatching {
                entities.add(moe.matsuri.nb4a.proxy.snell.parseSnell(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("mieru://") || lower.startsWith("mierus://")) {
            Logs.d("Try parse mieru link")
            runCatching {
                entities.addAll(parseMieruLinks(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        } else if (lower.startsWith("wg://") || lower.startsWith("wireguard://")) {
            Logs.d("Try parse wireguard link")
            runCatching {
                entities.add(parseWireGuardLink(normalized))
            }.onFailure {
                failure = it
                Logs.w(it)
            }
        }

        if (strictSubscription && isRecognizedSubscriptionProxyUri(this)) {
            if (failure != null || entities.size == beforeSize) {
                throw SubscriptionParseException(
                    "Corrupt or unsupported proxy entry in subscription: ${redactLink()}",
                )
            }
        }
    }

    if (forSubscription) {
        val strictEntities = ArrayList<AbstractBean>()
        for (line in linksByLine) {
            if (isIgnoredSubscriptionMetadataLine(line)) continue
            val candidates = MULTI_URI_SPLIT_REGEX.split(line)
            for (candidate in candidates) {
                val trimmed = candidate.trim()
                if (trimmed.isEmpty() || isIgnoredSubscriptionMetadataLine(trimmed)) continue
                trimmed.parseLink(
                    entities = strictEntities,
                    allowHttpSubscription = false,
                    strictSubscription = true,
                )
            }
        }
        strictEntities.forEach { it.initializeDefaultValues() }
        return strictEntities
    }

    val links = linksByLine.flatMap { it.split(' ') }.filter { it.isNotEmpty() }
    val entities = ArrayList<AbstractBean>()
    val entitiesByLine = ArrayList<AbstractBean>()

    for (link in links) {
        link.parseLink(entities, allowHttpSubscription = false)
    }
    for (link in linksByLine) {
        link.parseLink(entitiesByLine, allowHttpSubscription = true)
    }
    if (entities.onEach { it.initializeDefaultValues() }.size == entitiesByLine.onEach { it.initializeDefaultValues() }.size) run test@{
        entities.forEachIndexed { index, bean ->
            val lineBean = entitiesByLine[index]
            if (bean == lineBean && bean.displayName() != lineBean.displayName()) {
                return@test
            }
        }
    }
    val result = if (entities.size > entitiesByLine.size) entities else entitiesByLine
    if (!forSubscription && result.isEmpty() && pendingSubscriptionLink != null) {
        throw SubscriptionFoundException(pendingSubscriptionLink!!)
    }
    return result
}

fun <T : Serializable> T.applyDefaultValues(): T {
    initializeDefaultValues()
    return this
}