package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.utils.atomicReplaceFile
import io.nekohasekai.sagernet.utils.posixAtomicRename
import io.nekohasekai.sagernet.utils.posixChmodOwnerOnly
import kotlinx.coroutines.asContextElement
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.io.StringReader
import java.nio.channels.FileLock
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.CoroutineContext

/**
 * Metadata and raw body of a locally persisted subscription configuration snapshot,
 * modeled after FlClash's local profile configuration storage.
 *
 * @property groupId Owning [io.nekohasekai.sagernet.database.ProxyGroup] ID.
 * @property content Raw downloaded or user-edited subscription configuration text.
 * @property userAgent HTTP `User-Agent` that produced this snapshot (or `"local-edit"`).
 * @property updatedAtMs Epoch timestamp in milliseconds when the snapshot was written.
 * @property revision Monotonically increasing revision counter guarding concurrent edits.
 */
data class StoredSubscriptionConfig(
    val groupId: Long,
    val content: String,
    val userAgent: String,
    val updatedAtMs: Long,
    val revision: Long = 0L,
) {
    val sizeBytes: Int get() = content.toByteArray(Charsets.UTF_8).size
}

/**
 * Compare-and-swap token captured before an asynchronous subscription download begins so an
 * in-flight refresh can detect and refuse to overwrite a newer local edit saved concurrently.
 */
data class SubscriptionSnapshotToken(
    val revision: Long,
    val updatedAtMs: Long,
    val isLocalEdit: Boolean,
)

/**
 * Manages owner-only (`0600`) local storage of downloaded subscription configuration files
 * inside Android's `noBackupFilesDir` so private DoH tokens and node credentials are never
 * exported to cloud backups while remaining inspectable and editable by the user.
 */
class SubscriptionConfigFileStore internal constructor(
    private val baseDirectory: File,
    private val writer: (File, ByteArray) -> Unit,
    private val hasCustomWriter: Boolean,
) {

    internal constructor(
        baseDirectory: File,
        writer: (File, ByteArray) -> Unit,
    ) : this(
        baseDirectory = baseDirectory,
        writer = writer,
        hasCustomWriter = true,
    )

    constructor(baseDirectory: File) : this(
        baseDirectory = baseDirectory,
        writer = { target, bytes -> atomicReplaceFile(target = target, bytes = bytes, ownerOnly = true) },
        hasCustomWriter = false,
    )

    internal fun canPreStage(): Boolean = !hasCustomWriter

    /**
     * Atomically writes [content] and its metadata for [groupId], incrementing its revision.
     *
     * @throws IllegalArgumentException if [groupId] is non-positive or [content] exceeds [MAX_CONFIG_BYTES].
     */
    fun save(
        groupId: Long,
        content: String,
        userAgent: String,
        updatedAtMs: Long = System.currentTimeMillis(),
    ) {
        require(groupId > 0L) { "groupId must be positive" }
        val encoded = validateAndEncode(content)
        ensureDirectory()
        withGroupLock(groupId) {
            val currentToken = readTokenUnlocked(groupId)
            writeSnapshotUnlocked(
                groupId = groupId,
                encoded = encoded,
                userAgent = userAgent,
                updatedAtMs = updatedAtMs,
                nextRevision = currentToken.revision + 1L,
            )
        }
    }

    /**
     * Atomically writes [content] for [groupId] ONLY if the persisted revision/edit token still
     * matches [expectedToken] (i.e., no concurrent local edit or save occurred while downloading).
     *
     * @return `true` if the snapshot was saved, or `false` if a newer edit superseded [expectedToken].
     */
    fun saveIfUnchanged(
        groupId: Long,
        expectedToken: SubscriptionSnapshotToken,
        content: String,
        userAgent: String,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): Boolean {
        require(groupId > 0L) { "groupId must be positive" }
        val encoded = validateAndEncode(content)
        ensureDirectory()
        return withGroupLock(groupId) {
            val currentToken = readTokenUnlocked(groupId)
            if (!isTokenUnchanged(expectedToken, currentToken)) {
                return@withGroupLock false
            }
            writeSnapshotUnlocked(
                groupId = groupId,
                encoded = encoded,
                userAgent = userAgent,
                updatedAtMs = updatedAtMs,
                nextRevision = currentToken.revision + 1L,
            )
            true
        }
    }

    /**
     * Captures the current revision/edit token for [groupId] before starting an async refresh.
     */
    fun snapshotToken(groupId: Long): SubscriptionSnapshotToken {
        if (groupId <= 0L) return SubscriptionSnapshotToken(0L, 0L, false)
        ensureDirectory()
        return withGroupLock(groupId) {
            readTokenUnlocked(groupId)
        }
    }

    /**
     * Returns `true` if the current persisted revision/edit token for [groupId] still matches [expectedToken].
     */
    fun matchesToken(groupId: Long, expectedToken: SubscriptionSnapshotToken): Boolean {
        if (groupId <= 0L) return true
        if (!baseDirectory.isDirectory) {
            return expectedToken.revision == 0L && !expectedToken.isLocalEdit
        }
        return withGroupLock(groupId) {
            isTokenUnchanged(expectedToken, readTokenUnlocked(groupId))
        }
    }

    /**
     * Reads the persisted subscription configuration for [groupId], or returns `null` if none exists.
     */
    fun read(groupId: Long): StoredSubscriptionConfig? {
        if (groupId <= 0L || !baseDirectory.isDirectory) return null
        return withGroupLock(groupId) {
            val file = configFile(groupId)
            if (!file.isFile || file.length() > MAX_CONFIG_BYTES) return@withGroupLock null
            val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
                ?: return@withGroupLock null
            val props = readMetaPropertiesUnlocked(groupId)
            val userAgent = props?.getProperty("userAgent").orEmpty()
            val updatedAtMs = props?.getProperty("updatedAtMs")?.toLongOrNull()?.takeIf { it > 0L }
                ?: file.lastModified()
            val revision = props?.getProperty("revision")?.toLongOrNull()?.takeIf { it >= 0L } ?: 0L
            StoredSubscriptionConfig(
                groupId = groupId,
                content = content,
                userAgent = userAgent,
                updatedAtMs = updatedAtMs,
                revision = revision,
            )
        }
    }

    /**
     * Returns `true` if a local configuration file exists for [groupId].
     */
    fun exists(groupId: Long): Boolean = groupId > 0L && configFile(groupId).isFile

    /**
     * Returns `true` if the stored configuration for [groupId] was manually edited by the user.
     */
    fun isLocalEdit(groupId: Long): Boolean =
        groupId > 0L && read(groupId)?.userAgent == LOCAL_EDIT_USER_AGENT

    // Use the same file -> Room lock order as refreshes and local edits. A failed
    // group write must leave the previous source, body and local-edit flag intact.
    internal fun commitSourceChange(groupId: Long, updateRoom: () -> Unit) {
        require(groupId > 0L)
        withGroupLock(groupId) {
            updateRoom()
            delete(groupId)
        }
    }

    /**
     * Deletes any persisted configuration and metadata files for [groupId].
     */
    fun delete(groupId: Long) {
        if (groupId <= 0L || !baseDirectory.isDirectory) return
        withGroupLock(groupId) {
            runCatching { configFile(groupId).delete() }
            runCatching { metaFile(groupId).delete() }
        }
    }

    /**
     * Deletes all cached subscription configuration and metadata files across all groups
     * (used during full database reset / backup restore to prevent group ID cross-contamination).
     */
    fun deleteAll() {
        if (!baseDirectory.isDirectory) return
        val files = baseDirectory.listFiles() ?: return
        val groupIdRegex = Regex("""^group_(\d+)\.(?:conf|meta\.json)$""")
        val groupIds = LinkedHashSet<Long>()
        val strayFiles = ArrayList<File>()
        for (file in files) {
            if (!file.isFile || file.name.endsWith(".lock")) continue
            val match = groupIdRegex.matchEntire(file.name)
            val parsedGroupId = match?.groupValues?.get(1)?.toLongOrNull()
            if (parsedGroupId != null && parsedGroupId > 0L) {
                groupIds.add(parsedGroupId)
            } else if (file.name.startsWith("group_") || file.name.startsWith(".group_")) {
                strayFiles.add(file)
            }
        }
        for (gid in groupIds) {
            delete(gid)
        }
        for (file in strayFiles) {
            runCatching { file.delete() }
        }
    }

    internal class RawDiskBackup(
        val configBytes: ByteArray?,
        val metaBytes: ByteArray?,
    )

    internal fun captureBackup(groupId: Long): RawDiskBackup {
        if (groupId <= 0L || !baseDirectory.isDirectory) {
            return RawDiskBackup(null, null)
        }
        return withGroupLock(groupId) {
            val cf = configFile(groupId)
            val mf = metaFile(groupId)
            RawDiskBackup(
                configBytes = if (cf.isFile) cf.readBytes() else null,
                metaBytes = if (mf.isFile) mf.readBytes() else null,
            )
        }
    }

    internal fun restoreBackup(groupId: Long, backup: RawDiskBackup) {
        if (groupId <= 0L) return
        ensureDirectory()
        withGroupLock(groupId) {
            val cf = configFile(groupId)
            val mf = metaFile(groupId)
            if (backup.configBytes != null) {
                atomicReplaceFile(target = cf, bytes = backup.configBytes, ownerOnly = true)
            } else {
                runCatching { cf.delete() }
            }
            if (backup.metaBytes != null) {
                atomicReplaceFile(target = mf, bytes = backup.metaBytes, ownerOnly = true)
            } else {
                runCatching { mf.delete() }
            }
        }
    }

    private fun validateAndEncode(content: String): ByteArray {
        val encoded = content.toByteArray(Charsets.UTF_8)
        require(encoded.size <= MAX_CONFIG_BYTES) {
            "Subscription configuration exceeds 8 MiB limit"
        }
        return encoded
    }

    private fun isTokenUnchanged(
        expected: SubscriptionSnapshotToken,
        current: SubscriptionSnapshotToken,
    ): Boolean {
        if (current.revision != expected.revision) return false
        if (current.isLocalEdit && !expected.isLocalEdit) return false
        if (current.isLocalEdit && current.updatedAtMs != expected.updatedAtMs) return false
        return true
    }

    private fun readMetaPropertiesUnlocked(groupId: Long): Properties? {
        val mf = metaFile(groupId)
        if (!mf.isFile) return null
        return runCatching {
            Properties().apply { load(StringReader(mf.readText(Charsets.UTF_8))) }
        }.getOrNull()
    }

    private fun readTokenUnlocked(groupId: Long): SubscriptionSnapshotToken {
        val cf = configFile(groupId)
        val props = readMetaPropertiesUnlocked(groupId)
        if (!cf.isFile && props == null) {
            return SubscriptionSnapshotToken(revision = 0L, updatedAtMs = 0L, isLocalEdit = false)
        }
        val userAgent = props?.getProperty("userAgent").orEmpty()
        val updatedAtMs = props?.getProperty("updatedAtMs")?.toLongOrNull()?.takeIf { it > 0L }
            ?: (if (cf.isFile) cf.lastModified() else 0L)
        val revision = props?.getProperty("revision")?.toLongOrNull()?.takeIf { it > 0L }
            ?: (if (cf.isFile) 1L else 0L)
        return SubscriptionSnapshotToken(
            revision = revision,
            updatedAtMs = updatedAtMs,
            isLocalEdit = userAgent == LOCAL_EDIT_USER_AGENT,
        )
    }

    private fun writeSnapshotUnlocked(
        groupId: Long,
        encoded: ByteArray,
        userAgent: String,
        updatedAtMs: Long,
        nextRevision: Long,
    ) {
        writeAtomically(configFile(groupId), encoded)
        val props = Properties().apply {
            setProperty("userAgent", userAgent)
            setProperty("updatedAtMs", updatedAtMs.toString())
            setProperty("revision", nextRevision.toString())
        }
        val metaBytes = ByteArrayOutputStream().also { out ->
            props.store(out, null)
        }.toByteArray()
        writeAtomically(metaFile(groupId), metaBytes)
    }

    internal class StagedSnapshot(
        val groupId: Long,
        val expectedToken: SubscriptionSnapshotToken?,
        val configTemp: File,
        val configTarget: File,
        val metaTemp: File,
        val metaTarget: File,
    )

    internal fun preStageSnapshot(
        groupId: Long,
        content: String,
        userAgent: String,
        updatedAtMs: Long = System.currentTimeMillis(),
        expectedToken: SubscriptionSnapshotToken? = null,
    ): StagedSnapshot {
        require(groupId > 0L) { "groupId must be positive" }
        val encoded = validateAndEncode(content)
        ensureDirectory()
        val currentToken = withGroupLock(groupId) { readTokenUnlocked(groupId) }
        val nextRevision = currentToken.revision + 1L
        val cf = configFile(groupId)
        val mf = metaFile(groupId)
        val props = Properties().apply {
            setProperty("userAgent", userAgent)
            setProperty("updatedAtMs", updatedAtMs.toString())
            setProperty("revision", nextRevision.toString())
        }
        val metaBytes = ByteArrayOutputStream().also { out ->
            props.store(out, null)
        }.toByteArray()

        val configTemp = File.createTempFile(".${cf.name}.", ".tmp", baseDirectory)
        var metaTemp: File? = null
        try {
            posixChmodOwnerOnly(configTemp, allowExecute = false)
            FileOutputStream(configTemp).use { out ->
                out.write(encoded)
                out.flush()
                out.fd.sync()
            }
            val mt = File.createTempFile(".${mf.name}.", ".tmp", baseDirectory)
            metaTemp = mt
            posixChmodOwnerOnly(mt, allowExecute = false)
            FileOutputStream(mt).use { out ->
                out.write(metaBytes)
                out.flush()
                out.fd.sync()
            }
            return StagedSnapshot(
                groupId = groupId,
                expectedToken = expectedToken,
                configTemp = configTemp,
                configTarget = cf,
                metaTemp = mt,
                metaTarget = mf,
            )
        } catch (t: Throwable) {
            runCatching { configTemp.delete() }
            runCatching { metaTemp?.delete() }
            throw t
        }
    }

    internal fun commitStagedSnapshot(staged: StagedSnapshot): Boolean {
        return withGroupLock(staged.groupId) {
            val expected = staged.expectedToken
            if (expected != null && !isTokenUnchanged(expected, readTokenUnlocked(staged.groupId))) {
                return@withGroupLock false
            }
            posixAtomicRename(staged.configTemp, staged.configTarget)
            posixAtomicRename(staged.metaTemp, staged.metaTarget)
            true
        }
    }

    internal fun discardStagedSnapshot(staged: StagedSnapshot?) {
        if (staged == null) return
        if (staged.configTemp.exists()) runCatching { staged.configTemp.delete() }
        if (staged.metaTemp.exists()) runCatching { staged.metaTemp.delete() }
    }

    internal class HeldCrossProcessLock internal constructor(
        private val lockState: ProcessFileLockState,
        private val ownerToken: Any,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                lockState.release(ownerToken)
            }
        }
    }

    internal fun acquireCrossProcessLock(
        groupId: Long,
        ownerToken: Any = currentLockOwner(),
    ): HeldCrossProcessLock {
        require(groupId > 0L) { "groupId must be positive" }
        ensureDirectory()
        val lf = lockFile(groupId)
        val lockState = lockStateFor(lf)
        lockState.acquire(ownerToken) {
            ensureDirectory()
            if (!lf.exists()) {
                runCatching { lf.createNewFile() }
            }
            restrictToOwner(lf, allowExecute = false)
            lf
        }
        return HeldCrossProcessLock(lockState, ownerToken)
    }

    private inline fun <T> withGroupLock(groupId: Long, block: () -> T): T {
        ensureDirectory()
        val lf = lockFile(groupId)
        val lockState = lockStateFor(lf)
        val ownerToken = currentLockOwner()
        lockState.acquire(ownerToken) {
            ensureDirectory()
            if (!lf.exists()) {
                runCatching { lf.createNewFile() }
            }
            restrictToOwner(lf, allowExecute = false)
            lf
        }
        return try {
            block()
        } finally {
            lockState.release(ownerToken)
        }
    }

    private fun lockStateFor(lf: File): ProcessFileLockState {
        val lockKey = runCatching { lf.canonicalPath }.getOrDefault(lf.absolutePath)
        return FILE_LOCK_STATES.getOrPut(lockKey) { ProcessFileLockState() }
    }

    private fun configFile(groupId: Long): File = File(baseDirectory, "group_${groupId}.conf")

    private fun metaFile(groupId: Long): File = File(baseDirectory, "group_${groupId}.meta.json")

    private fun lockFile(groupId: Long): File = File(baseDirectory, ".group_${groupId}.lock")

    private fun ensureDirectory() {
        check(baseDirectory.isDirectory || baseDirectory.mkdirs()) {
            "Unable to create subscription_configs directory"
        }
        restrictToOwner(baseDirectory, allowExecute = true)
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        writer(target, bytes)
    }

    private fun restrictToOwner(file: File, allowExecute: Boolean) {
        posixChmodOwnerOnly(file, allowExecute = allowExecute)
    }

    internal class ProcessFileLockState {
        private val guard = ReentrantLock()
        private val released = guard.newCondition()
        private var owner: Any? = null
        private var depth = 0
        private var raf: RandomAccessFile? = null
        private var fileLock: FileLock? = null

        fun acquire(ownerToken: Any = Thread.currentThread(), prepareLockFile: () -> File) {
            var interrupted = false
            guard.lock()
            try {
                while (owner != null && owner !== ownerToken) {
                    try {
                        released.await()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (owner === ownerToken) {
                    depth++
                    return
                }
                val lf = prepareLockFile()
                val openedRaf = RandomAccessFile(lf, "rw")
                val acquiredLock = try {
                    openedRaf.channel.lock()
                } catch (t: Throwable) {
                    runCatching { openedRaf.close() }
                    released.signalAll()
                    throw t
                }
                raf = openedRaf
                fileLock = acquiredLock
                owner = ownerToken
                depth = 1
            } finally {
                guard.unlock()
                if (interrupted) {
                    Thread.currentThread().interrupt()
                }
            }
        }

        fun release(ownerToken: Any = Thread.currentThread()) {
            guard.lock()
            try {
                if (owner !== ownerToken || depth <= 0) return
                depth--
                if (depth == 0) {
                    val fl = fileLock
                    val r = raf
                    fileLock = null
                    raf = null
                    owner = null
                    runCatching { fl?.release() }
                    runCatching { r?.close() }
                    released.signalAll()
                }
            } finally {
                guard.unlock()
            }
        }
    }

    companion object {
        const val MAX_CONFIG_BYTES = 8 * 1024 * 1024
        const val LOCAL_EDIT_USER_AGENT = "local-edit"
        private val FILE_LOCK_STATES = ConcurrentHashMap<String, ProcessFileLockState>()
        private val ACTIVE_LOCK_OWNER = ThreadLocal<Any?>()

        internal fun currentLockOwner(): Any = ACTIVE_LOCK_OWNER.get() ?: Thread.currentThread()

        internal fun commitLockContext(ownerToken: Any): CoroutineContext =
            ACTIVE_LOCK_OWNER.asContextElement(ownerToken)

        internal inline fun <T> withActiveLockOwner(ownerToken: Any, block: () -> T): T {
            val prev = ACTIVE_LOCK_OWNER.get()
            ACTIVE_LOCK_OWNER.set(ownerToken)
            return try {
                block()
            } finally {
                if (prev == null) {
                    ACTIVE_LOCK_OWNER.remove()
                } else {
                    ACTIVE_LOCK_OWNER.set(prev)
                }
            }
        }
    }
}

/**
 * Process-wide accessor and DNS-section locator for persisted subscription configurations.
 */
object SubscriptionConfigStore {
    const val LOCAL_EDIT_USER_AGENT = SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT

    private val yamlDnsHeaderRegex = Regex("""(?m)^[\t ]*(?:dns|"dns"|'dns')[\t ]*:""")
    private val surgeGeneralRegex = Regex("""(?im)^[\t ]*(?:doh-server|dns-server)[\t ]*=""")

    private val delegate by lazy {
        SubscriptionConfigFileStore(File(SagerNet.application.noBackupFilesDir, "subscription_configs"))
    }

    internal val fileStore: SubscriptionConfigFileStore
        get() = delegate

    fun save(groupId: Long, content: String, userAgent: String) {
        delegate.save(groupId, content, userAgent)
    }

    fun saveIfUnchanged(
        groupId: Long,
        expectedToken: SubscriptionSnapshotToken,
        content: String,
        userAgent: String,
    ): Boolean = delegate.saveIfUnchanged(groupId, expectedToken, content, userAgent)

    fun snapshotToken(groupId: Long): SubscriptionSnapshotToken = delegate.snapshotToken(groupId)

    fun matchesToken(groupId: Long, expectedToken: SubscriptionSnapshotToken): Boolean =
        delegate.matchesToken(groupId, expectedToken)

    fun read(groupId: Long): StoredSubscriptionConfig? = delegate.read(groupId)

    fun exists(groupId: Long): Boolean = delegate.exists(groupId)

    fun isLocalEdit(groupId: Long): Boolean = delegate.isLocalEdit(groupId)

    fun delete(groupId: Long) {
        delegate.delete(groupId)
    }

    fun deleteAll() {
        delegate.deleteAll()
    }

    /**
     * Finds the character offset of the `dns:` block (YAML/JSON) or `doh-server`/`dns-server`
     * directive (Surge `.conf`) inside [content], or `-1` if not present.
     */
    fun findDnsSectionOffset(content: String): Int {
        yamlDnsHeaderRegex.find(content)?.let { return it.range.first }
        surgeGeneralRegex.find(content)?.let { return it.range.first }
        return -1
    }

    /**
     * Extracts a human-readable snippet of the `dns:` section (up to 60 lines) from [content]
     * for quick inspection inside the Private DNS manager dialog.
     */
    fun extractDnsSectionSnippet(content: String): String? {
        val cleaned = content.removePrefix("\uFEFF")
        val yamlMatch = Regex("""(?m)^([\t ]*)(?:dns|"dns"|'dns')[\t ]*:""").find(cleaned)
        if (yamlMatch != null) {
            val baseIndent = yamlMatch.groupValues[1].length
            val lines = cleaned.substring(yamlMatch.range.first).lineSequence().toList()
            val collected = ArrayList<String>()
            for ((idx, line) in lines.withIndex()) {
                if (idx == 0) {
                    collected.add(line)
                    continue
                }
                if (collected.size >= 60) {
                    collected.add("  # ...")
                    break
                }
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    collected.add(line)
                    continue
                }
                val indent = line.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) 0 else it }
                if (indent <= baseIndent && !trimmed.startsWith("-") && !trimmed.startsWith("}")) {
                    break
                }
                collected.add(line)
                if (indent <= baseIndent && trimmed.startsWith("}")) {
                    break
                }
            }
            return collected.joinToString("\n").trim().takeIf { it.isNotEmpty() }
        }
        val surgeLines = cleaned.lineSequence()
            .map { it.trim() }
            .filter {
                it.startsWith("doh-server", ignoreCase = true) ||
                    it.startsWith("dns-server", ignoreCase = true) ||
                    it.startsWith("encrypted-dns-server", ignoreCase = true)
            }
            .take(20)
            .toList()
        return surgeLines.joinToString("\n").takeIf { it.isNotEmpty() }
    }
}
