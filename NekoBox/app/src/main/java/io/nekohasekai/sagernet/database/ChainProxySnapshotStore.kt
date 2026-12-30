package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.ipinfo.AddressRedactor

/**
 * Persists lightweight last-known display names for profiles referenced as group
 * front/landing proxies or chain hops using [DataStore.configurationStore],
 * avoiding any Room schema migration while keeping missing-reference diagnostics
 * human-readable across processes (`:bg` and main UI).
 */
object ChainProxySnapshotStore {
    const val KEY_PREFIX = "chain_proxy_snapshot_"
    private const val MAX_NAME_LENGTH = 128

    fun remember(profileId: Long, displayName: String?) {
        if (profileId <= 0L) return
        val trimmed = displayName?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_NAME_LENGTH) ?: return
        runCatching {
            DataStore.configurationStore.putString("$KEY_PREFIX$profileId", trimmed)
        }
    }

    fun lookupName(profileId: Long, hideAddress: Boolean): String? {
        if (profileId <= 0L) return null
        val raw = runCatching {
            DataStore.configurationStore.getString("$KEY_PREFIX$profileId")
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (hideAddress) AddressRedactor.scrub(raw) else raw
    }

    fun formatReference(profileId: Long, hideAddress: Boolean): String {
        val saved = lookupName(profileId, hideAddress)
        return if (saved != null) "$saved (#$profileId)" else "#$profileId"
    }

    fun captureReferencedBeforeDelete(
        candidates: Collection<ProxyEntity>,
        groups: Collection<ProxyGroup> = runCatching { SagerDatabase.groupDao.allGroups() }.getOrDefault(emptyList()),
    ) {
        if (candidates.isEmpty()) return
        val referencedIds = HashSet<Long>()
        for (group in groups) {
            if (group.frontProxy > 0L) referencedIds.add(group.frontProxy)
            if (group.landingProxy > 0L) referencedIds.add(group.landingProxy)
        }
        runCatching {
            val allChains = SagerDatabase.proxyDao.getAll().filter { it.type == ProxyEntity.TYPE_CHAIN }
            for (chain in allChains) {
                (chain.requireBean() as? ChainBean)?.proxies?.forEach { hopId ->
                    if (hopId > 0L) referencedIds.add(hopId)
                }
            }
        }
        if (referencedIds.isEmpty()) return
        for (entity in candidates) {
            if (entity.id > 0L && entity.id in referencedIds) {
                remember(entity.id, entity.displayName())
            }
        }
    }
}
