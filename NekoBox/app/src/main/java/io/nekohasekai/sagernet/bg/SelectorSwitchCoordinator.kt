package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.fmt.computeGroupMetaDigest
import io.nekohasekai.sagernet.fmt.computeProfileConfigDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal sealed interface SelectorSwitchOutcome {
    data object SkippedAlreadyActive : SelectorSwitchOutcome
    data object Superseded : SelectorSwitchOutcome
    data class FastSwitched(
        val liveProfileId: Long,
        val liveTag: String,
        val title: String,
    ) : SelectorSwitchOutcome
    data object RequiresFullReload : SelectorSwitchOutcome
}

internal sealed interface SelectorCallbackOutcome {
    data class Reconciled(val liveProfileId: Long) : SelectorCallbackOutcome
    data object NoOp : SelectorCallbackOutcome
    data class RequiresFullReload(val targetProfileId: Long? = null) : SelectorCallbackOutcome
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
    val rootCustomProfileId: Long = 0L,
) {
    fun matchesRoot(target: ProxyEntity): Boolean =
        rootCustomProfileId == (if (target.requireBean().customConfigJson.isNullOrBlank()) 0L else target.id)
}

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
        selectCoreOutbound: suspend (tag: String) -> Boolean,
        querySelectedCoreTag: suspend () -> String,
        generateTitle: suspend (ProxyEntity) -> String,
        commitSelection: suspend (liveProfileId: Long, title: String) -> Unit,
        computeTargetDigest: suspend (ProxyEntity, ProxyGroup?) -> String? = { entity, _ ->
            computeProfileConfigDigest(entity)
        },
        isLatest: () -> Boolean = { true },
    ): SelectorSwitchOutcome = mutex.withLock {
        if (!isLatest()) return@withLock SelectorSwitchOutcome.Superseded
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
        if (ent != null && !latest.matchesRoot(ent)) return@withLock SelectorSwitchOutcome.RequiresFullReload
        val currentCoreTag = runCatching { querySelectedCoreTag() }.getOrDefault("")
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
            currentCoreTag = currentCoreTag,
        )
        if (action == SelectorReloadAction.SKIP_ALREADY_ACTIVE) {
            return@withLock SelectorSwitchOutcome.SkippedAlreadyActive
        }
        if (action != SelectorReloadAction.FAST_SWITCH || ent == null || targetTag == null) {
            return@withLock SelectorSwitchOutcome.RequiresFullReload
        }

        // An older request may have completed its database read after a newer switch.
        if (!isLatest()) return@withLock SelectorSwitchOutcome.Superseded
        val switched = runCatching { selectCoreOutbound(targetTag) }.getOrDefault(false)
        if (ReloadDecision.shouldFallbackToFullReload(switched)) {
            return@withLock SelectorSwitchOutcome.RequiresFullReload
        }

        val liveTag = runCatching { querySelectedCoreTag() }.getOrDefault("").ifEmpty { targetTag }
        val liveId = latest.tagToProfileId[liveTag] ?: return@withLock SelectorSwitchOutcome.RequiresFullReload
        val liveEnt = if (liveId == ent.id) ent else loadProfile(liveId)
        if (liveEnt == null || !latest.matchesRoot(liveEnt)) return@withLock SelectorSwitchOutcome.RequiresFullReload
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
        querySelectedCoreTag: suspend () -> String,
        loadProfile: suspend (profileId: Long) -> ProxyEntity?,
        loadGroup: suspend (groupId: Long) -> ProxyGroup?,
        computeTargetDigest: suspend (ProxyEntity, ProxyGroup?) -> String? = { entity, _ ->
            computeProfileConfigDigest(entity)
        },
        generateTitle: suspend (ProxyEntity) -> String,
        needsSync: (liveProfileId: Long, expectedTitle: String) -> Boolean,
        commitSelection: suspend (liveProfileId: Long, title: String) -> Unit,
    ): SelectorCallbackOutcome = mutex.withLock {
        val snapshot = readSnapshot() ?: return@withLock SelectorCallbackOutcome.NoOp
        if (!snapshot.isConnectingOrConnected || snapshot.runningSelectorGroupId < 0L) {
            return@withLock SelectorCallbackOutcome.NoOp
        }
        val liveTag = runCatching { querySelectedCoreTag() }.getOrDefault("").ifEmpty { callbackTag }
        val liveId = snapshot.tagToProfileId[liveTag]
            ?: return@withLock SelectorCallbackOutcome.RequiresFullReload(null)
        val ent = loadProfile(liveId)
        val group = loadGroup(snapshot.runningSelectorGroupId)

        // Re-verify after suspending IO that the core didn't move again or shut down.
        val latest = readSnapshot() ?: return@withLock SelectorCallbackOutcome.NoOp
        if (!latest.isConnectingOrConnected || latest.runningSelectorGroupId < 0L) {
            return@withLock SelectorCallbackOutcome.NoOp
        }
        val confirmedTag = runCatching { querySelectedCoreTag() }.getOrDefault("").ifEmpty { liveTag }
        val confirmedId = latest.tagToProfileId[confirmedTag]
            ?: return@withLock SelectorCallbackOutcome.RequiresFullReload(null)
        val confirmedEnt = if (confirmedId == liveId) ent else loadProfile(confirmedId)
        val confirmedGroup = if (latest.runningSelectorGroupId == snapshot.runningSelectorGroupId) {
            group
        } else {
            loadGroup(latest.runningSelectorGroupId)
        }
        if (confirmedEnt == null ||
            confirmedGroup == null ||
            !confirmedGroup.isSelector ||
            confirmedEnt.groupId != latest.runningSelectorGroupId
        ) {
            return@withLock SelectorCallbackOutcome.RequiresFullReload(confirmedEnt?.id)
        }
        if (!latest.matchesRoot(confirmedEnt) || computeGroupMetaDigest(confirmedGroup) != latest.selectorGroupMetaDigest) {
            return@withLock SelectorCallbackOutcome.RequiresFullReload(confirmedId)
        }
        val builtProfileDigest = latest.profileConfigDigests[confirmedId]
        if (builtProfileDigest.isNullOrEmpty() ||
            computeTargetDigest(confirmedEnt, confirmedGroup) != builtProfileDigest
        ) {
            return@withLock SelectorCallbackOutcome.RequiresFullReload(confirmedId)
        }
        val expectedTitle = generateTitle(confirmedEnt)
        if (needsSync(confirmedId, expectedTitle)) {
            commitSelection(confirmedId, expectedTitle)
        }
        SelectorCallbackOutcome.Reconciled(confirmedId)
    }
}
