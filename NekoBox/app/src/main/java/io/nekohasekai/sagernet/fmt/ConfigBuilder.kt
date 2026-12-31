package io.nekohasekai.sagernet.fmt

import android.widget.Toast
import io.nekohasekai.sagernet.*
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.TYPE_CONFIG
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.ConfigBuildResult.IndexEntity
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildSingBoxOutboundHysteriaBean
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.buildSingBoxOutboundShadowsocksBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.socks.buildSingBoxOutboundSocksBean
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.ssh.MissingSshHostKeyException
import io.nekohasekai.sagernet.fmt.ssh.buildSingBoxOutboundSSHBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.tuic.buildSingBoxOutboundTuicBean
import io.nekohasekai.sagernet.fmt.juicity.JuicityBean
import io.nekohasekai.sagernet.fmt.juicity.buildSingBoxOutboundJuicityBean
import io.nekohasekai.sagernet.fmt.masque.MASQUEBean
import io.nekohasekai.sagernet.fmt.masque.buildSingBoxOutboundMasqueBean
import io.nekohasekai.sagernet.fmt.mieru.MieruBean
import io.nekohasekai.sagernet.fmt.mieru.buildSingBoxOutboundMieruBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.fmt.wireguard.buildSingBoxEndpointWireGuardBean
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.mkPort
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import io.nekohasekai.sagernet.security.ClashApiSecret
import io.nekohasekai.sagernet.utils.PackageCache
import moe.matsuri.nb4a.*
import moe.matsuri.nb4a.SingBoxOptions.*
import moe.matsuri.nb4a.plugin.Plugins
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.buildSingBoxOutboundAnyTLSBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.shadowtls.ShadowTLSBean
import moe.matsuri.nb4a.proxy.shadowtls.buildSingBoxOutboundShadowTLSBean
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest

const val TAG_MIXED = "mixed-in"

const val TAG_PROXY = "proxy"
const val TAG_DIRECT = "direct"
const val TAG_BYPASS = "bypass"
const val TAG_BLOCK = "block"

const val LOCALHOST = "127.0.0.1"

class ConfigBuildResult(
    var config: String,
    var externalIndex: List<IndexEntity>,
    var mainEntId: Long,
    var trafficMap: Map<String, List<ProxyEntity>>,
    var profileTagMap: Map<Long, String>,
    val selectorGroupId: Long,
    val profileConfigDigests: Map<Long, String> = emptyMap(),
    val tagToProfileId: Map<String, Long> = profileTagMap.entries.associate { (id, tag) -> tag to id },
    val selectorGroupMetaDigest: String = "",
    val referencedProfileIds: Set<Long> = emptySet(),
    val selectorCandidateTags: Set<String>? = null,
    val rootCustomProfileId: Long = 0L,
) {
    data class IndexEntity(var chain: LinkedHashMap<Int, ProxyEntity>)
}

fun buildConfig(
    proxy: ProxyEntity, forTest: Boolean = false, forExport: Boolean = false
): ConfigBuildResult {

    if (proxy.type == TYPE_CONFIG) {
        val bean = proxy.requireBean() as ConfigBean
        if (bean.type == 0) {
            return ConfigBuildResult(
                bean.config!!, // Compatibility is applied only when libcore decodes this config.
                listOf(),
                proxy.id, //
                mapOf(TAG_PROXY to listOf(proxy)), //
                mapOf(proxy.id to TAG_PROXY), //
                -1L,
                profileConfigDigests = mapOf(proxy.id to computeProfileConfigDigest(proxy)),
                referencedProfileIds = if (proxy.id > 0L) setOf(proxy.id) else emptySet(),
            )
        }
    }

    val trafficMap = LinkedHashMap<String, List<ProxyEntity>>()
    val tagMap = HashMap<Long, String>()
    val selectorCandidateTags = LinkedHashSet<String>()
    val profileConfigDigests = HashMap<Long, String>()
    val resolvedChainHops = HashMap<Long, List<ProxyEntity>>()
    val referencedProfileIds = LinkedHashSet<Long>().apply {
        if (proxy.id > 0L) add(proxy.id)
    }
    val globalOutbounds = HashMap<Long, String>()
    val groupDirectOutbounds = LinkedHashMap<Long, String>()
    val groupNodeDnsPlan = GroupNodeDnsPlan(Logs::w)
    val selectorTagAllocator = SelectorTagAllocator(
        extractCustomOutboundTags(
            if (!forTest) DataStore.globalCustomConfig else null,
            proxy.requireBean().customConfigJson,
        )
    )
    val group = SagerDatabase.groupDao.getById(proxy.groupId)

    /**
     * Safely extracts entry server hostnames from a custom sing-box outbound/endpoint JSON.
     * Supports both top-level `server` (standard outbounds) and `peers[].address`
     * (WireGuard 1.13+ endpoint JSON).
     */
    fun extractConfigBeanEntryHosts(configJson: String?): List<String> {
        if (configJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val map = gson.fromJson(configJson, Map::class.java) ?: return@runCatching emptyList()
            val hosts = ArrayList<String>()
            (io.nekohasekai.sagernet.group.RawUpdater.findCaseFoldedMapEntry(map, "server") as? String)
                ?.trim()?.takeIf { it.isNotEmpty() }?.let { hosts.add(it) }
            val peers = io.nekohasekai.sagernet.group.RawUpdater.findCaseFoldedMapEntry(map, "peers") as? List<*>
            peers?.forEach { peer ->
                val addr = io.nekohasekai.sagernet.group.RawUpdater.findCaseFoldedMapEntry(peer as? Map<*, *>, "address") as? String
                addr?.trim()?.takeIf { it.isNotEmpty() }?.let { hosts.add(it) }
            }
            hosts.distinct()
        }.onFailure {
            Logs.w("Failed to parse custom outbound JSON for entry host extraction: ${it.message}")
        }.getOrDefault(emptyList())
    }

    fun selectorName(name_: String): String = selectorTagAllocator.allocate(name_)

    fun ProxyEntity.resolveChain(): MutableList<ProxyEntity> {
        val thisGroup = SagerDatabase.groupDao.getById(groupId)
        return resolveChainHops(
            root = this,
            lookupEntities = { ids -> SagerDatabase.proxyDao.getEntities(ids).associateBy { it.id } },
            frontProxyId = thisGroup?.frontProxy ?: -1L,
            landingProxyId = thisGroup?.landingProxy ?: -1L,
            ownerGroupName = thisGroup?.displayName().orEmpty(),
            onResolvedGroupProxy = if (!forTest) {
                { resolved ->
                    io.nekohasekai.sagernet.database.ChainProxySnapshotStore.remember(
                        resolved.id,
                        resolved.displayName(),
                    )
                }
            } else {
                {}
            },
        )
    }

    val isGlobalMode = DataStore.routeMode == 1
    val extraRules = if (forTest || isGlobalMode) listOf() else SagerDatabase.rulesDao.enabledRules()
    val extraProxies =
        if (forTest) mapOf() else SagerDatabase.proxyDao.getEntities(extraRules.mapNotNull { rule ->
            rule.outbound.takeIf {
                it > 0 && it != proxy.id && !parseCustomRuleDirectives(rule.config).overridesGuiOutbound
            }
        }.toHashSet().toList()).associateBy { it.id }
    val buildSelector = !forTest && group?.isSelector == true && !forExport
    val userDNSRuleList = mutableListOf<DNSRule_DefaultOptions>()
    val domainListDNSDirectForce = mutableListOf<String>()
    val bypassDNSBeans = hashSetOf<AbstractBean>()
    val isVPN = DataStore.serviceMode == Key.MODE_VPN
    val bind = if (!forTest && DataStore.allowAccess) "0.0.0.0" else LOCALHOST
    val remoteDns = DataStore.remoteDns.lineSequence()
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
        .toList()
    val directDNS = DataStore.directDns.lineSequence()
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
        .toList()
    val enableDnsRouting = DataStore.enableDnsRouting
    val useFakeDns = DataStore.enableFakeDns && !forTest
    val needSniff = DataStore.trafficSniffing > 0
    val needSniffOverride = DataStore.trafficSniffing == 2
    val externalIndexMap = ArrayList<IndexEntity>()
    val ipv6Mode = if (forTest) IPv6Mode.ENABLE else DataStore.ipv6Mode

    fun genDomainStrategy(noAsIs: Boolean): String {
        return when {
            !noAsIs -> ""
            ipv6Mode == IPv6Mode.DISABLE -> "ipv4_only"
            ipv6Mode == IPv6Mode.PREFER -> "prefer_ipv6"
            ipv6Mode == IPv6Mode.ONLY -> "ipv6_only"
            else -> "prefer_ipv4"
        }
    }

    return MyOptions().apply {
        val enableClashApi = DataStore.enableClashAPI && !forExport
        val needCacheFile = !forExport && (DataStore.enableCacheFile || useFakeDns)
        if (!forTest && (enableClashApi || needCacheFile)) experimental = ExperimentalOptions().apply {
            if (enableClashApi) {
                val uiDirName = if (DataStore.dashboardPanel == "yacd") "yacd" else "metacubexd"
                clash_api = buildClashApiOptions(
                    secretValue = ClashApiSecret.value,
                    externalUiPath = java.io.File(SagerNet.application.filesDir, uiDirName).absolutePath,
                    yacdUrl = DataStore.yacdURL,
                )
            }
            if (needCacheFile) cache_file = CacheFile().apply {
                enabled = true
                store_fakeip = useFakeDns
                path = "cache.db"
                // WHY: Android netd and apps cache 198.18.0.0/15 / fc00::/18 FakeIP answers
                // globally; sharing a single FakeIP cache bucket across groups avoids
                // `missing fakeip record` and cross-domain SNI mismatches on group switches.
            }
        }

        log = LogOptions().apply {
            level = when (DataStore.logLevel) {
                0 -> "panic"
                1 -> "warn"
                2 -> "info"
                3 -> "debug"
                4 -> "trace"
                else -> "warn"
            }
        }

        dns = DNSOptions().apply {
            servers = mutableListOf()
            rules = mutableListOf()
        }

        fun autoDnsDomainStrategy(s: String): String? {
            if (s.isNotEmpty()) {
                return s
            }
            return when (ipv6Mode) {
                IPv6Mode.DISABLE -> "ipv4_only"
                IPv6Mode.ENABLE -> "prefer_ipv4"
                IPv6Mode.PREFER -> "prefer_ipv6"
                IPv6Mode.ONLY -> "ipv6_only"
                else -> null
            }
        }

        val directDnsStrategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy("dns-direct"))

        inbounds = mutableListOf()

        if (!forTest) {
            if (isVPN) inbounds.add(Inbound_TunOptions().apply {
                type = "tun"
                tag = "tun-in"
                stack = when (DataStore.tunImplementation) {
                    TunImplementation.GVISOR -> "gvisor"
                    TunImplementation.SYSTEM -> "system"
                    else -> "mixed"
                }
                mtu = DataStore.mtu
                when (ipv6Mode) {
                    IPv6Mode.DISABLE -> {
                        address = listOf(VpnService.PRIVATE_VLAN4_CLIENT + "/30")
                    }

                    IPv6Mode.ONLY -> {
                        address = listOf(VpnService.PRIVATE_VLAN6_CLIENT + "/126")
                    }

                    else -> {
                        address = listOf(
                            VpnService.PRIVATE_VLAN4_CLIENT + "/30",
                            VpnService.PRIVATE_VLAN6_CLIENT + "/126"
                        )
                    }
                }
            })
            inbounds.add(Inbound_MixedOptions().apply {
                type = "mixed"
                tag = TAG_MIXED
                listen = bind
                listen_port = DataStore.mixedPort
            })
        }

        outbounds = mutableListOf()

        // init routing object
        route = RouteOptions().apply {
            auto_detect_interface = true
            val defaultResolver = buildDefaultDomainResolverOption(directDnsStrategy)
            if (defaultResolver is String) {
                default_domain_resolver = defaultResolver
            } else {
                _hack_config_map["default_domain_resolver"] = defaultResolver
            }
            // WireGuard is an endpoint since 1.13; without route.final the
            // default outbound falls back to the first *outbound* (direct),
            // so a WireGuard-only profile would leak all traffic direct.
            // "proxy" resolves both to the selector/exit outbound and to a
            // WireGuard endpoint tagged "proxy" (OutboundManager checks the
            // endpoint manager for the final tag at start).
            final_ = TAG_PROXY
            rules = mutableListOf()
            rule_set = mutableListOf()
        }

        // sing-box 1.11+ 迁移: sniff / domain_strategy 从 inbound 顶层
        // 移到 route rule actions (legacy inbound fields 在 1.13 已移除)
        if (needSniff) {
            route.rules.add(buildSniffRouteRule(needSniffOverride = needSniffOverride, forExport = forExport))
        }
        if (DataStore.resolveDestination) {
            route.rules.add(Rule_DefaultOptions().apply {
                inbound = listOf("tun-in", TAG_MIXED)
                action = "resolve"
                strategy = genDomainStrategy(true)
            })
        }

        // returns outbound tag
        fun buildChain(
            chainId: Long, entity: ProxyEntity
        ): String {
            val profileList = entity.resolveChain()
            if (profileList.isEmpty()) {
                throw IllegalStateException("Empty proxy chain for ${entity.displayName()}")
            }
            // Reject full sing-box ConfigBean(type == 0) anywhere in a chain or routing rule target.
            profileList.forEach { hop ->
                val hopBean = hop.requireBean()
                if (hopBean is ConfigBean && hopBean.type == 0) {
                    throw IllegalStateException(
                        "Full sing-box config '${hopBean.displayName()}' cannot be used in a proxy chain or rule target"
                    )
                }
            }
            validateExternalChainHopMapping(profileList)

            // Stage all mutations locally and snapshot allocator/DNS plan so a broken chain
            // never pollutes shared outbounds, endpoints, route rules, or globalOutbounds.
            val allocatorSnapshot = selectorTagAllocator.snapshot()
            val dnsPlanSnapshot = groupNodeDnsPlan.snapshot()
            val stagedReferencedProfileIds = LinkedHashSet<Long>().apply {
                if (entity.id > 0L) add(entity.id)
                (entity.requireBean() as? ChainBean)?.proxies?.forEach { hopId ->
                    if (hopId > 0L) add(hopId)
                }
                profileList.forEach { hop ->
                    if (hop.id > 0L) add(hop.id)
                }
            }
            val chainTrafficSet = HashSet<ProxyEntity>().apply {
                plusAssign(profileList)
                add(entity)
            }

            var currentOutbound: SingBoxOption
            lateinit var pastOutbound: SingBoxOption
            var pastInboundTag: String? = null
            var pastEntity: ProxyEntity? = null
            val externalChainMap = LinkedHashMap<Int, ProxyEntity>()
            val stagedOutbounds = ArrayList<SingBoxOption>()
            val stagedEndpoints = ArrayList<SingBoxOption>()
            val stagedInbounds = ArrayList<Inbound>()
            val stagedRouteRules = ArrayList<Rule_DefaultOptions>()
            val stagedGlobalOutbounds = LinkedHashMap<Long, String>()
            val stagedGroupDirectOutbounds = LinkedHashMap<Long, Pair<String, Outbound>>()
            val stagedBypassDNSBeans = HashSet<AbstractBean>()

            // chainTagOut: v2ray outbound tag for this chain
            var chainTagOut = ""
            val chainTag = "c-$chainId"
            var muxApplied = false

            val defaultServerDomainStrategy = SingBoxOptionsUtil.domainStrategy("server")
            val nonDialerCustomTypes = setOf("selector", "urltest", "block", "direct", "dns")

            try {
                profileList.forEachIndexed { index, proxyEntity ->
                    val bean = proxyEntity.requireBean()

                    // tagOut: v2ray outbound tag for a profile
                    // profile2 (in) (global)   tag g-(id)
                    // profile1                 tag (chainTag)-(index)-(id)
                    // profile0 (out)           tag (chainTag)-(index)-(id) / single: "proxy"
                    var tagOut = "$chainTag-$index-${proxyEntity.id}"

                    // needGlobal: can only contain one?
                    var needGlobal = false

                    val entityGroup = SagerDatabase.groupDao.getById(proxyEntity.groupId)
                    val groupNodeDnsList = entityGroup?.effectiveNodeDnsList().orEmpty()
                    // A custom outbound owns its `server` (or WireGuard `peers[].address`) setting.
                    val entryHosts = if (bean is ConfigBean) {
                        extractConfigBeanEntryHosts(bean.config)
                    } else {
                        listOfNotNull(bean.serverAddress?.trim()?.takeIf { it.isNotEmpty() })
                    }
                    val entryHost = entryHosts.firstOrNull().orEmpty()
                    val entryDomainHosts = entryHosts.filter { !SingBoxDnsServerParser.isIpLiteral(it) }
                    val entryIsDomain = entryDomainHosts.isNotEmpty()
                    if (entryIsDomain && groupNodeDnsList.isEmpty()) {
                        entryDomainHosts.forEach(groupNodeDnsPlan::registerDefaultDomain)
                        if (entityGroup?.requiresNodeDnsAdoption() == true) {
                            // 逻辑修正（2026-11-21）：不再硬性中止构建。自动采纳开启但订阅源从不提供
                            // dns.proxy-server-nameserver 时（如纯节点订阅），回退 default_domain_resolver=dns-direct
                            // 拨号，由 GroupSettings 的状态行和刷新提示引导手填。
                            Logs.w("Group '${entityGroup.displayName()}' has auto-adopt node DNS enabled but no resolver; falling back to the default resolver for ${bean.displayName()}")
                        }
                    }

                    // first profile set as global
                    if (index == profileList.lastIndex) {
                        needGlobal = true
                        if (groupNodeDnsList.isEmpty()) {
                            stagedBypassDNSBeans += proxyEntity.requireBean()
                        }
                    }

                    val effectiveGlobalOutbounds = if (stagedGlobalOutbounds.isEmpty()) {
                        globalOutbounds
                    } else {
                        LinkedHashMap(globalOutbounds).apply { putAll(stagedGlobalOutbounds) }
                    }
                    val tagDecision = resolveChainHopOutboundTag(
                        chainId = chainId,
                        index = index,
                        lastIndex = profileList.lastIndex,
                        hopEntityId = proxyEntity.id,
                        hopDisplayName = bean.displayName(),
                        rootEntityDisplayName = entity.displayName(),
                        buildSelector = buildSelector,
                        globalOutbounds = effectiveGlobalOutbounds,
                        selectorCandidateTags = tagMap.values,
                        allocator = selectorTagAllocator,
                    )
                    tagOut = tagDecision.tagOut

                    // chain rules
                    if (index > 0) {
                        // chain route/proxy rules
                        if (pastEntity!!.needExternal()) {
                            val inboundTag = pastInboundTag ?: throw IllegalStateException(
                                "Profile '${pastEntity!!.displayName()}' does not support upstream proxy chaining"
                            )
                            stagedRouteRules.add(Rule_DefaultOptions().apply {
                                inbound = listOf(inboundTag)
                                outbound = tagOut
                            })
                        } else {
                            pastOutbound._hack_config_map["detour"] = tagOut
                        }
                    } else {
                        // index == 0 means last profile in chain / not chain
                        chainTagOut = tagOut
                    }

                    // now tagOut is determined
                    if (needGlobal) {
                        if (tagDecision.reusedExistingGlobal) {
                            return@forEachIndexed
                        }
                        if (tagDecision.recordInGlobalOutbounds) {
                            stagedGlobalOutbounds[proxyEntity.id] = tagOut
                        }
                    }

                    if (proxyEntity.needExternal()) { // externel outbound
                        val localPort = mkPort()
                        externalChainMap[localPort] = proxyEntity
                        currentOutbound = Outbound_SocksOptions().apply {
                            type = "socks"
                            server = LOCALHOST
                            server_port = localPort
                        }
                    } else {
                        // internal outbound

                        currentOutbound = when (bean) {
                            is ConfigBean -> CustomSingBoxOption(bean.config)

                            is ShadowTLSBean -> // before StandardV2RayBean
                                buildSingBoxOutboundShadowTLSBean(bean)

                            is StandardV2RayBean -> // http/trojan/vmess/vless
                                buildSingBoxOutboundStandardV2RayBean(bean)

                            is HysteriaBean ->
                                buildSingBoxOutboundHysteriaBean(bean)

                            is TuicBean ->
                                buildSingBoxOutboundTuicBean(bean)

                            is JuicityBean ->
                                buildSingBoxOutboundJuicityBean(bean)

                            is MASQUEBean ->
                                buildSingBoxOutboundMasqueBean(bean)

                            is MieruBean ->
                                buildSingBoxOutboundMieruBean(bean)

                            is SOCKSBean ->
                                buildSingBoxOutboundSocksBean(bean)

                            is ShadowsocksBean ->
                                buildSingBoxOutboundShadowsocksBean(bean)

                            is WireGuardBean -> // sing-box 1.13+: WireGuard is an endpoint
                                buildSingBoxEndpointWireGuardBean(bean)

                            is SSHBean ->
                                buildSingBoxOutboundSSHBean(bean)

                            is AnyTLSBean ->
                                buildSingBoxOutboundAnyTLSBean(bean)

                            is moe.matsuri.nb4a.proxy.snell.SnellBean ->
                                moe.matsuri.nb4a.proxy.snell.buildSingBoxOutboundSnellBean(bean)

                            else -> throw IllegalStateException("can't reach")
                        }

                        val earlyCustomType = (io.nekohasekai.sagernet.group.RawUpdater.findCaseFoldedMapEntry(
                            (currentOutbound as? CustomSingBoxOption)?.getBasicMap(),
                            "type",
                        ) as? String)?.lowercase()
                        // internal mux (skip vless_xhttp since it delegates to Mihomo and ignores sing-box smux)
                        if (!muxApplied && shouldAttachMultiplex(currentOutbound, earlyCustomType)) {
                            val muxObj = proxyEntity.singMux()
                            if (muxObj != null && muxObj.enabled) {
                                muxApplied = true
                                currentOutbound._hack_config_map["multiplex"] = muxObj.asMap()
                            }
                        }
                    }

                    val customBasicMap = (currentOutbound as? CustomSingBoxOption)?.getBasicMap()
                    if (customBasicMap != null && io.nekohasekai.sagernet.group.RawUpdater.hasDuplicateFoldedMapKeys(customBasicMap)) {
                        throw IllegalArgumentException("Custom sing-box outbound contains colliding case-folded keys")
                    }
                    val customType = (io.nekohasekai.sagernet.group.RawUpdater.findCaseFoldedMapEntry(
                        customBasicMap,
                        "type",
                    ) as? String)?.lowercase()
                    checkAndroidEndpointSupport(customType, forExport)
                    if (!forExport && customType == "ssh" && !io.nekohasekai.sagernet.group.RawUpdater.hasNonEmptyCustomSshHostKey(customBasicMap)) {
                        throw MissingSshHostKeyException()
                    }
                    val isNonDialerCustom = customType != null && customType in nonDialerCustomTypes
                    val hasExplicitCustomDomainResolver =
                        io.nekohasekai.sagernet.group.RawUpdater.findCaseFoldedMapEntry(customBasicMap, "domain_resolver") != null

                    // internal & external
                    currentOutbound.apply {
                        // udp over tcp (type-safe check, zero reflection)
                        if ((bean as? io.nekohasekai.sagernet.fmt.UdpOverTcpConfigurable)?.sUoT == true) {
                            _hack_config_map["udp_over_tcp"] = true
                        }

                        // Use the same group resolver for native, bridged, and test dialers.
                        // A pinned export address no longer needs the resolver or its private URL.
                        var boundGroupResolverTag: String? = null
                        if (groupNodeDnsList.isNotEmpty() && !proxyEntity.needExternal() &&
                            !isNonDialerCustom && !hasExplicitCustomDomainResolver && (!forExport || entryIsDomain)
                        ) {
                            boundGroupResolverTag = try {
                                val primaryTag = groupNodeDnsPlan.bind(
                                    proxyEntity.groupId,
                                    groupNodeDnsList,
                                    entryDomainHosts.firstOrNull() ?: entryHost,
                                    forExport = forExport,
                                )
                                entryDomainHosts.drop(1).forEach { extraHost ->
                                    groupNodeDnsPlan.bind(
                                        proxyEntity.groupId,
                                        groupNodeDnsList,
                                        extraHost,
                                        forExport = forExport,
                                    )
                                }
                                primaryTag
                            } catch (_: IllegalArgumentException) {
                                throw IllegalArgumentException(app.getString(R.string.group_node_dns_invalid))
                            }
                        }

                        // Emit sing-box 1.14 domain_resolver instead of deprecated domain_strategy;
                        // leave unset when server strategy is "auto" ("") so route.default_domain_resolver
                        // (and ipv6Mode) applies without forcing prefer_ipv4.
                        if (!isNonDialerCustom && !hasExplicitCustomDomainResolver) {
                            if (!forTest && defaultServerDomainStrategy.isNotEmpty()) {
                                _hack_config_map["domain_resolver"] = mapOf(
                                    "server" to (boundGroupResolverTag ?: "dns-direct"),
                                    "strategy" to defaultServerDomainStrategy,
                                )
                            } else if (boundGroupResolverTag != null) {
                                _hack_config_map["domain_resolver"] = boundGroupResolverTag
                            }
                        }

                        _hack_config_map["tag"] = tagOut

                        _hack_custom_config = bean.customOutboundJson
                    }

                    // External proxy need a dokodemo-door inbound to forward the traffic
                    // For external proxy software, their traffic must goes to v2ray-core to use protected fd.
                    bean.finalAddress = bean.serverAddress
                    bean.finalPort = bean.serverPort!!
                    val externalGroupResolverTag = if (proxyEntity.needExternal() && groupNodeDnsList.isNotEmpty() && (!forExport || entryIsDomain)) {
                        try {
                            // Bind external plugin's entry domain into the group DNS plan so both
                            // mapped direct outbounds and unmapped TUN lookups use the group resolver.
                            groupNodeDnsPlan.bind(
                                proxyEntity.groupId,
                                groupNodeDnsList,
                                entryDomainHosts.firstOrNull() ?: entryHost,
                                forExport = forExport,
                            )
                        } catch (_: IllegalArgumentException) {
                            throw IllegalArgumentException(app.getString(R.string.group_node_dns_invalid))
                        }
                    } else {
                        null
                    }
                    var currentInboundTag: String? = null
                    if (bean.canMapping() && proxyEntity.needExternal()) {
                        // With ss protect, don't use mapping
                        var needExternal = true
                        if (index == profileList.lastIndex) {
                            val pluginId = when (bean) {
                                is HysteriaBean -> if (bean.protocolVersion == 1) "hysteria-plugin" else "hysteria2-plugin"
                                else -> ""
                            }
                            if (Plugins.isUsingMatsuriExe(pluginId)) {
                                needExternal = false
                            } else if (Plugins.getPluginExternal(pluginId) != null) {
                                throw Exception("You are using an unsupported $pluginId, please download the correct plugin.")
                            }
                        }
                        if (needExternal) {
                            val mappingPort = mkPort()
                            bean.finalAddress = LOCALHOST
                            bean.finalPort = mappingPort

                            stagedInbounds.add(Inbound_DirectOptions().apply {
                                type = "direct"
                                listen = LOCALHOST
                                listen_port = mappingPort
                                tag = "$chainTag-mapping-$index-${proxyEntity.id}"

                                override_address = bean.serverAddress
                                override_port = bean.serverPort

                                currentInboundTag = tag

                                // no chain rule and not outbound, so need to set to direct
                                if (index == profileList.lastIndex) {
                                    val mappingOutbound = if (externalGroupResolverTag != null) {
                                        groupDirectOutbounds[proxyEntity.groupId]
                                            ?: stagedGroupDirectOutbounds.getOrPut(proxyEntity.groupId) {
                                                val directTag = selectorTagAllocator.allocate("direct-group-${proxyEntity.groupId}")
                                                val directOutbound = Outbound().apply {
                                                    this.tag = directTag
                                                    type = "direct"
                                                    _hack_config_map["domain_resolver"] = externalGroupResolverTag
                                                }
                                                directTag to directOutbound
                                            }.first
                                    } else {
                                        TAG_DIRECT
                                    }
                                    stagedRouteRules.add(Rule_DefaultOptions().apply {
                                        inbound = listOf(tag)
                                        outbound = mappingOutbound
                                    })
                                }
                            })
                        }
                    }

                    val isCustomEndpoint = currentOutbound is CustomSingBoxOption && isEndpointCustomType(customType)
                    if (currentOutbound is Endpoint || isCustomEndpoint) {
                        stagedEndpoints.add(currentOutbound)
                    } else {
                        stagedOutbounds.add(currentOutbound)
                    }
                    pastInboundTag = currentInboundTag
                    pastOutbound = currentOutbound
                    pastEntity = proxyEntity
                }
            } catch (t: Throwable) {
                selectorTagAllocator.restore(allocatorSnapshot)
                groupNodeDnsPlan.restore(dnsPlanSnapshot)
                throw t
            }

            // Commit staged chain artifacts atomically only after the entire chain succeeded.
            resolvedChainHops[entity.id] = profileList.toList()
            referencedProfileIds.addAll(stagedReferencedProfileIds)
            bypassDNSBeans.addAll(stagedBypassDNSBeans)
            globalOutbounds.putAll(stagedGlobalOutbounds)
            stagedGroupDirectOutbounds.forEach { (gid, pair) ->
                if (!groupDirectOutbounds.containsKey(gid)) {
                    groupDirectOutbounds[gid] = pair.first
                    outbounds.add(pair.second)
                }
            }
            inbounds.addAll(stagedInbounds)
            route.rules.addAll(stagedRouteRules)
            outbounds.addAll(stagedOutbounds)
            if (stagedEndpoints.isNotEmpty()) {
                if (endpoints == null) endpoints = mutableListOf()
                endpoints.addAll(stagedEndpoints)
            }
            externalIndexMap.add(IndexEntity(externalChainMap))
            trafficMap[chainTagOut] = chainTrafficSet.toList()
            return chainTagOut
        }

        // build outbounds
        if (buildSelector) {
            val list = group!!.id.let { SagerDatabase.proxyDao.getByGroup(it) }
            // WHY: Build standalone members before ChainBeans so any member referenced as a chain hop
            // registers its human-readable selector display tag in `globalOutbounds` instead of `g-<id>`.
            val loggedGroupChainFailures = HashSet<String>()
            buildSelectorMembersSafely(
                orderedMembers = list.sortedBy { it.type == ProxyEntity.TYPE_CHAIN },
                selectedProxyId = proxy.id,
                idOf = { it.id },
                isFullConfig = { member ->
                    member.type == TYPE_CONFIG && (member.requireBean() as? ConfigBean)?.type == 0
                },
                buildMember = { member -> buildChain(member.id, member) },
                onMemberBuilt = { member, builtTag ->
                    tagMap[member.id] = builtTag
                    profileConfigDigests[member.id] = computeProfileConfigDigest(member, resolvedChainHops[member.id].orEmpty())
                },
                onNonSelectedFailure = { member, err ->
                    if (err is MissingChainProxyException &&
                        (err.kind == MissingChainProxyException.Kind.GROUP_FRONT ||
                            err.kind == MissingChainProxyException.Kind.GROUP_LANDING)
                    ) {
                        val key = "${err.kind}:${err.ownerGroupId}:${err.missingProxyId}"
                        if (loggedGroupChainFailures.add(key)) {
                            Logs.w("Skipping non-selected profiles in group '${err.ownerDisplayName}': ${err.message}")
                        }
                    } else {
                        Logs.w("Skipping broken non-selected profile '${member.displayName()}' (#${member.id}) in selector group: ${err.message}")
                    }
                },
            )
            val selectorOutbounds = list.mapNotNull { tagMap[it.id] }
            selectorCandidateTags.addAll(selectorOutbounds)
            outbounds.add(0, Outbound_SelectorOptions().apply {
                type = "selector"
                tag = TAG_PROXY
                default_ = tagMap[proxy.id]
                outbounds = selectorOutbounds
                interrupt_exist_connections = true
            })
        } else {
            buildChain(0, proxy)
            profileConfigDigests[proxy.id] = computeProfileConfigDigest(proxy, resolvedChainHops[proxy.id].orEmpty())
        }
        // build outbounds from route item (reuse existing tag if already built in selector group)
        populateExtraProxyTags(extraProxies.keys, tagMap) { key ->
            referencedProfileIds.add(key)
            val target = extraProxies.getValue(key)
            (target.requireBean() as? ChainBean)?.proxies?.forEach { hopId ->
                if (hopId > 0L) referencedProfileIds.add(hopId)
            }
            SagerDatabase.groupDao.getById(target.groupId)?.let { targetGroup ->
                if (targetGroup.frontProxy > 0L) referencedProfileIds.add(targetGroup.frontProxy)
                if (targetGroup.landingProxy > 0L) referencedProfileIds.add(targetGroup.landingProxy)
            }
            if (target.type == TYPE_CONFIG && (target.requireBean() as? ConfigBean)?.type == 0) {
                Logs.w("Skipping full-config profile '${target.displayName()}' (#$key) as routing rule outbound target")
                null
            } else {
                buildRuleTargetOrNull({ buildChain(key, target) }) { err ->
                    Logs.w("Skipping broken routing rule outbound '${target.displayName()}' (#$key): ${err.message}")
                }
            }
        }

        // apply user rules
        for (rule in extraRules) {
            val uidList = if (rule.packages.isNotEmpty()) {
                PackageCache.awaitLoadSync()
                if (!isVPN) {
                    runOnMainDispatcher {
                        Toast.makeText(
                            SagerNet.application,
                            SagerNet.application.getString(R.string.route_need_vpn, rule.displayName()),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                val resolvedUids = resolvePackageUids(rule.packages) { pkg -> PackageCache[pkg] }
                if (shouldSkipPackageScopedRule(rule.packages, isVPN, resolvedUids)) {
                    continue
                }
                resolvedUids
            } else {
                emptyList()
            }
            val parsedPortFilter = parseRulePortFilter(rule.port)
            if (!parsedPortFilter.valid) {
                Logs.w("Skipping routing rule '${rule.displayName()}': invalid port filter '${rule.port}'")
                continue
            }
            val parsedSourcePortFilter = parseRulePortFilter(rule.sourcePort)
            if (!parsedSourcePortFilter.valid) {
                Logs.w("Skipping routing rule '${rule.displayName()}': invalid sourcePort filter '${rule.sourcePort}'")
                continue
            }
            val ruleSets = mutableListOf<RuleSet>()
            var domainList: List<String>? = null

            val ruleObj = Rule_DefaultOptions().apply {
                if (uidList.isNotEmpty()) {
                    user_id = uidList
                }
                if (rule.domains.isNotBlank()) {
                    domainList = rule.domains.listByLineOrComma()
                    makeSingBoxRule(domainList!!, false)
                }
                if (rule.ip.isNotBlank()) {
                    makeSingBoxRule(rule.ip.listByLineOrComma(), true)
                }

                if (rule_set != null) generateRuleSet(rule_set, ruleSets)

                if (parsedPortFilter.ports != null) {
                    port = parsedPortFilter.ports.toMutableList()
                }
                if (parsedPortFilter.portRanges != null) {
                    port_range = parsedPortFilter.portRanges.toMutableList()
                }
                if (parsedSourcePortFilter.ports != null) {
                    source_port = parsedSourcePortFilter.ports.toMutableList()
                }
                if (parsedSourcePortFilter.portRanges != null) {
                    source_port_range = parsedSourcePortFilter.portRanges.toMutableList()
                }
                if (rule.network.isNotBlank()) {
                    network = listOf(rule.network)
                }
                if (rule.source.isNotBlank()) {
                    source_ip_cidr = rule.source.listByLineOrComma()
                }
                if (rule.protocol.isNotBlank()) {
                    protocol = rule.protocol.listByLineOrComma()
                }
            }

            fun makeDnsRuleObj(): DNSRule_DefaultOptions {
                return DNSRule_DefaultOptions().apply {
                    if (uidList.isNotEmpty()) user_id = uidList
                    domainList?.let { makeSingBoxRule(it) }
                }
            }

            val hasNonDnsConditions =
                rule.ip.isNotBlank() ||
                    rule.port.isNotBlank() ||
                    rule.sourcePort.isNotBlank() ||
                    rule.network.isNotBlank() ||
                    rule.source.isNotBlank() ||
                    rule.protocol.isNotBlank()

            val resolvedOutboundTag = resolveRuleOutboundTag(
                outId = rule.outbound,
                mainProxyId = proxy.id,
                buildSelector = buildSelector,
                tagMap = tagMap,
            )

            val reconciled = reconcileUserRouteRule(
                ruleObj = ruleObj,
                ruleOutboundId = rule.outbound,
                resolvedOutboundTag = resolvedOutboundTag,
                rawCustomConfig = rule.config,
                ruleId = rule.id,
            )
            if (reconciled.recordReferencedOutbound) {
                referencedProfileIds.add(rule.outbound)
            }
            if (reconciled.emitDnsRules && !hasNonDnsConditions) {
                userDNSRuleList += buildUserRuleDnsRules(
                    outId = rule.outbound,
                    resolvedOutboundTag = resolvedOutboundTag,
                    useFakeDns = useFakeDns,
                    makeBaseRule = ::makeDnsRuleObj,
                )
            }
            if (reconciled.warnMissingOutbound) {
                runOnMainDispatcher {
                    Toast.makeText(
                        SagerNet.application,
                        "Warning: " + rule.displayName() + ": A non-existent outbound was specified.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } else if (reconciled.rule != null) {
                route.rules.add(reconciled.rule)
                route.rule_set.addAll(ruleSets)
            }
        }

        // 对 rule_set tag 去重
        if (route.rule_set != null) {
            route.rule_set = route.rule_set.distinctBy { it.tag }
        }

        for (freedom in arrayOf(TAG_DIRECT, TAG_BYPASS)) outbounds.add(Outbound().apply {
            tag = freedom
            type = "direct"
        })

        // Bypass Lookup for the first profile
        bypassDNSBeans.forEach { bean ->
            val hosts = if (bean is ConfigBean) {
                extractConfigBeanEntryHosts(bean.config)
            } else {
                listOfNotNull(bean.serverAddress?.trim()?.takeIf { it.isNotEmpty() })
            }
            hosts.forEach { rawHost ->
                val normalized = rawHost.trim().trimEnd('.')
                if (normalized.isNotEmpty() && !SingBoxDnsServerParser.isIpLiteral(normalized)) {
                    domainListDNSDirectForce.add("full:$normalized")
                }
            }
        }

        remoteDns.forEach {
            SingBoxDnsServerParser.extractHost(it)?.let { host ->
                val normalized = host.trim().trimEnd('.')
                if (normalized.isNotEmpty() && !SingBoxDnsServerParser.isIpLiteral(normalized)) {
                    domainListDNSDirectForce.add("full:$normalized")
                }
            }
        }

        // Group DoH bootstraps through its explicit `dns-direct` resolver; that socket lookup
        // bypasses TUN rules. Do not route a node's exact host to public DNS if the names overlap.
        val groupNodeDnsRules = groupNodeDnsPlan.domainRules()
        val privateNodeHosts = groupNodeDnsRules.flatMap { it.domain.orEmpty() }.toHashSet()
        groupNodeDnsPlan.servers.forEach { serverOpt ->
            val normalized = serverOpt.server?.trim()?.trimEnd('.').orEmpty()
            if (normalized.isNotEmpty() && !SingBoxDnsServerParser.isIpLiteral(normalized)) {
                domainListDNSDirectForce.add("full:$normalized")
            }
        }
        domainListDNSDirectForce.removeAll { it.removePrefix("full:").trimEnd('.').lowercase() in privateNodeHosts }

        // sing-box 1.14 typed DNS servers (legacy address format and top-level dns.fakeip removed)
        dns.servers.add(DNSServerOptions().apply {
            type = "local"
            tag = "dns-local"
        })

        dns.servers.addAll(
            buildDirectDnsServers(
                directDNS = directDNS,
                forExport = forExport,
                allowSystemFallbackForEncrypted = DataStore.directDnsSystemFallback,
            )
        )

        val hasProxyTarget = outbounds.any {
            (it as? Outbound)?.tag == TAG_PROXY ||
                it._hack_config_map["tag"] == TAG_PROXY ||
                io.nekohasekai.sagernet.group.RawUpdater.findCaseFoldedMapEntry(
                    (it as? CustomSingBoxOption)?.basicMap,
                    "tag",
                ) == TAG_PROXY
        } || (endpoints?.any {
            it._hack_config_map["tag"] == TAG_PROXY ||
                io.nekohasekai.sagernet.group.RawUpdater.findCaseFoldedMapEntry(
                    (it as? CustomSingBoxOption)?.basicMap,
                    "tag",
                ) == TAG_PROXY
        } == true)
        val remoteDnsAddr = remoteDns.firstOrNull()
        if (!forTest && remoteDnsAddr == null) {
            throw Exception("No remote DNS, check your settings!")
        }
        if (remoteDnsAddr != null && (!forTest || hasProxyTarget)) {
            if (forTest) {
                runCatching {
                    SingBoxDnsServerParser.parse(
                        rawAddress = remoteDnsAddr,
                        tag = "dns-remote",
                        defaultDetour = TAG_PROXY,
                        domainResolver = "dns-direct",
                    )
                }.getOrNull()?.let { dns.servers.add(it) }
            } else {
                dns.servers.add(
                    SingBoxDnsServerParser.parse(
                        rawAddress = remoteDnsAddr,
                        tag = "dns-remote",
                        defaultDetour = TAG_PROXY,
                        domainResolver = "dns-direct",
                    )
                )
            }
        }

        dns.servers.addAll(groupNodeDnsPlan.servers)

        dns.strategy = autoDnsDomainStrategy(
            SingBoxOptionsUtil.domainStrategy(if (forTest) "dns-direct" else "dns-remote")
        )
        dns.final_ = if (forTest) "dns-direct" else "dns-remote"

        if (forTest) {
            // WHY: Ephemeral test instances (SpeedTest, URLTest, topology exit probe) must still honor
            // per-group Private DoH rules and bootstrap direct rules instead of clearing all DNS rules.
            dns.rules = mutableListOf()
            if (domainListDNSDirectForce.isNotEmpty()) {
                dns.rules.add(0, DNSRule_DefaultOptions().apply {
                    makeSingBoxRule(domainListDNSDirectForce.toHashSet().toList())
                    server = "dns-direct"
                })
            }
            dns.rules.addAll(0, groupNodeDnsRules)
        } else {
            // built-in DNS rules (insert after sniff so protocol=["dns"] can match sniffed DNS)
            val hijackInsertIndex = if (needSniff) 1 else 0
            route.rules.addAll(hijackInsertIndex, buildHijackDnsRouteRules())
            route.rules.addAll(buildLanAndMulticastRouteRules(DataStore.bypassLanInCore))
            // FakeDNS server (1.14 typed fakeip server format)
            if (useFakeDns) {
                dns.servers.add(DNSServerOptions().apply {
                    type = "fakeip"
                    tag = "dns-fake"
                    if (ipv6Mode != IPv6Mode.ONLY) {
                        inet4_range = "198.18.0.0/15"
                    }
                    if (ipv6Mode != IPv6Mode.DISABLE) {
                        inet6_range = "fc00::/18"
                    }
                })
            }
            dns.rules = assembleRuntimeDnsRules(
                groupNodeDnsRules = groupNodeDnsRules,
                directForceDomains = domainListDNSDirectForce,
                userDnsRules = userDNSRuleList,
                enableDnsRouting = enableDnsRouting,
                isGlobalMode = isGlobalMode,
                useFakeDns = useFakeDns,
            )
        }

        if (!forTest) _hack_custom_config = DataStore.globalCustomConfig
    }.let {
        val configMap = it.asMap()
        Util.mergeJSON(configMap, proxy.requireBean().customConfigJson!!)
        migrateLegacyWireGuardOutbounds(configMap)
        ConfigBuildResult(
            gson.toJson(configMap),
            externalIndexMap,
            proxy.id,
            trafficMap,
            tagMap,
            if (buildSelector) group.id else -1L,
            profileConfigDigests = profileConfigDigests,
            rootCustomProfileId = if (proxy.requireBean().customConfigJson.isNullOrBlank()) 0L else proxy.id,
            tagToProfileId = tagMap.entries.associate { (id, tag) -> tag to id },
            selectorGroupMetaDigest = if (buildSelector) computeGroupMetaDigest(group) else "",
            referencedProfileIds = referencedProfileIds.toSet(),
            selectorCandidateTags = if (buildSelector) {
                selectorOnlyTrafficTags(
                    selectorCandidateTags,
                    tagMap,
                    extraRules.asSequence()
                        .filter { !parseCustomRuleDirectives(it.config).overridesGuiOutbound }
                        .map { it.outbound },
                )
            } else null,
        )
    }

}

internal fun buildLanAndMulticastRouteRules(bypassLanInCore: Boolean): List<Rule_DefaultOptions> =
    buildList {
        // block mcast (split into two rules so dst and src are OR'd rather than AND'd)
        // Must precede bypassLanInCore (ip_is_private = true) so multicast packets are rejected rather than bypassed.
        add(Rule_DefaultOptions().apply {
            ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
            action = "reject"
        })
        add(Rule_DefaultOptions().apply {
            source_ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
            action = "reject"
        })
        if (bypassLanInCore) {
            add(Rule_DefaultOptions().apply {
                outbound = TAG_BYPASS
                ip_is_private = true
            })
        }
    }

internal val RESERVED_OUTBOUND_TAGS: Set<String> = setOf(
    TAG_PROXY,
    TAG_DIRECT,
    TAG_BYPASS,
    TAG_BLOCK,
    "dns-out",
)

internal val ENCRYPTED_DNS_SERVER_TYPES: Set<String> = setOf("https", "h3", "tls", "quic")

internal fun customHttpsOriginOrNull(rawUrl: String?): String? {
    val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val parsed = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
    val scheme = parsed.scheme?.lowercase(java.util.Locale.ROOT) ?: return null
    if (scheme != "https") return null
    val host = parsed.host?.lowercase(java.util.Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
    val portSuffix = if (parsed.port > 0 && parsed.port != 443) ":${parsed.port}" else ""
    return "https://$host$portSuffix"
}

internal fun buildClashApiOptions(
    secretValue: String,
    externalUiPath: String,
    yacdUrl: String?,
): ClashAPIOptions = ClashAPIOptions().apply {
    val customHttpsOrigin = customHttpsOriginOrNull(yacdUrl)
    external_controller = "127.0.0.1:9090"
    secret = secretValue
    external_ui = externalUiPath
    access_control_allow_origin = buildList {
        add("http://127.0.0.1:9090")
        add("http://localhost:9090")
        customHttpsOrigin?.let(::add)
    }
    access_control_allow_private_network = customHttpsOrigin != null
}

internal fun buildSniffRouteRule(
    needSniffOverride: Boolean,
    forExport: Boolean,
): Rule_DefaultOptions = Rule_DefaultOptions().apply {
    // Preserve the legacy inbound scope. Internal mapping
    // inbounds carry proxy handshakes and must not be sniffed.
    inbound = listOf("tun-in", TAG_MIXED)
    action = "sniff"
    if (!forExport) {
        sniff_override_destination = needSniffOverride
    }
}

internal fun buildHijackDnsRouteRules(): List<Rule_DefaultOptions> = listOf(
    Rule_DefaultOptions().apply {
        inbound = listOf("tun-in", TAG_MIXED)
        port = listOf(53)
        action = "hijack-dns"
    },
    Rule_DefaultOptions().apply {
        inbound = listOf("tun-in", TAG_MIXED)
        protocol = listOf("dns")
        action = "hijack-dns"
    },
)

internal data class ParsedPortFilter(
    val ports: List<Int>?,
    val portRanges: List<String>?,
    val valid: Boolean,
)

internal fun parseRulePortFilter(raw: String, strict: Boolean = false): ParsedPortFilter {
    if (raw.isBlank()) {
        return ParsedPortFilter(ports = null, portRanges = null, valid = true)
    }
    val ports = ArrayList<Int>()
    val ranges = ArrayList<String>()
    for (entry in raw.listByLineOrComma()) {
        val token = entry.trim()
        if (token.isEmpty()) continue
        val accepted = ports.size + ranges.size
        val sep = when {
            ':' in token -> ':'
            '-' in token -> '-'
            else -> null
        }
        if (sep != null) {
            val parts = token.split(sep)
            if (parts.size == 2) {
                val left = parts[0].trim()
                val right = parts[1].trim()
                val start = left.toIntOrNull()
                val end = right.toIntOrNull()
                when {
                    start != null && end != null && start in 1..65535 && end in 1..65535 && start <= end -> {
                        ranges.add("$start:$end")
                    }
                    sep == ':' && left.isEmpty() && end != null && end in 1..65535 -> {
                        ranges.add(":$end")
                    }
                    sep == ':' && right.isEmpty() && start != null && start in 1..65535 -> {
                        ranges.add("$start:")
                    }
                }
            }
        } else {
            val p = token.toIntOrNull()
            if (p != null && p in 1..65535) {
                ports.add(p)
            }
        }
        if (strict && ports.size + ranges.size == accepted) {
            return ParsedPortFilter(ports = null, portRanges = null, valid = false)
        }
    }
    if (ports.isEmpty() && ranges.isEmpty()) {
        return ParsedPortFilter(ports = null, portRanges = null, valid = false)
    }
    return ParsedPortFilter(
        ports = ports.takeIf { it.isNotEmpty() },
        portRanges = ranges.takeIf { it.isNotEmpty() },
        valid = true,
    )
}

// Keep portable endpoint/outbound JSON for export. Android's libcore does not
// register Tailscale or Tor; reject both during staged construction, not after startup.
private class UnsupportedAndroidEndpoint(message: String) : IllegalStateException(message)

internal fun checkAndroidEndpointSupport(type: String?, forExport: Boolean) {
    if (forExport) return
    when (type?.trim()?.lowercase()) {
        "tailscale" -> throw UnsupportedAndroidEndpoint("Tailscale endpoints are not supported by this Android core")
        "tor" -> throw UnsupportedAndroidEndpoint("Tor outbounds are not supported by this Android core")
    }
}

internal fun buildRuleTargetOrNull(build: () -> String, onFailure: (Throwable) -> Unit): String? =
    runCatching(build).onFailure { err ->
        // A fixed rule is not an optional selector candidate. Never drop this
        // rule and route its traffic through the default just because of this check.
        if (err is UnsupportedAndroidEndpoint || err is MissingSshHostKeyException) throw err
        onFailure(err)
    }.getOrNull()

internal fun isEndpointCustomType(type: String?): Boolean =
    type?.lowercase() in setOf("wireguard", "tailscale")

internal fun extractCustomOutboundTags(vararg configJsons: String?): Set<String> {
    val tags = LinkedHashSet<String>()
    val sectionKeys = listOf(
        "outbounds", "+outbounds", "outbounds+",
        "endpoints", "+endpoints", "endpoints+",
    )
    for (raw in configJsons) {
        if (raw.isNullOrBlank()) continue
        runCatching {
            val map = gson.fromJson(raw, Map::class.java) ?: return@runCatching
            for (section in sectionKeys) {
                val entries = map[section] as? List<*> ?: continue
                for (entry in entries) {
                    val tag = ((entry as? Map<*, *>)?.get("tag") as? String)?.trim()
                    if (!tag.isNullOrEmpty()) {
                        tags.add(tag)
                    }
                }
            }
        }
    }
    return tags
}

internal class SelectorTagAllocator(extraReservedTags: Iterable<String> = emptyList()) {
    private val usedTags = HashSet<String>(RESERVED_OUTBOUND_TAGS).apply {
        extraReservedTags.forEach { tag ->
            val trimmed = tag.trim()
            if (trimmed.isNotEmpty()) add(trimmed)
        }
    }

    fun snapshot(): Set<String> = HashSet(usedTags)

    fun restore(snapshot: Set<String>) {
        usedTags.clear()
        usedTags.addAll(snapshot)
    }

    fun reserve(tag: String) {
        if (tag.isNotEmpty()) {
            usedTags.add(tag)
        }
    }

    fun allocate(rawName: String): String {
        val base = rawName.ifBlank { "node" }
        var candidate = base
        var count = 0
        while (!usedTags.add(candidate)) {
            count++
            candidate = "$base-$count"
        }
        return candidate
    }
}

internal fun shouldAttachMultiplex(
    outbound: SingBoxOption,
    customType: String? = null,
): Boolean = outbound !is Outbound_VLESSXHTTPOptions && customType?.lowercase() != "vless_xhttp"

// Unlike extraProxies (a build deduplication list), fixed rules can also target
// the initial profile. Keep that profile metered after the selector moves away.
internal fun selectorOnlyTrafficTags(
    selectorTags: Set<String>,
    tagMap: Map<Long, String>,
    ruleOutbounds: Sequence<Long>,
): Set<String> = selectorTags.toMutableSet().apply {
    for (id in ruleOutbounds) {
        if (id > 0L) tagMap[id]?.let { remove(it) }
    }
}

internal fun populateExtraProxyTags(
    extraProxyIds: Iterable<Long>,
    tagMap: MutableMap<Long, String>,
    build: (Long) -> String?,
) {
    for (key in extraProxyIds) {
        if (!tagMap.containsKey(key)) {
            val built = build(key)
            if (!built.isNullOrBlank()) {
                tagMap[key] = built
            }
        }
    }
}

private fun sha256Hex(update: (MessageDigest) -> Unit): String {
    val digest = MessageDigest.getInstance("SHA-256")
    update(digest)
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun computeProfileConfigDigest(
    entity: ProxyEntity,
    resolvedHops: List<ProxyEntity> = emptyList(),
): String {
    val beanBytes = KryoConverters.serialize(entity.requireBean())
    return sha256Hex { md ->
        md.update(
            byteArrayOf(
                (entity.type ushr 24).toByte(),
                (entity.type ushr 16).toByte(),
                (entity.type ushr 8).toByte(),
                entity.type.toByte(),
            )
        )
        md.update(beanBytes)
        val hasExtraHops = resolvedHops.isNotEmpty() &&
            (entity.type == ProxyEntity.TYPE_CHAIN ||
                resolvedHops.size > 1 ||
                resolvedHops.single().id != entity.id)
        if (hasExtraHops) {
            for (hop in resolvedHops) {
                md.update(
                    byteArrayOf(
                        (hop.id ushr 56).toByte(),
                        (hop.id ushr 48).toByte(),
                        (hop.id ushr 40).toByte(),
                        (hop.id ushr 32).toByte(),
                        (hop.id ushr 24).toByte(),
                        (hop.id ushr 16).toByte(),
                        (hop.id ushr 8).toByte(),
                        hop.id.toByte(),
                        (hop.type ushr 24).toByte(),
                        (hop.type ushr 16).toByte(),
                        (hop.type ushr 8).toByte(),
                        hop.type.toByte(),
                    )
                )
                md.update(KryoConverters.serialize(hop.requireBean()))
            }
        }
    }
}

internal data class ChainHopTagDecision(
    val tagOut: String,
    val reusedExistingGlobal: Boolean,
    val recordInGlobalOutbounds: Boolean,
)

internal fun resolveChainHopOutboundTag(
    chainId: Long,
    index: Int,
    lastIndex: Int,
    hopEntityId: Long,
    hopDisplayName: String,
    rootEntityDisplayName: String,
    buildSelector: Boolean,
    globalOutbounds: Map<Long, String>,
    selectorCandidateTags: Collection<String>,
    allocator: SelectorTagAllocator,
): ChainHopTagDecision {
    val needGlobal = index == lastIndex
    val rawExistingGlobalTag = if (needGlobal) globalOutbounds[hopEntityId] else null
    val conflictWithTopLevelSelectorCandidate =
        buildSelector &&
            index == 0 &&
            rawExistingGlobalTag != null &&
            selectorCandidateTags.contains(rawExistingGlobalTag)
    if (rawExistingGlobalTag != null && !conflictWithTopLevelSelectorCandidate) {
        allocator.reserve(rawExistingGlobalTag)
        return ChainHopTagDecision(
            tagOut = rawExistingGlobalTag,
            reusedExistingGlobal = true,
            recordInGlobalOutbounds = false,
        )
    }
    val tagOut = when {
        buildSelector && index == 0 -> allocator.allocate(rootEntityDisplayName)
        chainId == 0L && index == 0 -> TAG_PROXY.also { allocator.reserve(it) }
        needGlobal -> allocator.allocate("g-$hopEntityId")
        else -> allocator.allocate("c-$chainId-$index-$hopEntityId")
    }
    return ChainHopTagDecision(
        tagOut = tagOut,
        reusedExistingGlobal = false,
        recordInGlobalOutbounds = needGlobal && rawExistingGlobalTag == null,
    )
}

internal fun computeLiveProfileConfigDigestFromDb(
    entity: ProxyEntity,
    group: ProxyGroup?,
): String? {
    val frontId = group?.frontProxy ?: -1L
    val landingId = group?.landingProxy ?: -1L
    return if (entity.type == ProxyEntity.TYPE_CHAIN || frontId > 0L || landingId > 0L) {
        runCatching {
            val hops = resolveChainHops(
                root = entity,
                lookupEntities = { ids ->
                    SagerDatabase.proxyDao.getEntities(ids).associateBy { it.id }
                },
                frontProxyId = frontId,
                landingProxyId = landingId,
            )
            computeProfileConfigDigest(entity, hops)
        }.getOrNull()
    } else {
        computeProfileConfigDigest(entity)
    }
}

internal fun computeGroupMetaDigest(group: ProxyGroup?): String {
    if (group == null) return ""
    return sha256Hex { md ->
        val payload = buildString {
            append("isSelector=").append(group.isSelector).append('\n')
            append("front=").append(group.frontProxy).append('\n')
            append("landing=").append(group.landingProxy).append('\n')
            group.effectiveNodeDnsList().forEach { dns ->
                append("dns=").append(dns).append('\n')
            }
        }
        md.update(payload.toByteArray(Charsets.UTF_8))
    }
}

internal class MissingChainProxyException(
    val kind: Kind,
    val missingProxyId: Long,
    val ownerGroupId: Long,
    val ownerDisplayName: String,
    rawMessage: String,
) : IllegalStateException(rawMessage) {
    enum class Kind { GROUP_FRONT, GROUP_LANDING, CHAIN_HOP }
}

internal fun resolveChainHops(
    root: ProxyEntity,
    lookupEntities: (List<Long>) -> Map<Long, ProxyEntity>,
    frontProxy: ProxyEntity? = null,
    landingProxy: ProxyEntity? = null,
    frontProxyId: Long = -1L,
    landingProxyId: Long = -1L,
    ownerGroupName: String = "",
    onResolvedGroupProxy: (ProxyEntity) -> Unit = {},
    onWarning: (String) -> Unit = Logs::w,
): MutableList<ProxyEntity> {
    fun resolveForward(entity: ProxyEntity, ancestors: Set<Long>): List<ProxyEntity> {
        if (entity.id in ancestors) {
            val msg = "Detected proxy chain cycle at '${entity.displayName()}' (#${entity.id})"
            onWarning(msg)
            throw IllegalStateException(msg)
        }
        val bean = entity.requireBean()
        if (bean is ConfigBean && bean.type == 0) {
            throw IllegalStateException(
                "Full sing-box config '${bean.displayName()}' cannot be used in a proxy chain or rule target"
            )
        }
        if (bean is ChainBean) {
            val proxyIds = bean.proxies.orEmpty()
            if (proxyIds.isEmpty()) {
                throw IllegalStateException(
                    "Chain '${entity.displayName()}' has no configured hops; please reconfigure it"
                )
            }
            val nextAncestors = ancestors + entity.id
            val beansMap = lookupEntities(proxyIds.distinct())
            val forwardList = ArrayList<ProxyEntity>()
            for (proxyId in proxyIds) {
                val item = beansMap[proxyId]
                    ?: throw MissingChainProxyException(
                        kind = MissingChainProxyException.Kind.CHAIN_HOP,
                        missingProxyId = proxyId,
                        ownerGroupId = entity.groupId,
                        ownerDisplayName = entity.displayName(),
                        rawMessage = "Chain '${entity.displayName()}' is missing hop #$proxyId; please reconfigure it",
                    )
                val resolvedHop = resolveForward(item, nextAncestors)
                if (resolvedHop.isEmpty()) {
                    throw IllegalStateException(
                        "Chain '${entity.displayName()}' hop #$proxyId resolved to empty; please reconfigure it"
                    )
                }
                forwardList.addAll(resolvedHop)
            }
            return forwardList
        }
        return listOf(entity)
    }

    val effectiveGroupLabel = ownerGroupName.ifBlank { "#${root.groupId}" }

    val effectiveFront: ProxyEntity? = when {
        frontProxy != null -> frontProxy.takeIf { it.id != root.id }
        frontProxyId > 0L && frontProxyId != root.id -> {
            lookupEntities(listOf(frontProxyId))[frontProxyId]
                ?: throw MissingChainProxyException(
                    kind = MissingChainProxyException.Kind.GROUP_FRONT,
                    missingProxyId = frontProxyId,
                    ownerGroupId = root.groupId,
                    ownerDisplayName = effectiveGroupLabel,
                    rawMessage = "Group frontProxy #$frontProxyId for '${root.displayName()}' is missing; please reconfigure group settings",
                )
        }
        else -> null
    }
    if (effectiveFront != null) {
        onResolvedGroupProxy(effectiveFront)
    }

    val effectiveLanding: ProxyEntity? = when {
        landingProxy != null -> landingProxy.takeIf { it.id != root.id }
        landingProxyId > 0L && landingProxyId != root.id -> {
            lookupEntities(listOf(landingProxyId))[landingProxyId]
                ?: throw MissingChainProxyException(
                    kind = MissingChainProxyException.Kind.GROUP_LANDING,
                    missingProxyId = landingProxyId,
                    ownerGroupId = root.groupId,
                    ownerDisplayName = effectiveGroupLabel,
                    rawMessage = "Group landingProxy #$landingProxyId for '${root.displayName()}' is missing; please reconfigure group settings",
                )
        }
        else -> null
    }
    if (effectiveLanding != null) {
        onResolvedGroupProxy(effectiveLanding)
    }

    val forwardHops = ArrayList<ProxyEntity>()
    if (effectiveFront != null) {
        forwardHops.addAll(resolveForward(effectiveFront, setOf(root.id)))
    }
    forwardHops.addAll(resolveForward(root, emptySet()))
    if (effectiveLanding != null) {
        forwardHops.addAll(resolveForward(effectiveLanding, setOf(root.id)))
    }
    return forwardHops.asReversed().toMutableList()
}

internal fun resolvePackageUids(
    packages: Collection<String>,
    lookupUid: (String) -> Int?,
): List<Int> = packages.mapNotNull { pkg ->
    lookupUid(pkg)?.takeIf { uid -> uid >= 1000 }
}.distinct()

internal fun shouldSkipPackageScopedRule(
    packages: Set<String>,
    isVPN: Boolean,
    resolvedUids: List<Int>,
): Boolean {
    if (packages.isEmpty()) return false
    return !isVPN || resolvedUids.isEmpty()
}

internal fun validateExternalChainHopMapping(profileList: List<ProxyEntity>) {
    if (profileList.size <= 1) return
    for (index in 0 until profileList.lastIndex) {
        val hop = profileList[index]
        val hopBean = hop.requireBean()
        if (hop.needExternal() && !hopBean.canMapping()) {
            throw IllegalStateException(
                "Profile '${hop.displayName()}' does not support upstream proxy chaining"
            )
        }
    }
}

internal data class CustomRuleActionDirectives(
    val customAction: String?,
    val hasCustomOutbound: Boolean,
) {
    val usesNonRouteAction: Boolean
        get() = !customAction.isNullOrEmpty() && customAction != "route"

    val overridesGuiOutbound: Boolean
        get() = hasCustomOutbound || (usesNonRouteAction && customAction != "bypass")
}

internal fun parseCustomRuleDirectives(rawJson: String?): CustomRuleActionDirectives {
    if (rawJson.isNullOrBlank()) {
        return CustomRuleActionDirectives(customAction = null, hasCustomOutbound = false)
    }
    val map = runCatching { gson.fromJson(rawJson, Map::class.java) }.getOrNull()
        ?: return CustomRuleActionDirectives(customAction = null, hasCustomOutbound = false)
    return CustomRuleActionDirectives(
        customAction = (map["action"] as? String)?.trim()?.takeIf { it in VALID_RULE_ACTIONS },
        hasCustomOutbound = (map["outbound"] as? String)?.isNotBlank() == true,
    )
}

internal data class ReconciledUserRouteRule(
    val rule: Rule_DefaultOptions?,
    val warnMissingOutbound: Boolean,
    val recordReferencedOutbound: Boolean,
    val emitDnsRules: Boolean,
)

// Keys understood by sing-box 1.14.10 rule actions (beyond matching conditions):
private val ROUTE_ACTION_OPTION_KEYS = setOf(
    "outbound", "override_address", "override_port", "network_strategy", "fallback_delay",
    "udp_disable_domain_unmapping", "udp_connect", "udp_timeout", "tls_fragment",
    "tls_fragment_fallback_delay", "tls_record_fragment", "tls_spoof", "tls_spoof_method",
)
private val ACTION_SPECIFIC_ALLOWED_KEYS: Map<String, Set<String>> = mapOf(
    "route" to ROUTE_ACTION_OPTION_KEYS,
    "bypass" to ROUTE_ACTION_OPTION_KEYS,
    "route-options" to (ROUTE_ACTION_OPTION_KEYS - "outbound"),
    "reject" to setOf("method", "no_drop"),
    "hijack-dns" to emptySet(),
    "sniff" to setOf("sniffer", "timeout", "sniff_override_destination"),
    "resolve" to setOf("server", "timeout", "strategy", "disable_cache", "disable_optimistic_cache", "rewrite_ttl", "client_subnet"),
)
private val VALID_RULE_ACTIONS = ACTION_SPECIFIC_ALLOWED_KEYS.keys
private val ALL_ROUTE_ACTION_OPTIONS = ACTION_SPECIFIC_ALLOWED_KEYS.values.flatten().toSet()

// Keep in sync with sing-box/option/rule.go (RawDefaultRule and RawLogicalRule).
private val DEFAULT_ROUTE_MATCH_KEYS = setOf(
    "inbound", "ip_version", "network", "auth_user", "protocol", "client", "domain",
    "domain_suffix", "domain_keyword", "domain_regex", "geosite", "source_geoip", "geoip",
    "source_ip_cidr", "source_ip_is_private", "ip_cidr", "ip_is_private", "source_port",
    "source_port_range", "port", "port_range", "process_name", "process_path", "process_path_regex",
    "package_name", "package_name_regex", "user", "user_id", "clash_mode", "network_type",
    "network_is_expensive", "network_is_constrained", "wifi_ssid", "wifi_bssid", "interface_address",
    "network_interface_address", "default_interface_address", "source_mac_address", "source_hostname",
    "preferred_by", "rule_set", "rule_set_ip_cidr_match_source", "rule_set_ipcidr_match_source", "invert",
)
private val LOGICAL_ROUTE_MATCH_KEYS = setOf("mode", "rules", "invert")
private val DNS_PROJECTABLE_MATCH_KEYS = setOf(
    "domain", "domain_suffix", "domain_keyword", "domain_regex", "rule_set", "user_id",
)

private fun hasRouteMatchValue(value: Any?): Boolean = when (value) {
    is Boolean -> value
    is String -> value.isNotBlank()
    is Number -> value.toDouble() != 0.0
    is Collection<*> -> value.any { it is Number || hasRouteMatchValue(it) }
    is Map<*, *> -> value.isNotEmpty()
    else -> false
}

internal fun reconcileUserRouteRule(
    ruleObj: Rule_DefaultOptions,
    ruleOutboundId: Long,
    resolvedOutboundTag: String,
    rawCustomConfig: String?,
    ruleId: Long? = null,
): ReconciledUserRouteRule {
    // Do not drop a broken rule or fall back to a partial GUI rule: a later rule would
    // then decide traffic for which the user explicitly supplied different conditions.
    fun invalid(reason: String): Nothing = throw IllegalArgumentException(
        "Invalid custom route rule" + (ruleId?.let { " #$it" } ?: "") + ": " + reason,
    )
    val customMap: Map<String, Any?> = if (rawCustomConfig.isNullOrBlank()) emptyMap() else {
        try {
            val json = com.google.gson.JsonParser.parseString(rawCustomConfig)
            if (!json.isJsonObject) invalid("expected a JSON object")
            gson.fromJson<Map<String, Any?>>(json, Map::class.java)
                ?: invalid("expected a JSON object")
        } catch (_: com.google.gson.JsonParseException) {
            invalid("expected a JSON object")
        }
    }

    // 2. Build GUI baseline action + outbound without raw custom overwrite.
    val guiOutbound = resolvedOutboundTag.takeIf { it.isNotBlank() }
    val guiIsBlock = guiOutbound == TAG_BLOCK
    val guiBaseMap = ruleObj.asMap()
    val guiAction = (guiBaseMap["action"] as? String)?.takeIf { it in VALID_RULE_ACTIONS }
        ?: if (guiIsBlock) "reject" else "route"

    // 3. A valid custom action wins; an explicit outbound alone overrides derived GUI reject.
    val customActionStr = (customMap["action"] as? String)?.trim()?.takeIf { it in VALID_RULE_ACTIONS }
    val customOutStr = (customMap["outbound"] as? String)?.trim()?.takeIf { it.isNotBlank() }
    val effectiveAction = customActionStr ?: if (customOutStr != null) "route" else guiAction

    // 4. Merge condition/other keys (strip action/outbound from merge first; handle them explicitly below).
    val merged = LinkedHashMap<String, Any?>(guiBaseMap)
    merged.remove("action")
    merged.remove("outbound")
    merged.remove("_hack_config_map")
    merged.remove("_hack_custom_config")
    val filteredCustom = LinkedHashMap<String, Any?>(customMap)
    filteredCustom.remove("action")
    filteredCustom.remove("outbound")
    filteredCustom.remove("+outbound")
    filteredCustom.remove("outbound+")
    Util.mergeMap(merged, filteredCustom)
    val isLogical = merged["type"] == "logical"
    val matchKeys = if (isLogical) LOGICAL_ROUTE_MATCH_KEYS else DEFAULT_ROUTE_MATCH_KEYS
    val actionKeys = ACTION_SPECIFIC_ALLOWED_KEYS.getValue(effectiveAction)
    // Validate the custom fields *before* pruning GUI fields and stale options belonging
    // to other actions. Merge into an empty map to use the very same +list/list+ semantics.
    val customKeys = Util.mergeMap(linkedMapOf(), filteredCustom).keys
    if (merged["type"] !in setOf(null, "", "default", "logical")) invalid("unknown rule type")
    if (customKeys.any { it != "type" && it !in matchKeys && it !in ALL_ROUTE_ACTION_OPTIONS }) {
        invalid("unsupported condition or option for this rule type; check the custom JSON field names")
    }
    merged.entries.removeIf { (key, value) ->
        value == null || key == "action" || key == "outbound" ||
            (key != "type" && key !in matchKeys && key !in actionKeys)
    }

    // Invert and rule-set source flags only modify matchers; by themselves they do not
    // create one. Logical rules match via their children, never via the mode alone.
    fun effectiveMatcher(key: String): Boolean = when (key) {
        "invert", "mode", "rule_set_ip_cidr_match_source", "rule_set_ipcidr_match_source" -> false
        // These Listable numeric matchers accept a scalar zero (e.g. the root UID).
        "user_id", "port", "source_port" -> merged[key] is Number || hasRouteMatchValue(merged[key])
        else -> hasRouteMatchValue(merged[key])
    }
    if (matchKeys.none(::effectiveMatcher)) {
        if (customMap.isEmpty()) return ReconciledUserRouteRule(null, false, false, false)
        if (isLogical || customKeys.any { it in matchKeys } ||
            (customActionStr == null && customOutStr == null)) {
            invalid("no effective match condition; specify a condition or an explicit unconditional action")
        }
    }

    // Preserve the existing fallback for an empty route-options action, which the core rejects.
    val action = if (effectiveAction == "route-options") {
        if (merged["tls_fragment"] == true && merged["tls_record_fragment"] == true) {
            merged["tls_record_fragment"] = false
        }
        if (actionKeys.any { hasRouteMatchValue(merged[it]) }) effectiveAction else "route"
    } else {
        effectiveAction
    }

    val usesOutbound = action == "route" || action == "bypass"
    val guiTarget = guiOutbound?.takeUnless { guiIsBlock }
    val chosenOutbound = if (usesOutbound) customOutStr ?: guiTarget else null
    if (chosenOutbound != null) {
        merged["outbound"] = chosenOutbound
    } else if (action == "route" && guiIsBlock && (customActionStr == "route" || effectiveAction == "route-options")) {
        // Honor an explicit request to route even when GUI Block cannot supply an outbound,
        // without silently falling back to TAG_PROXY when a pinned profile failed to build.
        merged["outbound"] = TAG_PROXY
    } else if (action == "route" || (action == "bypass" && ruleOutboundId > 0L)) {
        return ReconciledUserRouteRule(null, true, false, false)
    }
    if (action != "route") merged["action"] = action

    // Serialize only the reconciled fields. Reusing ruleObj would leak its typed GUI fields
    // (for example domain or port on a logical rule) back into the serialized map.
    val reconciled = Rule_DefaultOptions().apply {
        _hack_config_map = merged
        this.action = merged["action"] as? String
        outbound = merged["outbound"] as? String
    }
    val emitDnsRules = customMap.isEmpty() && !isLogical &&
        (action == "route" || (guiIsBlock && action == "reject")) &&
        merged.none { (key, value) ->
            key in DEFAULT_ROUTE_MATCH_KEYS && key !in DNS_PROJECTABLE_MATCH_KEYS && hasRouteMatchValue(value)
        }
    return ReconciledUserRouteRule(
        rule = reconciled,
        warnMissingOutbound = false,
        recordReferencedOutbound = usesOutbound && customOutStr == null && guiTarget != null && ruleOutboundId > 0L,
        emitDnsRules = emitDnsRules,
    )
}

internal fun resolveRuleOutboundTag(
    outId: Long,
    mainProxyId: Long,
    buildSelector: Boolean,
    tagMap: Map<Long, String>,
): String = when (outId) {
    0L -> TAG_PROXY
    -1L -> TAG_BYPASS
    -2L -> TAG_BLOCK
    else -> if (buildSelector) {
        tagMap[outId] ?: ""
    } else if (outId == mainProxyId) {
        TAG_PROXY
    } else {
        tagMap[outId] ?: ""
    }
}

internal fun buildUserRuleDnsRules(
    outId: Long,
    resolvedOutboundTag: String,
    useFakeDns: Boolean,
    makeBaseRule: () -> DNSRule_DefaultOptions,
): List<DNSRule_DefaultOptions> = when (outId) {
    -1L -> listOf(makeBaseRule().apply { server = "dns-direct" })
    0L -> buildProxyTargetDnsRules(useFakeDns, makeBaseRule)
    -2L -> listOf(
        makeBaseRule().apply {
            action = "predefined"
            rcode = "NOERROR"
        }
    )
    else -> if (outId > 0L && resolvedOutboundTag.isNotEmpty()) {
        buildProxyTargetDnsRules(useFakeDns, makeBaseRule)
    } else {
        emptyList()
    }
}

private fun buildProxyTargetDnsRules(
    useFakeDns: Boolean,
    makeBaseRule: () -> DNSRule_DefaultOptions,
): List<DNSRule_DefaultOptions> = buildList {
    if (useFakeDns) {
        add(makeBaseRule().apply {
            server = "dns-fake"
            inbound = listOf("tun-in")
            query_type = listOf("A", "AAAA")
        })
        add(makeBaseRule().apply {
            inbound = listOf("tun-in")
            query_type = listOf("HTTPS", "SVCB")
            action = "predefined"
            rcode = "NOERROR"
        })
    }
    add(makeBaseRule().apply {
        server = "dns-remote"
    })
}

internal fun buildPrivatePtrDnsRule(): DNSRule_DefaultOptions = DNSRule_DefaultOptions().apply {
    query_type = listOf("PTR")
    domain_suffix = listOf(
        "10.in-addr.arpa",
        "127.in-addr.arpa",
        "168.192.in-addr.arpa",
        "18.198.in-addr.arpa",
        "19.198.in-addr.arpa",
        "254.169.in-addr.arpa",
        "16.172.in-addr.arpa",
        "17.172.in-addr.arpa",
        "18.172.in-addr.arpa",
        "19.172.in-addr.arpa",
        "20.172.in-addr.arpa",
        "21.172.in-addr.arpa",
        "22.172.in-addr.arpa",
        "23.172.in-addr.arpa",
        "24.172.in-addr.arpa",
        "25.172.in-addr.arpa",
        "26.172.in-addr.arpa",
        "27.172.in-addr.arpa",
        "28.172.in-addr.arpa",
        "29.172.in-addr.arpa",
        "30.172.in-addr.arpa",
        "31.172.in-addr.arpa",
        "d.f.ip6.arpa",
        "c.f.ip6.arpa",
        "8.e.f.ip6.arpa",
        "9.e.f.ip6.arpa",
        "a.e.f.ip6.arpa",
        "b.e.f.ip6.arpa",
    )
    action = "predefined"
    rcode = "NXDOMAIN"
}

internal fun buildDefaultDomainResolverOption(directDnsStrategy: String?): Any =
    if (!directDnsStrategy.isNullOrEmpty()) {
        mapOf(
            "server" to "dns-direct",
            "strategy" to directDnsStrategy,
        )
    } else {
        "dns-direct"
    }

internal fun assembleRuntimeDnsRules(
    groupNodeDnsRules: List<DNSRule_DefaultOptions>,
    directForceDomains: Collection<String>,
    userDnsRules: List<DNSRule_DefaultOptions>,
    enableDnsRouting: Boolean,
    isGlobalMode: Boolean,
    useFakeDns: Boolean,
): MutableList<DNSRule_DefaultOptions> {
    val rules = mutableListOf<DNSRule_DefaultOptions>()
    // Only exact node-hostname requests are covered. Normal website and FakeIP rules stay intact.
    if (groupNodeDnsRules.isNotEmpty()) {
        rules.addAll(groupNodeDnsRules)
    }
    // Bootstrap and legacy direct targets keep their priority over ordinary DNS rules.
    if (directForceDomains.isNotEmpty()) {
        rules.add(DNSRule_DefaultOptions().apply {
            makeSingBoxRule(directForceDomains.toHashSet().toList())
            server = "dns-direct"
        })
    }
    if (enableDnsRouting && !isGlobalMode) {
        userDnsRules.forEach {
            if (!it.checkEmpty()) rules.add(it)
        }
    }
    // Answer RFC1918/link-local/ULA/FakeIP reverse DNS locally AFTER user rules so user-configured
    // LAN reverse lookup rules take precedence, instead of waiting for remote DNS timeouts.
    rules.add(buildPrivatePtrDnsRule())
    if (useFakeDns) {
        rules.add(DNSRule_DefaultOptions().apply {
            inbound = listOf("tun-in")
            query_type = listOf("A", "AAAA")
            server = "dns-fake"
            disable_cache = true
        })
        rules.add(DNSRule_DefaultOptions().apply {
            inbound = listOf("tun-in")
            query_type = listOf("HTTPS", "SVCB")
            action = "predefined"
            rcode = "NOERROR"
        })
    }
    return rules
}

internal fun buildDirectDnsServers(
    directDNS: List<String>,
    forExport: Boolean,
    allowSystemFallbackForEncrypted: Boolean = false,
): List<DNSServerOptions> {
    if (directDNS.isEmpty()) {
        throw Exception("No direct DNS, check your settings!")
    }
    if (forExport) {
        // Upstream sing-box 1.14 does not implement NekoPro's private `type: "fallback"` transport.
        return listOf(
            SingBoxDnsServerParser.parse(
                rawAddress = directDNS.first(),
                tag = "dns-direct",
                defaultDetour = null,
                domainResolver = "dns-local",
            )
        )
    }
    val directMemberTags = ArrayList<String>()
    val directSubServers = ArrayList<DNSServerOptions>()
    var hasLocalFallback = false
    var hasCleartextResolver = false
    directDNS.distinct().forEach { addr ->
        val parsed = SingBoxDnsServerParser.parse(
            rawAddress = addr,
            tag = "dns-direct-${directSubServers.size + 1}",
            defaultDetour = null,
            domainResolver = "dns-local",
        )
        if (parsed.type == "local") {
            hasCleartextResolver = true
            if (!hasLocalFallback) {
                directMemberTags.add("dns-local")
                hasLocalFallback = true
            }
        } else {
            if (parsed.type !in ENCRYPTED_DNS_SERVER_TYPES) {
                hasCleartextResolver = true
            }
            directSubServers.add(parsed)
            directMemberTags.add(parsed.tag)
        }
    }
    // Only auto-append cleartext `dns-local` fallback when cleartext/system resolvers are in use or
    // explicitly opted in; never silently downgrade encrypted-only direct DNS (`https`/`h3`/`tls`/`quic`).
    if (!hasLocalFallback && (hasCleartextResolver || allowSystemFallbackForEncrypted)) {
        directMemberTags.add("dns-local")
    }
    return when {
        directSubServers.isEmpty() -> listOf(
            DNSServerOptions().apply {
                type = "local"
                tag = "dns-direct"
            }
        )
        directMemberTags.size == 1 && directSubServers.size == 1 -> listOf(
            directSubServers.single().apply {
                tag = "dns-direct"
            }
        )
        else -> buildList {
            addAll(directSubServers)
            add(DNSServerOptions().apply {
                type = "fallback"
                tag = "dns-direct"
                servers = directMemberTags
            })
        }
    }
}

@Suppress("UNCHECKED_CAST")
internal fun migrateLegacyWireGuardOutbounds(configMap: MutableMap<String, Any>) {
    fun normalizeLegacyWireGuardMap(entry: MutableMap<String, Any?>) {
        if ((entry["type"] as? String) != "wireguard") return
        if (entry["address"] == null && entry["local_address"] != null) {
            entry["address"] = entry.remove("local_address")
        }
        if (entry["peers"] == null && entry["server"] != null) {
            val peer = LinkedHashMap<String, Any?>()
            entry.remove("server")?.let { peer["address"] = it }
            entry.remove("server_port")?.let { peer["port"] = it }
            entry.remove("peer_public_key")?.let { peer["public_key"] = it }
            entry.remove("pre_shared_key")?.let { peer["pre_shared_key"] = it }
            entry.remove("reserved")?.let { peer["reserved"] = it }
            peer["allowed_ips"] = listOf("0.0.0.0/0", "::/0")
            entry["peers"] = listOf(peer)
        }
        entry.remove("gso")
    }

    val existingEndpoints = (configMap["endpoints"] as? List<*>)?.toMutableList() ?: mutableListOf()
    var endpointsModified = false

    val outboundsList = configMap["outbounds"] as? List<*>
    if (outboundsList != null) {
        val remainingOutbounds = ArrayList<Any?>(outboundsList.size)
        var outboundsModified = false
        for (item in outboundsList) {
            val map = item as? MutableMap<String, Any?>
            if (map != null && (map["type"] as? String) == "wireguard") {
                normalizeLegacyWireGuardMap(map)
                existingEndpoints.add(map)
                outboundsModified = true
                endpointsModified = true
            } else {
                remainingOutbounds.add(item)
            }
        }
        if (outboundsModified) {
            configMap["outbounds"] = remainingOutbounds
        }
    }

    for (item in existingEndpoints) {
        val map = item as? MutableMap<String, Any?> ?: continue
        if ((map["type"] as? String) == "wireguard") {
            normalizeLegacyWireGuardMap(map)
            endpointsModified = true
        }
    }
    if (endpointsModified && existingEndpoints.isNotEmpty()) {
        configMap["endpoints"] = existingEndpoints
    }
}

internal inline fun <T> buildSelectorMembersSafely(
    orderedMembers: Iterable<T>,
    selectedProxyId: Long,
    idOf: (T) -> Long,
    isFullConfig: (T) -> Boolean,
    buildMember: (T) -> String,
    onMemberBuilt: (T, String) -> Unit,
    onNonSelectedFailure: (T, Throwable) -> Unit,
) {
    for (member in orderedMembers) {
        if (isFullConfig(member)) continue
        if (idOf(member) == selectedProxyId) {
            val builtTag = buildMember(member)
            onMemberBuilt(member, builtTag)
        } else {
            runCatching { buildMember(member) }
                .onSuccess { builtTag -> onMemberBuilt(member, builtTag) }
                .onFailure { err -> onNonSelectedFailure(member, err) }
        }
    }
}
