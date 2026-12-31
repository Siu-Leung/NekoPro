package io.nekohasekai.sagernet.database

import android.database.sqlite.SQLiteCantOpenDatabaseException
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import android.database.SQLException
import androidx.room.withTransaction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.*


object ProfileManager {

    interface Listener {
        suspend fun onAdd(profile: ProxyEntity)
        suspend fun onUpdated(data: TrafficData)
        suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean)
        suspend fun onRemoved(groupId: Long, profileId: Long)
    }

    interface RuleListener {
        suspend fun onAdd(rule: RuleEntity)
        suspend fun onUpdated(rule: RuleEntity)
        suspend fun onRemoved(ruleId: Long)
        suspend fun onCleared()
    }

    private val listeners = ArrayList<Listener>()
    private val ruleListeners = ArrayList<RuleListener>()

    suspend fun iterator(what: suspend Listener.() -> Unit) {
        synchronized(listeners) {
            listeners.toList()
        }.forEach { listener ->
            what(listener)
        }
    }

    suspend fun ruleIterator(what: suspend RuleListener.() -> Unit) {
        val ruleListeners = synchronized(ruleListeners) {
            ruleListeners.toList()
        }
        for (listener in ruleListeners) {
            what(listener)
        }
    }

    fun addListener(listener: Listener) {
        synchronized(listeners) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: Listener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }

    fun addListener(listener: RuleListener) {
        synchronized(ruleListeners) {
            ruleListeners.add(listener)
        }
    }

    fun removeListener(listener: RuleListener) {
        synchronized(ruleListeners) {
            ruleListeners.remove(listener)
        }
    }

    internal data class ActiveServiceGraphDependencies(
        val activeProfileIds: Set<Long>,
        val activeGroupId: Long,
        val activeGroupIsSelector: Boolean,
        val referencedProfileIds: Set<Long>,
        val referencedGroupIds: Set<Long>,
    )

    internal suspend fun collectActiveServiceGraphDependencies(): ActiveServiceGraphDependencies? {
        if (!io.nekohasekai.sagernet.bg.ServiceStateObserver.resolveCurrentState().canStop) return null
        val currentId = DataStore.currentProfile
        val selectedId = DataStore.selectedProxy
        val activeIds = buildSet {
            if (currentId > 0L) add(currentId)
            if (selectedId > 0L) add(selectedId)
        }
        val activeEnt = (currentId.takeIf { it > 0L }?.let { SagerDatabase.proxyDao.getById(it) })
            ?: (selectedId.takeIf { it > 0L && it != currentId }?.let { SagerDatabase.proxyDao.getById(it) })
        val groupCache = HashMap<Long, ProxyGroup?>()
        fun getGroupCached(gid: Long): ProxyGroup? =
            groupCache.getOrPut(gid) { SagerDatabase.groupDao.getById(gid) }

        val activeGroup = activeEnt?.let { getGroupCached(it.groupId) }
        val isSelector = activeGroup?.isSelector == true

        val refProfiles = LinkedHashSet<Long>(activeIds)
        val refGroups = LinkedHashSet<Long>()
        val queue = java.util.ArrayDeque<ProxyEntity>()
        val visited = HashSet<Long>()

        fun enqueueEntity(ent: ProxyEntity?) {
            if (ent == null || ent.id <= 0L || !visited.add(ent.id)) return
            queue.offer(ent)
        }

        fun enqueueById(id: Long) {
            if (id <= 0L || id in visited) return
            refProfiles.add(id)
            SagerDatabase.proxyDao.getById(id)?.let(::enqueueEntity)
        }

        if (activeEnt != null) {
            if (isSelector && activeGroup != null) {
                refGroups.add(activeGroup.id)
                SagerDatabase.proxyDao.getByGroup(activeGroup.id).forEach(::enqueueEntity)
            } else {
                enqueueEntity(activeEnt)
            }
        }

        if (DataStore.routeMode != 1) {
            SagerDatabase.rulesDao.enabledRules().forEach { rule ->
                if (rule.outbound > 0L) {
                    enqueueById(rule.outbound)
                }
            }
        }

        while (true) {
            val ent = queue.poll() ?: break
            refProfiles.add(ent.id)
            refGroups.add(ent.groupId)
            val grp = getGroupCached(ent.groupId)
            if (grp != null) {
                if (grp.frontProxy > 0L && grp.frontProxy != ent.id) {
                    enqueueById(grp.frontProxy)
                }
                if (grp.landingProxy > 0L && grp.landingProxy != ent.id) {
                    enqueueById(grp.landingProxy)
                }
            }
            if (ent.type == ProxyEntity.TYPE_CHAIN) {
                ent.chainBean?.proxies?.forEach(::enqueueById)
            }
        }

        return ActiveServiceGraphDependencies(
            activeProfileIds = activeIds,
            activeGroupId = activeEnt?.groupId ?: -1L,
            activeGroupIsSelector = isSelector,
            referencedProfileIds = refProfiles,
            referencedGroupIds = refGroups,
        )
    }

    suspend fun createProfile(groupId: Long, bean: AbstractBean): ProxyEntity {
        bean.applyDefaultValues()

        val profile = ProxyEntity(groupId = groupId).apply {
            id = 0
            putBean(bean)
            userOrder = SagerDatabase.proxyDao.nextOrder(groupId) ?: 1
        }
        profile.id = SagerDatabase.proxyDao.addProxy(profile)
        iterator { onAdd(profile) }
        val deps = collectActiveServiceGraphDependencies()
        if (deps != null && deps.activeGroupIsSelector && deps.activeGroupId == groupId) {
            io.nekohasekai.sagernet.SagerNet.reloadService(
                io.nekohasekai.sagernet.bg.ReloadReason.CoreConfigChanged
            )
        }
        return profile
    }

    suspend fun moveProfile(id: Long, from: Long, to: Long) {
        val deps = collectActiveServiceGraphDependencies()
        val moved = SagerDatabase.instance.withTransaction {
            val row = SagerDatabase.proxyDao.getById(id) ?: return@withTransaction null
            if (row.groupId != from || SagerDatabase.groupDao.getById(to) == null) return@withTransaction null
            row.groupId = to
            row.userOrder = SagerDatabase.proxyDao.nextOrder(to) ?: 1L
            SagerDatabase.proxyDao.updateProxy(row)
            row
        } ?: return
        iterator { onUpdated(moved, false) }
        if (deps != null && (id in deps.referencedProfileIds ||
                deps.activeGroupIsSelector && deps.activeGroupId == to)) {
            io.nekohasekai.sagernet.SagerNet.reloadService()
        }
    }

    /** The editor owns only configuration. Keep traffic, order and group changes from concurrent writers. */
    suspend fun saveEditedProfile(edited: ProxyEntity, expectedFingerprint: ByteArray): Boolean {
        val deps = collectActiveServiceGraphDependencies()
        val row = SagerDatabase.instance.withTransaction {
            val latest = SagerDatabase.proxyDao.getById(edited.id) ?: return@withTransaction null
            if (!expectedFingerprint.contentEquals(latest.endpointDigest())) return@withTransaction null
            latest.putBean(edited.requireBean())
            if (!expectedFingerprint.contentEquals(latest.endpointDigest())) latest.invalidateTestResults()
            SagerDatabase.proxyDao.updateProxy(latest)
            latest
        } ?: return false
        iterator { onUpdated(row, false) }
        if (deps != null && (row.id == DataStore.selectedProxy || row.id in deps.referencedProfileIds ||
                deps.activeGroupIsSelector && row.groupId == deps.activeGroupId)) {
            io.nekohasekai.sagernet.SagerNet.reloadService()
        }
        return true
    }

    suspend fun updateProfile(profiles: List<ProxyEntity>) {
        val preDeps = collectActiveServiceGraphDependencies()
        SagerDatabase.proxyDao.updateProxy(profiles)
        profiles.forEach {
            iterator { onUpdated(it, false) }
        }
        if (preDeps != null) {
            val affectsRunningGraph = profiles.any { p ->
                p.id in preDeps.referencedProfileIds ||
                    (preDeps.activeGroupIsSelector && p.groupId == preDeps.activeGroupId)
            }
            if (affectsRunningGraph) {
                io.nekohasekai.sagernet.SagerNet.reloadService(
                    io.nekohasekai.sagernet.bg.ReloadReason.CoreConfigChanged
                )
            }
        }
    }

    suspend fun updateTraffic(profileId: Long, tx: Long, rx: Long) {
        if (SagerDatabase.proxyDao.updateTraffic(profileId, tx, rx) == 0) return
        iterator { onUpdated(TrafficData(id = profileId, rx = rx, tx = tx)) }
    }

    internal suspend fun disableDanglingRulesForDeletedProfiles(
        deletedIds: Set<Long>,
        getRulesByOutbounds: (List<Long>) -> List<RuleEntity>,
        disableRulesByOutbounds: (List<Long>) -> Int,
        onRuleUpdated: suspend (RuleEntity) -> Unit,
    ): Boolean {
        val idList = deletedIds.filter { it > 0L }
        if (idList.isEmpty()) return false
        var enabledRulesAffected = false
        for (chunk in idList.chunked(500)) {
            val affectedRules = getRulesByOutbounds(chunk)
            if (affectedRules.isNotEmpty()) {
                disableRulesByOutbounds(chunk)
                affectedRules.forEach { rule ->
                    if (rule.enabled) {
                        enabledRulesAffected = true
                        rule.enabled = false
                        onRuleUpdated(rule)
                    }
                }
            }
        }
        return enabledRulesAffected
    }

    internal suspend fun cleanupDanglingProfileReferences(
        deletedIds: Set<Long>,
        affectedGroupIds: Set<Long> = emptySet(),
        triggerReloadIfActiveAffected: Boolean = true,
        preDeleteDeps: ActiveServiceGraphDependencies? = null,
    ): Boolean {
        val positiveIds = deletedIds.filter { it > 0L }.toSet()
        if (positiveIds.isEmpty() && affectedGroupIds.isEmpty()) return false

        val enabledRulesAffected = if (positiveIds.isNotEmpty()) {
            disableDanglingRulesForDeletedProfiles(
                deletedIds = positiveIds,
                getRulesByOutbounds = { SagerDatabase.rulesDao.getRulesByOutbounds(it) },
                disableRulesByOutbounds = { SagerDatabase.rulesDao.disableRulesForDeletedProfiles(it) },
                onRuleUpdated = { rule -> ruleIterator { onUpdated(rule) } },
            )
        } else {
            false
        }

        // Intentionally preserve both ChainBean.proxies hop IDs and ProxyGroup.frontProxy / landingProxy IDs
        // when a referenced profile is deleted: silently stripping a deleted hop would shorten a multi-hop
        // chain without user consent. ConfigBuilder.resolveChainHops fails closed with an explicit missing-hop
        // error until the user reconfigures the chain or group settings.
        if (positiveIds.isNotEmpty()) {
            val impactedGroups = runCatching {
                SagerDatabase.groupDao.allGroups().filter { group ->
                    (group.frontProxy > 0L && group.frontProxy in positiveIds) ||
                        (group.landingProxy > 0L && group.landingProxy in positiveIds)
                }
            }.getOrDefault(emptyList())
            if (impactedGroups.isNotEmpty()) {
                val names = impactedGroups.joinToString(", ") { it.displayName() }
                Logs.w("Deleted profile(s) $positiveIds left dangling frontProxy/landingProxy in group(s): $names")
                for (grp in impactedGroups) {
                    runCatching { GroupManager.postUpdate(grp) }
                }
                io.nekohasekai.sagernet.ktx.runOnMainDispatcher {
                    runCatching {
                        android.widget.Toast.makeText(
                            io.nekohasekai.sagernet.SagerNet.application,
                            io.nekohasekai.sagernet.SagerNet.application.getString(
                                io.nekohasekai.sagernet.R.string.dangling_chain_proxy_warning,
                                names,
                            ),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }

        if (triggerReloadIfActiveAffected) {
            val deps = preDeleteDeps ?: collectActiveServiceGraphDependencies() ?: return enabledRulesAffected
            val activeCleared = DataStore.selectedProxy == 0L ||
                positiveIds.any { it in deps.activeProfileIds }
            val affectsSelectorMembership =
                deps.activeGroupIsSelector && affectedGroupIds.contains(deps.activeGroupId)
            val affectsReferencedHops =
                positiveIds.any { it in deps.referencedProfileIds }
            if (activeCleared || enabledRulesAffected || affectsSelectorMembership || affectsReferencedHops) {
                io.nekohasekai.sagernet.SagerNet.reloadService(
                    io.nekohasekai.sagernet.bg.ReloadReason.CoreConfigChanged
                )
            }
        }
        return enabledRulesAffected
    }

    suspend fun deleteProfiles(
        groupId: Long,
        profileIds: Collection<Long>,
        revalidate: ((List<ProxyEntity>) -> Set<Long>)? = null,
    ) {
        val ids = profileIds.filter { it > 0L }.distinct()
        if (ids.isEmpty()) return
        val preDeleteDeps = collectActiveServiceGraphDependencies()
        val existingIds = SagerDatabase.instance.withTransaction {
            val found = ArrayList<Long>(ids.size)
            val allowed = revalidate?.invoke(SagerDatabase.proxyDao.getByGroup(groupId))
            val confirmed = if (allowed == null) ids else ids.filter { it in allowed }
            for (chunk in confirmed.chunked(500)) {
                val present = SagerDatabase.proxyDao.getExistingIds(groupId, chunk)
                if (present.isNotEmpty()) {
                    val toCapture = SagerDatabase.proxyDao.getEntities(present)
                    ChainProxySnapshotStore.captureReferencedBeforeDelete(toCapture)
                    found.addAll(present)
                    SagerDatabase.proxyDao.deleteByIds(groupId, present)
                }
            }
            found
        }
        if (existingIds.isEmpty()) return
        val deletedSet = existingIds.toSet()
        if (DataStore.selectedProxy in deletedSet) {
            DataStore.selectedProxy = 0L
        }
        cleanupDanglingProfileReferences(
            deletedIds = deletedSet,
            affectedGroupIds = setOf(groupId),
            preDeleteDeps = preDeleteDeps,
        )
        for (profileId in existingIds) {
            iterator { onRemoved(groupId, profileId) }
        }
        if (SagerDatabase.proxyDao.countByGroup(groupId) > 1) {
            GroupManager.rearrange(groupId)
        }
    }

    suspend fun deleteProfile2(groupId: Long, profileId: Long) {
        val preDeleteDeps = collectActiveServiceGraphDependencies()
        SagerDatabase.proxyDao.getById(profileId)?.let {
            ChainProxySnapshotStore.captureReferencedBeforeDelete(listOf(it))
        }
        if (SagerDatabase.proxyDao.deleteById(profileId) == 0) return
        if (DataStore.selectedProxy == profileId) {
            DataStore.selectedProxy = 0L
        }
        cleanupDanglingProfileReferences(
            deletedIds = setOf(profileId),
            affectedGroupIds = setOf(groupId),
            preDeleteDeps = preDeleteDeps,
        )
    }

    suspend fun deleteProfile(groupId: Long, profileId: Long) {
        val preDeleteDeps = collectActiveServiceGraphDependencies()
        SagerDatabase.proxyDao.getById(profileId)?.let {
            ChainProxySnapshotStore.captureReferencedBeforeDelete(listOf(it))
        }
        if (SagerDatabase.proxyDao.deleteById(profileId) == 0) return
        if (DataStore.selectedProxy == profileId) {
            DataStore.selectedProxy = 0L
        }
        cleanupDanglingProfileReferences(
            deletedIds = setOf(profileId),
            affectedGroupIds = setOf(groupId),
            preDeleteDeps = preDeleteDeps,
        )
        iterator { onRemoved(groupId, profileId) }
        if (SagerDatabase.proxyDao.countByGroup(groupId) > 1) {
            GroupManager.rearrange(groupId)
        }
    }

    fun getProfile(profileId: Long): ProxyEntity? {
        if (profileId == 0L) return null
        return try {
            SagerDatabase.proxyDao.getById(profileId)
        } catch (ex: SQLiteCantOpenDatabaseException) {
            throw IOException(ex)
        } catch (ex: SQLException) {
            Logs.w(ex)
            null
        }
    }

    fun getProfiles(profileIds: List<Long>): List<ProxyEntity> {
        if (profileIds.isEmpty()) return listOf()
        return try {
            if (profileIds.size <= 500) {
                SagerDatabase.proxyDao.getEntities(profileIds)
            } else {
                profileIds.chunked(500).flatMap { SagerDatabase.proxyDao.getEntities(it) }
            }
        } catch (ex: SQLiteCantOpenDatabaseException) {
            throw IOException(ex)
        } catch (ex: SQLException) {
            Logs.w(ex)
            listOf()
        }
    }

    // postUpdate: post to listeners, don't change the DB

    suspend fun postUpdate(profileId: Long, noTraffic: Boolean = false) {
        postUpdate(getProfile(profileId) ?: return, noTraffic)
    }

    suspend fun postUpdate(profile: ProxyEntity, noTraffic: Boolean = false) {
        iterator { onUpdated(profile, noTraffic) }
    }

    suspend fun postUpdate(data: TrafficData) {
        iterator { onUpdated(data) }
    }

    suspend fun createRule(rule: RuleEntity, post: Boolean = true): RuleEntity {
        rule.userOrder = SagerDatabase.rulesDao.nextOrder() ?: 1
        rule.id = SagerDatabase.rulesDao.createRule(rule)
        if (post) {
            ruleIterator { onAdd(rule) }
        }
        return rule
    }

    suspend fun updateRule(rule: RuleEntity) {
        SagerDatabase.rulesDao.updateRule(rule)
        ruleIterator { onUpdated(rule) }
    }

    suspend fun deleteRule(ruleId: Long) {
        SagerDatabase.rulesDao.deleteById(ruleId)
        ruleIterator { onRemoved(ruleId) }
    }

    suspend fun deleteRules(rules: List<RuleEntity>) {
        SagerDatabase.rulesDao.deleteRules(rules)
        ruleIterator {
            rules.forEach {
                onRemoved(it.id)
            }
        }
    }

    private val defaultRulesMutex = Mutex()

    suspend fun getRules(): List<RuleEntity> {
        var rules = SagerDatabase.rulesDao.allRules()
        if (rules.isEmpty() && !DataStore.rulesFirstCreate) {
            defaultRulesMutex.withLock {
                rules = SagerDatabase.rulesDao.allRules()
                if (rules.isEmpty() && !DataStore.rulesFirstCreate) {
                    DataStore.rulesFirstCreate = true
                    createRule(
                        RuleEntity(
                            name = app.getString(R.string.route_opt_block_quic),
                            port = "443",
                            network = "udp",
                            outbound = -2
                        )
                    )
                    createRule(
                        RuleEntity(
                            name = app.getString(R.string.route_opt_block_ads),
                            domains = "geosite:category-ads-all",
                            outbound = -2
                        )
                    )
                    val fuckedCountry = mutableListOf("cn:中国")
                    if (Locale.getDefault().country != Locale.CHINA.country) {
                        // 非中文用户
                        fuckedCountry += "ir:Iran"
                        fuckedCountry += "ru:Russia"
                    }
                    for (c in fuckedCountry) {
                        val country = c.substringBefore(":")
                        val displayCountry = c.substringAfter(":")
                        //
                        if (country == "cn") createRule(
                            RuleEntity(
                                name = app.getString(R.string.route_play_store, displayCountry),
                                domains = "googleapis.cn",
                            ), false
                        )
                        createRule(
                            RuleEntity(
                                name = app.getString(R.string.route_bypass_domain, displayCountry),
                                domains = "geosite:$country",
                                outbound = -1
                            ), false
                        )
                        createRule(
                            RuleEntity(
                                name = app.getString(R.string.route_bypass_ip, displayCountry),
                                ip = "geoip:$country",
                                outbound = -1
                            ), false
                        )
                    }
                    rules = SagerDatabase.rulesDao.allRules()
                }
            }
        }
        return rules
    }

}
