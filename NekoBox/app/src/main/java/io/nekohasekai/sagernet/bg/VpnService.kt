package io.nekohasekai.sagernet.bg

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ProxyInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import io.nekohasekai.sagernet.*
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.LOCALHOST
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.ui.VpnRequestActivity
import io.nekohasekai.sagernet.utils.Subnet
import java.util.concurrent.atomic.AtomicLong
import android.net.VpnService as BaseVpnService

class VpnService : BaseVpnService(),
    BaseService.Interface {

    companion object {

        const val PRIVATE_VLAN4_CLIENT = "172.19.0.1"
        const val PRIVATE_VLAN4_ROUTER = "172.19.0.2"
        const val FAKEDNS_VLAN4_CLIENT = "198.18.0.0"
        const val PRIVATE_VLAN6_CLIENT = "fdfe:dcba:9876::1"
        const val PRIVATE_VLAN6_ROUTER = "fdfe:dcba:9876::2"
        const val FAKEDNS_VLAN6_CLIENT = "fc00::"

    }

    var conn: ParcelFileDescriptor? = null

    private var metered = false
    private val protectServerOwner = AtomicLong()

    @Volatile
    private var serviceDestroyed = false

    @Volatile
    override var upstreamInterfaceName: String? = null
    @Volatile
    override var lastConnectedInterfaceName: String? = null

    override fun canRestartInPlace(): Boolean =
        DataStore.serviceMode == Key.MODE_VPN && prepare(this) == null

    override suspend fun startProcesses() {
        if (serviceDestroyed || data.state != BaseService.State.Connecting || data.proxy == null) {
            throw kotlinx.coroutines.CancellationException("VpnService destroyed or no longer connecting")
        }
        try {
            DataStore.vpnService = this
            protectServerOwner.set(libcore.Libcore.startProtectServer())
            super.startProcesses() // launch proxy instance
            if (serviceDestroyed) {
                closeVpnInterface()
                releaseProtectServer()
                throw kotlinx.coroutines.CancellationException("VpnService destroyed during startup")
            }
        } catch (t: Throwable) {
            closeVpnInterface()
            releaseProtectServer()
            throw t
        }
    }

    @Volatile
    override var wakeLock: PowerManager.WakeLock? = null

    @SuppressLint("WakelockTimeout")
    override fun acquireWakeLock() {
        wakeLock = SagerNet.power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sagernet:vpn")
            .apply { acquire() }
    }

    private fun closeVpnInterface() {
        runCatching { conn?.close() }.onFailure { Logs.w(it) }
        conn = null
        if (DataStore.vpnService === this) {
            DataStore.vpnService = null
        }
    }

    override fun onDestroyPlatformCleanup() {
        serviceDestroyed = true
        closeVpnInterface()
    }

    override fun onDestroyPlatformAsyncCleanup() {
        runCatching { releaseProtectServer() }.onFailure { Logs.w(it) }
    }

    @Suppress("EXPERIMENTAL_API_USAGE")
    override fun killProcesses() {
        closeVpnInterface()
        try {
            super.killProcesses()
        } finally {
            releaseProtectServer()
        }
    }

    private fun releaseProtectServer() {
        libcore.Libcore.stopProtectServer(protectServerOwner.getAndSet(0))
    }

    override fun onBind(intent: Intent) = when (intent.action) {
        SERVICE_INTERFACE -> super<BaseVpnService>.onBind(intent)
        else -> super<BaseService.Interface>.onBind(intent)
    }

    override val data = BaseService.Data(this)
    override val tag = "SagerNetVpnService"
    override fun createNotification(profileName: String, notificationId: Int) =
        ServiceNotification(this, profileName, "service-vpn", notificationId = notificationId)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val owner = DataStore.baseService
        if (owner != null && owner !== this) {
            return super<BaseService.Interface>.onStartCommand(intent, flags, startId)
        }
        if (DataStore.serviceMode == Key.MODE_VPN) {
            if (prepare(this) != null) {
                runCatching {
                    startActivity(
                        Intent(
                            this, VpnRequestActivity::class.java
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure { Logs.w(it) }
            } else {
                serviceDestroyed = false
                return super<BaseService.Interface>.onStartCommand(intent, flags, startId)
            }
        }
        // We were started via startForegroundService(): satisfy startForeground() safely
        // before stopping so Android 8+/14+ neither throws ForegroundServiceDidNotStartInTimeException
        // nor leaks a ServiceNotification BroadcastReceiver.
        runCatching {
            if (data.notification == null) {
                data.notification = createNotification("").apply { showImmediate() }
            } else {
                data.notification?.showImmediate()
            }
        }.onFailure { Logs.w(it) }
        stopRunner()
        return Service.START_NOT_STICKY
    }

    inner class NullConnectionException : NullPointerException(),
        BaseService.ExpectedException {
        override fun getLocalizedMessage() = getString(R.string.reboot_required)
    }

    fun startVpn(
        tunOptionsJson: String,
        tunPlatformOptionsJson: String,
        recordClientAddress: (String) -> Unit,
    ): Int {
//        Logs.d(tunOptionsJson)
//        Logs.d(tunPlatformOptionsJson)
//        val tunOptions = JSONObject(tunOptionsJson)

        // address & route & MTU ...... use NB4A GUI config
        val tun = checkNotNull(data.proxy?.tunSettings) { "No VPN configuration for this session" }
        val builder = Builder().setConfigureIntent(SagerNet.configureIntent(this))
            .setSession(getString(R.string.app_name))
            .setMtu(tun.mtu)
        val ipv6Mode = tun.ipv6Mode

        // The GUI, not the inbound JSON, chooses the actual TUN client addresses.
        fun addClientAddress(host: String, prefixLength: Int) {
            builder.addAddress(host, prefixLength)
            recordClientAddress(host)
        }
        if (ipv6Mode != IPv6Mode.ONLY) {
            addClientAddress(PRIVATE_VLAN4_CLIENT, 30)
            builder.addDnsServer(PRIVATE_VLAN4_ROUTER)
        }
        if (ipv6Mode != IPv6Mode.DISABLE) {
            addClientAddress(PRIVATE_VLAN6_CLIENT, 126)
            builder.addDnsServer(PRIVATE_VLAN6_ROUTER)
        }

        // route
        val ipv4BypassSubnets = if (DataStore.bypassLan && ipv6Mode != IPv6Mode.ONLY) {
            resources.getStringArray(R.array.bypass_private_route).map {
                val subnet = Subnet.fromString(it)!!
                VpnRouteSpec(subnet.address.hostAddress!!, subnet.prefixSize)
            }
        } else {
            emptyList()
        }
        computeVpnRoutes(
            ipv6Mode = ipv6Mode,
            bypassLan = DataStore.bypassLan,
            ipv4BypassSubnets = ipv4BypassSubnets,
        ).forEach { routeSpec ->
            builder.addRoute(routeSpec.address, routeSpec.prefixLength)
        }

        if (SagerNet.underlyingNetwork == null) {
            io.nekohasekai.sagernet.utils.DefaultNetworkListener.currentPhysicalNetwork()?.let {
                SagerNet.underlyingNetwork = it
            }
        }
        updateUnderlyingNetwork(builder)

        // app route
        val packageName = packageName
        val proxyApps = DataStore.proxyApps
        var bypass = DataStore.bypass
        val workaroundSYSTEM = false /* DataStore.tunImplementation == TunImplementation.SYSTEM */
        val needBypassRootUid = workaroundSYSTEM || data.proxy!!.config.trafficMap.values.any { entities ->
            entities.any { entity -> entity.hysteriaBean?.protocol == HysteriaBean.PROTOCOL_FAKETCP }
        }

        if (proxyApps || needBypassRootUid) {
            val individual = mutableSetOf<String>()
            val allApps by lazy {
                packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS).filter {
                    when (it.packageName) {
                        packageName -> false
                        "android" -> true
                        else -> it.requestedPermissions?.contains(Manifest.permission.INTERNET) == true
                    }
                }.map {
                    it.packageName
                }
            }
            if (proxyApps) {
                individual.addAll(DataStore.individual.split('\n').filter { it.isNotBlank() })
                if (bypass && needBypassRootUid) {
                    val individualNew = allApps.filterTo(HashSet(allApps.size)) { it !in individual }
                    individual.clear()
                    individual.addAll(individualNew)
                    bypass = false
                }
            } else {
                individual.addAll(allApps)
                bypass = false
            }

            val added = mutableListOf<String>()

            individual.apply {
                // Allow Matsuri itself using VPN.
                remove(packageName)
                if (!bypass) add(packageName)
            }.forEach {
                try {
                    if (bypass) {
                        builder.addDisallowedApplication(it)
                    } else {
                        builder.addAllowedApplication(it)
                    }
                    added.add(it)
                } catch (ex: PackageManager.NameNotFoundException) {
                    Logs.w(ex)
                }
            }

            if (bypass) {
                Logs.d("Add bypass: ${added.size} apps")
            } else {
                Logs.d("Add allow: ${added.size} apps")
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && DataStore.appendHttpProxy) {
            // WHY: Without loopback exclusions, Android WebView routes `http://127.0.0.1:9090` and
            // `ws://127.0.0.1:9090/{traffic,connections,logs}` through the HTTP forward proxy (`mixed-in`),
            // breaking WebSocket upgrades and causing Yacd dashboard authentication/connection failures.
            builder.setHttpProxy(
                ProxyInfo.buildDirectProxy(
                    LOCALHOST,
                    DataStore.mixedPort,
                    listOf("localhost", "127.0.0.1", "::1"),
                )
            )
        }

        metered = DataStore.meteredNetwork
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(metered)
        if (serviceDestroyed || data.state != BaseService.State.Connecting) {
            throw kotlinx.coroutines.CancellationException("VpnService destroyed or no longer connecting")
        }
        conn = builder.establish() ?: throw NullConnectionException()
        if (serviceDestroyed) {
            closeVpnInterface()
            throw kotlinx.coroutines.CancellationException("VpnService destroyed during TUN establish")
        }
        // Always re-apply latest underlying network after establish() (including null -> emptyArray())
        // so loss during establish() never leaves the TUN following system default.
        updateUnderlyingNetwork()

        return conn!!.detachFd()
    }

    fun updateUnderlyingNetwork(builder: Builder? = null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            val current = SagerNet.underlyingNetwork
            if (builder != null) {
                builder.setUnderlyingNetworks(current?.let { arrayOf(it) })
            } else {
                // Pass emptyArray() on runtime network loss rather than null ("follow system default").
                setUnderlyingNetworks(current?.let { arrayOf(it) } ?: emptyArray())
            }
        }
    }

    override fun onRevoke() = stopRunner()

    override fun onDestroy() {
        onDestroyCleanup()
        if (DataStore.vpnService === this) {
            DataStore.vpnService = null
        }
        super.onDestroy()
    }
}

internal data class VpnRouteSpec(
    val address: String,
    val prefixLength: Int,
)

internal fun computeVpnRoutes(
    ipv6Mode: Int,
    bypassLan: Boolean,
    ipv4BypassSubnets: List<VpnRouteSpec> = emptyList(),
): List<VpnRouteSpec> = buildList {
    val hasIpv4 = ipv6Mode != IPv6Mode.ONLY
    val hasIpv6 = ipv6Mode != IPv6Mode.DISABLE
    if (bypassLan) {
        if (hasIpv4) {
            addAll(ipv4BypassSubnets)
            add(VpnRouteSpec(VpnService.PRIVATE_VLAN4_ROUTER, 32))
            add(VpnRouteSpec(VpnService.FAKEDNS_VLAN4_CLIENT, 15))
        }
        // https://issuetracker.google.com/issues/149636790
        if (hasIpv6) {
            add(VpnRouteSpec("2000::", 3))
            add(VpnRouteSpec(VpnService.PRIVATE_VLAN6_ROUTER, 128))
            add(VpnRouteSpec(VpnService.FAKEDNS_VLAN6_CLIENT, 18))
        }
    } else {
        if (hasIpv4) {
            add(VpnRouteSpec("0.0.0.0", 0))
        }
        if (hasIpv6) {
            add(VpnRouteSpec("::", 0))
        }
    }
}