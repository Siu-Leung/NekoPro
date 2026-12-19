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
import libcore.NB4AInterface
import libcore.TunClientAddresses
import java.net.InetSocketAddress

class NativeInterface : BoxPlatformInterface, NB4AInterface {

    //  libbox interface

    override fun autoDetectInterfaceControl(fd: Int) {
        val vpn = DataStore.vpnService ?: return
        if (!vpn.protect(fd)) {
            error("VpnService.protect failed for fd $fd")
        }
    }

    override fun openTun(
        singTunOptionsJson: String,
        tunPlatformOptionsJson: String,
        clientAddresses: TunClientAddresses,
    ): Long {
        val vpn = DataStore.vpnService ?: throw Exception("no VpnService")
        return vpn.startVpn(singTunOptionsJson, tunPlatformOptionsJson, clientAddresses::add).toLong()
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

        val names = PackageCache.uidMap[uid]
        if (!names.isNullOrEmpty()) return names.joinToString("\n")
        return app.packageManager.getPackagesForUid(uid)?.joinToString("\n").orEmpty()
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
        val service = DataStore.baseService ?: return
        service.apply {
            // Startup ProxyInstance.launch() invokes box.selectOutbound() while state == Connecting;
            // never treat startup echoes as external Clash Dashboard switches.
            if (data.state != io.nekohasekai.sagernet.bg.BaseService.State.Connected) {
                return
            }
            val seqAtDispatch = data.uiSwitchSeq.get()
            runOnDefaultDispatcher {
                var targetProxyRef: io.nekohasekai.sagernet.bg.proto.ProxyInstance? = null
                var isExternalSwitch = false
                val outcome = data.selectorCoordinator.reconcileCoreCallback(
                    callbackTag = tag,
                    readSnapshot = {
                        targetProxyRef = data.proxy
                        data.currentSelectorSnapshot()
                    },
                    querySelectedCoreTag = {
                        val activeProxy = targetProxyRef
                        if (activeProxy != null && activeProxy === data.proxy && activeProxy.isInitialized()) {
                            activeProxy.box.selectedOutboundTag()
                        } else {
                            ""
                        }
                    },
                    loadProfile = { profileId ->
                        SagerDatabase.proxyDao.getById(profileId)
                    },
                    loadGroup = { groupId ->
                        SagerDatabase.groupDao.getById(groupId)
                    },
                    computeTargetDigest = { entity, group ->
                        io.nekohasekai.sagernet.fmt.computeLiveProfileConfigDigestFromDb(entity, group)
                    },
                    generateTitle = { ent ->
                        ServiceNotification.genTitle(ent)
                    },
                    needsSync = { liveId, expectedTitle ->
                        val activeProxy = targetProxyRef
                        if (activeProxy == null ||
                            activeProxy !== data.proxy ||
                            data.state != io.nekohasekai.sagernet.bg.BaseService.State.Connected ||
                            data.pendingReloadProfileId > 0L ||
                            data.uiSwitchSeq.get() != seqAtDispatch
                        ) {
                            false
                        } else {
                            isExternalSwitch = activeProxy.activeProfileId != liveId
                            isExternalSwitch ||
                                DataStore.currentProfile != liveId ||
                                activeProxy.displayProfileName != expectedTitle ||
                                activeProxy.looper?.let { it.isInitialized && it.selectorNowId != liveId } == true
                        }
                    },
                    commitSelection = { liveId, expectedTitle ->
                        val activeProxy = targetProxyRef
                        if (activeProxy != null) {
                            data.applySelectorSelection(
                                expectedProxy = activeProxy,
                                liveId = liveId,
                                title = expectedTitle,
                                updateSelectedProxy = isExternalSwitch,
                                allowCommit = {
                                    data.state == io.nekohasekai.sagernet.bg.BaseService.State.Connected &&
                                        data.pendingReloadProfileId == 0L &&
                                        data.uiSwitchSeq.get() == seqAtDispatch
                                },
                            )
                        }
                    },
                )
                if (outcome is io.nekohasekai.sagernet.bg.SelectorCallbackOutcome.RequiresFullReload) {
                    val activeProxy = targetProxyRef
                    if (activeProxy != null &&
                        activeProxy === data.proxy &&
                        data.state == io.nekohasekai.sagernet.bg.BaseService.State.Connected &&
                        data.pendingReloadProfileId == 0L &&
                        data.uiSwitchSeq.get() == seqAtDispatch
                    ) {
                        val targetId = outcome.targetProfileId
                        if (targetId != null && targetId > 0L) {
                            DataStore.selectedProxy = targetId
                        }
                        Logs.w("Clash Dashboard selected deleted or stale outbound '$tag'; forcing full reload (target=$targetId)")
                        reload(io.nekohasekai.sagernet.bg.ReloadReason.CoreConfigChanged)
                    }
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
