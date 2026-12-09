package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.fmt.computeGroupMetaDigest
import io.nekohasekai.sagernet.fmt.computeProfileConfigDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal sealed interface SelectorSwitchOutcome {
    data object SkippedAlreadyActive : SelectorSwitchOutcome
    data class FastSwitched(
        val liveProfileId: Long,
        val liveTag: String,
        val title: String,
    ) : SelectorSwitchOutcome
    data object RequiresFullReload : SelectorSwitchOutcome
}

internal data class SelectorRuntimeSnapshot(
    val isConnectingOrConnected: Boolean,
    val isConnectedAndInitialized: Boolean,
    val activeProfileId: Long,
    val runningSelectorGroupId: Long,
    val profileTagMap: Map<Long, String>,
    val tagToProfileId: Map<String, Long>,
    val profileConfigDigests: Map<Long, String>,
    val selectorGroupMetaDigest: String,
)

/**
 * Serializes all selector fast-switches (`ReloadReason.SelectorOnly`) and core/Clash Dashboard
 * callbacks (`NativeInterface.selector_OnProxySelected`) through a single [mutex] and reconciles
 * published state against the live core selection (`BoxInstance.selectedOutboundTag()`).
 */
internal class SelectorSwitchCoordinator(
    val mutex: Mutex = Mutex(),
) {

    suspend fun requestUiSwitch(
        targetProfileId: Long,
        readSnapshot: () -> SelectorRuntimeSnapshot?,
        loadTargetAndGroup: suspend (profileId: Long, groupId: Long) -> Pair<ProxyEntity?, ProxyGroup?>,
        loadProfile: suspend (profileId: Long) -> ProxyEntity?,
        selectCoreOutbound: (tag: String) -> Boolean,
        querySelectedCoreTag: () -> String,
        generateTitle: suspend (ProxyEntity) -> String,
        commitSelection: suspend (liveProfileId: Long, title: String) -> Unit,
        computeTargetDigest: suspend (ProxyEntity, ProxyGroup?) -> String? = { entity, _ ->
            computeProfileConfigDigest(entity)
        },
    ): SelectorSwitchOutcome = mutex.withLock {
        val snapshot = readSnapshot() ?: return@withLock SelectorSwitchOutcome.RequiresFullReload
        if (snapshot.isConnectingOrConnected &&
            !snapshot.isConnectedAndInitialized &&
            snapshot.activeProfileId > 0L &&
            snapshot.activeProfileId == targetProfileId
        ) {
            return@withLock SelectorSwitchOutcome.SkippedAlreadyActive
        }
        if (!snapshot.isConnectedAndInitialized || snapshot.runningSelectorGroupId < 0L) {
            return@withLock SelectorSwitchOutcome.RequiresFullReload
        }

        val (ent, group) = loadTargetAndGroup(targetProfileId, snapshot.runningSelectorGroupId)
        val currentProfileDigest = ent?.let { computeTargetDigest(it, group) }
        // Re-read runtime snapshot after suspending IO in case the service stopped or replaced ProxyInstance.
        val latest = readSnapshot() ?: return@withLock SelectorSwitchOutcome.RequiresFullReload
        val targetTag = latest.profileTagMap[targetProfileId]?.takeIf { it.isNotBlank() }
        val builtProfileDigest = latest.profileConfigDigests[targetProfileId] ?: ""
        val builtGroupMetaDigest = latest.selectorGroupMetaDigest
        val currentGroupMetaDigest = computeGroupMetaDigest(group)

        val action = ReloadDecision.resolveSelectorAction(
            reason = ReloadReason.SelectorOnly(targetProfileId),
            activeProfileId = latest.activeProfileId,
            isConnectingOrConnected = latest.isConnectingOrConnected,
            isConnectedAndInitialized = latest.isConnectedAndInitialized,
            runningSelectorGroupId = latest.runningSelectorGroupId,
            targetGroupId = ent?.groupId,
            targetTag = targetTag,
            builtProfileDigest = builtProfileDigest,
            currentProfileDigest = currentProfileDigest,
            builtGroupMetaDigest = builtGroupMetaDigest,
            currentGroupMetaDigest = currentGroupMetaDigest,
        )
        if (action == SelectorReloadAction.SKIP_ALREADY_ACTIVE) {
            return@withLock SelectorSwitchOutcome.SkippedAlreadyActive
        }
        if (action != SelectorReloadAction.FAST_SWITCH || ent == null || targetTag == null) {
            return@withLock SelectorSwitchOutcome.RequiresFullReload
        }

        val switched = runCatching { selectCoreOutbound(targetTag) }.getOrDefault(false)
        if (ReloadDecision.shouldFallbackToFullReload(switched)) {
            return@withLock SelectorSwitchOutcome.RequiresFullReload
        }

        val liveTag = runCatching { querySelectedCoreTag() }.getOrDefault("").ifEmpty { targetTag }
        val liveId = latest.tagToProfileId[liveTag] ?: targetProfileId
        val liveEnt = if (liveId == ent.id) ent else (loadProfile(liveId) ?: ent)
        val newTitle = generateTitle(liveEnt)
        commitSelection(liveId, newTitle)
        SelectorSwitchOutcome.FastSwitched(
            liveProfileId = liveId,
            liveTag = liveTag,
            title = newTitle,
        )
    }

    suspend fun reconcileCoreCallback(
        callbackTag: String,
        readSnapshot: () -> SelectorRuntimeSnapshot?,
        querySelectedCoreTag: () -> String,
        loadProfile: suspend (profileId: Long) -> ProxyEntity?,
        generateTitle: suspend (ProxyEntity) -> String,
        needsSync: (liveProfileId: Long, expectedTitle: String) -> Boolean,
        commitSelection: suspend (liveProfileId: Long, title: String) -> Unit,
    ): Long? = mutex.withLock {
        val snapshot = readSnapshot() ?: return@withLock null
        if (!snapshot.isConnectingOrConnected || snapshot.runningSelectorGroupId < 0L) {
            return@withLock null
        }
        val liveTag = runCatching { querySelectedCoreTag() }.getOrDefault("").ifEmpty { callbackTag }
        val liveId = snapshot.tagToProfileId[liveTag] ?: return@withLock null
        val ent = loadProfile(liveId) ?: return@withLock null
        // Re-verify after suspending loadProfile that the core didn't move again or shut down.
        val latest = readSnapshot() ?: return@withLock null
        if (!latest.isConnectingOrConnected) return@withLock null
        val confirmedTag = runCatching { querySelectedCoreTag() }.getOrDefault("").ifEmpty { liveTag }
        val confirmedId = latest.tagToProfileId[confirmedTag] ?: liveId
        val confirmedEnt = if (confirmedId == ent.id) ent else (loadProfile(confirmedId) ?: return@withLock null)
        val expectedTitle = generateTitle(confirmedEnt)
        if (!needsSync(confirmedId, expectedTitle)) {
            return@withLock confirmedId
        }
        commitSelection(confirmedId, expectedTitle)
        confirmedId
    }
}
