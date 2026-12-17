package io.nekohasekai.sagernet.utils

import android.annotation.TargetApi
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference

object DefaultNetworkListener {
    private sealed class NetworkMessage {
        class Start(val key: Any, val listener: (Network?) -> Unit) : NetworkMessage()
        class Get : NetworkMessage() {
            val response = CompletableDeferred<Network>()
        }

        class Stop(val key: Any) : NetworkMessage() {
            val ack = CompletableDeferred<Unit>()
        }

        class Put(val network: Network) : NetworkMessage()
        class Update(val network: Network) : NetworkMessage()
        class Lost(val network: Network) : NetworkMessage()
    }

    private val channel = Channel<NetworkMessage>(Channel.UNLIMITED)
    private val currentNetwork = AtomicReference<Network?>(null)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    init {
        actorScope.launch {
            val listeners = mutableMapOf<Any, (Network?) -> Unit>()
            var network: Network? = null
            val pendingRequests = arrayListOf<NetworkMessage.Get>()
            for (message in channel) {
                try {
                    when (message) {
                        is NetworkMessage.Start -> {
                            if (listeners.isEmpty()) register()
                            listeners[message.key] = message.listener
                            if (network != null) message.listener(network)
                        }
                        is NetworkMessage.Get -> {
                            if (listeners.isEmpty()) {
                                message.response.completeExceptionally(
                                    IllegalStateException("Getting network without any listeners is not supported")
                                )
                            } else if (network == null) {
                                pendingRequests += message
                            } else {
                                message.response.complete(network)
                            }
                        }
                        is NetworkMessage.Stop -> {
                            if (listeners.isNotEmpty() && // was not empty
                                listeners.remove(message.key) != null && listeners.isEmpty()
                            ) {
                                network = null
                                currentNetwork.set(null)
                                unregister()
                                val err = UnknownHostException("DefaultNetworkListener stopped")
                                pendingRequests.forEach { it.response.completeExceptionally(err) }
                                pendingRequests.clear()
                            }
                            message.ack.complete(Unit)
                        }

                        is NetworkMessage.Put -> {
                            network = message.network
                            currentNetwork.set(message.network)
                            pendingRequests.forEach { it.response.complete(message.network) }
                            pendingRequests.clear()
                            listeners.values.forEach { listener ->
                                runCatching { listener(network) }.onFailure { Logs.w(it) }
                            }
                        }
                        is NetworkMessage.Update -> if (network == message.network) listeners.values.forEach { listener ->
                            runCatching { listener(network) }.onFailure { Logs.w(it) }
                        }
                        is NetworkMessage.Lost -> if (network == message.network) {
                            network = null
                            currentNetwork.set(null)
                            listeners.values.forEach { listener ->
                                runCatching { listener(null) }.onFailure { Logs.w(it) }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    Logs.w("DefaultNetworkListener message handling failed", e)
                }
            }
        }
    }

    suspend fun start(key: Any, listener: (Network?) -> Unit) {
        channel.send(NetworkMessage.Start(key, listener))
    }

    /**
     * Returns the currently tracked physical (non-VPN) network if still valid, or probes
     * [ConnectivityManager] directly so cold VPN startup never establishes with a null/stale
     * underlying network while waiting for the first callback delivery.
     */
    @Suppress("DEPRECATION")
    fun currentPhysicalNetwork(): Network? {
        fun isUsablePhysical(candidate: Network): Boolean {
            val caps = runCatching { SagerNet.connectivity.getNetworkCapabilities(candidate) }.getOrNull()
                ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        currentNetwork.get()?.let { cached ->
            if (isUsablePhysical(cached)) return cached
        }
        if (Build.VERSION.SDK_INT >= 23) {
            val active = runCatching { SagerNet.connectivity.activeNetwork }.getOrNull()
            if (active != null && isUsablePhysical(active)) return active
        }
        var fallbackCandidate: Network? = null
        val networks = runCatching { SagerNet.connectivity.allNetworks }.getOrNull() ?: return null
        for (candidate in networks) {
            val caps = runCatching { SagerNet.connectivity.getNetworkCapabilities(candidate) }.getOrNull()
                ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                continue
            }
            if (Build.VERSION.SDK_INT >= 23 &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            ) {
                return candidate
            }
            if (fallbackCandidate == null) {
                fallbackCandidate = candidate
            }
        }
        return fallbackCandidate
    }

    @Suppress("DEPRECATION")
    suspend fun get() = if (fallback) {
        currentPhysicalNetwork() ?: throw UnknownHostException() // failed to listen, return current if available
    } else NetworkMessage.Get().run {
        channel.send(this)
        response.await()
    }

    suspend fun stop(key: Any) = NetworkMessage.Stop(key).run {
        channel.send(this)
        ack.await()
    }

    // NB: runs on ConnectivityThread on API < 26 and dedicated callbackHandler on API 26+; never block here.
    private object Callback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            channel.trySend(NetworkMessage.Put(network))
        }

        override fun onCapabilitiesChanged(
            network: Network, networkCapabilities: NetworkCapabilities
        ) { // it's a good idea to refresh capabilities
            channel.trySend(NetworkMessage.Update(network))
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            channel.trySend(NetworkMessage.Update(network))
        }

        override fun onLost(network: Network) {
            channel.trySend(NetworkMessage.Lost(network))
        }
    }

    @Volatile
    private var fallback = false
    private val request = NetworkRequest.Builder().apply {
        addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        if (Build.VERSION.SDK_INT == 23) {  // workarounds for OEM bugs
            removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            removeCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        }
    }.build()
    private val callbackThread by lazy {
        HandlerThread("DefaultNetworkListener").apply { start() }
    }
    private val callbackHandler by lazy {
        Handler(callbackThread.looper)
    }

    /**
     * Unfortunately registerDefaultNetworkCallback is going to return VPN interface since Android P DP1:
     * https://android.googlesource.com/platform/frameworks/base/+/dda156ab0c5d66ad82bdcf76cda07cbc0a9c8a2e
     *
     * This makes doing a requestNetwork with REQUEST necessary so that we don't get ALL possible networks that
     * satisfies default network capabilities but only THE default network. Unfortunately, we need to have
     * android.permission.CHANGE_NETWORK_STATE to be able to call requestNetwork.
     *
     * Source: https://android.googlesource.com/platform/frameworks/base/+/2df4c7d/services/core/java/com/android/server/ConnectivityService.java#887
     */
    private fun register() {
        try {
            fallback = false
            when (Build.VERSION.SDK_INT) {
                in 31..Int.MAX_VALUE -> @TargetApi(31) {
                    SagerNet.connectivity.registerBestMatchingNetworkCallback(
                        request, Callback, callbackHandler
                    )
                }
                in 28 until 31 -> @TargetApi(28) {  // we want REQUEST here instead of LISTEN
                    SagerNet.connectivity.requestNetwork(request, Callback, callbackHandler)
                }
                in 26 until 28 -> @TargetApi(26) {
                    SagerNet.connectivity.registerDefaultNetworkCallback(Callback, callbackHandler)
                }
                in 24 until 26 -> @TargetApi(24) {
                    SagerNet.connectivity.registerDefaultNetworkCallback(Callback)
                }
                else -> {
                    SagerNet.connectivity.requestNetwork(request, Callback)
                    // known bug on API 23: https://stackoverflow.com/a/33509180/2245107
                }
            }
        } catch (e: Exception) {
            Logs.w(e)
            fallback = true
        }
    }

    private fun unregister() {
        if (fallback) {
            fallback = false
            return
        }
        runCatching {
            SagerNet.connectivity.unregisterNetworkCallback(Callback)
        }.onFailure { Logs.w(it) }
    }
}
