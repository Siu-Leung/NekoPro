package io.nekohasekai.sagernet.utils

import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Atomically replaces [dst] with [src] on the same filesystem using POSIX `rename(2)`
 * (`android.system.Os.rename`, available since API 21) without touching API 26+ NIO Path APIs.
 *
 * Falls back to `File.renameTo` ONLY when running under the host JVM unit-test stub where
 * `android.system.Os.rename` throws `"Method ... not mocked"`.
 */
internal fun posixAtomicRename(src: File, dst: File) {
    try {
        Os.rename(src.absolutePath, dst.absolutePath)
    } catch (e: ErrnoException) {
        throw IOException("Atomic rename failed: ${e.message}", e)
    } catch (e: RuntimeException) {
        if (e.message?.contains("not mocked") == true) {
            if (!src.renameTo(dst)) {
                throw IOException("JVM renameTo failed from $src to $dst")
            }
        } else {
            throw e
        }
    }
}

/**
 * Atomically writes [bytes] to a sibling temporary file inside [target]'s parent directory,
 * syncs its file descriptor to disk, and atomically renames it over [target] via [renamer].
 *
 * Uses only API 21+ `java.io` and `android.system.Os` primitives so DEX verification
 * succeeds cleanly on Android 5.0–7.1 (API 21–25).
 */
internal fun atomicReplaceFile(
    target: File,
    bytes: ByteArray,
    ownerOnly: Boolean = true,
    renamer: (File, File) -> Unit = ::posixAtomicRename,
) {
    val absTarget = target.absoluteFile
    val parent = requireNotNull(absTarget.parentFile) {
        "Target file must have a parent directory: $absTarget"
    }
    if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
        throw IOException("Unable to create parent directory: $parent")
    }
    val tempFile = File.createTempFile(".${absTarget.name}.", ".tmp", parent)
    try {
        if (ownerOnly) {
            // Set 0600 BEFORE writing any bytes to disk.
            tempFile.setReadable(false, false)
            tempFile.setReadable(true, true)
            tempFile.setWritable(false, false)
            tempFile.setWritable(true, true)
            tempFile.setExecutable(false, false)
        }
        FileOutputStream(tempFile).use { stream ->
            stream.write(bytes)
            stream.flush()
            stream.fd.sync()
        }
        renamer(tempFile, absTarget)
        if (ownerOnly) {
            absTarget.setReadable(false, false)
            absTarget.setReadable(true, true)
            absTarget.setWritable(false, false)
            absTarget.setWritable(true, true)
            absTarget.setExecutable(false, false)
        }
    } finally {
        if (tempFile.exists()) {
            tempFile.delete()
        }
    }
}
