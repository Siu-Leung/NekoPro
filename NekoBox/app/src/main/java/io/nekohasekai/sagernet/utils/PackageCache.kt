package io.nekohasekai.sagernet.utils

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.listenForPackageChanges
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.plugin.Plugins
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

object PackageCache {

    @Volatile
    var installedPackages: Map<String, PackageInfo> = emptyMap()
        private set

    @Volatile
    var installedPluginPackages: Map<String, PackageInfo> = emptyMap()
        private set

    @Volatile
    var installedApps: Map<String, ApplicationInfo> = emptyMap()
        private set

    @Volatile
    var packageMap: Map<String, Int> = emptyMap()
        private set

    @Volatile
    var uidMap: Map<Int, Set<String>> = emptyMap()
        private set

    private val loaded = CompletableDeferred<Unit>()
    var registerd = AtomicBoolean(false)
    private val reloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // called from init (suspend)
    fun register() {
        if (registerd.getAndSet(true)) return
        try {
            reload()
            app.listenForPackageChanges(false) {
                reloadScope.launch {
                    runCatching { reload() }.onFailure { Logs.w(it) }
                    labelMap.clear()
                }
            }
        } catch (t: Throwable) {
            Logs.w(t)
        } finally {
            loaded.complete(Unit)
        }
    }

    @SuppressLint("InlinedApi")
    fun reload() {
        val rawPackageInfo = app.packageManager.getInstalledPackages(
            PackageManager.MATCH_UNINSTALLED_PACKAGES
                    or PackageManager.GET_PERMISSIONS
                    or PackageManager.GET_PROVIDERS
                    or PackageManager.GET_META_DATA
        )

        val nextInstalledPackages = Collections.unmodifiableMap(
            rawPackageInfo.filter {
                when (it.packageName) {
                    "android" -> true
                    else -> it.requestedPermissions?.contains(Manifest.permission.INTERNET) == true
                }
            }.associateBy { it.packageName }
        )

        val nextInstalledPluginPackages = Collections.unmodifiableMap(
            rawPackageInfo.filter {
                Plugins.isExe(it)
            }.associateBy { it.packageName }
        )

        val installed = app.packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        val nextInstalledApps = Collections.unmodifiableMap(installed.associateBy { it.packageName })
        val nextPackageMap = Collections.unmodifiableMap(installed.associate { it.packageName to it.uid })
        val mutableUidMap = HashMap<Int, MutableSet<String>>()
        for (info in installed) {
            mutableUidMap.getOrPut(info.uid) { LinkedHashSet() }.add(info.packageName)
        }
        val nextUidMap = Collections.unmodifiableMap(
            mutableUidMap.mapValues { (_, pkgs) -> Collections.unmodifiableSet(pkgs) }
        )

        installedPackages = nextInstalledPackages
        installedPluginPackages = nextInstalledPluginPackages
        installedApps = nextInstalledApps
        packageMap = nextPackageMap
        uidMap = nextUidMap
    }

    operator fun get(uid: Int): Set<String>? = uidMap[uid]
    operator fun get(packageName: String): Int? = packageMap[packageName]

    fun awaitLoadSync() {
        if (loaded.isCompleted) {
            return
        }
        if (!registerd.get()) {
            register()
        }
        if (!loaded.isCompleted) {
            runBlocking {
                loaded.await()
            }
        }
    }

    private val labelMap = ConcurrentHashMap<String, String>()
    fun loadLabel(packageName: String): String {
        labelMap[packageName]?.let { return it }
        val info = installedApps[packageName] ?: return packageName
        val label = info.loadLabel(app.packageManager).toString()
        labelMap[packageName] = label
        return label
    }

}