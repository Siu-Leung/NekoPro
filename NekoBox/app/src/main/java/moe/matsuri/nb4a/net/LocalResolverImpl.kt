package moe.matsuri.nb4a.net

import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.CancellationSignal
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.RequiresApi
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.runOnIoDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import libcore.ExchangeContext
import libcore.LocalDNSTransport
import java.net.InetAddress
import java.net.UnknownHostException

object LocalResolverImpl : LocalDNSTransport {

    // new local

    private const val RCODE_NXDOMAIN = 3
    internal const val MISSING_PHYSICAL_NETWORK_HANDLE = -1L

    internal fun shouldFailFastForMissingPhysicalNetwork(
        vpnActive: Boolean,
        hasPhysicalNetwork: Boolean,
    ): Boolean = vpnActive && !hasPhysicalNetwork

    internal fun computeIsVpnActive(
        hasVpnServiceInstance: Boolean,
        isBgProcess: Boolean,
        serviceMode: String,
        serviceState: BaseService.State,
        hasSystemVpnTransport: Boolean,
    ): Boolean {
        if (hasVpnServiceInstance) return true
        if (isBgProcess) return false
        if (serviceMode != Key.MODE_VPN) return false
        if (serviceState.started || serviceState == BaseService.State.Stopping) return true
        if (serviceState == BaseService.State.Idle) return hasSystemVpnTransport
        return false
    }

    internal fun filterAddressesForNetwork(
        addresses: Array<InetAddress>,
        network: String,
    ): List<InetAddress> = when {
        network.endsWith("4") -> addresses.filterIsInstance<java.net.Inet4Address>()
        network.endsWith("6") -> addresses.filterIsInstance<java.net.Inet6Address>()
        else -> addresses.toList()
    }

    internal fun selectRawNetworkHandle(
        vpnActive: Boolean,
        physicalNetworkHandle: Long?,
    ): Long {
        val hasPhysical = physicalNetworkHandle != null && physicalNetworkHandle != 0L
        return if (shouldFailFastForMissingPhysicalNetwork(vpnActive, hasPhysical)) {
            MISSING_PHYSICAL_NETWORK_HANDLE
        } else {
            physicalNetworkHandle ?: 0L
        }
    }

    @Suppress("DEPRECATION")
    private fun hasActiveVpnTransport(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return false
        val connectivity = runCatching { SagerNet.connectivity }.getOrNull() ?: return false
        val networks = runCatching { connectivity.allNetworks }.getOrNull().orEmpty()
        return networks.any { net ->
            val caps = runCatching { connectivity.getNetworkCapabilities(net) }.getOrNull()
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    private fun isVpnActive(): Boolean = runCatching {
        val hasVpnInstance = DataStore.vpnService != null
        val isBg = app.isBgProcess
        val mode = if (hasVpnInstance || isBg) "" else DataStore.serviceMode
        val state = if (hasVpnInstance || isBg) BaseService.State.Stopped else DataStore.serviceState
        val sysVpn = !hasVpnInstance && !isBg && mode == Key.MODE_VPN &&
            state == BaseService.State.Idle && hasActiveVpnTransport()
        computeIsVpnActive(
            hasVpnServiceInstance = hasVpnInstance,
            isBgProcess = isBg,
            serviceMode = mode,
            serviceState = state,
            hasSystemVpnTransport = sysVpn,
        )
    }.getOrDefault(false)

    /**
     * Returns an active non-VPN physical [Network] for bypassing TUN DNS loops.
     * Prefers [SagerNet.underlyingNetwork] when non-VPN, otherwise scans active
     * physical interfaces so ephemeral test boxes in the UI process never fall back
     * to `networkHandle = 0` (the active VPN TUN) when `DefaultNetworkListener` is
     * transitioning or in fallback mode.
     */
    @Suppress("DEPRECATION")
    internal fun resolvePhysicalNetwork(): Network? {
        val connectivity = runCatching { SagerNet.connectivity }.getOrNull() ?: return SagerNet.underlyingNetwork
        val cached = SagerNet.underlyingNetwork
        if (cached != null) {
            val caps = runCatching { connectivity.getNetworkCapabilities(cached) }.getOrNull()
            if (caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                return cached
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return cached
        var candidate: Network? = null
        val networks = runCatching { connectivity.allNetworks }.getOrNull().orEmpty()
        for (net in networks) {
            val caps = runCatching { connectivity.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            ) {
                return net
            }
            if (candidate == null) candidate = net
        }
        return candidate
    }

    override fun raw(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    }

    override fun networkHandle(): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return selectRawNetworkHandle(isVpnActive(), resolvePhysicalNetwork()?.networkHandle)
        }
        return 0
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        val signal = CancellationSignal()
        ctx.onCancel(signal::cancel)

        val callback = object : DnsResolver.Callback<ByteArray> {
            override fun onAnswer(answer: ByteArray, rcode: Int) {
                ctx.rawSuccess(answer)
            }

            override fun onError(error: DnsResolver.DnsException) {
                val cause = error.cause
                if (cause is ErrnoException) {
                    ctx.errnoCode(cause.errno)
                } else {
                    Logs.w(error)
                    ctx.errnoCode(114514)
                }
            }
        }

        val physicalNetwork = resolvePhysicalNetwork()
        if (shouldFailFastForMissingPhysicalNetwork(isVpnActive(), physicalNetwork != null)) {
            ctx.errnoCode(OsConstants.ENETUNREACH)
            return
        }

        DnsResolver.getInstance().rawQuery(
            physicalNetwork,
            message,
            DnsResolver.FLAG_NO_RETRY,
            Dispatchers.IO.asExecutor(),
            signal,
            callback
        )
    }

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val signal = CancellationSignal()
            ctx.onCancel(signal::cancel)

            val callback = object : DnsResolver.Callback<Collection<InetAddress>> {
                override fun onAnswer(answer: Collection<InetAddress>, rcode: Int) {
                    try {
                        if (rcode == 0) {
                            ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n"))
                        } else {
                            ctx.errorCode(rcode)
                        }
                    } catch (e: Exception) {
                        Logs.w(e)
                        ctx.errnoCode(114514)
                    }
                }

                override fun onError(error: DnsResolver.DnsException) {
                    try {
                        val cause = error.cause
                        if (cause is ErrnoException) {
                            ctx.errnoCode(cause.errno)
                        } else {
                            Logs.w(error)
                            ctx.errnoCode(114514)
                        }
                    } catch (e: Exception) {
                        Logs.w(e)
                        ctx.errnoCode(114514)
                    }
                }
            }

            val type = when {
                network.endsWith("4") -> DnsResolver.TYPE_A
                network.endsWith("6") -> DnsResolver.TYPE_AAAA
                else -> null
            }
            val physicalNetwork = resolvePhysicalNetwork()
            if (shouldFailFastForMissingPhysicalNetwork(isVpnActive(), physicalNetwork != null)) {
                ctx.errnoCode(OsConstants.ENETUNREACH)
                return
            }
            if (type != null) {
                DnsResolver.getInstance().query(
                    physicalNetwork,
                    domain,
                    type,
                    DnsResolver.FLAG_NO_RETRY,
                    Dispatchers.IO.asExecutor(),
                    signal,
                    callback
                )
            } else {
                DnsResolver.getInstance().query(
                    physicalNetwork,
                    domain,
                    DnsResolver.FLAG_NO_RETRY,
                    Dispatchers.IO.asExecutor(),
                    signal,
                    callback
                )
            }
        } else {
            runOnIoDispatcher {
                // 老版本系统，继续用阻塞的 InetAddress
                try {
                    val physicalNetwork = resolvePhysicalNetwork()
                    if (shouldFailFastForMissingPhysicalNetwork(isVpnActive(), physicalNetwork != null)) {
                        ctx.errnoCode(OsConstants.ENETUNREACH)
                        return@runOnIoDispatcher
                    }
                    val answer = if (physicalNetwork != null) {
                        physicalNetwork.getAllByName(domain)
                    } else {
                        InetAddress.getAllByName(domain)
                    }
                    if (answer != null) {
                        val filtered = filterAddressesForNetwork(answer, network)
                        ctx.success(filtered.mapNotNull { it.hostAddress }.joinToString("\n"))
                    } else {
                        ctx.errnoCode(114514)
                    }
                } catch (e: UnknownHostException) {
                    // InetAddress.getAllByName conflates transient network/DNS failures with NXDOMAIN;
                    // report transient EAGAIN so sing-box does not poison negative caches or skip fallbacks.
                    ctx.errnoCode(OsConstants.EAGAIN)
                } catch (e: Exception) {
                    Logs.w(e)
                    ctx.errnoCode(114514)
                }
            }
        }
    }

}