package moe.matsuri.nb4a

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Build.VERSION_CODES
import androidx.annotation.RequiresApi
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.ServiceNotification
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.utils.PackageCache
import libcore.BoxPlatformInterface
import libcore.Libcore
import libcore.NB4AInterface
import java.net.InetSocketAddress

class NativeInterface : BoxPlatformInterface, NB4AInterface {

    //  libbox interface

    override fun autoDetectInterfaceControl(fd: Int) {
        val vpn = DataStore.vpnService ?: return
        if (!vpn.protect(fd)) {
            error("VpnService.protect failed for fd $fd")
        }
    }

    override fun openTun(singTunOptionsJson: String, tunPlatformOptionsJson: String): Long {
        if (DataStore.vpnService == null) {
            throw Exception("no VpnService")
        }
        return DataStore.vpnService!!.startVpn(singTunOptionsJson, tunPlatformOptionsJson).toLong()
    }

    override fun useProcFS(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun findConnectionOwner(
        ipProto: Int, srcIp: String, srcPort: Int, destIp: String, destPort: Int
    ): Int {
        return SagerNet.connectivity.getConnectionOwnerUid(
            ipProto, InetSocketAddress(srcIp, srcPort), InetSocketAddress(destIp, destPort)
        )
    }

    override fun packageNameByUid(uid: Int): String {
        PackageCache.awaitLoadSync()

        if (uid <= 1000L) {
            return "android"
        }

        val packageNames = PackageCache.uidMap[uid]
        if (!packageNames.isNullOrEmpty()) for (packageName in packageNames) {
            return packageName
        }

        error("unknown uid $uid")
    }

    override fun uidByPackageName(packageName: String): Int {
        PackageCache.awaitLoadSync()
        return PackageCache[packageName] ?: 0
    }

    override fun wifiState(): String {
        return runCatching {
            val wifiManager =
                app.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    ?: return@runCatching ","
            @Suppress("DEPRECATION")
            val connectionInfo = wifiManager.connectionInfo ?: return@runCatching ","
            formatWifiState(connectionInfo.ssid, connectionInfo.bssid)
        }.getOrDefault(",")
    }

    // nb4a interface

    override fun useOfficialAssets(): Boolean {
        return DataStore.rulesProvider == 0
    }

    override fun selector_OnProxySelected(selectorTag: String, tag: String) {
        if (selectorTag != "proxy") {
            Logs.d("other selector: $selectorTag")
            return
        }
        Libcore.resetAllConnections(true)
        DataStore.baseService?.apply {
            runOnDefaultDispatcher {
                val proxy = data.proxy ?: return@runOnDefaultDispatcher
                if (!proxy.isInitialized()) return@runOnDefaultDispatcher
                val id = proxy.config.profileTagMap
                    .filterValues { it == tag }.keys.firstOrNull() ?: -1
                val ent = SagerDatabase.proxyDao.getById(id) ?: return@runOnDefaultDispatcher
                // WHY: Persist active profile directly in `:bg` so SwitchActivity and Clash API
                // outbound switches stay consistent even when MainActivity is unbound.
                proxy.activeProfileId = id
                DataStore.selectedProxy = id
                DataStore.currentProfile = id
                // traffic & title
                proxy.apply {
                    looper?.selectMain(id)
                    displayProfileName = ServiceNotification.genTitle(ent)
                    data.notification?.postNotificationTitle(displayProfileName)
                }
                // post binder
                data.binder.broadcast { b ->
                    b.cbSelectorUpdate(id)
                }
            }
        }
    }

}

internal fun formatWifiState(rawSsid: String?, rawBssid: String?): String {
    val cleanedSsid = rawSsid
        ?.trim()
        ?.takeUnless { it.equals("<unknown ssid>", ignoreCase = true) }
        ?.let { s ->
            if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) {
                s.substring(1, s.length - 1)
            } else {
                s
            }
        }
        .orEmpty()
    val cleanedBssid = rawBssid
        ?.trim()
        ?.takeUnless { it.equals("02:00:00:00:00:00", ignoreCase = true) }
        .orEmpty()
    return "$cleanedSsid,$cleanedBssid"
}
