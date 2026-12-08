package io.nekohasekai.sagernet.fmt

import android.widget.Toast
import io.nekohasekai.sagernet.*
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.TYPE_CONFIG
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
                -1L
            )
        }
    }

    val trafficMap = HashMap<String, List<ProxyEntity>>()
    val tagMap = HashMap<Long, String>()
    val globalOutbounds = HashMap<Long, String>()
    val groupDirectOutbounds = LinkedHashMap<Long, String>()
    val groupNodeDnsPlan = GroupNodeDnsPlan(Logs::w)
    val selectorNames = ArrayList<String>()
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
            (map["server"] as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { hosts.add(it) }
            val peers = map["peers"] as? List<*>
            peers?.forEach { peer ->
                val addr = (peer as? Map<*, *>)?.get("address") as? String
                addr?.trim()?.takeIf { it.isNotEmpty() }?.let { hosts.add(it) }
            }
            hosts.distinct()
        }.onFailure {
            Logs.w("Failed to parse custom outbound JSON for entry host extraction: ${it.message}")
        }.getOrDefault(emptyList())
    }

    fun ProxyEntity.resolveChainInternal(visited: MutableSet<Long> = hashSetOf()): MutableList<ProxyEntity> {
        if (!visited.add(id)) {
            Logs.w("Detected proxy chain cycle at profile $id, breaking cycle")
            return mutableListOf()
        }
        val bean = requireBean()
        if (bean is ChainBean) {
            val beans = SagerDatabase.proxyDao.getEntities(bean.proxies!!)
            val beansMap = beans.associateBy { it.id }
            val beanList = ArrayList<ProxyEntity>()
            for (proxyId in bean.proxies!!) {
                val item = beansMap[proxyId] ?: continue
                beanList.addAll(item.resolveChainInternal(HashSet(visited)))
            }
            return beanList.asReversed()
        }
        return mutableListOf(this)
    }

    fun selectorName(name_: String): String {
        var name = name_
        var count = 0
        while (selectorNames.contains(name)) {
            count++
            name = "$name_-$count"
        }
        selectorNames.add(name)
        return name
    }

    fun ProxyEntity.resolveChain(): MutableList<ProxyEntity> {
        val thisGroup = SagerDatabase.groupDao.getById(groupId)
        val frontProxy = thisGroup?.frontProxy?.takeIf { it > 0 && it != id }?.let { SagerDatabase.proxyDao.getById(it) }
        val landingProxy = thisGroup?.landingProxy?.takeIf { it > 0 && it != id }?.let { SagerDatabase.proxyDao.getById(it) }
        val visited = hashSetOf<Long>()
        val list = resolveChainInternal(visited)
        if (frontProxy != null) {
            list.addAll(frontProxy.resolveChainInternal(HashSet(visited)))
        }
        if (landingProxy != null) {
            list.addAll(0, landingProxy.resolveChainInternal(HashSet(visited)))
        }
        return list
    }

    val isGlobalMode = DataStore.routeMode == 1
    val extraRules = if (forTest || isGlobalMode) listOf() else SagerDatabase.rulesDao.enabledRules()
    val extraProxies =
        if (forTest) mapOf() else SagerDatabase.proxyDao.getEntities(extraRules.mapNotNull { rule ->
            rule.outbound.takeIf { it > 0 && it != proxy.id }
        }.toHashSet().toList()).associateBy { it.id }
    val buildSelector = !forTest && group?.isSelector == true && !forExport
    val userDNSRuleList = mutableListOf<DNSRule_DefaultOptions>()
    val domainListDNSDirectForce = mutableListOf<String>()
    val bypassDNSBeans = hashSetOf<AbstractBean>()
    val isVPN = DataStore.serviceMode == Key.MODE_VPN
    val bind = if (!forTest && DataStore.allowAccess) "0.0.0.0" else LOCALHOST
    val remoteDns = DataStore.remoteDns.split("\n")
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
    val directDNS = DataStore.directDns.split("\n")
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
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
            if (enableClashApi) clash_api = ClashAPIOptions().apply {
                external_controller = "127.0.0.1:9090"
                secret = ClashApiSecret.value
                val uiDirName = if (DataStore.dashboardPanel == "yacd") "yacd" else "metacubexd"
                external_ui = java.io.File(SagerNet.application.filesDir, uiDirName).absolutePath
                access_control_allow_private_network = true
            }
            if (needCacheFile) cache_file = CacheFile().apply {
                enabled = true
                store_fakeip = useFakeDns
                path = "cache.db"
                // WHY: Keying cache_id by groupId preserves 198.18.0.0/15 FakeIP -> domain records
                // when switching between standalone profiles in the same group while isolating groups.
                cache_id = "group-${if (buildSelector) group!!.id else proxy.groupId}"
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
                        address = listOf(VpnService.PRIVATE_VLAN4_CLIENT + "/28")
                    }

                    IPv6Mode.ONLY -> {
                        address = listOf(VpnService.PRIVATE_VLAN6_CLIENT + "/126")
                    }

                    else -> {
                        address = listOf(
                            VpnService.PRIVATE_VLAN4_CLIENT + "/28",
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
            default_domain_resolver = "dns-direct"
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
            route.rules.add(Rule_DefaultOptions().apply {
                // Preserve the legacy inbound scope. Internal mapping
                // inbounds carry proxy handshakes and must not be sniffed.
                inbound = listOf("tun-in", TAG_MIXED)
                action = "sniff"
                sniff_override_destination = needSniffOverride
            })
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
            val chainTrafficSet = HashSet<ProxyEntity>().apply {
                plusAssign(profileList)
                add(entity)
            }

            var currentOutbound: SingBoxOption
            lateinit var pastOutbound: SingBoxOption
            lateinit var pastInboundTag: String
            var pastEntity: ProxyEntity? = null
            val externalChainMap = LinkedHashMap<Int, ProxyEntity>()
            externalIndexMap.add(IndexEntity(externalChainMap))
            val chainOutbounds = ArrayList<SingBoxOption>()

            // chainTagOut: v2ray outbound tag for this chain
            var chainTagOut = ""
            val chainTag = "c-$chainId"
            var muxApplied = false

            val defaultServerDomainStrategy = SingBoxOptionsUtil.domainStrategy("server")
            val nonDialerCustomTypes = setOf("selector", "urltest", "block", "direct", "dns")

            profileList.forEachIndexed { index, proxyEntity ->
                val bean = proxyEntity.requireBean()

                // tagOut: v2ray outbound tag for a profile
                // profile2 (in) (global)   tag g-(id)
                // profile1                 tag (chainTag)-(id)
                // profile0 (out)           tag (chainTag)-(id) / single: "proxy"
                var tagOut = "$chainTag-${proxyEntity.id}"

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
                    tagOut = "g-" + proxyEntity.id
                    if (groupNodeDnsList.isEmpty()) {
                        bypassDNSBeans += proxyEntity.requireBean()
                    }
                }

                val existingGlobalTag = if (needGlobal) globalOutbounds[proxyEntity.id] else null
                if (existingGlobalTag != null) {
                    tagOut = existingGlobalTag
                } else {
                    // last profile set as "proxy"
                    if (chainId == 0L && index == 0) {
                        tagOut = TAG_PROXY
                    }

                    // selector human readable name
                    if (buildSelector && index == 0) {
                        tagOut = selectorName(bean.displayName())
                    }
                }

                // chain rules
                if (index > 0) {
                    // chain route/proxy rules
                    if (pastEntity!!.needExternal()) {
                        route.rules.add(Rule_DefaultOptions().apply {
                            inbound = listOf(pastInboundTag)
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
                    if (existingGlobalTag != null) {
                        return@forEachIndexed
                    }
                    globalOutbounds[proxyEntity.id] = tagOut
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

                    // internal mux
                    if (!muxApplied) {
                        val muxObj = proxyEntity.singMux()
                        if (muxObj != null && muxObj.enabled) {
                            muxApplied = true
                            currentOutbound._hack_config_map["multiplex"] = muxObj.asMap()
                        }
                    }
                }

                val customBasicMap = (currentOutbound as? CustomSingBoxOption)?.getBasicMap()
                val customType = (customBasicMap?.get("type") as? String)?.lowercase()
                val isNonDialerCustom = customType != null && customType in nonDialerCustomTypes
                val hasExplicitCustomDomainResolver = customBasicMap?.containsKey("domain_resolver") == true

                // internal & external
                currentOutbound.apply {
                    // udp over tcp (type-safe check, zero reflection)
                    if ((bean as? io.nekohasekai.sagernet.fmt.UdpOverTcpConfigurable)?.sUoT == true) {
                        _hack_config_map["udp_over_tcp"] = true
                    }

                    // Omit domain_strategy on non-dialer custom outbounds (selector/urltest/block/direct/dns)
                    // and when blank to avoid sing-box 1.14 unknown/deprecated field rejections.
                    if (!isNonDialerCustom && !forTest && defaultServerDomainStrategy.isNotEmpty()) {
                        _hack_config_map["domain_strategy"] = defaultServerDomainStrategy
                    }

                    // Use the same group resolver for native, bridged, and test dialers.
                    // A pinned export address no longer needs the resolver or its private URL.
                    if (groupNodeDnsList.isNotEmpty() && !proxyEntity.needExternal() &&
                        !isNonDialerCustom && !hasExplicitCustomDomainResolver && (!forExport || entryIsDomain)
                    ) {
                        val boundTag = try {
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
                        _hack_config_map["domain_resolver"] = boundTag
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

                        inbounds.add(Inbound_DirectOptions().apply {
                            type = "direct"
                            listen = LOCALHOST
                            listen_port = mappingPort
                            tag = "$chainTag-mapping-${proxyEntity.id}"

                            override_address = bean.serverAddress
                            override_port = bean.serverPort

                            pastInboundTag = tag

                            // no chain rule and not outbound, so need to set to direct
                            if (index == profileList.lastIndex) {
                                val mappingOutbound = if (externalGroupResolverTag != null) {
                                    groupDirectOutbounds.getOrPut(proxyEntity.groupId) {
                                        val directTag = "direct-group-${proxyEntity.groupId}"
                                        outbounds.add(Outbound().apply {
                                            this.tag = directTag
                                            type = "direct"
                                            _hack_config_map["domain_resolver"] = externalGroupResolverTag
                                        })
                                        directTag
                                    }
                                } else {
                                    TAG_DIRECT
                                }
                                route.rules.add(Rule_DefaultOptions().apply {
                                    inbound = listOf(tag)
                                    outbound = mappingOutbound
                                })
                            }
                        })
                    }
                }

                val isWireGuardCustom = currentOutbound is CustomSingBoxOption && customType == "wireguard"
                if (currentOutbound is Endpoint || isWireGuardCustom) {
                    if (endpoints == null) endpoints = mutableListOf()
                    endpoints.add(currentOutbound)
                } else {
                    outbounds.add(currentOutbound)
                }
                chainOutbounds.add(currentOutbound)
                pastOutbound = currentOutbound
                pastEntity = proxyEntity
            }

            trafficMap[chainTagOut] = chainTrafficSet.toList()
            return chainTagOut
        }

        // build outbounds
        if (buildSelector) {
            val list = group!!.id.let { SagerDatabase.proxyDao.getByGroup(it) }
            // WHY: Build standalone members before ChainBeans so any member referenced as a chain hop
            // registers its human-readable selector display tag in `globalOutbounds` instead of `g-<id>`.
            list.sortedBy { it.type == ProxyEntity.TYPE_CHAIN }.forEach {
                if (it.type == TYPE_CONFIG && (it.requireBean() as? ConfigBean)?.type == 0) {
                    return@forEach
                }
                tagMap[it.id] = buildChain(it.id, it)
            }
            outbounds.add(0, Outbound_SelectorOptions().apply {
                type = "selector"
                tag = TAG_PROXY
                default_ = tagMap[proxy.id]
                outbounds = list.mapNotNull { tagMap[it.id] }
            })
        } else {
            buildChain(0, proxy)
        }
        // build outbounds from route item
        extraProxies.forEach { (key, p) ->
            tagMap[key] = buildChain(key, p)
        }

        // apply user rules
        for (rule in extraRules) {
            if (rule.packages.isNotEmpty()) {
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
            }
            val uidList = rule.packages.map {
                PackageCache[it]?.takeIf { uid -> uid >= 1000 }
            }.toHashSet().filterNotNull()
            val ruleSets = mutableListOf<RuleSet>()

            val ruleObj = Rule_DefaultOptions().apply {
                if (uidList.isNotEmpty()) {
                    PackageCache.awaitLoadSync()
                    user_id = uidList
                }
                var domainList: List<String>? = null
                if (rule.domains.isNotBlank()) {
                    domainList = rule.domains.listByLineOrComma()
                    makeSingBoxRule(domainList, false)
                }
                if (rule.ip.isNotBlank()) {
                    makeSingBoxRule(rule.ip.listByLineOrComma(), true)
                }

                if (rule_set != null) generateRuleSet(rule_set, ruleSets)

                if (rule.port.isNotBlank()) {
                    port = mutableListOf<Int>()
                    port_range = mutableListOf<String>()
                    rule.port.listByLineOrComma().map {
                        if (it.contains(":")) {
                            port_range.add(it)
                        } else {
                            it.toIntOrNull()?.apply { port.add(this) }
                        }
                    }
                }
                if (rule.sourcePort.isNotBlank()) {
                    source_port = mutableListOf<Int>()
                    source_port_range = mutableListOf<String>()
                    rule.sourcePort.listByLineOrComma().map {
                        if (it.contains(":")) {
                            source_port_range.add(it)
                        } else {
                            it.toIntOrNull()?.apply { source_port.add(this) }
                        }
                    }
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
                        rule.protocol.isNotBlank() ||
                        rule.config.isNotBlank()

                if (!hasNonDnsConditions) {
                    when (val outId = rule.outbound) {
                        -1L -> {
                            userDNSRuleList += makeDnsRuleObj().apply { server = "dns-direct" }
                        }

                        0L -> {
                            if (useFakeDns) userDNSRuleList += makeDnsRuleObj().apply {
                                server = "dns-fake"
                                inbound = listOf("tun-in")
                                query_type = listOf("A", "AAAA")
                            }
                            userDNSRuleList += makeDnsRuleObj().apply {
                                server = "dns-remote"
                            }
                        }

                        -2L -> {
                            userDNSRuleList += makeDnsRuleObj().apply {
                                action = "predefined"
                                rcode = "NOERROR"
                            }
                        }

                        else -> if (outId > 0L && (outId == proxy.id || tagMap.containsKey(outId))) {
                            if (useFakeDns) userDNSRuleList += makeDnsRuleObj().apply {
                                server = "dns-fake"
                                inbound = listOf("tun-in")
                                query_type = listOf("A", "AAAA")
                            }
                            userDNSRuleList += makeDnsRuleObj().apply {
                                server = "dns-remote"
                            }
                        }
                    }
                }

                outbound = when (val outId = rule.outbound) {
                    0L -> TAG_PROXY
                    -1L -> TAG_BYPASS
                    -2L -> TAG_BLOCK
                    else -> if (outId == proxy.id) TAG_PROXY else tagMap[outId] ?: ""
                }

                _hack_custom_config = rule.config
            }

            if (!ruleObj.checkEmpty()) {
                if (ruleObj.outbound.isNullOrBlank()) {
                    runOnMainDispatcher {
                        Toast.makeText(
                            SagerNet.application,
                            "Warning: " + rule.displayName() + ": A non-existent outbound was specified.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    // block 改用新的写法
                    if (ruleObj.outbound == TAG_BLOCK) {
                        ruleObj.outbound = null
                        ruleObj.action = "reject"
                    }
                    route.rules.add(ruleObj)
                    route.rule_set.addAll(ruleSets)
                }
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

        if (directDNS.isEmpty()) {
            throw Exception("No direct DNS, check your settings!")
        }
        if (forExport) {
            // Upstream sing-box 1.14 does not implement NekoPro's private `type: "fallback"` transport.
            dns.servers.add(
                SingBoxDnsServerParser.parse(
                    rawAddress = directDNS.first(),
                    tag = "dns-direct",
                    defaultDetour = null,
                    domainResolver = "dns-local",
                )
            )
        } else {
            val directMemberTags = ArrayList<String>()
            val directSubServers = ArrayList<DNSServerOptions>()
            var hasLocalFallback = false
            directDNS.distinct().forEach { addr ->
                val parsed = SingBoxDnsServerParser.parse(
                    rawAddress = addr,
                    tag = "dns-direct-${directSubServers.size + 1}",
                    defaultDetour = null,
                    domainResolver = "dns-local",
                )
                if (parsed.type == "local") {
                    if (!hasLocalFallback) {
                        directMemberTags.add("dns-local")
                        hasLocalFallback = true
                    }
                } else {
                    directSubServers.add(parsed)
                    directMemberTags.add(parsed.tag)
                }
            }
            // WHY: Public direct resolvers (e.g., AliDNS 223.5.5.5) periodically return SERVFAIL for
            // private/newer airport TLDs (e.g., .sbs/.top) that carrier/Wi-Fi DNS (`dns-local`) resolves cleanly.
            // Automatic failover to `dns-local` preserves primary speed while eliminating single-resolver SERVFAIL.
            if (!hasLocalFallback) {
                directMemberTags.add("dns-local")
            }
            if (directSubServers.isEmpty()) {
                dns.servers.add(DNSServerOptions().apply {
                    type = "local"
                    tag = "dns-direct"
                })
            } else {
                dns.servers.addAll(directSubServers)
                dns.servers.add(DNSServerOptions().apply {
                    type = "fallback"
                    tag = "dns-direct"
                    servers = directMemberTags
                })
            }
        }

        val hasProxyTarget = outbounds.any {
            (it as? Outbound)?.tag == TAG_PROXY ||
                it._hack_config_map["tag"] == TAG_PROXY ||
                (it as? CustomSingBoxOption)?.basicMap?.get("tag") == TAG_PROXY
        } || (endpoints?.any {
            it._hack_config_map["tag"] == TAG_PROXY ||
                (it as? CustomSingBoxOption)?.basicMap?.get("tag") == TAG_PROXY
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

        // dns object user rules
        if (enableDnsRouting && !isGlobalMode) {
            userDNSRuleList.forEach {
                if (!it.checkEmpty()) dns.rules.add(it)
            }
        }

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
            route.rules.add(hijackInsertIndex, Rule_DefaultOptions().apply {
                protocol = listOf("dns")
                action = "hijack-dns"
            })
            route.rules.add(hijackInsertIndex, Rule_DefaultOptions().apply {
                port = listOf(53)
                action = "hijack-dns"
            })
            if (DataStore.bypassLanInCore) {
                route.rules.add(Rule_DefaultOptions().apply {
                    outbound = TAG_BYPASS
                    ip_is_private = true
                })
            }
            // block mcast (split into two rules so dst and src are OR'd rather than AND'd)
            route.rules.add(Rule_DefaultOptions().apply {
                ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
                action = "reject"
            })
            route.rules.add(Rule_DefaultOptions().apply {
                source_ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
                action = "reject"
            })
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
                dns.rules.add(DNSRule_DefaultOptions().apply {
                    inbound = listOf("tun-in")
                    query_type = listOf("A", "AAAA")
                    server = "dns-fake"
                    disable_cache = true
                })
                dns.rules.add(DNSRule_DefaultOptions().apply {
                    inbound = listOf("tun-in")
                    query_type = listOf("HTTPS", "SVCB")
                    action = "predefined"
                    rcode = "NOERROR"
                })
            }
            // Answer RFC1918/link-local/ULA reverse DNS locally instead of waiting for remote DNS timeouts.
            dns.rules.add(0, DNSRule_DefaultOptions().apply {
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
            })
            // Bootstrap and legacy direct targets keep their priority over ordinary DNS rules.
            if (domainListDNSDirectForce.isNotEmpty()) {
                dns.rules.add(0, DNSRule_DefaultOptions().apply {
                    makeSingBoxRule(domainListDNSDirectForce.toHashSet().toList())
                    server = "dns-direct"
                })
            }
            // Only exact node-hostname requests are covered. Normal website and FakeIP rules stay intact.
            dns.rules.addAll(0, groupNodeDnsRules)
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
            if (buildSelector) group.id else -1L
        )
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
