package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.bg.SubscriptionUpdater
import io.nekohasekai.sagernet.ktx.applyDefaultValues

object GroupManager {

    interface Listener {
        suspend fun groupAdd(group: ProxyGroup)
        suspend fun groupUpdated(group: ProxyGroup)

        suspend fun groupRemoved(groupId: Long)
        suspend fun groupUpdated(groupId: Long)
    }

    interface Interface {
        suspend fun confirm(message: String): Boolean
        suspend fun alert(message: String)
        suspend fun onUpdateSuccess(
            group: ProxyGroup,
            changed: Int,
            added: List<String>,
            updated: Map<String, String>,
            deleted: List<String>,
            duplicate: List<String>,
            byUser: Boolean
        )

        suspend fun onUpdateFailure(group: ProxyGroup, message: String)
    }

    private val listeners = ArrayList<Listener>()
    var userInterface: Interface? = null

    suspend fun iterator(what: suspend Listener.() -> Unit) {
        synchronized(listeners) {
            listeners.toList()
        }.forEach { listener ->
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

    suspend fun clearGroup(groupId: Long) {
        val preDeleteDeps = ProfileManager.collectActiveServiceGraphDependencies()
        var existingIds: Set<Long> = emptySet()
        SagerDatabase.instance.runInTransaction {
            existingIds = SagerDatabase.proxyDao.getIdsByGroup(groupId).toSet()
            SagerDatabase.proxyDao.deleteAll(groupId)
        }
        val selected = DataStore.selectedProxy
        if (selected != 0L && selected in existingIds) {
            DataStore.selectedProxy = 0L
        }
        ProfileManager.cleanupDanglingProfileReferences(
            deletedIds = existingIds,
            affectedGroupIds = setOf(groupId),
            preDeleteDeps = preDeleteDeps,
        )
        io.nekohasekai.sagernet.group.SubscriptionConfigStore.delete(groupId)
        iterator { groupUpdated(groupId) }
    }

    fun rearrange(groupId: Long) {
        SagerDatabase.instance.runInTransaction {
            val entities = SagerDatabase.proxyDao.getByGroup(groupId)
            for (index in entities.indices) {
                val targetOrder = (index + 1).toLong()
                if (entities[index].userOrder != targetOrder) {
                    SagerDatabase.proxyDao.updateUserOrder(entities[index].id, targetOrder)
                }
            }
        }
    }

    suspend fun postUpdate(group: ProxyGroup) {
        iterator { groupUpdated(group) }
    }

    suspend fun postUpdate(groupId: Long) {
        postUpdate(SagerDatabase.groupDao.getById(groupId) ?: return)
    }

    suspend fun postReload(groupId: Long) {
        iterator { groupUpdated(groupId) }
    }

    suspend fun createGroup(group: ProxyGroup): ProxyGroup {
        group.userOrder = SagerDatabase.groupDao.nextOrder() ?: 1
        group.id = SagerDatabase.groupDao.createGroup(group.applyDefaultValues())
        iterator { groupAdd(group) }
        if (group.type == GroupType.SUBSCRIPTION) {
            SubscriptionUpdater.reconfigureUpdater()
        }
        return group
    }

    suspend fun updateGroup(group: ProxyGroup, sourceChangeFrom: String? = null) {
        val previous = if (group.id > 0L) SagerDatabase.groupDao.getById(group.id) else null
        val metaChanged = previous != null &&
            io.nekohasekai.sagernet.fmt.computeGroupMetaDigest(previous) !=
                io.nekohasekai.sagernet.fmt.computeGroupMetaDigest(group)
        // Only an explicit change in the group editor may invalidate local edits.
        if (sourceChangeFrom != null) {
            io.nekohasekai.sagernet.group.SubscriptionConfigStore.fileStore.commitSourceChange(group.id) {
                SagerDatabase.instance.runInTransaction {
                    val current = checkNotNull(SagerDatabase.groupDao.getById(group.id))
                    check(current.type == GroupType.SUBSCRIPTION && current.subscription?.link.orEmpty() == sourceChangeFrom)
                    SagerDatabase.groupDao.updateGroup(group)
                }
            }
        } else {
            SagerDatabase.groupDao.updateGroup(group)
        }
        iterator { groupUpdated(group) }
        if (group.type == GroupType.SUBSCRIPTION || previous?.type == GroupType.SUBSCRIPTION) {
            SubscriptionUpdater.reconfigureUpdater()
        }
        if (metaChanged) {
            val deps = ProfileManager.collectActiveServiceGraphDependencies()
            if (deps != null && (group.id == deps.activeGroupId || group.id in deps.referencedGroupIds)) {
                io.nekohasekai.sagernet.SagerNet.reloadService(
                    io.nekohasekai.sagernet.bg.ReloadReason.CoreConfigChanged
                )
            }
        }
    }

    suspend fun deleteGroup(groupId: Long) {
        val preDeleteDeps = ProfileManager.collectActiveServiceGraphDependencies()
        var deletedProxyIds: Set<Long> = emptySet()
        SagerDatabase.instance.runInTransaction {
            deletedProxyIds = SagerDatabase.proxyDao.getIdsByGroup(groupId).toSet()
            SagerDatabase.groupDao.deleteById(groupId)
            SagerDatabase.proxyDao.deleteByGroup(groupId)
        }
        val selected = DataStore.selectedProxy
        if (selected != 0L && selected in deletedProxyIds) {
            DataStore.selectedProxy = 0L
        }
        ProfileManager.cleanupDanglingProfileReferences(
            deletedIds = deletedProxyIds,
            affectedGroupIds = setOf(groupId),
            preDeleteDeps = preDeleteDeps,
        )
        io.nekohasekai.sagernet.group.SubscriptionConfigStore.delete(groupId)
        iterator { groupRemoved(groupId) }
        SubscriptionUpdater.reconfigureUpdater()
    }

    suspend fun deleteGroup(group: List<ProxyGroup>) {
        val preDeleteDeps = ProfileManager.collectActiveServiceGraphDependencies()
        val deletedGroupIds = group.map { it.id }.toHashSet()
        val groupIdsArray = group.map { it.id }.toLongArray()
        var deletedProxyIds: Set<Long> = emptySet()
        SagerDatabase.instance.runInTransaction {
            deletedProxyIds = deletedGroupIds.flatMap { gid ->
                SagerDatabase.proxyDao.getIdsByGroup(gid)
            }.toSet()
            SagerDatabase.groupDao.deleteGroup(group)
            SagerDatabase.proxyDao.deleteByGroup(groupIdsArray)
        }
        val selected = DataStore.selectedProxy
        if (selected != 0L && selected in deletedProxyIds) {
            DataStore.selectedProxy = 0L
        }
        ProfileManager.cleanupDanglingProfileReferences(
            deletedIds = deletedProxyIds,
            affectedGroupIds = deletedGroupIds,
            preDeleteDeps = preDeleteDeps,
        )
        for (proxyGroup in group) {
            io.nekohasekai.sagernet.group.SubscriptionConfigStore.delete(proxyGroup.id)
            iterator { groupRemoved(proxyGroup.id) }
        }
        SubscriptionUpdater.reconfigureUpdater()
    }

}