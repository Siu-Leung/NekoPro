package io.nekohasekai.sagernet.group

import android.annotation.SuppressLint
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.*
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1Json
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGo
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import io.nekohasekai.sagernet.fmt.juicity.normalizePinnedCertChainHash
import io.nekohasekai.sagernet.fmt.parseCertSha256PinListStrict
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.extractTlsSniHostFromAuthority
import io.nekohasekai.sagernet.fmt.v2ray.isCertSha256Fingerprint
import io.nekohasekai.sagernet.fmt.v2ray.stripPortFromHostAuthority
import io.nekohasekai.sagernet.fmt.v2ray.isTLS
import io.nekohasekai.sagernet.fmt.v2ray.normalizeUtlsFingerprint
import io.nekohasekai.sagernet.fmt.v2ray.normalizeVlessEncryption
import io.nekohasekai.sagernet.fmt.v2ray.setTLS
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.ktx.*
import libcore.Libcore
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.listByLineOrComma
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException
import androidx.core.net.toUri
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex

@Suppress("EXPERIMENTAL_API_USAGE")
object RawUpdater : GroupUpdater() {

    internal val commitCoordinator = SubscriptionCommitCoordinator()

    internal fun groupCommitMutex(groupId: Long): Mutex =
        commitCoordinator.groupCommitMutex(groupId)

    private const val CLASH_META_USER_AGENT = "clash-meta"
    private const val MAX_SUBSCRIPTION_BYTES = 8L * 1024 * 1024
    private const val MAX_YAML_ALIASES = 8
    private const val MAX_YAML_NESTING_DEPTH = 20
    private const val MAX_JSON_NESTING_DEPTH = 32
    private val EXCLUDED_SINGBOX_OUTBOUND_TYPES = setOf("dns", "block", "direct", "selector", "urltest", "tor", "tailscale")
    // Explicit allowlist of sing-box outbound/endpoint types permitted from untrusted
    // external/subscription imports. Excludes tor, tailscale, direct, block, dns, selector, urltest.
    private val ALLOWED_UNTRUSTED_SINGBOX_OUTBOUND_TYPES = setOf(
        "socks",
        "http",
        "shadowsocks",
        "vmess",
        "trojan",
        "ssh",
        "shadowtls",
        "vless",
        "vless_xhttp",
        "anytls",
        "snell",
        "masque",
        "mieru",
        "hysteria",
        "tuic",
        "hysteria2",
        "juicity",
        "wireguard",
        // Portable export-only endpoint: compiled out via no_tailscale and blocked at runtime
        // by checkAndroidEndpointSupport(..., forExport = false), while state_directory /
        // taildrop_directory are stripped below.
        "tailscale",
    )
    private val SUBSCRIPTION_STRIPPED_OUTBOUND_FIELDS = setOf(
        "detour",
        "domain_resolver",
        "bind_interface",
        "routing_mark",
        "inet4_bind_address",
        "inet6_bind_address",
        "netns",
        "stun_domain_resolver",
        "realm",
        "http_client",
    )
    // Local filesystem path/directory/exec options must NEVER be accepted from an untrusted
    // import: sing-box filemanager allows absolute paths and CWD is no_backup/
    // (where clash_api.secret lives). Matched after Go contextjson Unicode case-folding.
    private val SUBSCRIPTION_STRIPPED_FILE_PATH_FIELDS = setOf(
        "certificate_path",
        "certificate_directory_path",
        "client_certificate_path",
        "client_key_path",
        "certificate_authority_path",
        "key_path",
        "crl_path",
        "static_key_path",
        "secret_path",
        "private_key_path",
        "config_path",
        "config_file_path",
        "state_directory",
        "taildrop_directory",
        "data_directory",
        "cache_path",
        "cache_file",
        "executable_path",
        "extra_args",
        "torrc",
        "netns",
        "stun_domain_resolver",
        "mca_certificate_path",
        "mca_key_path",
        "initial_path",
        "mesh_psk_file",
        "protect_path",
        "pid_file",
        "wrapper_path",
    )
    private val SUBSCRIPTION_STRIPPED_KEY_SUFFIXES = listOf(
        "_directory",
        "_dir",
        "_file",
        "_file_path",
        "_key_path",
        "_cert_path",
        "_certificate_path",
        "_ca_path",
        "_exec_path",
        "_executable_path",
        "_config_path",
        "_cache_path",
    )

    // Matches Go sing/common/json contextjson.foldName (ASCII case folding + the only
    // two non-ASCII runes whose unicode.SimpleFold reaches ASCII a-z: U+212A Kelvin -> k,
    // U+017F long s -> s).
    internal fun foldGoJsonKey(key: String): String =
        key.lowercase(java.util.Locale.ROOT)
            .replace('\u212A', 'k')
            .replace('\u017F', 's')

    internal fun findCaseFoldedJsonElement(obj: com.google.gson.JsonObject, targetLowerKey: String): com.google.gson.JsonElement? {
        for (k in obj.keySet()) {
            if (foldGoJsonKey(k) == targetLowerKey) {
                return obj.get(k)
            }
        }
        return null
    }

    internal fun findCaseFoldedJsonPrimitiveString(obj: com.google.gson.JsonObject, targetLowerKey: String): String? =
        findCaseFoldedJsonElement(obj, targetLowerKey)?.takeIf { it.isJsonPrimitive }?.asString

    internal fun hasCaseFoldedJsonKey(obj: com.google.gson.JsonObject, targetLowerKey: String): Boolean =
        obj.keySet().any { foldGoJsonKey(it) == targetLowerKey }

    internal fun hasDuplicateFoldedJsonKeys(node: com.google.gson.JsonElement): Boolean {
        when {
            node.isJsonObject -> {
                val obj = node.asJsonObject
                val seen = HashSet<String>(obj.size())
                for (k in obj.keySet()) {
                    if (!seen.add(foldGoJsonKey(k))) return true
                    val child = obj.get(k)
                    if (child != null && hasDuplicateFoldedJsonKeys(child)) return true
                }
            }
            node.isJsonArray -> {
                for (elem in node.asJsonArray) {
                    if (hasDuplicateFoldedJsonKeys(elem)) return true
                }
            }
        }
        return false
    }

    internal fun hasRecursiveCaseFoldedJsonKey(node: com.google.gson.JsonElement, targetLowerKeys: Set<String>): Boolean {
        when {
            node.isJsonObject -> {
                val obj = node.asJsonObject
                for (k in obj.keySet()) {
                    if (foldGoJsonKey(k) in targetLowerKeys) return true
                    val child = obj.get(k)
                    if (child != null && hasRecursiveCaseFoldedJsonKey(child, targetLowerKeys)) return true
                }
            }
            node.isJsonArray -> {
                for (elem in node.asJsonArray) {
                    if (hasRecursiveCaseFoldedJsonKey(elem, targetLowerKeys)) return true
                }
            }
        }
        return false
    }

    internal fun hasDuplicateFoldedMapKeys(value: Any?): Boolean {
        when (value) {
            is Map<*, *> -> {
                val seen = HashSet<String>(value.size)
                for ((k, v) in value) {
                    if (k is String && !seen.add(foldGoJsonKey(k))) return true
                    if (hasDuplicateFoldedMapKeys(v)) return true
                }
            }
            is Collection<*> -> {
                for (elem in value) {
                    if (hasDuplicateFoldedMapKeys(elem)) return true
                }
            }
        }
        return false
    }

    internal fun findCaseFoldedMapEntry(map: Map<*, *>?, targetLowerKey: String): Any? {
        if (map == null) return null
        for ((k, v) in map) {
            if (k is String && foldGoJsonKey(k) == targetLowerKey) {
                return v
            }
        }
        return null
    }

    internal fun hasNonEmptyCustomSshHostKey(map: Map<*, *>?): Boolean {
        val raw = findCaseFoldedMapEntry(map, "host_key") ?: return false
        return when (raw) {
            is String -> raw.isNotBlank()
            is Collection<*> -> raw.any { it is String && it.isNotBlank() }
            else -> false
        }
    }

    private fun hasNonEmptyJsonSshHostKey(obj: com.google.gson.JsonObject): Boolean {
        val elem = findCaseFoldedJsonElement(obj, "host_key") ?: return false
        return when {
            elem.isJsonPrimitive && elem.asJsonPrimitive.isString -> elem.asString.isNotBlank()
            elem.isJsonArray -> elem.asJsonArray.any { it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString.isNotBlank() }
            else -> false
        }
    }

    private fun isForbiddenUntrustedJsonKey(foldedKey: String): Boolean {
        if (foldedKey in SUBSCRIPTION_STRIPPED_OUTBOUND_FIELDS) return true
        if (foldedKey in SUBSCRIPTION_STRIPPED_FILE_PATH_FIELDS) return true
        return SUBSCRIPTION_STRIPPED_KEY_SUFFIXES.any { foldedKey.endsWith(it) }
    }

    /**
     * Recursively strips dangerous keys under Go contextjson case-folding semantics and
     * rejects any JSON object with duplicate keys that collide after folding.
     */
    private fun sanitizeUntrustedSingBoxJsonTree(node: com.google.gson.JsonElement, isTopLevel: Boolean): Boolean {
        when {
            node.isJsonObject -> {
                val obj = node.asJsonObject
                val keys = ArrayList(obj.keySet())
                val seenFolded = HashSet<String>(keys.size)
                for (k in keys) {
                    val folded = foldGoJsonKey(k)
                    if (!seenFolded.add(folded)) {
                        return false
                    }
                    if ((isTopLevel && folded == "tag") || isForbiddenUntrustedJsonKey(folded)) {
                        obj.remove(k)
                    } else {
                        val child = obj.get(k)
                        if (child != null && !sanitizeUntrustedSingBoxJsonTree(child, isTopLevel = false)) {
                            return false
                        }
                    }
                }
            }
            node.isJsonArray -> {
                for (elem in node.asJsonArray) {
                    if (!sanitizeUntrustedSingBoxJsonTree(elem, isTopLevel = false)) {
                        return false
                    }
                }
            }
        }
        return true
    }

    internal fun sanitizeUntrustedSingBoxOutbound(entry: com.google.gson.JsonObject): com.google.gson.JsonObject? {
        val copy = entry.deepCopy()
        if (!sanitizeUntrustedSingBoxJsonTree(copy, isTopLevel = true)) {
            return null
        }
        val outType = findCaseFoldedJsonPrimitiveString(copy, "type")?.lowercase(java.util.Locale.ROOT)?.trim()
        if (outType.isNullOrBlank() || outType !in ALLOWED_UNTRUSTED_SINGBOX_OUTBOUND_TYPES) {
            return null
        }
        if (outType == "ssh" && !hasNonEmptyJsonSshHostKey(copy)) {
            return null
        }
        return copy
    }

    internal fun sanitizeSubscriptionBeans(beans: List<AbstractBean>): List<AbstractBean> =
        sanitizeUntrustedBeans(beans)

    internal fun sanitizeUntrustedBeans(beans: List<AbstractBean>): List<AbstractBean> {
        val sanitized = ArrayList<AbstractBean>(beans.size)
        for (bean in beans) {
            if (bean is moe.matsuri.nb4a.proxy.neko.NekoBean) {
                // Reject arbitrary third-party Neko plugin beans from untrusted external or subscription imports.
                continue
            }
            if (bean is io.nekohasekai.sagernet.fmt.ssh.SSHBean && bean.publicKey?.listByLineOrComma().isNullOrEmpty()) {
                // Reject host-keyless SSH profiles from untrusted imports to prevent MITM fallback.
                continue
            }
            if (bean is ConfigBean) {
                if (bean.type != 1) {
                    // Reject full sing-box root configs (or unset type defaulting to 0) from untrusted imports.
                    continue
                }
                val rawConfig = bean.config?.trim().orEmpty()
                if (rawConfig.isEmpty()) continue
                val sanitizedObj = runCatching {
                    validateJsonNestingDepth(rawConfig)
                    val parsed = com.google.gson.JsonParser.parseString(rawConfig)
                    if (!parsed.isJsonObject) return@runCatching null
                    sanitizeUntrustedSingBoxOutbound(parsed.asJsonObject)
                }.getOrNull() ?: continue
                bean.config = sanitizedObj.toString()
            }
            bean.customConfigJson = ""
            bean.customOutboundJson = ""
            sanitized.add(bean)
        }
        return sanitized
    }

    internal fun validateJsonNestingDepth(raw: String, maxDepth: Int = MAX_JSON_NESTING_DEPTH) {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in raw.indices) {
            val ch = raw[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    if (depth > maxDepth) {
                        throw IllegalArgumentException("JSON nesting depth exceeds limit ($maxDepth)")
                    }
                }
                '}', ']' -> {
                    if (depth > 0) depth--
                }
            }
        }
    }

    internal fun escapeSip003PluginOpt(value: String): String =
        value.replace("\\", "\\\\").replace(";", "\\;")

    private val KNOWN_UNSUPPORTED_CLASH_TYPES = setOf(
        "ssr", "ssh", "shadowtls", "naive", "direct", "reject", "reject-drop", "pass", "dns",
    )
    private val HTML_DOCUMENT_PREFIX = Regex("""(?is)^\s*(?:<!doctype\s+html|<html\b|<head\b|<body\b|<script\b)""")

    /**
     * Default DNS-inspection clients, most reliable first. FlClash and Clash Verge are
     * commonly served the complete profile, while plain `clash-meta` is often answered
     * with a nodes-only payload.
     */
    internal val DNS_CANDIDATE_USER_AGENTS = ClashDnsCandidates.CLIENT_USER_AGENTS

    /** Reads a subscription HTTP response body capped at [MAX_SUBSCRIPTION_BYTES] (8 MiB). */
    private fun readBoundedResponseText(response: libcore.HTTPResponse): String =
        response.getContentWithLimit(MAX_SUBSCRIPTION_BYTES).decodeToString()

    /** Detects HTML error/maintenance/challenge pages that must not be parsed as subscriptions. */
    private fun isLikelyHtmlDocument(text: String): Boolean =
        HTML_DOCUMENT_PREFIX.containsMatchIn(text.take(512))

    @SuppressLint("Recycle")
    private fun readSubscriptionFile(link: String): String =
        app.contentResolver.openInputStream(link.toUri())?.bufferedReader()?.use { reader ->
            val maxChars = 16 * 1024 * 1024
            val text = StringBuilder()
            val buffer = CharArray(8192)
            var count: Int
            while (reader.read(buffer).also { count = it } != -1) {
                require(text.length + count <= maxChars) { "Subscription file exceeds 16 MB limit" }
                text.append(buffer, 0, count)
            }
            text.toString()
        } ?: error(app.getString(R.string.no_proxies_found_in_subscription))

    private inline fun <T> withSubscriptionResponse(
        link: String, userAgent: String, forceProxy: Boolean, block: (libcore.HTTPResponse) -> T,
    ): T {
        val client = Libcore.newHttpClient()
        try {
            if (forceProxy) {
                client.forceSocks5(DataStore.mixedPort)
            } else {
                // Only attempt local mixedPort if NekoPro's service actually owns the port.
                if (DataStore.serviceState.started) {
                    client.trySocks5(DataStore.mixedPort)
                }
                client.tryH3Direct()
            }
            if (DataStore.appTLSVersion == "1.3") client.restrictedTLS()
            val response = client.newRequest().apply {
                if (DataStore.allowInsecureOnRequest) allowInsecure()
                setURL(link)
                setUserAgent(userAgent)
            }.execute()
            return block(response)
        } finally {
            client.close()
        }
    }

    /**
     * Reads cached subscription config without ever issuing network requests.
     * Returns non-null only when the cached config exists and yields at least one selectable DNS entry.
     */
    internal fun inspectCachedSubscriptionDns(groupId: Long): ClashDnsCandidates.Profile? {
        if (groupId <= 0L) return null
        val cached = SubscriptionConfigStore.read(groupId) ?: return null
        val parsed = ClashDnsCandidates.parseOrScanInteractive(cached.content)
        return parsed.takeIf { it.hasDns && it.rows.any { row -> row.selectable != null } }
    }

    /**
     * Read the DNS section using a caller-supplied UA order and a validated [SubscriptionFetchPlan].
     *
     * Re-checks proxy readiness before every network attempt so a proxy drop mid-loop fails
     * closed instead of downgrading to direct traffic.
     *
     * @param fetchPlan Transport/source authorization locked when the user initiated inspection.
     * @param userAgents Ordered client identifiers; the first usable answer wins.
     * @param customUserAgent Optional group custom UA tried first when non-blank.
     * @param groupId Optional group ID used to cache complete downloaded profiles locally.
     * @param preferCached When `true`, returns selectable DNS candidates from the locally cached
     * subscription file first before performing any network request.
     * @throws Exception if every HTTP attempt failed with a network/TLS/HTTP error.
     */
    internal suspend fun inspectSubscriptionDns(
        fetchPlan: SubscriptionFetchPlan,
        userAgents: List<String> = DNS_CANDIDATE_USER_AGENTS,
        customUserAgent: String? = null,
        groupId: Long = 0L,
        preferCached: Boolean = false,
        awaitReady: suspend () -> Boolean = io.nekohasekai.sagernet.bg.ServiceStateObserver::awaitReadyForRequest,
    ): ClashDnsCandidates.Profile {
        currentCoroutineContext().ensureActive()
        if (preferCached && groupId > 0L) {
            inspectCachedSubscriptionDns(groupId)?.let { return it }
        }
        val link = fetchPlan.link.trim()
        val preInspectToken = if (groupId > 0L) {
            SubscriptionConfigStore.snapshotToken(groupId)
        } else {
            null
        }
        if (link.startsWith("content://", ignoreCase = true)) {
            val content = readSubscriptionFile(link)
            commitCoordinator.seedInspectionCacheIfEmpty(
                store = SubscriptionConfigStore.fileStore,
                groupId = groupId,
                preInspectToken = preInspectToken,
                content = content,
                userAgent = "content-uri",
            )
            return ClashDnsCandidates.parseOrScanInteractive(content)
        }
        require(link.startsWith("http://", true) || link.startsWith("https://", true))
        val effectiveUserAgents = buildList {
            customUserAgent?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            addAll(userAgents.ifEmpty { DNS_CANDIDATE_USER_AGENTS })
        }.distinct()
        var lastProfile: ClashDnsCandidates.Profile? = null
        var lastError: Exception? = null
        for (userAgent in effectiveUserAgents) {
            currentCoroutineContext().ensureActive()
            val forceProxy = fetchPlan.forceProxyForDownload(awaitReady)
            var downloadedBody: String? = null
            val profile = try {
                withSubscriptionResponse(link, userAgent, forceProxy) { response ->
                    val body = readBoundedResponseText(response)
                    downloadedBody = body
                    ClashDnsCandidates.parseOrScanInteractive(body)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                continue
            }
            if (profile.hasDns && profile.rows.any { it.selectable != null }) {
                commitCoordinator.seedInspectionCacheIfEmpty(
                    store = SubscriptionConfigStore.fileStore,
                    groupId = groupId,
                    preInspectToken = preInspectToken,
                    content = downloadedBody.orEmpty(),
                    userAgent = userAgent,
                )
                return profile
            }
            if (lastProfile == null || (profile.hasDns && !lastProfile.hasDns)) {
                lastProfile = profile
            }
        }
        if (lastProfile == null && lastError != null) {
            throw lastError
        }
        return lastProfile ?: ClashDnsCandidates.Profile(
            emptyList(), emptyList(), false, false,
        )
    }

    /**
     * Downloads the raw subscription text using modern Clash/FlClash User-Agents first so
     * providers return the full YAML configuration (including `dns:` and protocol extensions).
     *
     * @return Pair of `(rawConfigText, winningUserAgent)`.
     */
    internal suspend fun fetchSubscriptionConfigText(
        fetchPlan: SubscriptionFetchPlan,
        userAgents: List<String> = DNS_CANDIDATE_USER_AGENTS,
        customUserAgent: String? = null,
    ): Pair<String, String> {
        currentCoroutineContext().ensureActive()
        val link = fetchPlan.link.trim()
        if (link.startsWith("content://", ignoreCase = true)) {
            return readSubscriptionFile(link) to "content-uri"
        }
        require(link.startsWith("http://", true) || link.startsWith("https://", true))
        val effectiveUserAgents = buildList {
            customUserAgent?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            addAll(userAgents.ifEmpty { DNS_CANDIDATE_USER_AGENTS })
            add(USER_AGENT)
            add("v2rayN/7.8.2")
            add("sing-box/1.14.0")
        }.distinct()

        var fallbackBody: Pair<String, String>? = null
        var lastError: Exception? = null
        for (userAgent in effectiveUserAgents) {
            currentCoroutineContext().ensureActive()
            val forceProxy = fetchPlan.forceProxyForDownload(
                io.nekohasekai.sagernet.bg.ServiceStateObserver::awaitReadyForRequest,
            )
            try {
                val candidateBody = withSubscriptionResponse(link, userAgent, forceProxy) { response ->
                    readBoundedResponseText(response)
                }
                if (candidateBody.isBlank() || isLikelyHtmlDocument(candidateBody)) continue
                val dnsProfile = ClashDnsCandidates.parseOrScanInteractive(candidateBody)
                if (dnsProfile.hasDns) {
                    return candidateBody to userAgent
                }
                if (fallbackBody == null) {
                    val hasNodes = runCatching { !parseSubscription(candidateBody).isNullOrEmpty() }.getOrDefault(false)
                    if (hasNodes) fallbackBody = candidateBody to userAgent
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        fallbackBody?.let { return it }
        if (lastError != null) throw lastError
        error(app.getString(R.string.group_dns_candidates_failed))
    }

    /**
     * Parses a locally edited subscription configuration file, persists it to
     * [SubscriptionConfigStore], and atomically updates the group's nodes and adopted DNS.
     *
     * @return Number of parsed nodes committed into [proxyGroup].
     */
    suspend fun applyEditedSubscriptionConfig(
        proxyGroup: ProxyGroup,
        editedText: String,
        byUser: Boolean = true,
        expectedVersion: Pair<Long, Long>? = null,
    ): Int {
        currentCoroutineContext().ensureActive()
        val subscription = proxyGroup.subscription
            ?: SubscriptionBean().apply { initializeDefaultValues() }.also { proxyGroup.subscription = it }
        val parsedProxies = parseSubscription(editedText).orEmpty()
        if (parsedProxies.isEmpty()) {
            error(app.getString(R.string.no_proxies_found_in_subscription))
        }
        val adoptedNodeDnsCandidate = if (subscription.autoAdoptNodeDns == true && proxyGroup.manualNodeDns() == null) {
            extractClashProxyServerNameservers(editedText)
        } else {
            emptyList()
        }
        val prepared = prepareSubscriptionProxies(
            proxyGroup = proxyGroup,
            subscription = subscription,
            initialProxies = parsedProxies,
            adoptedNodeDnsCandidate = adoptedNodeDnsCandidate,
        )
        val outcome = commitCoordinator.commitLocalEditAtomically(
            store = SubscriptionConfigStore.fileStore,
            groupId = proxyGroup.id,
            editedText = editedText,
            expectedVersion = expectedVersion,
        ) { commitDisk ->
            commitPreparedSnapshotLocked(
                proxyGroup = proxyGroup,
                downloadedSub = SubscriptionBean().apply { link = subscription.link },
                prepared = prepared,
                adoptedNodeDnsCandidate = adoptedNodeDnsCandidate,
                remoteDispositionName = null,
                userInterface = GroupManager.userInterface,
                byUser = byUser,
                clearAdoptedDnsWhenEmpty = true,
                verifySubscriptionLink = true,
                commitDisk = commitDisk,
            ) ?: error("Subscription group or source changed; reopen the editor")
        }
        outcome.runPostCommitEffects()
        return outcome.committedCount
    }

    override suspend fun doUpdate(
        proxyGroup: ProxyGroup,
        subscription: SubscriptionBean,
        userInterface: GroupManager.Interface?,
        byUser: Boolean,
        fetchPlan: SubscriptionFetchPlan,
    ) {
        // Capture pre-download edit revision token once up front so local-edit evaluation and
        // post-download CAS compare the exact same snapshot without a TOCTOU window.
        val preDownloadToken = if (proxyGroup.id > 0L) {
            SubscriptionConfigStore.snapshotToken(proxyGroup.id)
        } else {
            null
        }
        if (preDownloadToken?.isLocalEdit == true) {
            if (!byUser) {
                Logs.d("Skipping background auto-update for locally edited subscription group ${proxyGroup.id}")
                return
            }
            if (userInterface != null &&
                !userInterface.confirm(app.getString(R.string.subscription_config_overwrite_message))
            ) {
                return
            }
        }
        check(fetchPlan.matches(subscription.link.orEmpty(), subscription.updateWhenConnectedOnly == true)) {
            "Subscription source or transport policy changed; retry the update"
        }
        val link = fetchPlan.link.trim()
        val requireAdoptedDns = proxyGroup.requiresNodeDnsAdoption()
        var adoptedNodeDnsCandidate: List<String> = emptyList()
        var proxies: List<AbstractBean>
        var downloadedRawText: String? = null
        var winningUserAgent = ""
        var remoteDispositionName: String? = null
        val downloadedSubMeta = SubscriptionBean().apply {
            this.link = subscription.link
        }

        if (link.startsWith("content://", ignoreCase = true)) {
            val contentText = try {
                readSubscriptionFile(link)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error(app.getString(R.string.group_dns_candidates_failed))
            }
            proxies = try {
                parseSubscription(contentText).orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (e: InvalidMieruPortsException) {
                throw e
            } catch (_: Exception) {
                error(app.getString(R.string.group_dns_candidates_refresh_failed))
            }
            if (proxies.isEmpty()) error(app.getString(R.string.no_proxies_found_in_subscription))
            if (requireAdoptedDns) {
                adoptedNodeDnsCandidate = extractClashProxyServerNameservers(contentText)
                if (adoptedNodeDnsCandidate.isEmpty()) error(app.getString(R.string.group_dns_candidates_auto_missing))
            } else if (subscription.autoAdoptNodeDns == true) {
                adoptedNodeDnsCandidate = extractClashProxyServerNameservers(contentText)
            }
            downloadedRawText = contentText
            winningUserAgent = "content-uri"
        } else {
            require(link.startsWith("http://", true) || link.startsWith("https://", true)) {
                "Unsupported subscription URL scheme"
            }
            // WHY: Always prioritize FlClash / Clash Verge / clash-meta User-Agents ahead of bare
            // `NekoPro/Android/...` when no custom UA is configured. Otherwise commercial panels
            // fall back to stripped Base64 node links without `dns:` or Clash protocol metadata.
            val candidateUserAgents = buildList {
                subscription.customUserAgent?.takeIf { it.isNotBlank() }?.let { add(it) }
                addAll(DNS_CANDIDATE_USER_AGENTS)
                if (!requireAdoptedDns) {
                    add(USER_AGENT)
                    add("v2rayN/7.8.2")
                    add("sing-box/1.14.0")
                }
            }.distinct()

            var validNodesWithoutDns = false
            var lastUserinfo = ""
            var lastDisposition = ""
            proxies = emptyList()

            for (candidate in candidateUserAgents) {
                currentCoroutineContext().ensureActive()
                val forceProxy = fetchPlan.forceProxyForDownload(
                    io.nekohasekai.sagernet.bg.ServiceStateObserver::awaitReadyForRequest,
                )
                try {
                    val accepted = withSubscriptionResponse(link, candidate, forceProxy) { response ->
                        val responseText = readBoundedResponseText(response)
                        val parsed = parseSubscription(responseText).orEmpty()
                        if (parsed.isEmpty()) return@withSubscriptionResponse false

                        val candidateDns = extractClashProxyServerNameservers(responseText)
                        if (requireAdoptedDns && candidateDns.isEmpty()) {
                            validNodesWithoutDns = true
                            return@withSubscriptionResponse false
                        }

                        lastUserinfo = Util.getStringBox(response.getHeader("Subscription-Userinfo"))
                        if (proxyGroup.name?.startsWith("Subscription #") == true) {
                            lastDisposition = Util.getStringBox(response.getHeader("content-disposition"))
                        }
                        proxies = parsed
                        adoptedNodeDnsCandidate = if (subscription.autoAdoptNodeDns == true) candidateDns else emptyList()
                        downloadedRawText = responseText
                        winningUserAgent = candidate
                        true
                    }
                    if (accepted) break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: InvalidMieruPortsException) {
                    throw e
                } catch (_: Exception) {
                    Logs.d("Subscription response could not be downloaded or parsed")
                }
            }

            if (proxies.isEmpty()) {
                if (validNodesWithoutDns) error(app.getString(R.string.group_dns_candidates_auto_missing))
                error(app.getString(R.string.group_dns_candidates_refresh_failed))
            }

            downloadedSubMeta.subscriptionUserinfo = lastUserinfo

            if (proxyGroup.name?.startsWith("Subscription #") == true && lastDisposition.isNotBlank()) {
                val remoteName = Util.decodeFilename(lastDisposition)
                if (remoteName.isNotBlank()) {
                    remoteDispositionName = remoteName
                }
            }
        }

        if (proxyGroup.id > 0L && preDownloadToken != null && !SubscriptionConfigStore.matchesToken(proxyGroup.id, preDownloadToken)) {
            Logs.i("Discarding stale subscription refresh for group ${proxyGroup.id}: newer local edit saved concurrently")
            return
        }

        val prepared = prepareSubscriptionProxies(
            proxyGroup = proxyGroup,
            subscription = subscription,
            initialProxies = proxies,
            adoptedNodeDnsCandidate = adoptedNodeDnsCandidate,
        )

        val outcome = commitCoordinator.commitRefreshAtomically(
            store = SubscriptionConfigStore.fileStore,
            groupId = proxyGroup.id,
            preDownloadToken = preDownloadToken,
            rawContent = downloadedRawText,
            userAgent = winningUserAgent,
            allowOverwriteLocalEdit = byUser,
        ) { commitDisk ->
            commitPreparedSnapshotLocked(
                proxyGroup = proxyGroup,
                downloadedSub = downloadedSubMeta,
                prepared = prepared,
                adoptedNodeDnsCandidate = adoptedNodeDnsCandidate,
                remoteDispositionName = remoteDispositionName,
                userInterface = userInterface,
                byUser = byUser,
                clearAdoptedDnsWhenEmpty = false,
                verifySubscriptionLink = true,
                commitDisk = commitDisk,
            )
        }
        if (outcome == null) {
            Logs.i("Discarding stale subscription refresh for group ${proxyGroup.id}")
            return
        }
        outcome.runPostCommitEffects()
    }

    private class PreparedSubscriptionProxies(
        val proxies: List<AbstractBean>,
        val duplicate: List<String>,
    )

    private class SubscriptionCommitOutcome(
        val committedCount: Int,
        val runPostCommitEffects: suspend () -> Unit,
    )

    private suspend fun prepareSubscriptionProxies(
        proxyGroup: ProxyGroup,
        subscription: SubscriptionBean,
        initialProxies: List<AbstractBean>,
        adoptedNodeDnsCandidate: List<String>,
    ): PreparedSubscriptionProxies {
        val savedManualDns = proxyGroup.manualNodeDns()
        val proxiesMap = LinkedHashMap<String, AbstractBean>()
        for (proxy in initialProxies) {
            var index = 0
            val baseName = proxy.displayName()
            var name = baseName
            while (proxiesMap.containsKey(name)) {
                index++
                name = "$baseName ($index)"
                proxy.name = name
            }
            proxiesMap[proxy.displayName()] = proxy
        }
        var proxies = proxiesMap.values.toList()

        // A group resolver must see the original node hostname, not a public DNS result.
        if (subscription.forceResolve == true && savedManualDns == null && adoptedNodeDnsCandidate.isEmpty()) {
            forceResolve(proxies, proxyGroup.id, proxyGroup.effectiveNodeDnsList())
        }

        val duplicate = ArrayList<String>()
        if (subscription.deduplication == true) {
            Logs.d("Before deduplication: ${proxies.size}")
            val uniqueProxies = LinkedHashSet<Protocols.Deduplication>()
            val uniqueNames = HashMap<Protocols.Deduplication, String>()
            for (_proxy in proxies) {
                val proxy = Protocols.Deduplication(_proxy, _proxy.javaClass.toString())
                if (!uniqueProxies.add(proxy)) {
                    val index = uniqueProxies.indexOf(proxy)
                    if (uniqueNames.containsKey(proxy)) {
                        val name = uniqueNames[proxy]!!.replace(" ($index)", "")
                        if (name.isNotBlank()) {
                            duplicate.add("$name ($index)")
                            uniqueNames[proxy] = ""
                        }
                    }
                    duplicate.add(_proxy.displayName() + " ($index)")
                } else {
                    uniqueNames[proxy] = _proxy.displayName()
                }
            }
            uniqueProxies.retainAll(uniqueNames.keys)
            proxies = uniqueProxies.toList().map { it.bean }
        }
        return PreparedSubscriptionProxies(proxies = proxies, duplicate = duplicate)
    }

    /**
     * Pure field-ownership merge between the freshly re-read [liveGroup] from Room and
     * [downloadedSub] metadata from an in-flight subscription refresh.
     *
     * Preserves all user-editable columns on [liveGroup] (`name`, `outboundDns`, manual `nodeDns`,
     * `isSelector`, `frontProxy`, `landingProxy`, `order`, `userOrder`, `autoUpdate`,
     * `autoUpdateDelay`, `customUserAgent`, `forceResolve`, `deduplication`,
     * `updateWhenConnectedOnly`, `autoAdoptNodeDns`, `link`) while updating only refresh-owned
     * metadata (`adoptedNodeDns`, `lastUpdated`, `bytesUsed`, `bytesRemaining`, `expiryDate`,
     * `subscriptionUserinfo`). Returns `null` if the group is no longer a subscription or if
     * [verifyLink] is `true` and the subscription URL changed while the old URL was downloading.
     */
    internal fun mergeSubscriptionFieldsIntoLiveGroup(
        liveGroup: ProxyGroup,
        downloadedSub: SubscriptionBean,
        adoptedNodeDnsCandidate: List<String>,
        clearAdoptedDnsWhenEmpty: Boolean,
        updatedAtEpochSec: Int,
        remoteDispositionName: String? = null,
        verifyLink: Boolean = true,
    ): ProxyGroup? {
        if (liveGroup.type != io.nekohasekai.sagernet.GroupType.SUBSCRIPTION) {
            return null
        }
        val liveSub = liveGroup.subscription
            ?: SubscriptionBean().apply { initializeDefaultValues() }
        if (verifyLink && liveSub.link.orEmpty() != downloadedSub.link.orEmpty()) {
            return null
        }
        val mergedSub = SubscriptionBean().apply {
            type = liveSub.type
            link = liveSub.link
            token = liveSub.token
            forceResolve = liveSub.forceResolve
            deduplication = liveSub.deduplication
            updateWhenConnectedOnly = liveSub.updateWhenConnectedOnly
            customUserAgent = liveSub.customUserAgent
            autoUpdate = liveSub.autoUpdate
            autoUpdateDelay = liveSub.autoUpdateDelay
            nodeDns = liveSub.nodeDns
            autoAdoptNodeDns = liveSub.autoAdoptNodeDns

            lastUpdated = updatedAtEpochSec
            bytesUsed = downloadedSub.bytesUsed ?: liveSub.bytesUsed
            bytesRemaining = downloadedSub.bytesRemaining ?: liveSub.bytesRemaining
            username = downloadedSub.username ?: liveSub.username
            expiryDate = downloadedSub.expiryDate ?: liveSub.expiryDate
            protocols = downloadedSub.protocols?.toMutableList() ?: liveSub.protocols?.toMutableList()
            subscriptionUserinfo = downloadedSub.subscriptionUserinfo ?: liveSub.subscriptionUserinfo
            adoptedNodeDns = when {
                adoptedNodeDnsCandidate.isNotEmpty() -> adoptedNodeDnsCandidate.joinToString("\n")
                clearAdoptedDnsWhenEmpty && liveSub.autoAdoptNodeDns == true && liveGroup.manualNodeDns() == null -> ""
                else -> liveSub.adoptedNodeDns
            }
        }
        val mergedName = if (
            liveGroup.name?.startsWith("Subscription #") == true &&
            !remoteDispositionName.isNullOrBlank()
        ) {
            remoteDispositionName
        } else {
            liveGroup.name
        }
        return liveGroup.copy(
            name = mergedName,
            subscription = mergedSub,
        )
    }

    private class TxCommitData(
        val mergedGroup: ProxyGroup,
        val previousEffectiveDns: List<String>,
        val serviceCanStop: Boolean,
        val activeSelectedBefore: Long,
        val activeCurrentBefore: Long,
        val nextSelectedProxy: Long?,
        val activeProfileInThisGroup: Boolean,
        val changed: Int,
        val added: List<String>,
        val updated: Map<String, String>,
        val deleted: List<String>,
        val modifiedBeanIds: Set<Long>,
        val deletedIds: Set<Long>,
    )

    private suspend fun commitPreparedSnapshotLocked(
        proxyGroup: ProxyGroup,
        downloadedSub: SubscriptionBean,
        prepared: PreparedSubscriptionProxies,
        adoptedNodeDnsCandidate: List<String>,
        remoteDispositionName: String?,
        userInterface: GroupManager.Interface?,
        byUser: Boolean,
        clearAdoptedDnsWhenEmpty: Boolean = false,
        verifySubscriptionLink: Boolean = true,
        commitDisk: () -> Unit,
    ): SubscriptionCommitOutcome? {
        val proxies = prepared.proxies
        val duplicate = prepared.duplicate
        Logs.d("New profiles: ${proxies.size}")

        val preDeleteDeps = io.nekohasekai.sagernet.database.ProfileManager.collectActiveServiceGraphDependencies()
        val txData = SagerDatabase.instance.withTransaction {
            val liveGroup = if (proxyGroup.id > 0L) {
                SagerDatabase.groupDao.getById(proxyGroup.id)
            } else {
                proxyGroup
            } ?: return@withTransaction null

            val mergedGroup = mergeSubscriptionFieldsIntoLiveGroup(
                liveGroup = liveGroup,
                downloadedSub = downloadedSub,
                adoptedNodeDnsCandidate = adoptedNodeDnsCandidate,
                clearAdoptedDnsWhenEmpty = clearAdoptedDnsWhenEmpty,
                updatedAtEpochSec = (System.currentTimeMillis() / 1000).toInt(),
                remoteDispositionName = remoteDispositionName,
                verifyLink = verifySubscriptionLink,
            ) ?: return@withTransaction null

            val previousEffectiveDns = liveGroup.effectiveNodeDnsList()
            val exists = SagerDatabase.proxyDao.getByGroup(liveGroup.id)
            val reconciled = reconcileSubscriptionProxies(
                groupId = liveGroup.id,
                exists = exists,
                proxies = proxies,
            )
            Logs.d("Unique profiles: ${reconciled.uniqueCount}")
            val toAdd = reconciled.toAdd
            val toUpdate = reconciled.toUpdate
            val toReorderOnly = reconciled.toReorderOnly
            val toDelete = reconciled.toDelete
            val added = reconciled.added
            val updated = reconciled.updated
            val deleted = reconciled.deleted
            val modifiedBeanIds = reconciled.modifiedBeanIds
            val deletedIds = reconciled.deletedIds
            val changed = reconciled.changed

            val serviceCanStop = DataStore.serviceState.canStop
            val activeSelectedBefore = DataStore.selectedProxy
            val activeCurrentBefore = DataStore.currentProfile
            val activeProfileInThisGroup = exists.any {
                it.id == activeCurrentBefore || it.id == activeSelectedBefore
            }

            if (toAdd.isNotEmpty()) {
                SagerDatabase.proxyDao.insert(toAdd)
            }
            if (toUpdate.isNotEmpty()) {
                SagerDatabase.proxyDao.updateProxy(toUpdate)
                for (updatedEnt in toUpdate) {
                    if (io.nekohasekai.sagernet.database.ChainProxySnapshotStore.lookupName(updatedEnt.id, hideAddress = false) != null) {
                        io.nekohasekai.sagernet.database.ChainProxySnapshotStore.remember(updatedEnt.id, updatedEnt.displayName())
                    }
                }
            }
            for ((proxyId, newOrder) in toReorderOnly) {
                SagerDatabase.proxyDao.updateUserOrder(proxyId, newOrder)
            }
            if (toDelete.isNotEmpty()) {
                io.nekohasekai.sagernet.database.ChainProxySnapshotStore.captureReferencedBeforeDelete(toDelete)
                SagerDatabase.proxyDao.deleteProxy(toDelete)
            }

            val currentSelected = DataStore.selectedProxy
            val nextSelectedProxy = if (currentSelected != 0L && currentSelected in deletedIds) {
                if (serviceCanStop) {
                    SagerDatabase.proxyDao.getByGroup(liveGroup.id).firstOrNull()?.id ?: 0L
                } else {
                    0L
                }
            } else {
                null
            }

            SagerDatabase.groupDao.updateGroup(mergedGroup)

            TxCommitData(
                mergedGroup = mergedGroup,
                previousEffectiveDns = previousEffectiveDns,
                serviceCanStop = serviceCanStop,
                activeSelectedBefore = activeSelectedBefore,
                activeCurrentBefore = activeCurrentBefore,
                nextSelectedProxy = nextSelectedProxy,
                activeProfileInThisGroup = activeProfileInThisGroup,
                changed = changed,
                added = added,
                updated = updated,
                deleted = deleted,
                modifiedBeanIds = modifiedBeanIds,
                deletedIds = deletedIds,
            )
        } ?: return null

        // Persist disk snapshot only after SQLite transaction commits cleanly so a rollback never leaves stale disk state.
        commitDisk()

        return SubscriptionCommitOutcome(
            committedCount = proxies.size,
            runPostCommitEffects = {
                if (txData.nextSelectedProxy != null &&
                    DataStore.selectedProxy == txData.activeSelectedBefore
                ) {
                    DataStore.selectedProxy = txData.nextSelectedProxy
                }

                val enabledRulesAffected = if (txData.deletedIds.isNotEmpty()) {
                    runCatching {
                        io.nekohasekai.sagernet.database.ProfileManager.cleanupDanglingProfileReferences(
                            deletedIds = txData.deletedIds,
                            affectedGroupIds = setOf(txData.mergedGroup.id),
                            triggerReloadIfActiveAffected = false,
                            preDeleteDeps = preDeleteDeps,
                        )
                    }.onFailure { Logs.w(it) }.getOrDefault(false)
                } else {
                    false
                }

                if (txData.serviceCanStop) {
                    val activeDeletedOrModified =
                        txData.activeCurrentBefore in txData.deletedIds ||
                            txData.activeSelectedBefore in txData.deletedIds ||
                            txData.activeCurrentBefore in txData.modifiedBeanIds ||
                            txData.activeSelectedBefore in txData.modifiedBeanIds
                    val activeGroupDnsChanged =
                        txData.activeProfileInThisGroup &&
                            txData.mergedGroup.effectiveNodeDnsList() != txData.previousEffectiveDns
                    val activeSelectorGraphChanged =
                        txData.activeProfileInThisGroup &&
                            txData.mergedGroup.isSelector &&
                            (txData.changed > 0 ||
                                txData.added.isNotEmpty() ||
                                txData.modifiedBeanIds.isNotEmpty() ||
                                txData.deletedIds.isNotEmpty())
                    val deps = preDeleteDeps
                        ?: io.nekohasekai.sagernet.database.ProfileManager.collectActiveServiceGraphDependencies()
                    val referencedHopOrGroupChanged = deps != null && (
                        txData.modifiedBeanIds.any { it in deps.referencedProfileIds } ||
                            txData.deletedIds.any { it in deps.referencedProfileIds } ||
                            (txData.mergedGroup.id in deps.referencedGroupIds &&
                                txData.mergedGroup.effectiveNodeDnsList() != txData.previousEffectiveDns)
                    )
                    if (activeDeletedOrModified ||
                        activeSelectorGraphChanged ||
                        activeGroupDnsChanged ||
                        referencedHopOrGroupChanged ||
                        enabledRulesAffected
                    ) {
                        io.nekohasekai.sagernet.SagerNet.reloadService(
                            io.nekohasekai.sagernet.bg.ReloadReason.CoreConfigChanged
                        )
                    }
                }

                userInterface?.onUpdateSuccess(
                    txData.mergedGroup,
                    txData.changed,
                    txData.added,
                    txData.updated,
                    txData.deleted,
                    duplicate,
                    byUser,
                )
            },
        )
    }

    suspend fun parseRaw(text: String, fileName: String = ""): List<AbstractBean>? =
        parseRaw(text, fileName, forSubscription = false)

    /**
     * Single choke-point parser for untrusted external UI imports (clipboard, file/ZIP,
     * QR scanner, ACTION_SEND). Keeps manual multi-line tolerance and subscription-link
     * detection while rejecting full sing-box root configs, Neko plugin beans, host-keyless
     * SSH nodes, custom JSON overrides, and local filesystem path options.
     */
    suspend fun parseExternalImport(text: String, fileName: String = ""): List<AbstractBean>? =
        parseRaw(text, fileName, forSubscription = false)?.let(::sanitizeUntrustedBeans)

    /**
     * Single choke-point parser for untrusted external deep-link / share URI imports
     * (e.g. BROWSABLE `sn://` links).
     */
    suspend fun parseExternalProxies(text: String): List<AbstractBean> =
        sanitizeUntrustedBeans(parseProxies(text, forSubscription = false))

    /** Only the explicit node resolver or a proven listener mirror set is eligible. */
    internal fun extractClashProxyServerNameservers(text: String): List<String> = ClashDnsCandidates.parse(text).auto

    internal suspend fun parseSubscription(text: String): List<AbstractBean>? {
        currentCoroutineContext().ensureActive()
        return parseRaw(text, "", forSubscription = true).also {
            currentCoroutineContext().ensureActive()
        }
    }

    // Recognize YAML-looking declarations without treating URI substrings as malformed YAML.
    private val clashProxiesKey = Regex("""(?m)^[\t ]*(?:\{[\t ]*)?(?:proxies|"proxies"|'proxies')[\t ]*:""")

    @Suppress("UNCHECKED_CAST")
    internal suspend fun parseRaw(rawText: String, fileName: String, forSubscription: Boolean): List<AbstractBean>? {
        val text = rawText.removePrefix("\uFEFF")
        val proxies = mutableListOf<AbstractBean>()
        val hasClashDeclaration = forSubscription && clashProxiesKey.containsMatchIn(text)

        if (hasClashDeclaration || (!forSubscription && text.contains("proxies:"))) {

            // clash & meta

            try {

                val loaderOptions = LoaderOptions().apply {
                    codePointLimit = 8 * 1024 * 1024 // 8 MiB YAML bomb guard
                    setAllowRecursiveKeys(false)
                    maxAliasesForCollections = MAX_YAML_ALIASES
                    nestingDepthLimit = MAX_YAML_NESTING_DEPTH
                }
                val yaml = try {
                    Yaml(SafeConstructor(loaderOptions)).load<Any?>(text) as? Map<*, *>
                } catch (_: StackOverflowError) {
                    throw YAMLException("Clash YAML exceeded safe nesting depth")
                } ?: throw YAMLException("Clash YAML root must be a mapping")

                val globalClientFingerprint = yaml["global-client-fingerprint"]?.toString() ?: ""

                val rawProxies = (yaml["proxies"] as? List<*>) ?: error(
                    app.getString(R.string.no_proxies_found_in_file)
                )

                fun Map<*, *>.optStr(key: String): String? = this[key]?.toString()
                fun Map<*, *>.optInt(key: String): Int? = this[key]?.toString()?.trim()?.toIntOrNull()
                fun Map<*, *>.optBool(key: String): Boolean = when (val v = this[key]) {
                    is Boolean -> v
                    is Number -> v.toInt() != 0
                    else -> v?.toString()?.let { it.equals("true", ignoreCase = true) || it == "1" } == true
                }
                fun Map<*, *>.hasCertSha256Pin(key: String = "fingerprint"): Boolean = when (val v = this[key]) {
                    null -> false
                    is List<*> -> v.isNotEmpty()
                    else -> v.toString().isNotBlank()
                }
                fun Map<*, *>.extractCertSha256Pins(key: String = "fingerprint"): String = when (val v = this[key]) {
                    null -> ""
                    is List<*> -> {
                        require(v.isNotEmpty()) { "Invalid certificate SHA-256 pin" }
                        val items = LinkedHashSet<String>()
                        for (elem in v) {
                            val s = elem?.toString().orEmpty()
                            require(s.isNotBlank()) { "Invalid certificate SHA-256 pin" }
                            items.addAll(parseCertSha256PinListStrict(s))
                        }
                        items.joinToString("\n")
                    }
                    else -> parseCertSha256PinListStrict(v.toString()).joinToString("\n")
                }
                fun yamlAnyToGsonElement(value: Any?): JsonElement = when (value) {
                    null -> JsonNull.INSTANCE
                    is Boolean -> JsonPrimitive(value)
                    is Number -> JsonPrimitive(value)
                    is String -> JsonPrimitive(value)
                    is Map<*, *> -> JsonObject().apply {
                        for ((mk, mv) in value) {
                            val kStr = mk?.toString()?.trim().orEmpty()
                            if (kStr.isNotEmpty() && mv != null) {
                                add(kStr, yamlAnyToGsonElement(mv))
                            }
                        }
                    }
                    is Iterable<*> -> JsonArray().apply {
                        for (item in value) {
                            if (item != null) add(yamlAnyToGsonElement(item))
                        }
                    }
                    else -> JsonPrimitive(value.toString())
                }

                val explicitClientFpBeans = java.util.Collections.newSetFromMap(
                    java.util.IdentityHashMap<StandardV2RayBean, Boolean>()
                )
                var skippedKnownUnsupported = 0
                var parsedEntries = 0
                // Protect explicit names (including later rows) from generated binding names.
                val reservedNames by lazy(LazyThreadSafetyMode.NONE) {
                    rawProxies.mapNotNullTo(hashSetOf()) { (it as? Map<*, *>)?.get("name")?.toString() }
                }
                for (rawEntry in rawProxies) {
                    val proxy = rawEntry as? Map<*, *> ?: continue
                    val before = proxies.size
                    runCatching {
                        // Note: YAML numbers parsed as "Long"
                        val proxyType = proxy.optStr("type")?.lowercase()
                        when (proxyType) {
                            "socks5" -> {
                                if (proxy.optBool("tls")) {
                                    // SOCKS5 over TLS is unsupported; skip rather than silently downgrading to plaintext.
                                    skippedKnownUnsupported++
                                    return@runCatching
                                }
                                val server = proxy.optStr("server")?.trim()?.removeSurrounding("[", "]")
                                    ?.takeIf { it.isNotEmpty() } ?: return@runCatching
                                val port = proxy.optInt("port")?.takeIf { it in 1..65535 } ?: return@runCatching
                                proxies.add(SOCKSBean().apply {
                                    serverAddress = server
                                    serverPort = port
                                    username = proxy.optStr("username")
                                    password = proxy.optStr("password")
                                    name = proxy.optStr("name")
                                })
                            }

                            "http" -> {
                                val server = proxy.optStr("server")?.trim()?.removeSurrounding("[", "]")
                                    ?.takeIf { it.isNotEmpty() } ?: return@runCatching
                                val port = proxy.optInt("port")?.takeIf { it in 1..65535 } ?: return@runCatching
                                val hasCertPinField = proxy.hasCertSha256Pin()
                                val extractedPins = proxy.extractCertSha256Pins()
                                proxies.add(HttpBean().apply {
                                    serverAddress = server
                                    serverPort = port
                                    username = proxy.optStr("username")
                                    password = proxy.optStr("password")
                                    setTLS(proxy.optBool("tls"))
                                    sni = stripPortFromHostAuthority(proxy.optStr("sni") ?: proxy.optStr("servername"))
                                    name = proxy.optStr("name")
                                    if (extractedPins.isNotEmpty()) {
                                        pinnedPeerCertificateSha256 = extractedPins
                                    }
                                    allowInsecure = !hasCertPinField && proxy.optBool("skip-cert-verify")
                                })
                            }

                            "ss" -> {
                                val server = proxy.optStr("server")?.trim()?.removeSurrounding("[", "]")
                                    ?.takeIf { it.isNotEmpty() } ?: return@runCatching
                                val port = proxy.optInt("port")?.takeIf { it in 1..65535 } ?: return@runCatching
                                val cipher = proxy.optStr("cipher") ?: return@runCatching
                                val ssPlugin = mutableListOf<String>()
                                val pluginName = proxy.optStr("plugin")?.trim()
                                if (!pluginName.isNullOrBlank()) {
                                    val opts = proxy["plugin-opts"] as? Map<*, *> ?: emptyMap<Any, Any>()
                                    when (pluginName.lowercase()) {
                                        "obfs", "simple-obfs", "obfs-local" -> {
                                            ssPlugin.apply {
                                                add("obfs-local")
                                                opts.optStr("mode")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                                    add("obfs=${escapeSip003PluginOpt(it)}")
                                                }
                                                opts.optStr("host")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                                    add("obfs-host=${escapeSip003PluginOpt(it)}")
                                                }
                                            }
                                        }

                                        "v2ray-plugin" -> {
                                            ssPlugin.apply {
                                                add("v2ray-plugin")
                                                opts.optStr("mode")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                                    add("mode=${escapeSip003PluginOpt(it)}")
                                                }
                                                if (opts.optBool("tls")) add("tls")
                                                opts.optStr("host")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                                    add("host=${escapeSip003PluginOpt(it)}")
                                                }
                                                opts.optStr("path")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                                    add("path=${escapeSip003PluginOpt(it)}")
                                                }
                                                if (opts.optBool("mux")) add("mux=8")
                                            }
                                        }

                                        else -> {
                                            skippedKnownUnsupported++
                                            return@runCatching
                                        }
                                    }
                                }
                                proxies.add(ShadowsocksBean().apply {
                                    serverAddress = server
                                    serverPort = port
                                    password = proxy.optStr("password")
                                    method = clashCipher(cipher)
                                    plugin = ssPlugin.joinToString(";")
                                    sUoT = proxy.optBool("udp-over-tcp")
                                    name = proxy.optStr("name")
                                })
                            }

                            "vmess", "vless", "trojan" -> {
                                val proxyType = proxy.optStr("type")?.lowercase() ?: return@runCatching
                                val bean = when (proxyType) {
                                    "vmess" -> VMessBean()
                                    "vless" -> VMessBean().apply {
                                        alterId = -1 // make it VLESS
                                        packetEncoding = 2 // clash meta default XUDP
                                    }

                                    "trojan" -> TrojanBean().apply {
                                        security = "tls"
                                    }

                                    else -> error("impossible")
                                }

                                bean.serverAddress = proxy.optStr("server")?.trim()?.removeSurrounding("[", "]")
                                    ?.takeIf { it.isNotEmpty() } ?: return@runCatching
                                bean.serverPort = proxy.optInt("port")?.takeIf { it in 1..65535 } ?: return@runCatching

                                var rawNetwork = "tcp"
                                bean.type = "tcp"
                                var sawPacketEncoding = false
                                var legacyPacketAddr: Boolean? = null
                                var legacyXudp: Boolean? = null
                                var explicitClientFpSpecified = false
                                // Pass 1: parse core scalar options before transport/reality sub-maps
                                // so field ordering in YAML cannot overwrite derived settings.
                                for ((rawKey, rawVal) in proxy) {
                                    val key = rawKey?.toString() ?: continue
                                    when (key) {
                                        "name" -> bean.name = rawVal?.toString()
                                        "password" -> if (bean is TrojanBean) bean.password =
                                            rawVal?.toString()

                                        "uuid" -> if (bean is VMessBean) bean.uuid =
                                            rawVal?.toString()

                                        "alterId" -> if (bean is VMessBean && !bean.isVLESS) bean.alterId =
                                            rawVal?.toString()?.toIntOrNull()

                                        "cipher" -> if (bean is VMessBean && !bean.isVLESS) bean.encryption =
                                            rawVal?.toString()

                                        "encryption" -> if (bean is VMessBean && bean.isVLESS) {
                                            bean.vlessEncryption = normalizeVlessEncryption(rawVal?.toString())
                                        }

                                        "flow" -> if (bean is VMessBean && bean.isVLESS) {
                                            rawVal?.toString()?.let {
                                                if (it.contains("xtls-rprx-vision")) {
                                                    bean.encryption = "xtls-rprx-vision"
                                                }
                                            }
                                        }

                                        "packet-encoding" -> if (bean is VMessBean && rawVal != null) {
                                            sawPacketEncoding = true
                                            bean.packetEncoding = when (rawVal.toString().trim().lowercase()) {
                                                "packetaddr", "packet" -> 1
                                                "xudp" -> 2
                                                else -> 0
                                            }
                                        }

                                        "packet-addr" -> if (bean is VMessBean && rawVal != null) {
                                            legacyPacketAddr = proxy.optBool(key)
                                        }

                                        "xudp" -> if (bean is VMessBean && rawVal != null) {
                                            legacyXudp = proxy.optBool(key)
                                        }

                                        "tls" -> if (bean is VMessBean) {
                                            bean.security =
                                                if (proxy.optBool("tls")) "tls" else ""
                                        }

                                        "servername", "sni" -> bean.sni = stripPortFromHostAuthority(rawVal?.toString())

                                        "alpn" -> bean.alpn = when (rawVal) {
                                            is List<*> -> rawVal.mapNotNull { it?.toString() }.joinToString("\n")
                                            is String -> rawVal
                                            else -> bean.alpn
                                        }

                                        "skip-cert-verify" -> bean.allowInsecure =
                                            proxy.optBool("skip-cert-verify")

                                        "client-fingerprint" -> rawVal?.toString()?.trim()?.let { fp ->
                                            if (fp.isNotEmpty()) {
                                                explicitClientFpSpecified = true
                                                bean.utlsFingerprint = if (fp.equals("none", ignoreCase = true)) "" else fp
                                            }
                                        }

                                        "network" -> {
                                            rawNetwork = rawVal?.toString()?.trim()?.lowercase().orEmpty().ifEmpty { "tcp" }
                                            when (rawNetwork) {
                                                "h2", "http" -> bean.type = "http"
                                                "ws", "grpc", "httpupgrade", "quic", "tcp" -> bean.type = rawNetwork
                                                "xhttp", "splithttp" -> {
                                                    if (bean is VMessBean && bean.isVLESS) {
                                                        bean.type = "xhttp"
                                                    } else {
                                                        skippedKnownUnsupported++
                                                        return@runCatching
                                                    }
                                                }
                                                else -> {
                                                    skippedKnownUnsupported++
                                                    return@runCatching
                                                }
                                            }
                                        }

                                        "smux" -> (rawVal as? Map<*, *>)?.also { smux ->
                                            for ((sk, sv) in smux) {
                                                when (sk?.toString()) {
                                                    "enabled" -> bean.enableMux = smux.optBool("enabled")

                                                    "protocol" -> when (sv?.toString()?.trim()?.lowercase()) {
                                                        "smux" -> bean.muxType = 1
                                                        "yamux" -> bean.muxType = 2
                                                        "h2mux" -> bean.muxType = 0
                                                    }

                                                    "max-streams" -> sv?.toString()?.toIntOrNull()?.let {
                                                        bean.muxConcurrency = it
                                                    }

                                                    "padding" -> bean.muxPadding = smux.optBool("padding")
                                                }
                                            }
                                        }

                                        "ech-opts" -> (rawVal as? Map<*, *>)?.also { ech ->
                                            bean.enableECH = ech.optBool("enable")
                                            ech.optStr("config")?.trim()?.takeIf { it.isNotEmpty() }?.let { cfg ->
                                                bean.echConfig = normalizeEchConfigPem(cfg)
                                            }
                                        }
                                    }
                                }

                                if (bean is VMessBean && !sawPacketEncoding) {
                                    if (bean.isVLESS) {
                                        bean.packetEncoding = when {
                                            legacyXudp == true -> 2
                                            legacyPacketAddr == true -> 1
                                            legacyXudp == false -> 0
                                            else -> 2
                                        }
                                    } else if (legacyXudp != null || legacyPacketAddr != null) {
                                        bean.packetEncoding = when {
                                            legacyXudp == true -> 2
                                            legacyPacketAddr == true -> 1
                                            else -> 0
                                        }
                                    }
                                }

                                // Pass 2: parse reality & transport sub-maps ONLY for the declared network
                                (proxy["reality-opts"] as? Map<*, *>)?.also { reality ->
                                    for ((rk, rv) in reality) {
                                        bean.security = "tls"
                                        when (rk?.toString()) {
                                            "public-key" -> bean.realityPubKey = rv?.toString()
                                            "short-id" -> bean.realityShortId = rv?.toString()
                                        }
                                    }
                                }

                                when (rawNetwork) {
                                    "xhttp", "splithttp" -> {
                                        val xhttpOpts = (proxy["xhttp-opts"] ?: proxy["splithttp-opts"]) as? Map<*, *>
                                        xhttpOpts?.also { opts ->
                                            bean.type = "xhttp"
                                            val extraHeaders = LinkedHashMap<String, String>()
                                            var baseExtraObj: JsonObject? = null
                                            val topLevelExtra = JsonObject()
                                            for ((xk, xv) in opts) {
                                                if (xv == null) continue
                                                val normKey = xk?.toString()?.trim().orEmpty()
                                                when (normKey.lowercase()) {
                                                    "path" -> bean.path = xv.toString()
                                                    "host" -> bean.host = xv.toString().trim().replace("\r", "").replace("\n", "")
                                                    "mode" -> bean.xhttpMode = xv.toString()
                                                    "extra" -> {
                                                        baseExtraObj = when (xv) {
                                                            is Map<*, *> -> yamlAnyToGsonElement(xv).takeIf { it.isJsonObject }?.asJsonObject
                                                            else -> runCatching {
                                                                JsonParser.parseString(xv.toString()).takeIf { it.isJsonObject }?.asJsonObject
                                                            }.getOrNull()
                                                        }
                                                        if (baseExtraObj == null) {
                                                            bean.xhttpExtra = xv.toString()
                                                        }
                                                    }
                                                    "headers" -> (xv as? Map<*, *>)?.forEach { (rawK, rawV) ->
                                                        val hk = rawK?.toString()?.trim()?.replace("\r", "")?.replace("\n", "").orEmpty()
                                                        if (hk.isEmpty()) return@forEach
                                                        val hv = when (rawV) {
                                                            is List<*> -> rawV.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }.firstOrNull()
                                                            else -> rawV?.toString()?.trim()
                                                        }?.replace("\r", "")?.replace("\n", "").orEmpty()
                                                        if (hv.isEmpty()) return@forEach
                                                        if (hk.equals("host", ignoreCase = true)) {
                                                            if (bean.host.isNullOrBlank()) bean.host = hv
                                                        } else {
                                                            extraHeaders[hk] = hv
                                                        }
                                                    }
                                                    "no-grpc-header", "nogrpcheader",
                                                    "x-padding-bytes", "xpaddingbytes",
                                                    "x-padding-obfs-mode", "xpaddingobfsmode",
                                                    "x-padding-key", "xpaddingkey",
                                                    "x-padding-header", "xpaddingheader",
                                                    "x-padding-placement", "xpaddingplacement",
                                                    "x-padding-method", "xpaddingmethod",
                                                    "uplink-http-method", "uplinkhttpmethod",
                                                    "session-placement", "sessionplacement",
                                                    "session-key", "sessionkey",
                                                    "session-table", "sessiontable",
                                                    "session-length", "sessionlength",
                                                    "seq-placement", "seqplacement",
                                                    "seq-key", "seqkey",
                                                    "uplink-data-placement", "uplinkdataplacement",
                                                    "uplink-data-key", "uplinkdatakey",
                                                    "uplink-chunk-size", "uplinkchunksize",
                                                    "sc-max-each-post-bytes", "scmaxeachpostbytes",
                                                    "sc-min-posts-interval-ms", "scminpostsintervalms",
                                                    "max-receive-buffer-per-stream", "maxreceivebufferperstream",
                                                    "reuse-settings", "reusesettings", "xmux",
                                                    "download-settings", "downloadsettings" -> {
                                                        topLevelExtra.add(normKey, yamlAnyToGsonElement(xv))
                                                    }
                                                }
                                            }
                                            if (extraHeaders.isNotEmpty()) {
                                                bean.headers = extraHeaders.entries.joinToString("\n") { (k, v) -> "$k: $v" }
                                            }
                                            if (baseExtraObj != null || topLevelExtra.size() > 0) {
                                                val merged = JsonObject()
                                                baseExtraObj?.entrySet()?.forEach { (k, v) -> merged.add(k, v) }
                                                topLevelExtra.entrySet().forEach { (k, v) ->
                                                    if (!merged.has(k)) merged.add(k, v)
                                                }
                                                bean.xhttpExtra = merged.toString()
                                            }
                                        }
                                    }

                                    "ws", "httpupgrade" -> {
                                        val wsOpts = (proxy["ws-opts"] ?: proxy["http-upgrade-opts"]) as? Map<*, *>
                                        val extraHeaders = LinkedHashMap<String, String>()
                                        fun consumeHeadersMap(map: Map<*, *>?) {
                                            map?.forEach { (rawK, rawV) ->
                                                val hk = rawK?.toString()?.trim()?.replace("\r", "")?.replace("\n", "").orEmpty()
                                                if (hk.isEmpty()) return@forEach
                                                val hv = when (rawV) {
                                                    is List<*> -> rawV.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }.firstOrNull()
                                                    else -> rawV?.toString()?.trim()
                                                }?.replace("\r", "")?.replace("\n", "").orEmpty()
                                                if (hv.isEmpty()) return@forEach
                                                if (hk.equals("host", ignoreCase = true)) {
                                                    bean.host = hv
                                                } else {
                                                    extraHeaders[hk] = hv
                                                }
                                            }
                                        }
                                        // Support legacy Clash top-level ws-path / ws-headers alongside ws-opts.
                                        proxy["ws-path"]?.toString()?.takeIf { it.isNotBlank() }?.let {
                                            bean.path = it
                                        }
                                        consumeHeadersMap(proxy["ws-headers"] as? Map<*, *>)
                                        wsOpts?.also { ws ->
                                            for ((wk, wv) in ws) {
                                                when (wk?.toString()) {
                                                    "headers" -> consumeHeadersMap(wv as? Map<*, *>)

                                                    "host" -> if (bean.host.isNullOrBlank()) {
                                                        bean.host = wv?.toString()?.trim()?.replace("\r", "")?.replace("\n", "")
                                                    }

                                                    "path" -> bean.path = wv?.toString()

                                                    "max-early-data" -> {
                                                        bean.wsMaxEarlyData = wv?.toString()?.toIntOrNull()
                                                    }

                                                    "early-data-header-name" -> {
                                                        bean.earlyDataHeaderName = wv?.toString()
                                                    }

                                                    "v2ray-http-upgrade" -> {
                                                        if (ws.optBool("v2ray-http-upgrade")) {
                                                            bean.type = "httpupgrade"
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        if (extraHeaders.isNotEmpty()) {
                                            bean.headers = extraHeaders.entries.joinToString("\n") { (k, v) -> "$k: $v" }
                                        }
                                    }

                                    "h2" -> {
                                        (proxy["h2-opts"] as? Map<*, *>)?.also { h2 ->
                                            for ((hk, hv) in h2) {
                                                when (hk?.toString()) {
                                                    "host" -> bean.host = (hv as? List<*>)?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }?.joinToString(",")
                                                        ?: hv?.toString()

                                                    "path" -> bean.path = hv?.toString()
                                                }
                                            }
                                        }
                                    }

                                    "http" -> {
                                        (proxy["http-opts"] as? Map<*, *>)?.also { http ->
                                            val extraHeaders = LinkedHashMap<String, String>()
                                            for ((hk, hv) in http) {
                                                when (hk?.toString()) {
                                                    "method" -> bean.httpMethod = hv?.toString()
                                                    "path" -> bean.path = (hv as? List<*>)?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }?.firstOrNull()
                                                        ?: hv?.toString()
                                                    "headers" -> (hv as? Map<*, *>)?.forEach { (rk, rv) ->
                                                        val k = rk?.toString()?.trim()?.replace("\r", "")?.replace("\n", "").orEmpty()
                                                        if (k.isEmpty()) return@forEach
                                                        val v = when (rv) {
                                                            is List<*> -> rv.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }.joinToString(",")
                                                            else -> rv?.toString()?.trim().orEmpty()
                                                        }.replace("\r", "").replace("\n", "")
                                                        if (v.isEmpty()) return@forEach
                                                        if (k.equals("host", ignoreCase = true)) {
                                                            bean.host = v
                                                        } else {
                                                            extraHeaders[k] = v
                                                        }
                                                    }
                                                }
                                            }
                                            if (extraHeaders.isNotEmpty()) {
                                                bean.headers = extraHeaders.entries.joinToString("\n") { (k, v) -> "$k: $v" }
                                            }
                                        }
                                    }

                                    "grpc" -> {
                                        (proxy["grpc-opts"] as? Map<*, *>)?.also { grpc ->
                                            for ((gk, gv) in grpc) {
                                                if (gk?.toString() == "grpc-service-name") {
                                                    bean.path = gv?.toString()
                                                }
                                            }
                                        }
                                    }
                                }

                                if (proxy.hasCertSha256Pin()) {
                                    bean.allowInsecure = false
                                    val pins = proxy.extractCertSha256Pins()
                                    if (pins.isNotEmpty()) {
                                        bean.pinnedPeerCertificateSha256 = pins
                                    }
                                }
                                if (explicitClientFpSpecified) {
                                    explicitClientFpBeans.add(bean)
                                }
                                proxies.add(bean)
                            }

                            "snell" -> {
                                val bean = moe.matsuri.nb4a.proxy.snell.SnellBean()
                                for ((rawKey, rawVal) in proxy) {
                                    if (rawVal == null) continue
                                    when (rawKey?.toString()?.replace("_", "-")) {
                                        "name" -> bean.name = rawVal.toString()
                                        "server" -> bean.serverAddress = rawVal.toString().trim().removeSurrounding("[", "]")
                                        "port" -> bean.serverPort = rawVal.toString().toIntOrNull()?.takeIf { it in 1..65535 } ?: return@runCatching
                                        "psk" -> bean.psk = rawVal.toString()
                                        "userkey", "user-key" -> bean.userkey = rawVal.toString()
                                        "version" -> bean.version = rawVal.toString().toIntOrNull() ?: 4
                                        "mode" -> bean.mode = rawVal.toString().trim().lowercase()
                                        "reuse" -> bean.reuse = proxy.optBool(rawKey.toString())
                                        "obfs-opts" -> {
                                            (rawVal as? Map<*, *>)?.let { obfs ->
                                                bean.obfsMode = obfs["mode"]?.toString()?.trim()?.lowercase() ?: "none"
                                                bean.obfsHost = obfs["host"]?.toString()?.trim() ?: ""
                                            }
                                        }
                                    }
                                }
                                if (bean.serverAddress.isNullOrBlank()) return@runCatching
                                if (bean.version != null && bean.version !in 4..6) {
                                    // Snell v1-v3 are intentionally unsupported; count as skipped rather than malformed.
                                    skippedKnownUnsupported++
                                    return@runCatching
                                }
                                proxies.add(bean)
                            }

                            "mieru" -> proxies.addAll(parseClashMieru(proxy, reservedNames))

                            "juicity" -> {
                                val bean = io.nekohasekai.sagernet.fmt.juicity.JuicityBean()
                                for ((rawKey, rawVal) in proxy) {
                                    if (rawVal == null) continue
                                    when (rawKey?.toString()?.replace("_", "-")) {
                                        "name" -> bean.name = rawVal.toString()
                                        "server" -> bean.serverAddress = rawVal.toString().trim().removeSurrounding("[", "]")
                                        "port" -> bean.serverPort = rawVal.toString().toIntOrNull()?.takeIf { it in 1..65535 } ?: return@runCatching
                                        "uuid" -> bean.uuid = rawVal.toString()
                                        "password" -> bean.password = rawVal.toString()
                                        "sni", "servername", "server-name" -> bean.sni = stripPortFromHostAuthority(rawVal.toString())
                                        "skip-cert-verify" -> bean.allowInsecure = proxy.optBool(rawKey.toString())
                                        "congestion-control", "congestion-controller" -> bean.congestionControl = rawVal.toString()
                                        "pinned-certchain-sha256" -> {
                                            val rawPinStr = rawVal.toString().trim()
                                            if (rawPinStr.isNotEmpty()) {
                                                bean.pinnedCertchainSha256 = normalizePinnedCertChainHash(rawPinStr)
                                                    ?: throw IllegalArgumentException("Invalid Juicity pinned-certchain-sha256")
                                            }
                                        }
                                    }
                                }
                                if (bean.serverAddress.isNullOrBlank()) return@runCatching
                                proxies.add(bean)
                            }

                            "masque" -> {
                                val bean = io.nekohasekai.sagernet.fmt.masque.MASQUEBean()
                                for ((rawKey, rawVal) in proxy) {
                                    if (rawVal == null) continue
                                    when (rawKey?.toString()?.replace("_", "-")) {
                                        "name" -> bean.name = rawVal.toString()
                                        "server" -> bean.serverAddress = rawVal.toString().trim().removeSurrounding("[", "]")
                                        "port" -> bean.serverPort = rawVal.toString().toIntOrNull()?.takeIf { it in 1..65535 } ?: return@runCatching
                                        "private-key" -> bean.privateKey = rawVal.toString()
                                        "public-key", "endpoint-public-key" -> bean.publicKey = rawVal.toString()
                                        "ip", "local-address" -> bean.localAddress = rawVal.toString()
                                        "ipv6", "local-address-v6" -> bean.localAddressV6 = rawVal.toString()
                                        "uri" -> bean.uri = rawVal.toString()
                                        "sni", "servername", "server-name" -> bean.sni = stripPortFromHostAuthority(rawVal.toString())
                                        "mtu" -> bean.mtu = rawVal.toString().toIntOrNull() ?: 1280
                                        "udp" -> bean.udp = proxy.optBool(rawKey.toString())
                                        "network" -> bean.network = rawVal.toString()
                                        "congestion-controller", "congestion-control" -> bean.congestionController = rawVal.toString()
                                        "skip-cert-verify" -> bean.allowInsecure = proxy.optBool(rawKey.toString())
                                        "remote-dns-resolve" -> bean.remoteDnsResolve = proxy.optBool(rawKey.toString())
                                        "dns" -> bean.dns = when (rawVal) {
                                            is List<*> -> rawVal.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
                                                .joinToString("\n")
                                            is String -> rawVal.listByLineOrComma().joinToString("\n")
                                            else -> bean.dns
                                        }
                                    }
                                }
                                if (bean.serverAddress.isNullOrBlank()) return@runCatching
                                if (proxy.hasCertSha256Pin()) {
                                    throw IllegalArgumentException("MASQUE does not support certificate SHA-256 fingerprint pinning")
                                }
                                proxies.add(bean)
                            }

                            "anytls" -> {
                                val bean = AnyTLSBean()
                                var explicitClientFpSpecified = false
                                for ((rawKey, rawVal) in proxy) {
                                    if (rawVal == null) continue
                                    when (rawKey?.toString()?.replace("_", "-")) {
                                        "name" -> bean.name = rawVal.toString()
                                        "server" -> bean.serverAddress = rawVal.toString().trim().removeSurrounding("[", "]")
                                        "port" -> bean.serverPort = rawVal.toString().toIntOrNull()?.takeIf { it in 1..65535 } ?: return@runCatching
                                        "password" -> bean.password = rawVal.toString()
                                        "client-fingerprint" -> {
                                            explicitClientFpSpecified = true
                                            bean.utlsFingerprint = normalizeUtlsFingerprint(rawVal.toString())
                                        }
                                        "fingerprint" -> bean.certificateSha256 =
                                            moe.matsuri.nb4a.proxy.anytls.parseAnyTLSClashCertificatePin(rawVal)

                                        "sni", "server-name", "servername" -> bean.sni = stripPortFromHostAuthority(rawVal.toString())
                                        "skip-cert-verify", "insecure", "allow-insecure" -> bean.allowInsecure =
                                            proxy.optBool(rawKey.toString())

                                        "alpn" -> {
                                            val alpn = when (rawVal) {
                                                is List<*> -> rawVal.mapNotNull { it?.toString() }
                                                is String -> listOf(rawVal)
                                                else -> null
                                            }
                                            bean.alpn = alpn?.joinToString("\n")
                                        }

                                        "ech-opts" -> (rawVal as? Map<*, *>)?.also { ech ->
                                            val enabled = ech.optBool("enable")
                                            bean.enableECH = enabled
                                            if (enabled) {
                                                ech.optStr("config")?.trim()?.takeIf { it.isNotEmpty() }?.let { cfg ->
                                                    bean.echConfig = normalizeEchConfigPem(cfg)
                                                }
                                            } else {
                                                bean.echConfig = ""
                                            }
                                        }

                                        "idle-session-check-interval" -> {
                                            val v = rawVal.toString().trim()
                                            if (v.isNotEmpty()) {
                                                bean.idleSessionCheckInterval = if (v.all { it.isDigit() }) "${v}s" else v
                                            }
                                        }

                                        "idle-session-timeout" -> {
                                            val v = rawVal.toString().trim()
                                            if (v.isNotEmpty()) {
                                                bean.idleSessionTimeout = if (v.all { it.isDigit() }) "${v}s" else v
                                            }
                                        }

                                        "min-idle-session" -> rawVal.toString().trim().toIntOrNull()?.let {
                                            bean.minIdleSession = it
                                        }

                                        "client-metadata" -> bean.clientMetadata = rawVal.toString().trim()
                                    }
                                }
                                if (bean.serverAddress.isNullOrBlank()) return@runCatching
                                if (!bean.certificateSha256.isNullOrBlank()) {
                                    bean.allowInsecure = false
                                }
                                if (!explicitClientFpSpecified && bean.utlsFingerprint.isNullOrBlank() && globalClientFingerprint.isNotBlank()) {
                                    bean.utlsFingerprint = normalizeUtlsFingerprint(globalClientFingerprint)
                                }
                                proxies.add(bean)
                            }

                            "hysteria" -> {
                                val bean = HysteriaBean()
                                bean.protocolVersion = 1
                                var hopPorts = ""
                                var authBase64: String? = null
                                var authString: String? = null
                                for ((rawKey, rawVal) in proxy) {
                                    if (rawVal == null) continue
                                    when (rawKey?.toString()?.replace("_", "-")) {
                                        "name" -> bean.name = rawVal.toString()
                                        "server" -> bean.serverAddress = rawVal.toString().trim().removeSurrounding("[", "]")
                                        "port" -> bean.serverPorts = rawVal.toString()
                                        "ports" -> hopPorts = rawVal.toString()
                                        "hop-interval" -> rawVal.toString().trim().removeSuffix("s").removeSuffix("S").trim().toIntOrNull()?.takeIf { it > 0 }?.let {
                                            bean.hopInterval = it
                                        }

                                        "protocol" -> when (rawVal.toString().trim().lowercase()) {
                                            "wechat-video" -> bean.protocol = HysteriaBean.PROTOCOL_WECHAT_VIDEO
                                            "faketcp" -> bean.protocol = HysteriaBean.PROTOCOL_FAKETCP
                                            "udp" -> bean.protocol = HysteriaBean.PROTOCOL_UDP
                                        }

                                        "obfs" -> bean.obfuscation = rawVal.toString()

                                        "auth" -> rawVal.toString().trim().takeIf { it.isNotEmpty() }?.let {
                                            authBase64 = it
                                        }

                                        "auth-str" -> rawVal.toString().takeIf { it.isNotEmpty() }?.let {
                                            authString = it
                                        }

                                        "sni", "servername", "server-name" -> bean.sni = stripPortFromHostAuthority(rawVal.toString())

                                        "skip-cert-verify" -> bean.allowInsecure =
                                            proxy.optBool(rawKey.toString())

                                        "up" -> bean.uploadMbps =
                                            parseClashBandwidthMbps(rawVal.toString()) ?: 100

                                        "down" -> bean.downloadMbps =
                                            parseClashBandwidthMbps(rawVal.toString()) ?: 100

                                        "recv-window-conn" -> bean.streamReceiveWindow =
                                            rawVal.toString().toIntOrNull() ?: 0

                                        "recv-window" -> bean.connectionReceiveWindow =
                                            rawVal.toString().toIntOrNull() ?: 0

                                        "disable-mtu-discovery" -> bean.disableMtuDiscovery =
                                            proxy.optBool(rawKey.toString())

                                        "alpn" -> {
                                            val alpn = when (rawVal) {
                                                is List<*> -> rawVal.mapNotNull { it?.toString() }
                                                is String -> listOf(rawVal)
                                                else -> null
                                            }
                                            bean.alpn = alpn?.joinToString("\n") ?: "h3"
                                        }
                                    }
                                }
                                if (bean.serverAddress.isNullOrBlank()) return@runCatching
                                if (!authBase64.isNullOrEmpty()) {
                                    bean.authPayloadType = HysteriaBean.TYPE_BASE64
                                    bean.authPayload = authBase64
                                } else if (!authString.isNullOrEmpty()) {
                                    bean.authPayloadType = HysteriaBean.TYPE_STRING
                                    bean.authPayload = authString
                                }
                                if (proxy.hasCertSha256Pin()) {
                                    bean.allowInsecure = false
                                    val pins = proxy.extractCertSha256Pins()
                                    if (pins.isNotEmpty()) bean.pinnedPeerCertificateSha256 = pins
                                }
                                if (hopPorts.isNotBlank()) {
                                    bean.serverPorts = hopPorts
                                }
                                proxies.add(bean)
                            }

                            "hysteria2" -> {
                                val bean = HysteriaBean()
                                bean.protocolVersion = 2
                                var hopPorts = ""
                                var obfsType = ""
                                var obfsPassword = ""
                                for ((rawKey, rawVal) in proxy) {
                                    if (rawVal == null) continue
                                    when (rawKey?.toString()?.replace("_", "-")) {
                                        "name" -> bean.name = rawVal.toString()
                                        "server" -> bean.serverAddress = rawVal.toString().trim().removeSurrounding("[", "]")
                                        "port" -> bean.serverPorts = rawVal.toString()
                                        "ports" -> hopPorts = rawVal.toString()
                                        "hop-interval" -> rawVal.toString().trim().removeSuffix("s").removeSuffix("S").trim().toIntOrNull()?.takeIf { it > 0 }?.let {
                                            bean.hopInterval = it
                                        }

                                        "obfs" -> obfsType = rawVal.toString().trim().lowercase()
                                        "obfs-password" -> obfsPassword = rawVal.toString()

                                        "password" -> bean.authPayload = rawVal.toString()

                                        "sni", "servername", "server-name" -> bean.sni = stripPortFromHostAuthority(rawVal.toString())

                                        "skip-cert-verify" -> bean.allowInsecure =
                                            proxy.optBool(rawKey.toString())

                                        "up" -> bean.uploadMbps =
                                            parseClashBandwidthMbps(rawVal.toString()) ?: 0

                                        "down" -> bean.downloadMbps =
                                            parseClashBandwidthMbps(rawVal.toString()) ?: 0
                                    }
                                }
                                if (bean.serverAddress.isNullOrBlank()) return@runCatching
                                if (obfsType.isNotEmpty() && obfsType != "none" && obfsType != "salamander") {
                                    skippedKnownUnsupported++
                                    return@runCatching
                                }
                                if (obfsType == "salamander" && obfsPassword.isNotEmpty()) {
                                    bean.obfuscation = obfsPassword
                                }
                                if (proxy.hasCertSha256Pin()) {
                                    bean.allowInsecure = false
                                    val pins = proxy.extractCertSha256Pins()
                                    if (pins.isNotEmpty()) bean.pinnedPeerCertificateSha256 = pins
                                }
                                if (hopPorts.isNotBlank()) {
                                    bean.serverPorts = hopPorts
                                }
                                proxies.add(bean)
                            }

                            "tuic" -> {
                                val bean = TuicBean()
                                var ip = ""
                                var v4Token: String? = null
                                var v5Password: String? = null
                                var explicitVersion: Int? = null
                                for ((rawKey, rawVal) in proxy) {
                                    if (rawVal == null) continue
                                    when (rawKey?.toString()?.replace("_", "-")) {
                                        "name" -> bean.name = rawVal.toString()
                                        "server" -> bean.serverAddress = rawVal.toString().trim().removeSurrounding("[", "]")
                                        "ip" -> ip = rawVal.toString().trim().removeSurrounding("[", "]")
                                        "port" -> bean.serverPort = rawVal.toString().toIntOrNull()?.takeIf { it in 1..65535 } ?: return@runCatching
                                        "version" -> explicitVersion = rawVal.toString().trim().toIntOrNull()

                                        "token" -> {
                                            rawVal.toString().trim().takeIf { it.isNotEmpty() }?.let {
                                                v4Token = it
                                            }
                                        }

                                        "uuid" -> bean.uuid = rawVal.toString().trim()

                                        "password" -> v5Password = rawVal.toString()

                                        "skip-cert-verify" -> bean.allowInsecure =
                                            proxy.optBool(rawKey.toString())

                                        "disable-sni" -> bean.disableSNI =
                                            proxy.optBool(rawKey.toString())

                                        "reduce-rtt" -> bean.reduceRTT =
                                            proxy.optBool(rawKey.toString())

                                        "sni", "servername", "server-name" -> bean.sni = stripPortFromHostAuthority(rawVal.toString())

                                        "alpn" -> {
                                            val alpn = when (rawVal) {
                                                is List<*> -> rawVal.mapNotNull { it?.toString() }
                                                is String -> listOf(rawVal)
                                                else -> null
                                            }
                                            bean.alpn = alpn?.joinToString("\n")
                                        }

                                        "congestion-controller" -> bean.congestionController =
                                            rawVal.toString()

                                        "udp-relay-mode" -> bean.udpRelayMode = rawVal.toString()
                                    }
                                }
                                if (!bean.uuid.isNullOrBlank()) {
                                    bean.protocolVersion = explicitVersion ?: 5
                                    bean.token = v5Password ?: v4Token ?: ""
                                } else if (!v4Token.isNullOrBlank()) {
                                    bean.protocolVersion = explicitVersion ?: 4
                                    bean.token = v4Token
                                } else {
                                    bean.protocolVersion = explicitVersion ?: 5
                                    bean.token = v5Password ?: ""
                                }
                                if (ip.isNotBlank()) {
                                    if (bean.sni.isNullOrBlank() && !bean.serverAddress.isNullOrBlank() && !bean.serverAddress!!.isIpAddress()) {
                                        bean.sni = stripPortFromHostAuthority(bean.serverAddress)
                                    }
                                    bean.serverAddress = ip
                                }
                                if (proxy.hasCertSha256Pin()) {
                                    bean.allowInsecure = false
                                    val pins = proxy.extractCertSha256Pins()
                                    if (pins.isNotEmpty()) bean.pinnedPeerCertificateSha256 = pins
                                }
                                if (bean.serverAddress.isNullOrBlank()) return@runCatching
                                proxies.add(bean)
                            }

                            "wireguard" -> {
                                val firstPeer = (proxy["peers"] as? List<*>)?.firstOrNull() as? Map<*, *>
                                val server = (proxy.optStr("server") ?: firstPeer?.optStr("server"))
                                    ?.trim()?.removeSurrounding("[", "]")
                                    ?.takeIf { it.isNotEmpty() } ?: return@runCatching
                                val port = (proxy.optInt("port") ?: firstPeer?.optInt("port"))
                                    ?.takeIf { it in 1..65535 } ?: return@runCatching
                                val privateKey = proxy.optStr("private-key")?.trim()
                                    ?.takeIf { it.isNotEmpty() } ?: return@runCatching
                                val publicKey = (proxy.optStr("public-key") ?: firstPeer?.optStr("public-key"))
                                    ?.trim()?.takeIf { it.isNotEmpty() } ?: return@runCatching
                                val addresses = buildList {
                                    proxy.optStr("ip")?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                                    proxy.optStr("ipv6")?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                                }
                                if (addresses.isEmpty()) return@runCatching
                                val rawReserved = proxy["reserved"] ?: firstPeer?.get("reserved")
                                val reservedStr = when (rawReserved) {
                                    is List<*> -> rawReserved.mapNotNull { it?.toString()?.trim()?.toIntOrNull() }
                                        .takeIf { it.size == 3 }?.joinToString(",")
                                    is String -> rawReserved.trim().takeIf { it.isNotEmpty() }
                                    else -> null
                                }
                                val rawAllowed = proxy["allowed-ips"] ?: firstPeer?.get("allowed-ips")
                                val allowedIpsStr = when (rawAllowed) {
                                    is List<*> -> rawAllowed.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
                                        .joinToString(",")
                                    is String -> rawAllowed.trim()
                                    else -> ""
                                }
                                val psk = proxy.optStr("pre-shared-key")
                                    ?: proxy.optStr("preshared-key")
                                    ?: firstPeer?.optStr("pre-shared-key")
                                    ?: firstPeer?.optStr("preshared-key")
                                val keepalive = (
                                    proxy.optInt("persistent-keepalive")
                                        ?: firstPeer?.optInt("persistent-keepalive")
                                    )?.takeIf { it in 1..65535 }
                                proxies.add(WireGuardBean().apply {
                                    name = proxy.optStr("name")
                                    serverAddress = server
                                    serverPort = port
                                    this.privateKey = privateKey
                                    peerPublicKey = publicKey
                                    peerPreSharedKey = psk
                                    localAddress = addresses.joinToString("\n")
                                    if (!reservedStr.isNullOrBlank()) reserved = reservedStr
                                    if (allowedIpsStr.isNotBlank()) allowedIps = allowedIpsStr
                                    proxy.optInt("mtu")?.takeIf { it in 576..65535 }?.let { mtu = it }
                                    keepalive?.let { persistentKeepalive = it }
                                })
                            }

                            else -> {
                                if (proxyType != null && proxyType in KNOWN_UNSUPPORTED_CLASH_TYPES) {
                                    skippedKnownUnsupported++
                                }
                            }
                        }
                    }.onFailure { err ->
                        if (err is CancellationException || err is InvalidMieruPortsException || forSubscription) throw err
                        Logs.w("Skip malformed proxy entry in YAML: ${err.readableMessage}")
                    }
                    // A multi-binding row may yield several nodes. It cannot make up for a missing row.
                    if (proxies.size > before) parsedEntries++
                }

                if (forSubscription && (parsedEntries + skippedKnownUnsupported != rawProxies.size ||
                        (rawProxies.isNotEmpty() && proxies.isEmpty()))
                ) {
                    error("Incomplete Clash subscription: parsed $parsedEntries (skipped $skippedKnownUnsupported unsupported) of ${rawProxies.size} entries")
                }

                // Fix ent
                proxies.forEach {
                    it.initializeDefaultValues()
                    if (it is StandardV2RayBean) {
                        // 1. SNI: only take the first DNS hostname (without :port) if host was imported.
                        if (it.isTLS() && it.sni.isNullOrBlank() && !it.host.isNullOrBlank()) {
                            val cleanHost = extractTlsSniHostFromAuthority(it.host)
                            if (cleanHost.isNotEmpty()) {
                                it.sni = cleanHost
                            }
                        }
                        // 2. globalClientFingerprint
                        if (it !in explicitClientFpBeans && it.utlsFingerprint.isNullOrBlank()) {
                            val globalFp = globalClientFingerprint.trim()
                            if (!it.realityPubKey.isNullOrBlank()) {
                                it.utlsFingerprint = normalizeUtlsFingerprint(globalFp).ifEmpty { "chrome" }
                            } else if (it.isTLS() && globalFp.isNotEmpty()) {
                                it.utlsFingerprint = normalizeUtlsFingerprint(globalFp)
                            }
                        }
                    }
                }
                return proxies
            } catch (e: YAMLException) {
                if (forSubscription) error("Malformed Clash subscription YAML")
                Logs.w(e)
            }
        } else if (text.contains("[Interface]")) {
            // wireguard
            try {
                proxies.addAll(parseWireGuard(text).map {
                    if (fileName.isNotBlank()) it.name = fileName.removeSuffix(".conf")
                    it
                })
                return proxies
            } catch (e: Exception) {
                Logs.w(e)
            }
        }

        val trimmed = text.trim()
        if (forSubscription && isLikelyHtmlDocument(trimmed)) {
            error("HTML response cannot be imported as a subscription")
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                validateJsonNestingDepth(trimmed)
                if (trimmed.startsWith("{")) {
                    parseSingBoxJsonOutboundsAndEndpoints(trimmed, forSubscription = forSubscription)?.let {
                        return if (forSubscription) sanitizeSubscriptionBeans(it) else it
                    }
                }
                val json = JSONTokener(trimmed).nextValue()
                val parsed = parseJSON(json, forSubscription = forSubscription)
                return if (forSubscription) sanitizeSubscriptionBeans(parsed) else parsed
            } catch (e: CancellationException) {
                throw e
            } catch (e: StackOverflowError) {
                if (forSubscription) {
                    throw IllegalStateException("Malformed JSON subscription: nesting depth exceeded", e)
                }
            } catch (e: Exception) {
                if (forSubscription) {
                    throw IllegalStateException("Malformed JSON subscription: ${e.message}", e)
                }
            }
        }
        val trimmedLower = trimmed.lowercase()
        val isExplicitPlainText = trimmedLower.startsWith("snell://") ||
                trimmedLower.startsWith("mieru://") ||
                trimmedLower.startsWith("mierus://") ||
                trimmedLower.startsWith("vmess://") ||
                trimmedLower.startsWith("vless://") ||
                trimmedLower.startsWith("ss://") ||
                trimmedLower.startsWith("ssr://") ||
                trimmedLower.startsWith("brook://") ||
                trimmedLower.startsWith("trojan://") ||
                trimmedLower.startsWith("trojan-go://") ||
                trimmedLower.startsWith("naive+") ||
                trimmedLower.startsWith("hysteria://") ||
                trimmedLower.startsWith("hysteria2://") ||
                trimmedLower.startsWith("hy2://") ||
                trimmedLower.startsWith("tuic://") ||
                trimmedLower.startsWith("juicity://") ||
                trimmedLower.startsWith("masque://") ||
                trimmedLower.startsWith("anytls://") ||
                trimmedLower.startsWith("socks://") ||
                trimmedLower.startsWith("socks4://") ||
                trimmedLower.startsWith("socks4a://") ||
                trimmedLower.startsWith("socks5://") ||
                trimmedLower.startsWith("wg://") ||
                trimmedLower.startsWith("wireguard://") ||
                trimmedLower.startsWith("http://") ||
                trimmedLower.startsWith("https://") ||
                trimmedLower.startsWith("sn://")

        if (isExplicitPlainText) {
            try {
                val parsed = parseProxies(text, forSubscription = forSubscription)
                val safe = if (forSubscription) sanitizeSubscriptionBeans(parsed) else parsed
                return safe.takeIf { it.isNotEmpty() } ?: error("Not found")
            } catch (e: SubscriptionFoundException) {
                throw e
            } catch (e: SubscriptionParseException) {
                throw e
            } catch (ignored: Exception) {
            }
        }

        try {
            val decoded = text.decodeBase64UrlSafe()
            if (forSubscription && isLikelyHtmlDocument(decoded)) {
                error("HTML response cannot be imported as a subscription")
            }
            val parsed = parseProxies(decoded, forSubscription = forSubscription)
            val safe = if (forSubscription) sanitizeSubscriptionBeans(parsed) else parsed
            return safe.takeIf { it.isNotEmpty() } ?: error("Not found")
        } catch (e: SubscriptionFoundException) {
            throw e
        } catch (e: SubscriptionParseException) {
            throw e
        } catch (e: Exception) {
            if (!forSubscription) Logs.d(e.message ?: "Base64 decode fallback")
        }

        try {
            val parsed = parseProxies(text, forSubscription = forSubscription)
            val safe = if (forSubscription) sanitizeSubscriptionBeans(parsed) else parsed
            return safe.takeIf { it.isNotEmpty() } ?: error("Not found")
        } catch (e: SubscriptionFoundException) {
            throw e
        } catch (e: SubscriptionParseException) {
            throw e
        } catch (ignored: Exception) {
        }

        return null
    }

    internal fun normalizeEchConfigPem(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.contains("-----BEGIN ")) return trimmed
        val compact = trimmed.filterNot { it.isWhitespace() }
        val wrapped = compact.chunked(64).joinToString("\n")
        return "-----BEGIN ECH CONFIGS-----\n$wrapped\n-----END ECH CONFIGS-----"
    }

    internal fun parseClashBandwidthMbps(raw: String?): Int? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val match = Regex(
            """^(\d+(?:\.\d+)?)\s*(bps|kbps|mbps|gbps|tbps|b/s|kb/s|mb/s|gb/s|k|m|g)?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(text) ?: return null
        val value = match.groupValues[1].toDoubleOrNull() ?: return null
        if (value <= 0.0) return 0
        val unit = match.groupValues[2].lowercase()
        val mbps = when (unit) {
            "", "mbps", "m" -> value
            "gbps", "g" -> value * 1000.0
            "tbps" -> value * 1_000_000.0
            "kbps", "k" -> value / 1000.0
            "bps" -> value / 1_000_000.0
            "mb/s" -> value * 8.0
            "gb/s" -> value * 8000.0
            "kb/s" -> (value * 8.0) / 1000.0
            "b/s" -> (value * 8.0) / 1_000_000.0
            else -> value
        }
        return mbps.toInt().coerceAtLeast(1)
    }

    fun clashCipher(cipher: String): String {
        return when (cipher) {
            "dummy" -> "none"
            else -> cipher
        }
    }

    private fun parseWireGuardIniSections(conf: String): Map<String, List<Map<String, List<String>>>> {
        val sections = LinkedHashMap<String, MutableList<LinkedHashMap<String, MutableList<String>>>>()
        var currentSection: LinkedHashMap<String, MutableList<String>>? = null
        var lineCount = 0
        for (rawLine in conf.lineSequence()) {
            lineCount++
            if (lineCount > 10_000) error("WireGuard configuration exceeds maximum line count")
            val commentIdx = rawLine.indexOfAny(charArrayOf('#', ';'))
            val trimmed = (if (commentIdx >= 0) rawLine.substring(0, commentIdx) else rawLine).trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                val sectionName = trimmed.substring(1, trimmed.length - 1).trim()
                if (sectionName.isNotEmpty()) {
                    val map = LinkedHashMap<String, MutableList<String>>()
                    sections.getOrPut(sectionName) { ArrayList() }.add(map)
                    currentSection = map
                }
                continue
            }
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx <= 0 || currentSection == null) continue
            val key = trimmed.substring(0, eqIdx).trim()
            val value = trimmed.substring(eqIdx + 1).trim()
            if (key.isNotEmpty()) {
                currentSection.getOrPut(key) { ArrayList() }.add(value)
            }
        }
        return sections
    }

    fun parseWireGuard(conf: String): List<WireGuardBean> {
        val sections = parseWireGuardIniSections(conf)
        val iface = sections["Interface"]?.firstOrNull() ?: error("Missing 'Interface' selection")
        val bean = WireGuardBean().applyDefaultValues()
        val localAddresses = iface["Address"]
        if (localAddresses.isNullOrEmpty()) error("Empty address in 'Interface' selection")
        bean.localAddress = localAddresses.flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        bean.privateKey = iface["PrivateKey"]?.lastOrNull()
        iface["MTU"]?.lastOrNull()?.toIntOrNull()?.let { bean.mtu = it }
        val peers = sections["Peer"]
        if (peers.isNullOrEmpty()) error("Missing 'Peer' selections")
        val beans = mutableListOf<WireGuardBean>()
        for (peer in peers) {
            val endpoint = peer["Endpoint"]?.lastOrNull()
            if (endpoint.isNullOrBlank() || !endpoint.contains(":")) {
                continue
            }

            val peerBean = bean.clone()
            peerBean.serverAddress = endpoint.substringBeforeLast(":").trim().removeSurrounding("[", "]")
            peerBean.serverPort = endpoint.substringAfterLast(":").trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: continue
            peerBean.peerPublicKey = peer["PublicKey"]?.lastOrNull() ?: continue
            peerBean.peerPreSharedKey = peer["PresharedKey"]?.lastOrNull()
            // Collect all AllowedIPs entries across repeated INI lines (matches Address handling).
            val allowedIpsEntries = peer["AllowedIPs"]
                ?.flatMap { it.split(",") }
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            if (allowedIpsEntries.isNotEmpty()) {
                peerBean.allowedIps = allowedIpsEntries.joinToString(",")
            }
            peer["PersistentKeepalive"]?.lastOrNull()?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }?.let {
                peerBean.persistentKeepalive = it
            }
            beans.add(peerBean.applyDefaultValues())
        }
        if (beans.isEmpty()) error("Empty available peer list")
        return beans
    }

    private fun sanitizeSingBoxOutboundJsonObject(entry: com.google.gson.JsonObject, forSubscription: Boolean): com.google.gson.JsonObject? {
        if (!forSubscription) return entry
        return sanitizeUntrustedSingBoxOutbound(entry)
    }

    private fun sanitizeSingBoxOutboundOrgJson(entry: JSONObject, forSubscription: Boolean): JSONObject? {
        if (!forSubscription) return entry
        val parsed = runCatching { com.google.gson.JsonParser.parseString(entry.toString()) }.getOrNull()
        if (parsed == null || !parsed.isJsonObject) return null
        val safe = sanitizeUntrustedSingBoxOutbound(parsed.asJsonObject) ?: return null
        return JSONObject(safe.toString())
    }

    internal fun parseSingBoxJsonOutboundsAndEndpoints(
        rawJson: String,
        forSubscription: Boolean = false,
    ): List<AbstractBean>? {
        validateJsonNestingDepth(rawJson)
        val elem = com.google.gson.JsonParser.parseString(rawJson)
        if (!elem.isJsonObject) return null
        val obj = elem.asJsonObject
        if (!obj.has("outbounds") && !obj.has("endpoints")) return null
        val prettyGson = com.google.gson.GsonBuilder().setPrettyPrinting().create()
        val results = ArrayList<AbstractBean>()
        obj.get("outbounds")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { item ->
            if (!item.isJsonObject) return@forEach
            val entry = item.asJsonObject
            val ty = findCaseFoldedJsonPrimitiveString(entry, "type")?.lowercase(java.util.Locale.ROOT)?.trim()
            if (!ty.isNullOrBlank() && ty !in EXCLUDED_SINGBOX_OUTBOUND_TYPES) {
                val safeEntry = sanitizeSingBoxOutboundJsonObject(entry, forSubscription) ?: return@forEach
                results.add(ConfigBean().apply {
                    applyDefaultValues()
                    type = 1
                    config = prettyGson.toJson(safeEntry)
                    name = findCaseFoldedJsonPrimitiveString(entry, "tag")
                })
            }
        }
        obj.get("endpoints")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { item ->
            if (!item.isJsonObject) return@forEach
            val entry = item.asJsonObject
            val ty = findCaseFoldedJsonPrimitiveString(entry, "type")?.lowercase(java.util.Locale.ROOT)?.trim()
            if (ty == "wireguard" || ty == "tailscale") {
                val safeEntry = sanitizeSingBoxOutboundJsonObject(entry, forSubscription) ?: return@forEach
                results.add(ConfigBean().apply {
                    applyDefaultValues()
                    type = 1
                    config = prettyGson.toJson(safeEntry)
                    name = findCaseFoldedJsonPrimitiveString(entry, "tag")
                })
            }
        }
        return results
    }

    private fun findCaseFoldedOrgJsonString(obj: JSONObject, targetLowerKey: String): String? {
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (foldGoJsonKey(k) == targetLowerKey) {
                val v = obj.opt(k)
                if (v is String) return v
            }
        }
        return null
    }

    private fun hasCaseFoldedOrgJsonKey(obj: JSONObject, targetLowerKey: String): Boolean {
        val it = obj.keys()
        while (it.hasNext()) {
            if (foldGoJsonKey(it.next()) == targetLowerKey) return true
        }
        return false
    }

    fun parseJSON(json: Any): List<AbstractBean> = parseJSON(json, forSubscription = false, depth = 0)

    internal fun parseJSON(json: Any, forSubscription: Boolean, depth: Int = 0): List<AbstractBean> {
        if (depth > MAX_JSON_NESTING_DEPTH) {
            throw IllegalArgumentException("JSON nesting depth exceeds limit ($MAX_JSON_NESTING_DEPTH)")
        }
        val proxies = ArrayList<AbstractBean>()

        if (json is JSONObject) {
            val declaredType = findCaseFoldedOrgJsonString(json, "type")?.lowercase(java.util.Locale.ROOT)?.trim()
            val hasSingBoxServer = hasCaseFoldedOrgJsonKey(json, "server")
            val hasSingBoxPort = hasCaseFoldedOrgJsonKey(json, "server_port") || hasCaseFoldedOrgJsonKey(json, "server_ports")
            when {
                json.has("servers") && json.optJSONArray("servers") != null -> {
                    // SIP008 Shadowsocks subscription format
                    val servers = json.getJSONArray("servers")
                    for (i in 0 until servers.length()) {
                        val item = servers.optJSONObject(i)
                        if (item == null) {
                            if (forSubscription) error("Malformed SIP008 server entry at index $i")
                            continue
                        }
                        runCatching {
                            if (item.has("method") && item.has("server")) {
                                proxies.add(item.parseShadowsocks())
                            } else if (forSubscription) {
                                error("Incomplete SIP008 server entry at index $i")
                            }
                        }.onFailure {
                            if (forSubscription) throw it
                            Logs.w(it)
                        }
                    }
                    if (forSubscription && proxies.size != servers.length()) {
                        error("Incomplete SIP008 subscription: parsed ${proxies.size} of ${servers.length()} entries")
                    }
                    proxies.forEach { it.initializeDefaultValues() }
                    return proxies
                }

                // Legacy Hysteria embeds ports in "server". A typed sing-box outbound
                // can also have up_mbps, but needs its own protocol, TLS and ports intact.
                json.has("server") && (json.has("up") || json.has("up_mbps")) &&
                    (declaredType == null || (declaredType == "hysteria" && !hasSingBoxPort)) -> {
                    return listOf(json.parseHysteria1Json().applyDefaultValues())
                }

                json.has("method") -> {
                    return listOf(json.parseShadowsocks().applyDefaultValues())
                }

                json.has("remote_addr") -> {
                    return listOf(json.parseTrojanGo().applyDefaultValues())
                }

                json.has("outbounds") || json.has("endpoints") -> {
                    val results = ArrayList<AbstractBean>()
                    json.optJSONArray("outbounds")
                        ?.filterIsInstance<JSONObject>()
                        ?.forEach { obj ->
                            val ty = findCaseFoldedOrgJsonString(obj, "type")?.lowercase(java.util.Locale.ROOT)?.trim()
                            if (!ty.isNullOrBlank() && ty !in EXCLUDED_SINGBOX_OUTBOUND_TYPES) {
                                val safeObj = sanitizeSingBoxOutboundOrgJson(obj, forSubscription) ?: return@forEach
                                results.add(ConfigBean().apply {
                                    applyDefaultValues()
                                    type = 1
                                    config = safeObj.toStringPretty()
                                    name = findCaseFoldedOrgJsonString(obj, "tag")
                                })
                            }
                        }
                    json.optJSONArray("endpoints")
                        ?.filterIsInstance<JSONObject>()
                        ?.forEach { obj ->
                            val ty = findCaseFoldedOrgJsonString(obj, "type")?.lowercase(java.util.Locale.ROOT)?.trim()
                            if (ty == "wireguard" || ty == "tailscale") {
                                val safeObj = sanitizeSingBoxOutboundOrgJson(obj, forSubscription) ?: return@forEach
                                results.add(ConfigBean().apply {
                                    applyDefaultValues()
                                    type = 1
                                    config = safeObj.toStringPretty()
                                    name = findCaseFoldedOrgJsonString(obj, "tag")
                                })
                            }
                        }
                    return results
                }

                hasSingBoxServer && hasSingBoxPort -> {
                    if (declaredType != null && declaredType !in EXCLUDED_SINGBOX_OUTBOUND_TYPES) {
                        val safeObj = sanitizeSingBoxOutboundOrgJson(json, forSubscription) ?: return emptyList()
                        return listOf(ConfigBean().applyDefaultValues().apply {
                            type = 1
                            config = safeObj.toStringPretty()
                            name = findCaseFoldedOrgJsonString(json, "tag")
                        })
                    }
                }
            }
        } else if (json is JSONArray) {
            for (index in 0 until json.length()) {
                val item = json.opt(index)
                if (item != null && isJsonObjectValid(item)) {
                    proxies.addAll(parseJSON(item, forSubscription = forSubscription, depth = depth + 1))
                } else if (forSubscription) {
                    error("Malformed JSON array subscription entry at index $index")
                }
            }
        } else if (forSubscription) {
            error("Unsupported JSON subscription root type")
        }

        proxies.forEach { it.initializeDefaultValues() }
        return proxies
    }

}

internal data class ReconciledSubscriptionDiff(
    val uniqueCount: Int,
    val toAdd: List<ProxyEntity>,
    val toUpdate: List<ProxyEntity>,
    val toReorderOnly: List<Pair<Long, Long>>,
    val toDelete: List<ProxyEntity>,
    val added: List<String>,
    val updated: Map<String, String>,
    val deleted: List<String>,
    val modifiedBeanIds: Set<Long>,
    val deletedIds: Set<Long>,
    val changed: Int,
)

internal fun reconcileSubscriptionProxies(
    groupId: Long,
    exists: List<ProxyEntity>,
    proxies: List<AbstractBean>,
): ReconciledSubscriptionDiff {
    // Clone each incoming bean before copying existing custom JSON overrides so retrying or
    // inspecting prepared beans never leaks mutated state across attempts.
    val nameMap = proxies.associate { bean -> bean.displayName() to bean.clone() }

    val unmatchedOld = ArrayList<ProxyEntity>()
    val toReplace = HashMap<String, ProxyEntity>()
    for (entity in exists) {
        val name = entity.displayName()
        if (nameMap.contains(name) && !toReplace.containsKey(name)) {
            toReplace[name] = entity
        } else {
            unmatchedOld.add(entity)
        }
    }

    // Secondary match by unique subscription endpoint fingerprint (ignoring local custom JSON
    // overrides) so simple provider renames preserve profile IDs, custom JSON, and references.
    val unmatchedNewNames = nameMap.keys.filter { it !in toReplace }
    val slotMatchedNames = HashSet<String>()
    val toDelete = ArrayList<ProxyEntity>()
    if (unmatchedOld.isNotEmpty() && unmatchedNewNames.isNotEmpty()) {
        val matchedOldIds = HashSet<Long>()
        val matchedNewNames = HashSet<String>()

        fun matchUniqueByKey(
            oldCandidates: List<ProxyEntity>,
            newCandidates: List<String>,
            keyOfOld: (ProxyEntity) -> String?,
            keyOfNew: (String, AbstractBean) -> String?,
            isSlotMatch: Boolean,
        ) {
            val oldByKey = HashMap<String, MutableList<ProxyEntity>>()
            for (oldEnt in oldCandidates) {
                val key = keyOfOld(oldEnt) ?: continue
                if (key.isNotEmpty()) {
                    oldByKey.getOrPut(key) { ArrayList() }.add(oldEnt)
                }
            }
            val newByKey = HashMap<String, MutableList<String>>()
            for (newName in newCandidates) {
                val bean = nameMap[newName] ?: continue
                val key = keyOfNew(newName, bean) ?: continue
                if (key.isNotEmpty()) {
                    newByKey.getOrPut(key) { ArrayList() }.add(newName)
                }
            }
            for ((key, oldList) in oldByKey) {
                val newList = newByKey[key]
                if (oldList.size == 1 && newList != null && newList.size == 1) {
                    val oldEnt = oldList[0]
                    val newName = newList[0]
                    toReplace[newName] = oldEnt
                    matchedOldIds.add(oldEnt.id)
                    matchedNewNames.add(newName)
                    if (isSlotMatch) {
                        slotMatchedNames.add(newName)
                    }
                }
            }
        }

        // Pass 2: unique subscription endpoint fingerprint.
        matchUniqueByKey(
            oldCandidates = unmatchedOld,
            newCandidates = unmatchedNewNames,
            keyOfOld = { it.subscriptionEndpointFingerprint().takeIf(String::isNotEmpty) },
            keyOfNew = { _, bean ->
                ProxyEntity(groupId = groupId).apply { putBean(bean) }
                    .subscriptionEndpointFingerprint()
                    .takeIf(String::isNotEmpty)
            },
            isSlotMatch = false,
        )

        // Pass 3A: unique normalized stem (strips flags and multiplier labels) when a provider
        // both rotates entry address and tweaks decorative suffixes.
        val remOld3A = unmatchedOld.filter { it.id !in matchedOldIds }
        val remNew3A = unmatchedNewNames.filter { it !in matchedNewNames }
        if (remOld3A.isNotEmpty() && remNew3A.isNotEmpty()) {
            matchUniqueByKey(
                oldCandidates = remOld3A,
                newCandidates = remNew3A,
                keyOfOld = { normalizeSubscriptionStemKey(it.displayName()) },
                keyOfNew = { newName, _ -> normalizeSubscriptionStemKey(newName) },
                isSlotMatch = true,
            )
        }

        // Pass 3B: unique canonical leading region + numeric slot (e.g. HK03-S1 -> HK03-GTM).
        val remOld3B = unmatchedOld.filter { it.id !in matchedOldIds }
        val remNew3B = unmatchedNewNames.filter { it !in matchedNewNames }
        if (remOld3B.isNotEmpty() && remNew3B.isNotEmpty()) {
            matchUniqueByKey(
                oldCandidates = remOld3B,
                newCandidates = remNew3B,
                keyOfOld = { extractCanonicalRegionSlotKey(it.displayName()) },
                keyOfNew = { newName, _ -> extractCanonicalRegionSlotKey(newName) },
                isSlotMatch = true,
            )
        }

        for (oldEnt in unmatchedOld) {
            if (oldEnt.id !in matchedOldIds) {
                toDelete.add(oldEnt)
            }
        }
    } else {
        toDelete.addAll(unmatchedOld)
    }

    val toUpdate = ArrayList<ProxyEntity>()
    val toReorderOnly = ArrayList<Pair<Long, Long>>()
    val toAdd = ArrayList<ProxyEntity>()
    val added = mutableListOf<String>()
    val updated = mutableMapOf<String, String>()
    val deleted = toDelete.map { it.displayName() }

    val modifiedBeanIds = HashSet<Long>()
    val deletedIds = toDelete.map { it.id }.filter { it > 0L }.toHashSet()

    var userOrder = 1L
    var changed = toDelete.size
    for ((name, bean) in nameMap.entries) {
        if (toReplace.contains(name)) {
            val entity = toReplace[name]!!
            val existsBean = entity.requireBean()
            val previousName = entity.displayName()
            val preserveCustomJson = name !in slotMatchedNames || existsBean.javaClass == bean.javaClass
            if (preserveCustomJson) {
                bean.customOutboundJson = existsBean.customOutboundJson
                bean.customConfigJson = existsBean.customConfigJson
            }
            when {
                existsBean != bean || previousName != name || existsBean.name != bean.name -> {
                    changed++
                    modifiedBeanIds.add(entity.id)
                    val previousFingerprint = entity.endpointFingerprint()
                    entity.userOrder = userOrder
                    entity.putBean(bean)
                    if (previousFingerprint != entity.endpointFingerprint()) entity.invalidateTestResults()
                    toUpdate.add(entity)
                    updated[previousName] = name
                }
                entity.userOrder != userOrder -> {
                    toReorderOnly.add(entity.id to userOrder)
                }
            }
        } else {
            changed++
            toAdd.add(
                ProxyEntity(
                    groupId = groupId,
                    userOrder = userOrder,
                ).apply {
                    putBean(bean)
                }
            )
            added.add(name)
        }
        userOrder++
    }

    return ReconciledSubscriptionDiff(
        uniqueCount = nameMap.size,
        toAdd = toAdd,
        toUpdate = toUpdate,
        toReorderOnly = toReorderOnly,
        toDelete = toDelete,
        added = added,
        updated = updated,
        deleted = deleted,
        modifiedBeanIds = modifiedBeanIds,
        deletedIds = deletedIds,
        changed = changed,
    )
}

private val SUBSCRIPTION_BANNER_KEYWORDS = listOf(
    "剩余流量",
    "距离下次",
    "套餐到期",
    "过期时间",
    "到期",
    "重置",
    "官网",
    "网址",
    "群组",
    "公告",
    "traffic",
    "expire",
    "reset",
)

private fun stripRegionalFlagsAndJoiners(input: String): String {
    val sb = StringBuilder(input.length)
    var i = 0
    while (i < input.length) {
        val cp = Character.codePointAt(input, i)
        if (cp in 0x1F1E6..0x1F1FF || cp == 0xFE0F || cp == 0x200D || cp == 0x20E3) {
            sb.append(' ')
        } else {
            sb.appendCodePoint(cp)
        }
        i += Character.charCount(cp)
    }
    return sb.toString()
}

private val RATE_MULTIPLIER_REGEX = Regex(
    """(?i)(?:(?<=^)|(?<=[\s|\[\]()\-_×*]))(?:\d+(?:\.\d+)?\s*[xX×]|[xX×]\s*\d+(?:\.\d+)?|倍率\s*\d+(?:\.\d+)?)(?=$|[\s|\[\]()\-_])"""
)
private val STEM_SEPARATOR_REGEX = Regex("""[\s|\[\]()【】]+""")
private val LEADING_SLOT_NOISE_REGEX = Regex("""^[\s|\[\]()【】\-_•·.:：/]+""")
private val IPV6_MARKER_REGEX = Regex("""(?i)(?:^|[^a-z0-9])(ipv6|v6)(?=$|[^a-z0-9])""")

private val REGION_SLOT_TOKENS: List<Pair<Regex, String>> = listOf(
    Regex("""^(?i)(hong\s*kong|香港|hk|港)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "hk",
    Regex("""^(?i)(taiwan|台湾|臺灣|tw|台)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "tw",
    Regex("""^(?i)(singapore|新加坡|狮城|sg|新)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "sg",
    Regex("""^(?i)(japan|日本|东京|大阪|jp|日)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "jp",
    Regex("""^(?i)(united\s*states|america|usa|美国|美國|us|美)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "us",
    Regex("""^(?i)(britain|england|london|英国|英國|uk|gb|英)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "uk",
    Regex("""^(?i)(korea|seoul|韩国|韓國|kr|韩)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "kr",
    Regex("""^(?i)(germany|frankfurt|德国|德國|de|德)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "de",
    Regex("""^(?i)(france|paris|法国|法國|fr|法)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "fr",
    Regex("""^(?i)(netherlands|amsterdam|荷兰|荷蘭|nl|荷)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "nl",
    Regex("""^(?i)(canada|toronto|vancouver|加拿大|ca|加)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "ca",
    Regex("""^(?i)(australia|sydney|澳大利亚|澳洲|au|澳)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "au",
    Regex("""^(?i)(india|mumbai|印度|in)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "in",
    Regex("""^(?i)(russia|moscow|俄罗斯|俄羅斯|ru|俄)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "ru",
    Regex("""^(?i)(turkiye|turkey|istanbul|土耳其|tr)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "tr",
    Regex("""^(?i)(malaysia|kuala\s*lumpur|马来西亚|馬來西亞|my)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "my",
    Regex("""^(?i)(thailand|bangkok|泰国|泰國|th)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "th",
    Regex("""^(?i)(vietnam|越南|vn)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "vn",
    Regex("""^(?i)(philippines|菲律宾|菲律賓|ph)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "ph",
    Regex("""^(?i)(indonesia|印度尼西亚|印尼|id)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "id",
    Regex("""^(?i)(brazil|巴西|br)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "br",
    Regex("""^(?i)(argentina|阿根廷|ar)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "ar",
    Regex("""^(?i)(switzerland|zurich|瑞士|ch)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "ch",
    Regex("""^(?i)(sweden|stockholm|瑞典|se)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "se",
    Regex("""^(?i)(italy|milan|意大利|義大利|it)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "it",
    Regex("""^(?i)(spain|madrid|西班牙|es)(?:\s*[-_]?\s*0*(\d{1,3}))(?![0-9A-Za-z])""") to "es",
)

internal fun isSubscriptionBannerTitle(name: String): Boolean {
    val lower = name.lowercase()
    return SUBSCRIPTION_BANNER_KEYWORDS.any { keyword -> lower.contains(keyword) }
}

internal fun normalizeSubscriptionStemKey(name: String): String? {
    if (isSubscriptionBannerTitle(name)) return null
    val cleaned = stripRegionalFlagsAndJoiners(name)
        .let { RATE_MULTIPLIER_REGEX.replace(it, " ") }
        .let { STEM_SEPARATOR_REGEX.replace(it, "-") }
        .trim('-', '_')
        .lowercase()
    return cleaned.takeIf { it.length >= 3 }
}

internal fun extractCanonicalRegionSlotKey(name: String): String? {
    if (isSubscriptionBannerTitle(name)) return null
    val stripped = stripRegionalFlagsAndJoiners(name)
        .let { LEADING_SLOT_NOISE_REGEX.replace(it, "") }
    val ipv6Suffix = if (IPV6_MARKER_REGEX.containsMatchIn(stripped)) ":v6" else ""
    for ((pattern, region) in REGION_SLOT_TOKENS) {
        val match = pattern.find(stripped) ?: continue
        val slotNum = match.groupValues.getOrNull(2)?.toIntOrNull() ?: continue
        if (slotNum > 0) {
            return "$region#$slotNum$ipv6Suffix"
        }
    }
    return null
}
