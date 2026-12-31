package io.nekohasekai.sagernet.bg

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher

class SagerConnection internal constructor(
    private var connectionId: Int,
    private var listenForDeath: Boolean,
    private val serviceResolver: (IBinder) -> ISagerNetService?,
    private val callbackFactory: (SagerConnection) -> ISagerNetServiceCallback,
    private val mainDispatcher: (() -> Unit) -> Unit,
) : ServiceConnection, IBinder.DeathRecipient {

    constructor(
        connectionId: Int,
        listenForDeath: Boolean = false,
    ) : this(
        connectionId = connectionId,
        listenForDeath = listenForDeath,
        serviceResolver = { ISagerNetService.Stub.asInterface(it) },
        callbackFactory = { conn -> conn.createDefaultServiceCallback() },
        mainDispatcher = { block -> runOnMainDispatcher { block() } },
    )

    companion object {
        internal fun resolveServiceClassForMode(mode: String?): Class<out android.app.Service> =
            when (mode) {
                Key.MODE_PROXY -> ProxyService::class.java
                Key.MODE_VPN -> VpnService::class.java
                else -> {
                    Logs.w("Unknown serviceMode '${mode.orEmpty()}', falling back to VpnService")
                    VpnService::class.java
                }
            }

        val serviceClass: Class<out android.app.Service>
            get() = resolveServiceClassForMode(DataStore.serviceMode)

        const val CONNECTION_ID_SHORTCUT = 0
        const val CONNECTION_ID_TILE = 1
        const val CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND = 2
        const val CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND = 3
        const val CONNECTION_ID_RESTART_BG = 4
        const val CONNECTION_ID_OBSERVER = 5

        @Volatile
        var restartingApp = false
    }

    interface Callback {
        // smaller ISagerNetServiceCallback

        fun cbSpeedUpdate(stats: SpeedDisplayData) {}
        fun cbTrafficUpdate(data: TrafficData) {}
        fun cbSelectorUpdate(id: Long) {}

        fun stateChanged(state: BaseService.State, profileName: String?, msg: String?)

        fun missingPlugin(profileName: String, pluginName: String) {}

        fun onServiceConnected(service: ISagerNetService)

        /**
         * Different from Android framework, this method will be called even when you call `detachService`.
         */
        fun onServiceDisconnected() {}
        fun onBinderDied() {}
    }

    @Volatile
    private var connectionActive = false
    internal val isConnectionActive: Boolean
        get() = connectionActive
    @Volatile
    private var callbackRegistered = false
    @Volatile
    private var callback: Callback? = null

    private fun createDefaultServiceCallback(): ISagerNetServiceCallback =
        object : ISagerNetServiceCallback.Stub() {

            override fun stateChanged(state: Int, profileName: String?, msg: String?) {
                if (state < 0) return // skip private
                val s = BaseService.State.values().getOrNull(state) ?: return
                val callback = callback ?: return
                mainDispatcher {
                    if (serviceCallback !== this || this@SagerConnection.callback !== callback) return@mainDispatcher
                    DataStore.serviceState = s
                    callback.stateChanged(s, profileName, msg)
                }
            }

            override fun cbSpeedUpdate(stats: SpeedDisplayData) {
                val callback = callback ?: return
                mainDispatcher {
                    if (serviceCallback !== this || this@SagerConnection.callback !== callback) return@mainDispatcher
                    callback.cbSpeedUpdate(stats)
                }
            }

            override fun cbTrafficUpdate(stats: TrafficData) {
                val callback = callback ?: return
                mainDispatcher {
                    if (serviceCallback !== this || this@SagerConnection.callback !== callback) return@mainDispatcher
                    callback.cbTrafficUpdate(stats)
                }
            }

            override fun cbSelectorUpdate(id: Long) {
                val callback = callback ?: return
                mainDispatcher {
                    if (serviceCallback !== this || this@SagerConnection.callback !== callback) return@mainDispatcher
                    callback.cbSelectorUpdate(id)
                }
            }

            override fun missingPlugin(profileName: String, pluginName: String) {
                val callback = callback ?: return
                mainDispatcher {
                    if (serviceCallback !== this || this@SagerConnection.callback !== callback) return@mainDispatcher
                    callback.missingPlugin(profileName, pluginName)
                }
            }

        }

    @Volatile
    private var serviceCallback: ISagerNetServiceCallback? = null

    @Volatile
    private var binder: IBinder? = null

    @Volatile
    private var deathRecipient: IBinder.DeathRecipient? = null

    @Volatile
    var service: ISagerNetService? = null

    internal fun attachCallbackForTest(callback: Callback?) {
        this.callback = callback
    }

    private fun unlinkDeathRecipient(targetBinder: IBinder?, recipient: IBinder.DeathRecipient?) {
        if (targetBinder != null && recipient != null) {
            runCatching { targetBinder.unlinkToDeath(recipient, 0) }
        }
    }

    fun updateConnectionId(id: Int) {
        connectionId = id
        try {
            serviceCallback?.let { service?.registerCallback(it, id) }
        } catch (e: RemoteException) {
            Logs.w(e)
        } catch (e: Exception) {
            Logs.w(e)
        }
    }

    override fun onServiceConnected(name: ComponentName?, binder: IBinder) {
        val service = serviceResolver(binder) ?: return
        onServiceConnectedInternal(binder, service) { it is RemoteException }
    }

    internal fun onServiceConnectedInternal(
        binder: IBinder,
        service: ISagerNetService,
        isRemoteError: (Throwable) -> Boolean = { it is RemoteException },
    ) {
        unregisterCallback()
        // Unlink any stale death recipient from a prior bind before rebinding.
        unlinkDeathRecipient(this.binder, this.deathRecipient)
        this.deathRecipient = null

        this.binder = binder
        this.service = service
        var linkedRecipient: IBinder.DeathRecipient? = null
        try {
            if (listenForDeath) {
                val recipient = IBinder.DeathRecipient { onBinderDied(binder) }
                binder.linkToDeath(recipient, 0)
                linkedRecipient = recipient
                this.deathRecipient = recipient
            }
            val registration = callbackFactory(this)
            serviceCallback = registration
            service.registerCallback(registration, connectionId)
            callbackRegistered = true
        } catch (t: Throwable) {
            if (!isRemoteError(t)) throw t
            unlinkDeathRecipient(binder, linkedRecipient)
            this.deathRecipient = null
            this.service = null
            this.binder = null
            callbackRegistered = false
            serviceCallback = null
            if (connectionId == CONNECTION_ID_RESTART_BG) {
                // BaseService.Binder.registerCallback synchronously exits :bg for CONNECTION_ID_RESTART_BG,
                // intentionally triggering DeadObjectException. Still notify RestartCallback to rebirth the app.
                callback?.onServiceConnected(service)
                return
            }
            Logs.w(t)
            callback?.onServiceDisconnected()
            return
        }
        callback?.onServiceConnected(service)
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        unregisterCallback()
        unlinkDeathRecipient(binder, deathRecipient)
        deathRecipient = null
        service = null
        binder = null
        callback?.onServiceDisconnected()
    }

    override fun onBindingDied(name: ComponentName?) {
        onServiceDisconnected(name)
        // Unlike a temporary disconnect, Android requires an explicit rebind.
        if (!restartingApp) callback?.onBinderDied()
    }

    override fun binderDied() {
        val currentBinder = binder ?: return
        onBinderDied(currentBinder)
    }

    internal fun onBinderDied(deadBinder: IBinder) {
        // Serialize with ServiceConnection callbacks. A replacement may have
        // arrived while the death notification was waiting on the main thread.
        mainDispatcher {
            if (binder !== deadBinder) return@mainDispatcher
            unlinkDeathRecipient(deadBinder, deathRecipient)
            deathRecipient = null
            binder = null
            service = null
            serviceCallback = null
            callbackRegistered = false
            if (!restartingApp) callback?.onBinderDied()
        }
    }

    private fun unregisterCallback() {
        val service = service
        val registration = serviceCallback
        serviceCallback = null
        if (service != null && registration != null && callbackRegistered) try {
            service.unregisterCallback(registration)
        } catch (_: RemoteException) {
        }
        callbackRegistered = false
    }

    private var boundClass: Class<*>? = null
    val needsRebind get() = connectionActive && boundClass != serviceClass

    fun connect(context: Context, callback: Callback?) {
        if (connectionActive) return
        connectionActive = true
        check(this.callback == null)
        this.callback = callback
        val target = serviceClass
        boundClass = target
        val intent = Intent(context, target).setAction(Action.SERVICE)
        if (!context.bindService(intent, this, Context.BIND_AUTO_CREATE)) {
            connectionActive = false
            boundClass = null
            this.callback = null
            callback?.onServiceDisconnected()
        }
    }

    fun disconnect(context: Context) {
        unregisterCallback()
        if (connectionActive) try {
            context.unbindService(this)
        } catch (_: IllegalArgumentException) {
        }   // ignore
        connectionActive = false
        unlinkDeathRecipient(binder, deathRecipient)
        deathRecipient = null
        binder = null
        service = null
        callback = null
    }
}
