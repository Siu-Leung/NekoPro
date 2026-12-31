package io.nekohasekai.sagernet.security

import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.utils.atomicReplaceFile
import io.nekohasekai.sagernet.utils.posixChmodOwnerOnly
import java.io.File
import java.io.RandomAccessFile
import java.security.SecureRandom
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

/** Stores one installation-scoped secret in Android's no-backup directory. */
class InstallSecretStore(
    private val directory: File,
    private val random: SecureRandom = SecureRandom(),
) {
    fun get(): String {
        check(directory.isDirectory || directory.mkdirs()) { "Unable to create no-backup directory" }
        val lockFile = File(directory, "$SECRET_FILE.lock")
        if (!lockFile.exists()) {
            runCatching { lockFile.createNewFile() }
        }
        restrictToOwner(lockFile)
        return RandomAccessFile(lockFile, "rw").use { randomAccessFile ->
            randomAccessFile.channel.lock().use {
                val secretFile = File(directory, SECRET_FILE)
                readValidSecret(secretFile) ?: createSecret(secretFile)
            }
        }
    }

    private fun createSecret(secretFile: File): String {
        val bytes = ByteArray(SECRET_BYTES).also(random::nextBytes)
        // java.util.Base64 is unavailable on API < 26 (not desugared); okio works everywhere.
        val secret = bytes.toByteString().base64Url().trimEnd('=')
        atomicReplaceFile(
            target = secretFile,
            bytes = secret.toByteArray(Charsets.US_ASCII),
            ownerOnly = true,
        )
        return secret
    }

    private fun readValidSecret(file: File): String? {
        if (!file.isFile) return null
        val secret = file.readText(Charsets.US_ASCII).trim()
        val decoded = runCatching { secret.decodeBase64()?.toByteArray() }.getOrNull()
        return secret.takeIf { decoded?.size == SECRET_BYTES }
    }

    private fun restrictToOwner(file: File) {
        posixChmodOwnerOnly(file, allowExecute = false)
    }

    companion object {
        private const val SECRET_BYTES = 32
        private const val SECRET_FILE = "clash_api.secret"
    }
}

object ClashApiSecret {
    private data class SecretSnapshot(
        val signature: Pair<Long, Long>,
        val value: String,
    )

    private val cacheLock = Any()

    @Volatile
    private var cachedSnapshot: SecretSnapshot? = null

    /**
     * Returns the current installation-scoped Clash API secret, re-reading from disk
     * whenever the underlying file's modification time or size changes across processes.
     */
    val value: String
        get() = read(forceRefresh = false)

    /** Forces a fresh locked read from disk to synchronize UI and `:bg` processes. */
    fun refresh(): String = read(forceRefresh = true)

    private fun read(forceRefresh: Boolean): String {
        val dir = SagerNet.application.noBackupFilesDir
        val file = File(dir, "clash_api.secret")
        if (!forceRefresh && file.isFile) {
            val sig = file.lastModified() to file.length()
            val snapshot = cachedSnapshot
            if (snapshot != null && snapshot.signature == sig) {
                return snapshot.value
            }
        }
        return synchronized(cacheLock) {
            val fresh = InstallSecretStore(dir).get()
            cachedSnapshot = if (file.isFile) {
                SecretSnapshot(file.lastModified() to file.length(), fresh)
            } else {
                null
            }
            fresh
        }
    }
}