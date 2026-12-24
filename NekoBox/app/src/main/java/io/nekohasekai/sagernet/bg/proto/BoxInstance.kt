package io.nekohasekai.sagernet.bg.proto

import android.os.SystemClock
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.AbstractInstance
import io.nekohasekai.sagernet.bg.GuardedProcessPool
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.ConfigBuildResult
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildHysteria1Config
import io.nekohasekai.sagernet.fmt.naive.NaiveBean
import io.nekohasekai.sagernet.fmt.naive.buildNaiveConfig
import io.nekohasekai.sagernet.fmt.trojan_go.TrojanGoBean
import io.nekohasekai.sagernet.fmt.trojan_go.buildTrojanGoConfig
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.plugin.PluginManager
import kotlinx.coroutines.*
import libcore.BoxInstance
import libcore.Libcore
import moe.matsuri.nb4a.net.LocalResolverImpl
import java.io.File
import java.util.concurrent.atomic.AtomicLong

abstract class BoxInstance(
    val profile: ProxyEntity
) : AbstractInstance {

    companion object {
        internal const val BG_TEMP_CONFIG_PREFIX = "bg_"
        internal const val UI_TEMP_CONFIG_PREFIX = "ui_"
        private val tempFileCounter = AtomicLong(0L)
        private fun uniqueTempName(prefix: String, ext: String): String {
            val procPrefix = if (runCatching { app.isBgProcess }.getOrDefault(false)) {
                BG_TEMP_CONFIG_PREFIX
            } else {
                UI_TEMP_CONFIG_PREFIX
            }
            return "${procPrefix}${prefix}_${SystemClock.elapsedRealtime()}_${tempFileCounter.incrementAndGet()}.$ext"
        }
    }

    lateinit var config: ConfigBuildResult
    lateinit var box: BoxInstance

    private val boxLifecycleLock = Any()
    @Volatile
    private var boxClosed = false

    internal val isConfigInitialized: Boolean
        get() = ::config.isInitialized

    protected val isBoxInitialized: Boolean
        get() = synchronized(boxLifecycleLock) { ::box.isInitialized }

    protected val isProcessesInitialized: Boolean
        get() = ::processes.isInitialized

    val pluginPath = hashMapOf<String, PluginManager.InitResult>()
    val pluginConfigs = hashMapOf<Int, Pair<Int, String>>()
    val externalInstances = hashMapOf<Int, AbstractInstance>()
    open lateinit var processes: GuardedProcessPool
    private val cacheFilesLock = Any()
    private val cacheFiles = ArrayList<File>()

    /** Registers a temporary plugin config or CA file for cleanup on [close]. */
    protected fun registerCacheFile(file: File) {
        synchronized(cacheFilesLock) {
            cacheFiles.add(file)
        }
    }

    /** Deletes and clears all registered temporary files in a thread-safe snapshot. */
    protected fun deleteCacheFiles() {
        val snapshot = synchronized(cacheFilesLock) {
            val copy = cacheFiles.toList()
            cacheFiles.clear()
            copy
        }
        snapshot.forEach { file ->
            runCatching { file.delete() }
        }
    }

    fun isInitialized(): Boolean {
        return synchronized(boxLifecycleLock) { ::config.isInitialized && ::box.isInitialized && !boxClosed }
    }

    protected fun initPlugin(name: String): PluginManager.InitResult {
        return pluginPath.getOrPut(name) { PluginManager.init(name)!! }
    }

    protected open fun buildConfig() {
        config = buildConfig(profile)
    }

    internal var tunSettings: AndroidTunSettings? = null
        private set

    protected open suspend fun loadConfig() {
        synchronized(boxLifecycleLock) {
            if (boxClosed) throw CancellationException("BoxInstance already closed")
        }
        val tun = if (DataStore.serviceMode == io.nekohasekai.sagernet.Key.MODE_VPN)
            AndroidTunSettings(DataStore.mtu, DataStore.ipv6Mode) else null
        tunSettings = tun
        val created = Libcore.newSingBoxInstance(tun?.align(config.config) ?: config.config, LocalResolverImpl)
        val shouldCloseImmediately = synchronized(boxLifecycleLock) {
            if (boxClosed) {
                true
            } else {
                box = created
                false
            }
        }
        if (shouldCloseImmediately) {
            runCatching { created.close() }.onFailure { Logs.w(it) }
            throw CancellationException("BoxInstance closed during creation")
        }
    }

    open suspend fun init() {
        buildConfig()
        for ((chain) in config.externalIndex) {
            chain.entries.forEachIndexed { index, (port, profile) ->
                when (val bean = profile.requireBean()) {
                    is TrojanGoBean -> {
                        initPlugin("trojan-go-plugin")
                        pluginConfigs[port] = profile.type to bean.buildTrojanGoConfig(port)
                    }

                    is NaiveBean -> {
                        initPlugin("naive-plugin")
                        pluginConfigs[port] = profile.type to bean.buildNaiveConfig(port)
                    }

                    is HysteriaBean -> {
                        initPlugin("hysteria-plugin")
                        pluginConfigs[port] = profile.type to bean.buildHysteria1Config(port) {
                            File(
                                app.cacheDir, uniqueTempName("hysteria", "ca")
                            ).apply {
                                parentFile?.mkdirs()
                                registerCacheFile(this)
                            }
                        }
                    }
                }
            }
        }
        loadConfig()
    }

    open fun launchExternal() {
        // TODO move, this is not box
        val tmpRoot = if (runCatching { app.isBgProcess }.getOrDefault(false)) "tmpcfg" else "tmpcfg_ui"
        val cacheDir = File(SagerNet.application.cacheDir, "$tmpRoot/pid-${android.os.Process.myPid()}")
        cacheDir.mkdirs()

        for ((chain) in config.externalIndex) {
            chain.entries.forEachIndexed { index, (port, profile) ->
                val bean = profile.requireBean()
                val needChain = index != chain.size - 1
                val (profileType, config) = pluginConfigs[port] ?: (0 to "")

                when {
                    externalInstances.containsKey(port) -> {
                        externalInstances[port]!!.launch()
                    }

                    bean is TrojanGoBean -> {
                        val configFile = File(
                            cacheDir, uniqueTempName("trojan_go", "json")
                        )
                        configFile.parentFile?.mkdirs()
                        configFile.writeText(config)
                        registerCacheFile(configFile)

                        val commands = mutableListOf(
                            initPlugin("trojan-go-plugin").path, "-config", configFile.absolutePath
                        )

                        processes.start(commands)
                    }

                    bean is NaiveBean -> {
                        val configFile = File(
                            cacheDir, uniqueTempName("naive", "json")
                        )

                        configFile.parentFile?.mkdirs()
                        configFile.writeText(config)
                        registerCacheFile(configFile)

                        val envMap = mutableMapOf<String, String>()

                        val certificates = bean.certificates ?: ""
                        if (certificates.isNotBlank()) {
                            val certFile = File(
                                cacheDir, uniqueTempName("naive", "crt")
                            )

                            certFile.parentFile?.mkdirs()
                            certFile.writeText(certificates)
                            registerCacheFile(certFile)

                            envMap["SSL_CERT_FILE"] = certFile.absolutePath
                        }

                        val commands = mutableListOf(
                            initPlugin("naive-plugin").path, configFile.absolutePath
                        )

                        processes.start(commands, envMap)
                    }

                    bean is HysteriaBean -> {
                        val configFile = File(
                            cacheDir, uniqueTempName("hysteria", "json")
                        )

                        configFile.parentFile?.mkdirs()
                        configFile.writeText(config)
                        registerCacheFile(configFile)

                        val plugin = initPlugin("hysteria-plugin")
                        val commands = mutableListOf(
                            plugin.path,
                            "--no-check",
                            "--config",
                            configFile.absolutePath,
                            "--log-level",
                            if (DataStore.logLevel > 0) "trace" else "warn",
                            "client"
                        )

                        if (bean.protocol == HysteriaBean.PROTOCOL_FAKETCP) {
                            // Never invoke su implicitly from imported profiles without explicit user opt-in.
                            check(DataStore.allowFakeTcpRoot) {
                                "FakeTCP requires Root access; enable 'Allow Root for FakeTCP' in Settings first"
                            }
                            // Never run a third-party provided binary as root.
                            check(plugin.info.applicationInfo == null) {
                                "FakeTCP requires the built-in hysteria plugin"
                            }
                            // `su -c` only takes ONE argument: pass the whole command line quoted.
                            val shellCommand = commands.joinToString(" ") {
                                "'" + it.replace("'", "'\\''") + "'"
                            }
                            commands.clear()
                            commands.addAll(listOf("su", "-c", shellCommand))
                        }

                        processes.start(commands)

                    }
                }
            }
        }
    }

    override fun launch() {
        synchronized(boxLifecycleLock) {
            if (boxClosed) throw CancellationException("BoxInstance already closed")
        }
        launchExternal()
        synchronized(boxLifecycleLock) {
            if (boxClosed) throw CancellationException("BoxInstance closed before start")
        }
        box.start()
    }

    /**
     * Thread-safe abort hook safe to invoke while [init] or [launch] is blocked in JNI.
     * `libcore.BoxInstance.close()` cancels its startup context before acquiring its lock.
     */
    fun cancelPendingStartup() {
        val activeBox = synchronized(boxLifecycleLock) {
            boxClosed = true
            if (::box.isInitialized) box else null
        }
        runCatching { activeBox?.close() }.onFailure { Logs.w(it) }
    }

    @Suppress("EXPERIMENTAL_API_USAGE")
    override fun close() {
        var failure: Throwable? = null
        fun cleanup(action: () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                failure?.addSuppressed(error) ?: run { failure = error }
            }
        }
        val activeBox = synchronized(boxLifecycleLock) {
            boxClosed = true
            if (::box.isInitialized) box else null
        }
        if (activeBox != null) cleanup { activeBox.close() }
        for (instance in externalInstances.values) cleanup { instance.close() }
        if (::processes.isInitialized) cleanup { runBlocking { processes.closeAndJoin() } }
        cleanup { deleteCacheFiles() }
        failure?.let { throw it }
    }

}