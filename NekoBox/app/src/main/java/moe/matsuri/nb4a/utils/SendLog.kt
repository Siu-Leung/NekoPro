package moe.matsuri.nb4a.utils

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.use
import io.nekohasekai.sagernet.utils.CrashHandler
import java.io.File
import java.io.FileInputStream
import java.io.IOException

object SendLog {
    private const val STALE_LOG_MAX_AGE_MS = 24L * 60 * 60 * 1000

    internal fun cleanupStaleLogFiles(
        logDir: File,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = STALE_LOG_MAX_AGE_MS,
    ) {
        if (!logDir.isDirectory) return
        logDir.listFiles()?.forEach { candidate ->
            if (candidate.isFile && nowMs - candidate.lastModified() > maxAgeMs) {
                runCatching { candidate.delete() }
            }
        }
    }

    /**
     * Always scrubs credentials, proxy URIs, literal IPs, and hostnames when exporting `.log`
     * bundles externally via `ACTION_SEND`, regardless of the in-app screenshot UI eye toggle.
     */
    internal fun sanitizeExportedLogChunk(raw: String): String {
        val base = moe.matsuri.nb4a.Protocols.sanitizeLogText(raw)
        return io.nekohasekai.sagernet.ipinfo.AddressRedactor.scrub(base)
    }

    // Create full log and send
    fun sendLog(context: Context, title: String) {
        val logDir = File(app.cacheDir, "log").also { it.mkdirs() }
        cleanupStaleLogFiles(logDir)
        val logFile = File.createTempFile(
            "$title ",
            ".log",
            logDir,
        )

        var report = CrashHandler.buildReportHeader()

        report += "Logcat: \n\n"

        logFile.writeText(report)

        try {
            val process = ProcessBuilder("logcat", "-d", "-t", "5000")
                .redirectErrorStream(true)
                .start()
            try {
                process.outputStream.close()
                val logcatText = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                logFile.appendText(sanitizeExportedLogChunk(logcatText))
                process.waitFor()
            } finally {
                process.destroy()
            }
            logFile.appendText("\n")
        } catch (e: IOException) {
            Logs.w(e)
            logFile.appendText("Export logcat error: " + CrashHandler.formatThrowable(e))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Logs.w(e)
        }

        logFile.appendText("\n")
        val nekoLog = File(SagerNet.application.cacheDir, "neko.log")
        val rotatedNekoLog = File(SagerNet.application.cacheDir, "neko.log.1")
        if (nekoLog.exists() || rotatedNekoLog.exists()) {
            try {
                val nekoText = String(getNekoLog(512 * 1024), Charsets.UTF_8)
                logFile.appendText(sanitizeExportedLogChunk(nekoText))
            } catch (e: Exception) {
                Logs.w(e)
                logFile.appendText("Export neko.log error: " + CrashHandler.formatThrowable(e))
            }
        }

        io.nekohasekai.sagernet.ktx.runOnMainDispatcher {
            if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) {
                return@runOnMainDispatcher
            }
            val chooser = Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType("text/x-log")
                    .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra(
                        Intent.EXTRA_STREAM, FileProvider.getUriForFile(
                            context, BuildConfig.APPLICATION_ID + ".cache", logFile
                        )
                    ), context.getString(R.string.abc_shareactionprovider_share_with)
            ).apply {
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(chooser)
        }
    }

    private fun tailFileBytes(file: File, maxBytes: Long): ByteArray {
        if (!file.isFile) return ByteArray(0)
        val len = file.length()
        if (len <= 0L) return ByteArray(0)
        return FileInputStream(file).use { stream ->
            var skipped = false
            if (maxBytes in 1 until len) {
                var remaining = len - maxBytes
                while (remaining > 0) {
                    val n = stream.skip(remaining)
                    if (n <= 0) break
                    remaining -= n
                }
                skipped = true
            }
            val bytes = stream.readBytes()
            if (!skipped || bytes.isEmpty()) return@use bytes
            // WHY: When tailing the last `maxBytes` of a larger ring log, the slice boundary
            // lands inside an arbitrary line (or mid-UTF8/ANSI sequence). Advance to the next
            // newline when one exists so the log console always starts cleanly on a whole line.
            val firstNewline = bytes.indexOf('\n'.code.toByte())
            if (firstNewline in 0 until bytes.lastIndex) {
                return@use bytes.copyOfRange(firstNewline + 1, bytes.size)
            }
            var start = 0
            while (start < bytes.size && start < 3 && (bytes[start].toInt() and 0xC0) == 0x80) {
                start++
            }
            if (start > 0) bytes.copyOfRange(start, bytes.size) else bytes
        }
    }

    internal fun readCombinedNekoLogs(cacheDir: File, maxBytes: Long): ByteArray {
        val current = File(cacheDir, "neko.log")
        val rotated = File(cacheDir, "neko.log.1")
        val currentLen = if (current.isFile) current.length() else 0L
        if (maxBytes > 0L && currentLen >= maxBytes) {
            return tailFileBytes(current, maxBytes)
        }
        val rotatedBudget = if (maxBytes > 0L) (maxBytes - currentLen).coerceAtLeast(0L) else 0L
        val rotatedBytes = if (rotated.isFile && (maxBytes <= 0L || rotatedBudget > 0L)) {
            tailFileBytes(rotated, rotatedBudget)
        } else {
            ByteArray(0)
        }
        val currentBytes = if (current.isFile) tailFileBytes(current, 0L) else ByteArray(0)
        if (rotatedBytes.isEmpty()) return currentBytes
        if (currentBytes.isEmpty()) return rotatedBytes
        return ByteArray(rotatedBytes.size + currentBytes.size).apply {
            System.arraycopy(rotatedBytes, 0, this, 0, rotatedBytes.size)
            System.arraycopy(currentBytes, 0, this, rotatedBytes.size, currentBytes.size)
        }
    }

    // Get log bytes from neko.log (merging rotated neko.log.1 when present)
    fun getNekoLog(max: Long): ByteArray {
        return try {
            readCombinedNekoLogs(SagerNet.application.cacheDir, max)
        } catch (e: Exception) {
            e.stackTraceToString().toByteArray()
        }
    }
}
