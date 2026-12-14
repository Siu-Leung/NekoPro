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
 * Sets owner-only POSIX permissions (`0600` for files, `0700` for directories) in a single atomic
 * `chmod(2)` syscall via `android.system.Os.chmod` (API 21+), avoiding the transient `0000` window
 * created by chained `File.setReadable(false, false)` + `setWritable(false, false)` calls.
 *
 * Falls back to `File.set*` ONLY when running under the host JVM unit-test stub where
 * `android.system.Os.chmod` is unmocked.
 */
internal fun posixChmodOwnerOnly(file: File, allowExecute: Boolean = false) {
    if (!file.exists()) return
    val mode = if (allowExecute) 0b111_000_000 else 0b110_000_000 // 0700 or 0600
    try {
        Os.chmod(file.absolutePath, mode)
    } catch (e: ErrnoException) {
        throw IOException("chmod failed for $file: ${e.message}", e)
    } catch (e: Throwable) {
        val isHostStub = (e is RuntimeException && e.message?.contains("not mocked") == true) ||
            e is UnsatisfiedLinkError
        if (isHostStub) {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
            if (allowExecute) {
                file.setExecutable(true, true)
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
    atomicWriteFile(target, ownerOnly, renamer) { it.write(bytes) }
}

internal fun atomicWriteFile(
    target: File,
    ownerOnly: Boolean = true,
    renamer: (File, File) -> Unit = ::posixAtomicRename,
    write: (FileOutputStream) -> Unit,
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
            // Set 0600 atomically BEFORE writing any bytes to disk; rename(2) preserves mode.
            posixChmodOwnerOnly(tempFile, allowExecute = false)
        }
        FileOutputStream(tempFile).use { stream ->
            write(stream)
            stream.flush()
            stream.fd.sync()
        }
        renamer(tempFile, absTarget)
    } finally {
        if (tempFile.exists()) {
            tempFile.delete()
        }
    }
}
