package io.nekohasekai.sagernet.group

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Serializes per-group subscription commits across network refreshes, local YAML edits,
 * and read-only DNS inspections so the on-disk [SubscriptionConfigFileStore] revision/content
 * and Room's proxy/group rows stay in sync across caller cancellation.
 */
internal class SubscriptionCommitCoordinator {

    private val groupCommitMutexes = ConcurrentHashMap<Long, Mutex>()

    fun groupCommitMutex(groupId: Long): Mutex =
        groupCommitMutexes.getOrPut(groupId) { Mutex() }

    // Room can commit on its transaction executor, then lose the result to prompt
    // cancellation on the way back. Keep the rollback decision INSIDE the protected
    // context: cancellation while leaving that context is not a failed transaction.
    // Lock acquisition and staging remain cancellable.
    private suspend fun <R> finishTransaction(
        store: SubscriptionConfigFileStore,
        groupId: Long,
        backup: SubscriptionConfigFileStore.RawDiskBackup?,
        diskTouched: () -> Boolean,
        transaction: suspend () -> R,
    ): R {
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            try {
                transaction()
            } catch (t: Throwable) {
                if (diskTouched() && groupId > 0L && backup != null) {
                    withContext(Dispatchers.IO) {
                        runCatching { store.restoreBackup(groupId, backup) }
                            .onFailure { t.addSuppressed(it) }
                    }
                }
                throw t
            }
        }
    }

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
     * Commits a remote subscription refresh under [groupCommitMutex] and a cross-process
     * `.group_<id>.lock` [java.nio.channels.FileLock], re-verifying [preDownloadToken] after
     * network download and `forceResolve` complete, pre-staging/fsyncing temp files before
     * entering the Room transaction, and rolling back any on-disk snapshot write if the
     * surrounding Room transaction throws after [commitRoomAndDisk] invokes `commitDisk`.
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
            val lockOwner = Any()
            return withContext(SubscriptionConfigFileStore.commitLockContext(lockOwner)) {
                val crossProcessLockRef = AtomicReference<SubscriptionConfigFileStore.HeldCrossProcessLock?>(null)
                val stagedRef = AtomicReference<SubscriptionConfigFileStore.StagedSnapshot?>(null)
                try {
                    if (groupId > 0L) {
                        withContext(Dispatchers.IO) {
                            crossProcessLockRef.set(store.acquireCrossProcessLock(groupId, lockOwner))
                        }
                    }
                    if (!allowOverwriteLocalEdit &&
                        (preDownloadToken?.isLocalEdit == true || (groupId > 0L && store.isLocalEdit(groupId)))
                    ) {
                        return@withContext null
                    }
                    if (groupId > 0L && preDownloadToken != null && !store.matchesToken(groupId, preDownloadToken)) {
                        return@withContext null
                    }
                    val backup = if (groupId > 0L) {
                        withContext(Dispatchers.IO) { store.captureBackup(groupId) }
                    } else {
                        null
                    }
                    if (groupId > 0L && preDownloadToken != null && !rawContent.isNullOrEmpty() && store.canPreStage()) {
                        withContext(Dispatchers.IO) {
                            stagedRef.set(
                                store.preStageSnapshot(
                                    groupId = groupId,
                                    content = rawContent,
                                    userAgent = userAgent,
                                    expectedToken = preDownloadToken,
                                )
                            )
                        }
                    }
                    var diskTouchStarted = false
                    return@withContext finishTransaction(store, groupId, backup, { diskTouchStarted }) {
                        commitRoomAndDisk {
                            SubscriptionConfigFileStore.withActiveLockOwner(lockOwner) {
                                if (groupId > 0L && preDownloadToken != null) {
                                    if (!rawContent.isNullOrEmpty()) {
                                        diskTouchStarted = true
                                        val stagedSnapshot = stagedRef.get()
                                        val saved = if (stagedSnapshot != null) {
                                            store.commitStagedSnapshot(stagedSnapshot)
                                        } else {
                                            store.saveIfUnchanged(
                                                groupId = groupId,
                                                expectedToken = preDownloadToken,
                                                content = rawContent,
                                                userAgent = userAgent,
                                            )
                                        }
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
                        }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { store.discardStagedSnapshot(stagedRef.get()) }
                        runCatching { crossProcessLockRef.get()?.close() }
                    }
                }
            }
        }

        return if (groupId > 0L) {
            groupCommitMutex(groupId).withLock { executeUnlocked() }
        } else {
            executeUnlocked()
        }
    }

    /**
     * Commits a user-edited subscription configuration under [groupCommitMutex] and a cross-process
     * `.group_<id>.lock` [java.nio.channels.FileLock], rolling back the on-disk snapshot to its
     * prior bytes/revision if either file write or the Room transaction throws after `commitDisk`
     * begins touching disk.
     */
    suspend fun <R> commitLocalEditAtomically(
        store: SubscriptionConfigFileStore,
        groupId: Long,
        editedText: String,
        expectedVersion: Pair<Long, Long>? = null,
        commitRoomAndDisk: suspend (commitDisk: () -> Unit) -> R,
    ): R {
        suspend fun executeUnlocked(): R {
            val lockOwner = Any()
            return withContext(SubscriptionConfigFileStore.commitLockContext(lockOwner)) {
                val crossProcessLockRef = AtomicReference<SubscriptionConfigFileStore.HeldCrossProcessLock?>(null)
                val stagedRef = AtomicReference<SubscriptionConfigFileStore.StagedSnapshot?>(null)
                try {
                    if (groupId > 0L) {
                        withContext(Dispatchers.IO) {
                            crossProcessLockRef.set(store.acquireCrossProcessLock(groupId, lockOwner))
                        }
                    }
                    if (expectedVersion != null) {
                        val live = store.snapshotToken(groupId)
                        check(expectedVersion == (live.revision to live.updatedAtMs)) {
                            "Subscription changed while editing; reopen the editor before applying this draft"
                        }
                    }
                    val backup = if (groupId > 0L) {
                        withContext(Dispatchers.IO) { store.captureBackup(groupId) }
                    } else {
                        null
                    }
                    if (groupId > 0L && store.canPreStage()) {
                        withContext(Dispatchers.IO) {
                            stagedRef.set(
                                store.preStageSnapshot(
                                    groupId = groupId,
                                    content = editedText,
                                    userAgent = SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT,
                                )
                            )
                        }
                    }
                    var diskTouchStarted = false
                    return@withContext finishTransaction(store, groupId, backup, { diskTouchStarted }) {
                        commitRoomAndDisk {
                            SubscriptionConfigFileStore.withActiveLockOwner(lockOwner) {
                                if (groupId > 0L) {
                                    diskTouchStarted = true
                                    val stagedSnapshot = stagedRef.get()
                                    if (stagedSnapshot != null) {
                                        store.commitStagedSnapshot(stagedSnapshot)
                                    } else {
                                        store.save(
                                            groupId = groupId,
                                            content = editedText,
                                            userAgent = SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT,
                                        )
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { store.discardStagedSnapshot(stagedRef.get()) }
                        runCatching { crossProcessLockRef.get()?.close() }
                    }
                }
            }
        }

        return if (groupId > 0L) {
            groupCommitMutex(groupId).withLock { executeUnlocked() }
        } else {
            executeUnlocked()
        }
    }
}
