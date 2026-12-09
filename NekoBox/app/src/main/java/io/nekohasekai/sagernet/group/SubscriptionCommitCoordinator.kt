package io.nekohasekai.sagernet.group

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Serializes per-group subscription commits across network refreshes, local YAML edits,
 * and read-only DNS inspections so the on-disk [SubscriptionConfigFileStore] revision/content
 * and Room's proxy/group rows never diverge.
 */
internal class SubscriptionCommitCoordinator {

    private val groupCommitMutexes = ConcurrentHashMap<Long, Mutex>()

    fun groupCommitMutex(groupId: Long): Mutex =
        groupCommitMutexes.getOrPut(groupId) { Mutex() }

    /**
     * Seeds the on-disk subscription config cache from a read-only DNS inspection ONLY when
     * no cached revision or local edit existed before inspection began (`revision == 0L`)
     * AND no concurrent refresh or local edit wrote a snapshot while inspection was running.
     */
    fun seedInspectionCacheIfEmpty(
        store: SubscriptionConfigFileStore,
        groupId: Long,
        preInspectToken: SubscriptionSnapshotToken?,
        content: String,
        userAgent: String,
    ): Boolean {
        if (groupId <= 0L ||
            preInspectToken == null ||
            preInspectToken.revision != 0L ||
            preInspectToken.isLocalEdit ||
            content.isBlank()
        ) {
            return false
        }
        return runCatching {
            store.saveIfUnchanged(
                groupId = groupId,
                expectedToken = preInspectToken,
                content = content,
                userAgent = userAgent,
            )
        }.getOrDefault(false)
    }

    /**
     * Commits a remote subscription refresh under [groupCommitMutex], re-verifying
     * [preDownloadToken] after network download and `forceResolve` complete, and rolling back
     * any on-disk snapshot write if the surrounding Room transaction throws after [commitRoomAndDisk]
     * invokes `commitDisk`.
     *
     * @return The result of [commitRoomAndDisk], or `null` if [preDownloadToken] was superseded.
     */
    suspend fun <R> commitRefreshAtomically(
        store: SubscriptionConfigFileStore,
        groupId: Long,
        preDownloadToken: SubscriptionSnapshotToken?,
        rawContent: String?,
        userAgent: String,
        allowOverwriteLocalEdit: Boolean = false,
        commitRoomAndDisk: suspend (commitDisk: () -> Unit) -> R,
    ): R? {
        suspend fun executeUnlocked(): R? {
            if (!allowOverwriteLocalEdit &&
                (preDownloadToken?.isLocalEdit == true || (groupId > 0L && store.isLocalEdit(groupId)))
            ) {
                return null
            }
            if (groupId > 0L && preDownloadToken != null && !store.matchesToken(groupId, preDownloadToken)) {
                return null
            }
            val backup = if (groupId > 0L) store.captureBackup(groupId) else null
            var diskTouchStarted = false
            return try {
                commitRoomAndDisk {
                    if (groupId > 0L && preDownloadToken != null) {
                        if (!rawContent.isNullOrEmpty()) {
                            diskTouchStarted = true
                            val saved = store.saveIfUnchanged(
                                groupId = groupId,
                                expectedToken = preDownloadToken,
                                content = rawContent,
                                userAgent = userAgent,
                            )
                            if (!saved) {
                                diskTouchStarted = false
                                error("Concurrent subscription config modification detected for group $groupId")
                            }
                        } else {
                            check(store.matchesToken(groupId, preDownloadToken)) {
                                "Concurrent subscription config modification detected for group $groupId"
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (diskTouchStarted && groupId > 0L && backup != null) {
                    runCatching { store.restoreBackup(groupId, backup) }
                }
                throw t
            }
        }

        return if (groupId > 0L) {
            groupCommitMutex(groupId).withLock { executeUnlocked() }
        } else {
            executeUnlocked()
        }
    }

    /**
     * Commits a user-edited subscription configuration under [groupCommitMutex], rolling back
     * the on-disk snapshot to its prior bytes/revision if either file write or the Room
     * transaction throws after `commitDisk` begins touching disk.
     */
    suspend fun <R> commitLocalEditAtomically(
        store: SubscriptionConfigFileStore,
        groupId: Long,
        editedText: String,
        commitRoomAndDisk: suspend (commitDisk: () -> Unit) -> R,
    ): R {
        suspend fun executeUnlocked(): R {
            val backup = if (groupId > 0L) store.captureBackup(groupId) else null
            var diskTouchStarted = false
            return try {
                commitRoomAndDisk {
                    if (groupId > 0L) {
                        diskTouchStarted = true
                        store.save(
                            groupId = groupId,
                            content = editedText,
                            userAgent = SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT,
                        )
                    }
                }
            } catch (t: Throwable) {
                if (diskTouchStarted && groupId > 0L && backup != null) {
                    runCatching { store.restoreBackup(groupId, backup) }
                }
                throw t
            }
        }

        return if (groupId > 0L) {
            groupCommitMutex(groupId).withLock { executeUnlocked() }
        } else {
            executeUnlocked()
        }
    }
}
