package io.nekohasekai.sagernet.bg

sealed interface ReloadReason {
    data class SelectorOnly(val profileId: Long) : ReloadReason
    data object RouteModeChanged : ReloadReason
    data object CoreConfigChanged : ReloadReason
    data object DnsChanged : ReloadReason
    data object TunChanged : ReloadReason
    data object ClashApiChanged : ReloadReason
}

enum class SelectorReloadAction {
    SKIP_ALREADY_ACTIVE,
    FAST_SWITCH,
    FULL_RELOAD,
}

object ReloadDecision {
    fun requiresFullRebuild(reason: ReloadReason): Boolean {
        return when (reason) {
            is ReloadReason.SelectorOnly -> false
            else -> true
        }
    }

    fun shouldSelectOnly(reason: ReloadReason, currentFingerprint: String, targetFingerprint: String): Boolean {
        return reason is ReloadReason.SelectorOnly && currentFingerprint == targetFingerprint
    }

    fun resolveSelectorAction(
        reason: ReloadReason,
        activeProfileId: Long,
        isConnectingOrConnected: Boolean,
        isConnectedAndInitialized: Boolean,
        runningSelectorGroupId: Long,
        targetGroupId: Long?,
        targetTag: String?,
        builtProfileDigest: String? = null,
        currentProfileDigest: String? = null,
        builtGroupMetaDigest: String? = null,
        currentGroupMetaDigest: String? = null,
        currentCoreTag: String? = null,
    ): SelectorReloadAction {
        if (requiresFullRebuild(reason) || reason !is ReloadReason.SelectorOnly) {
            return SelectorReloadAction.FULL_RELOAD
        }
        val profileDigestMatches =
            (builtProfileDigest == null && currentProfileDigest == null) ||
                (!builtProfileDigest.isNullOrEmpty() && builtProfileDigest == currentProfileDigest)
        val groupMetaDigestMatches =
            (builtGroupMetaDigest == null && currentGroupMetaDigest == null) ||
                (builtGroupMetaDigest == currentGroupMetaDigest)
        if (!profileDigestMatches || !groupMetaDigestMatches) {
            return SelectorReloadAction.FULL_RELOAD
        }
        val coreTagMatchesTarget =
            currentCoreTag.isNullOrEmpty() || (!targetTag.isNullOrBlank() && currentCoreTag == targetTag)
        if (activeProfileId > 0L &&
            activeProfileId == reason.profileId &&
            isConnectingOrConnected &&
            coreTagMatchesTarget
        ) {
            return SelectorReloadAction.SKIP_ALREADY_ACTIVE
        }
        if (isConnectedAndInitialized &&
            runningSelectorGroupId >= 0L &&
            targetGroupId != null &&
            shouldSelectOnly(reason, runningSelectorGroupId.toString(), targetGroupId.toString()) &&
            !targetTag.isNullOrBlank()
        ) {
            return SelectorReloadAction.FAST_SWITCH
        }
        return SelectorReloadAction.FULL_RELOAD
    }

    fun shouldFallbackToFullReload(fastSwitchSucceeded: Boolean): Boolean = !fastSwitchSucceeded
}

internal fun shouldResetConnectionsForInterfaceTransition(
    previousConnectedInterface: String?,
    newInterfaceName: String?,
): Boolean {
    val prev = previousConnectedInterface?.takeIf { it.isNotEmpty() } ?: return false
    val next = newInterfaceName?.takeIf { it.isNotEmpty() } ?: return false
    return prev != next
}

internal data class NetworkIdentity(
    val networkHandle: Long,
    val interfaceName: String,
    val linkAddresses: Set<String>,
)

internal fun filterStableLinkAddresses(
    addresses: Iterable<java.net.InetAddress>,
    ipv6Disabled: Boolean,
): Set<String> {
    val result = LinkedHashSet<String>()
    for (addr in addresses) {
        if (addr.isLinkLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isAnyLocalAddress ||
            addr.isMulticastAddress
        ) {
            continue
        }
        if (ipv6Disabled && addr is java.net.Inet6Address) {
            continue
        }
        val host = addr.hostAddress?.substringBefore('%')
        if (!host.isNullOrEmpty()) {
            result.add(host)
        }
    }
    return result
}

internal fun shouldResetConnectionsForNetworkTransition(
    previous: NetworkIdentity?,
    current: NetworkIdentity?,
    hadNetworkLoss: Boolean = false,
): Boolean {
    if (previous == null || current == null) return false
    if (hadNetworkLoss) return true
    if (previous.interfaceName != current.interfaceName) return true
    if (previous.networkHandle != 0L && current.networkHandle != 0L &&
        previous.networkHandle != current.networkHandle
    ) {
        return true
    }
    // Reset only when an active address disappears (e.g., IPv4 lease replacement),
    // not when cellular IPv6 SLAAC/RA appends a temporary privacy address.
    if (previous.linkAddresses.isNotEmpty() && current.linkAddresses.isNotEmpty() &&
        previous.linkAddresses.any { it !in current.linkAddresses }
    ) {
        return true
    }
    return false
}
