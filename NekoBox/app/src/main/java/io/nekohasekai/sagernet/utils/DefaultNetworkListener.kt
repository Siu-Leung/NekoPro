package io.nekohasekai.sagernet.utils

import android.annotation.TargetApi
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.net.UnknownHostException

object DefaultNetworkListener {
    internal data class Snapshot(
        val network: Network,
        val link: LinkProperties? = null,
        val validated: Boolean = false,
    )

    private sealed class NetworkMessage {
        class Start(val key: Any, val listener: (Snapshot?) -> Unit) : NetworkMessage()
        class Get : NetworkMessage() {
            val response = CompletableDeferred<Network>()
        }

        class Stop(val key: Any) : NetworkMessage() {
            val ack = CompletableDeferred<Unit>()
        }

        class Put(val source: Callback, val network: Network) : NetworkMessage()
        class Update(
            val source: Callback,
            val network: Network,
            val link: LinkProperties? = null,
            val validated: Boolean? = null,
        ) : NetworkMessage()
        class Lost(val source: Callback, val network: Network) : NetworkMessage()
    }

    private val channel = Channel<NetworkMessage>(Channel.UNLIMITED)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val actorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    init {
        actorScope.launch {
            val listeners = mutableMapOf<Any, (Snapshot?) -> Unit>()
            var snapshot: Snapshot? = null
            var callback: Callback? = null
            fun publish(value: Snapshot?) {
                snapshot = value
                listeners.values.forEach { listener ->
                    runCatching { listener(value) }.onFailure { Logs.w(it) }
                }
            }
            val pendingRequests = arrayListOf<NetworkMessage.Get>()
            for (message in channel) {
                try {
                    when (message) {
                        is NetworkMessage.Start -> {
                            if (listeners.isEmpty()) callback = Callback().also { register(it) }
                            listeners[message.key] = message.listener
                            snapshot?.let(message.listener)
                        }
                        is NetworkMessage.Get -> {
                            if (listeners.isEmpty()) {
                                message.response.completeExceptionally(
                                    IllegalStateException("Getting network without any listeners is not supported")
                                )
                            } else if (snapshot == null) {
                                pendingRequests += message
                            } else {
                                message.response.complete(checkNotNull(snapshot).network)
                            }
                        }
                        is NetworkMessage.Stop -> {
                            if (listeners.isNotEmpty() && // was not empty
                                listeners.remove(message.key) != null && listeners.isEmpty()
                            ) {
                                snapshot = null
                                callback?.let { unregister(it) }
                                callback = null
                                val err = UnknownHostException("DefaultNetworkListener stopped")
                                pendingRequests.forEach { it.response.completeExceptionally(err) }
                                pendingRequests.clear()
                            }
                            message.ack.complete(Unit)
                        }

                        // A queued callback from a previous registration must
                        // never repopulate a fresh service's network cache.
                        is NetworkMessage.Put -> if (message.source === callback) {
                            pendingRequests.forEach { it.response.complete(message.network) }
                            pendingRequests.clear()
                            if (snapshot?.network != message.network) {
                                // Before O an initial LinkProperties callback is not
                                // guaranteed. Only query on the worker, never the callback.
                                val initial = if (Build.VERSION.SDK_INT < 26) {
                                    runCatching { SagerNet.connectivity.getLinkProperties(message.network) }
                                        .getOrNull()
                                } else null
                                publish(Snapshot(message.network, initial))
                            }
                        }
                        is NetworkMessage.Update -> {
                            val old = snapshot
                            if (message.source === callback && old?.network == message.network) {
                                val next = old.copy(
                                    link = message.link ?: old.link,
                                    validated = message.validated ?: old.validated,
                                )
                                if (next != old) publish(next)
                            }
                        }
                        is NetworkMessage.Lost -> if (
                            message.source === callback && snapshot?.network == message.network
                        ) {
                            publish(null)
                        }
                    }
                } catch (e: Throwable) {
                    Logs.w("DefaultNetworkListener message handling failed", e)
                }
            }
        }
    }

    suspend fun start(key: Any, listener: (Network?) -> Unit) {
        startWithLink(key) { listener(it?.network) }
    }

    internal suspend fun startWithLink(key: Any, listener: (Snapshot?) -> Unit) {
        channel.send(NetworkMessage.Start(key, listener))
    }

    @Suppress("DEPRECATION")
    suspend fun get() = if (fallback) {
        val net = if (Build.VERSION.SDK_INT >= 23) {
            SagerNet.connectivity.activeNetwork
        } else {
            SagerNet.connectivity.allNetworks.firstOrNull { candidate ->
                val caps = SagerNet.connectivity.getNetworkCapabilities(candidate)
                caps != null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
        }
        net ?: throw UnknownHostException() // failed to listen, return current if available
    } else NetworkMessage.Get().run {
        channel.send(this)
        response.await()
    }

    suspend fun stop(key: Any) = NetworkMessage.Stop(key).run {
        channel.send(this)
        ack.await()
    }

    // NB: this runs in ConnectivityThread on API < 26 and mainHandler on API 26+; never block here.
    private class Callback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            channel.trySend(NetworkMessage.Put(this, network))
        }

        override fun onCapabilitiesChanged(
            network: Network, networkCapabilities: NetworkCapabilities
        ) {
            val validated = Build.VERSION.SDK_INT >= 23 &&
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            channel.trySend(NetworkMessage.Update(this, network, validated = validated))
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            channel.trySend(NetworkMessage.Update(this, network, link = linkProperties))
        }

        override fun onLost(network: Network) {
            channel.trySend(NetworkMessage.Lost(this, network))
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
    private val mainHandler = Handler(Looper.getMainLooper())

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
    private fun register(callback: Callback) {
        try {
            fallback = false
            when (Build.VERSION.SDK_INT) {
                in 31..Int.MAX_VALUE -> @TargetApi(31) {
                    SagerNet.connectivity.registerBestMatchingNetworkCallback(
                        request, callback, mainHandler
                    )
                }
                in 28 until 31 -> @TargetApi(28) {  // we want REQUEST here instead of LISTEN
                    SagerNet.connectivity.requestNetwork(request, callback, mainHandler)
                }
                in 26 until 28 -> @TargetApi(26) {
                    SagerNet.connectivity.registerDefaultNetworkCallback(callback, mainHandler)
                }
                in 24 until 26 -> @TargetApi(24) {
                    SagerNet.connectivity.registerDefaultNetworkCallback(callback)
                }
                else -> {
                    SagerNet.connectivity.requestNetwork(request, callback)
                    // known bug on API 23: https://stackoverflow.com/a/33509180/2245107
                }
            }
        } catch (e: Exception) {
            Logs.w(e)
            fallback = true
        }
    }

    private fun unregister(callback: Callback) {
        if (fallback) {
            fallback = false
            return
        }
        runCatching {
            SagerNet.connectivity.unregisterNetworkCallback(callback)
        }.onFailure { Logs.w(it) }
    }
}
