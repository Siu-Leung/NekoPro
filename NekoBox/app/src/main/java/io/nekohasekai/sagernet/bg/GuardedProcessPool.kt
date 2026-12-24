package io.nekohasekai.sagernet.bg

import android.os.Build
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.utils.Commandline
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import libcore.Libcore
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread

/**
 * Register the supervisor with the pool *before* synchronous process creation. UNDISPATCHED
 * entry makes spawn errors visible to the caller and installs the supervisor's cleanup before
 * its first suspension. Once spawn succeeds, supervise must enter its try/finally even if close
 * cancelled this job during spawn. Never put a cancellation check between the two callbacks.
 */
internal fun <T> CoroutineScope.startOwnedProcess(spawn: () -> T, supervise: suspend (T) -> Unit) {
    var spawnFailure: Throwable? = null
    launch(start = CoroutineStart.UNDISPATCHED) {
        if (!isActive) return@launch
        val owned = try {
            spawn()
        } catch (e: Throwable) {
            spawnFailure = e
            return@launch
        }
        supervise(owned)
    }
    // The undispatched prefix, including spawn(), has already run on this thread.
    spawnFailure?.let { throw it }
}

class GuardedProcessPool(private val onFatal: suspend (IOException) -> Unit) : CoroutineScope {
    companion object {
        private val pid by lazy {
            Class.forName("java.lang.ProcessManager\$ProcessImpl").getDeclaredField("pid")
                .apply { isAccessible = true }
        }
    }

    private inner class Guard(
        private val cmd: List<String>,
        private val env: Map<String, String> = mapOf()
    ) {
        private lateinit var process: Process

        private fun streamLogger(input: InputStream, logger: (String) -> Unit) = try {
            input.bufferedReader().forEachLine(logger)
        } catch (_: IOException) {
        }    // ignore

        fun start() {
            process = ProcessBuilder(cmd).directory(SagerNet.application.noBackupFilesDir).apply {
                environment().putAll(env)
            }.start()
        }

        @DelicateCoroutinesApi
        suspend fun looper(onRestartCallback: (suspend () -> Unit)?) {
            var running = true
            val cmdName = File(cmd.first()).nameWithoutExtension
            val exitChannel = Channel<Int>(Channel.UNLIMITED)
            fun spawnReaders(proc: Process) {
                thread(name = "stderr-$cmdName") {
                    streamLogger(proc.errorStream) { Libcore.nekoLogPrintln("[$cmdName] $it") }
                }
                thread(name = "stdout-$cmdName") {
                    streamLogger(proc.inputStream) { Libcore.nekoLogPrintln("[$cmdName] $it") }
                    // this thread also acts as a daemon thread for waitFor
                    exitChannel.trySend(proc.waitFor())
                }
            }
            try {
                var startTime = SystemClock.elapsedRealtime()
                spawnReaders(process)
                // Reader setup and this finally are installed in the undispatched prefix, but
                // supervision/restarts should use the pool dispatcher, not the calling thread.
                yield()
                while (true) {
                    val exitCode = exitChannel.receive()
                    running = false
                    currentCoroutineContext().ensureActive()
                    when {
                        SystemClock.elapsedRealtime() - startTime < 1000 -> throw IOException(
                            "$cmdName exits too fast (exit code: $exitCode)"
                        )

                        exitCode == 128 + OsConstants.SIGKILL -> Logs.w("$cmdName was killed")
                        else -> Logs.w(IOException("$cmdName unexpectedly exits with code $exitCode"))
                    }
                    Logs.i("restart process: ${Commandline.toString(cmd)} (last exit code: $exitCode)")
                    start()
                    running = true
                    startTime = SystemClock.elapsedRealtime()
                    spawnReaders(process)
                    onRestartCallback?.invoke()
                }
            } catch (e: IOException) {
                Logs.w("error occurred. stop guard: ${Commandline.toString(cmd)}")
                GlobalScope.launch(Dispatchers.Main) { onFatal(e) }
            } finally {
                if (running) withContext(NonCancellable + Dispatchers.IO) {  // clean-up cannot be cancelled
                    if (Build.VERSION.SDK_INT < 24) {
                        try {
                            Os.kill(pid.get(process) as Int, OsConstants.SIGTERM)
                        } catch (e: ErrnoException) {
                            if (e.errno != OsConstants.ESRCH) Logs.w(e)
                        } catch (e: ReflectiveOperationException) {
                            Logs.w(e)
                        }
                        if (withTimeoutOrNull(500) { exitChannel.receive() } != null) return@withContext
                    }
                    process.destroy()                       // kill the process
                    if (Build.VERSION.SDK_INT >= 26) {
                        if (withTimeoutOrNull(1000) { exitChannel.receive() } != null) return@withContext
                        process.destroyForcibly()           // Force to kill the process if it's still alive
                    }
                    withTimeoutOrNull(2000) { exitChannel.receive() }
                }                                           // otherwise process already exited, nothing to be done
            }
        }
    }

    override val coroutineContext = Dispatchers.IO + Job()
    private val stateLock = Any()
    @Volatile
    private var isClosed = false
    @Volatile
    var processCount = 0

    /**
     * Spawns and supervises an external plugin process unless this pool has already been
     * closed or cancelled. Thread-safe against concurrent [close] calls from test cancellation.
     */
    fun start(
        cmd: List<String>,
        env: MutableMap<String, String> = mutableMapOf(),
        onRestartCallback: (suspend () -> Unit)? = null
    ) {
        synchronized(stateLock) {
            if (isClosed || !isActive) return
        }
        Logs.i("start process: ${Commandline.toString(cmd)}")
        val guard = Guard(cmd, env)
        startOwnedProcess(spawn = {
            guard.start() // synchronous IOException contract
            synchronized(stateLock) { if (!isClosed && isActive) processCount += 1 }
            guard
        }) { owned -> owned.looper(onRestartCallback) }
    }

    /** Marks the pool closed, cancels all supervisor coroutines, and joins cleanup on [scope]. */
    fun close(scope: CoroutineScope) {
        synchronized(stateLock) {
            isClosed = true
            cancel()
        }
        coroutineContext[Job]!!.also { job -> scope.launch(Dispatchers.IO) { job.cancelAndJoin() } }
    }

    /** Waits up to [timeoutMs] for supervisor cleanup before protect server teardown. */
    suspend fun closeAndJoin(timeoutMs: Long = 3000L) {
        val job = synchronized(stateLock) {
            isClosed = true
            cancel()
            coroutineContext[Job]
        }
        if (job != null) {
            val joined = withTimeoutOrNull(timeoutMs) { job.join(); true } ?: false
            if (!joined) Logs.w("Timed out waiting for external process cleanup after ${timeoutMs}ms")
        }
    }
}
