package io.nekohasekai.sagernet.bg

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.core.text.isDigitsOnly
import io.nekohasekai.sagernet.bg.proto.BoxInstance
import io.nekohasekai.sagernet.ktx.Logs
import java.io.File
import java.io.IOException

object Executable {
    private val EXECUTABLES = setOf(
        "libtrojan.so", "libtrojan-go.so", "libnaive.so", "libtuic.so", "libhysteria.so"
    )

    internal fun parseCmdlineTokens(rawCmdline: String): List<String> =
        rawCmdline.split(Character.MIN_VALUE).filter { it.isNotEmpty() }

    internal fun shouldKillProcess(cmdlineTokens: List<String>, alsoKillBg: Boolean): Boolean {
        if (cmdlineTokens.isEmpty()) return false
        val exeName = File(cmdlineTokens.first()).name
        if (alsoKillBg && exeName.endsWith(":bg")) return true
        if (exeName !in EXECUTABLES) return false
        if (alsoKillBg) return true
        val isUiTestPlugin = cmdlineTokens.drop(1).any { token ->
            token.contains("/tmpcfg_ui/") ||
                File(token).name.startsWith(BoxInstance.UI_TEMP_CONFIG_PREFIX)
        }
        return !isUiTestPlugin
    }

    fun killAll(alsoKillBg: Boolean = false) {
        // kill bg may fail
        for (process in File("/proc").listFiles { _, name -> name.isDigitsOnly() } ?: return) {
            val rawCmdline = try {
                File(process, "cmdline").inputStream().bufferedReader().use {
                    it.readText()
                }
            } catch (_: IOException) {
                continue
            }
            val tokens = parseCmdlineTokens(rawCmdline)
            if (!shouldKillProcess(tokens, alsoKillBg)) continue
            val exe = File(tokens.first())
            try {
                Os.kill(process.name.toInt(), OsConstants.SIGKILL)
                Logs.w("SIGKILL ${exe.name} (${process.name}) succeed")
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.ESRCH) {
                    Logs.w("SIGKILL ${exe.absolutePath} (${process.name}) failed")
                    Logs.w(e)
                }
            }
        }
    }
}
