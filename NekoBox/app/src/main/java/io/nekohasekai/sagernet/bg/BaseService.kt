package io.nekohasekai.sagernet.bg

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.*
import android.widget.Toast
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.BootReceiver
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback
import io.nekohasekai.sagernet.bg.proto.testBudget
import io.nekohasekai.sagernet.bg.proto.ProxyInstance
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.plugin.PluginManager
import io.nekohasekai.sagernet.utils.DefaultNetworkListener
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libcore.Libcore
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.utils.Util
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

class BaseService {

    companion object {
        private const val EXTRA_REASON = "reload_reason"
        private val serviceTeardown = ServiceTeardownBarrier()
        private const val EXTRA_PROFILE_ID = "reload_profile_id"

        fun putReloadReason(intent: Intent, reason: ReloadReason): Intent = intent.apply {
            putExtra(EXTRA_REASON, reason.javaClass.simpleName)
            if (reason is ReloadReason.SelectorOnly) putExtra(EXTRA_PROFILE_ID, reason.profileId)
        }

        fun reloadReasonFrom(intent: Intent): ReloadReason = when (intent.getStringExtra(EXTRA_REASON)) {
            ReloadReason.SelectorOnly::class.java.simpleName ->
                ReloadReason.SelectorOnly(intent.getLongExtra(EXTRA_PROFILE_ID, 0L))
            ReloadReason.RouteModeChanged::class.java.simpleName -> ReloadReason.RouteModeChanged
            ReloadReason.DnsChanged::class.java.simpleName -> ReloadReason.DnsChanged
            ReloadReason.TunChanged::class.java.simpleName -> ReloadReason.TunChanged
            ReloadReason.ClashApiChanged::class.java.simpleName -> ReloadReason.ClashApiChanged
            else -> ReloadReason.CoreConfigChanged
        }
    }

    enum class State(
        val canStop: Boolean = false,
        val started: Boolean = false,
        val connected: Boolean = false,
    ) {
        /**
         * Idle state is only used by UI and will never be returned by BaseService.
         */
        Idle, Connecting(true, true, false), Connected(true, true, true), Stopping, Stopped,
    }

    interface ExpectedException

    class Data internal constructor(private val service: Interface) {
        @Volatile var state = State.Stopped
        var proxy: ProxyInstance? = null
        var notification: ServiceNotification? = null

        val receiver = broadcastReceiver { ctx, intent ->
            when (intent.action) {
                Intent.ACTION_SHUTDOWN -> service.persistStats()
                Action.RELOAD -> service.reload(reloadReasonFrom(intent))
                // Action.SWITCH_WAKE_LOCK -> runOnDefaultDispatcher { service.switchWakeLock() }
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        val activeProxy = proxy?.takeIf { it.isInitialized() }
                        if (SagerNet.power.isDeviceIdleMode) {
                            activeProxy?.box?.sleep()
                        } else {
                            activeProxy?.box?.wake()
                            if (DataStore.wakeResetConnections) {
                                serviceScope.launch(Dispatchers.IO) {
                                    runCatching { Libcore.resetAllConnections(true) }.onFailure { Logs.w(it) }
                                }
                            }
                        }
                    }
                }

                Action.RESET_UPSTREAM_CONNECTIONS -> runOnDefaultDispatcher {
                    Libcore.resetAllConnections(true)
                    runOnMainDispatcher {
                        Util.collapseStatusBar(ctx)
                        Toast.makeText(ctx, "Reset upstream connections done", Toast.LENGTH_SHORT)
                            .show()
                    }
                }

                else -> service.stopRunner()
            }
        }
        var closeReceiverRegistered = false

        val binder = Binder(this)
        val selectorMutex = Mutex()
        internal val selectorCoordinator = SelectorSwitchCoordinator(selectorMutex)
        var connectingJob: Job? = null
        private val serviceJob = SupervisorJob()
        val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)
        @Volatile var generation = 0L
        @Volatile
        var pendingRestart = false
        @Volatile
        internal var handover: NetworkHandover? = null

        // Serialize withdrawal with a network callback that already passed its
        // owner check. A destroyed service must never clear a successor's cache.
        internal fun withdrawNetwork() = synchronized(this) {
            handover = null
            if (DataStore.baseService === service) SagerNet.underlyingNetwork = null
        }

        internal fun currentSelectorSnapshot(): SelectorRuntimeSnapshot? {
            val currentProxy = proxy ?: return null
            val connectingOrConnected = state == State.Connecting || state == State.Connected
            val connectedAndInitialized = state == State.Connected && currentProxy.isInitialized()
            if (!currentProxy.isInitialized()) {
                return SelectorRuntimeSnapshot(
                    isConnectingOrConnected = connectingOrConnected,
                    isConnectedAndInitialized = false,
                    activeProfileId = currentProxy.activeProfileId,
                    runningSelectorGroupId = -1L,
                    profileTagMap = emptyMap(),
                    tagToProfileId = emptyMap(),
                    profileConfigDigests = emptyMap(),
                    selectorGroupMetaDigest = "",
                )
            }
            val cfg = currentProxy.config
            return SelectorRuntimeSnapshot(
                isConnectingOrConnected = connectingOrConnected,
                isConnectedAndInitialized = connectedAndInitialized,
                activeProfileId = currentProxy.activeProfileId,
                runningSelectorGroupId = cfg.selectorGroupId,
                profileTagMap = cfg.profileTagMap,
                tagToProfileId = cfg.tagToProfileId,
                profileConfigDigests = cfg.profileConfigDigests,
                rootCustomProfileId = cfg.rootCustomProfileId,
                selectorGroupMetaDigest = cfg.selectorGroupMetaDigest,
            )
        }

        internal suspend fun applySelectorSelection(
            expectedProxy: ProxyInstance,
            liveId: Long,
            title: String,
        ) {
            if (proxy !== expectedProxy) return
            expectedProxy.looper?.selectMain(liveId)
            expectedProxy.activeProfileId = liveId
            DataStore.selectedProxy = liveId
            DataStore.currentProfile = liveId
            expectedProxy.displayProfileName = title
            notification?.postNotificationTitle(title)
            binder.broadcast { b ->
                b.cbSelectorUpdate(liveId)
            }
        }

        fun close() {
            serviceJob.cancel()
        }

        fun changeState(s: State, msg: String? = null) {
            if (state == s && msg == null) return
            state = s
            DataStore.serviceState = s
            binder.stateChanged(s, msg)
        }
    }

    class Binder(private var data: Data? = null) : ISagerNetService.Stub(), CoroutineScope,
        AutoCloseable {
        val callbackIdMap = ConcurrentHashMap<IBinder, Int>()

        private val callbacks = object : RemoteCallbackList<ISagerNetServiceCallback>() {
            override fun onCallbackDied(callback: ISagerNetServiceCallback?, cookie: Any?) {
                super.onCallbackDied(callback, cookie)
                callback?.asBinder()?.let { callbackIdMap.remove(it) }
            }
        }

        override val coroutineContext = Dispatchers.Main.immediate + Job()

        override fun getState(): Int = (DataStore.baseService?.data?.state ?: data?.state ?: State.Idle).ordinal
        override fun getProfileName(): String = data?.proxy?.displayProfileName ?: "Idle"

        override fun registerCallback(cb: ISagerNetServiceCallback, id: Int) {
            if (id == SagerConnection.CONNECTION_ID_RESTART_BG) {
                if (getState() == State.Stopped.ordinal) Runtime.getRuntime().exit(0)
                return
            }
            val binder = cb.asBinder()
            if (callbackIdMap.put(binder, id) == null) {
                callbacks.register(cb)
            }
        }

        private val broadcastMutex = Mutex()

        suspend fun broadcast(work: (ISagerNetServiceCallback) -> Unit) {
            broadcastMutex.withLock {
                val count = callbacks.beginBroadcast()
                try {
                    repeat(count) {
                        try {
                            work(callbacks.getBroadcastItem(it))
                        } catch (_: RemoteException) {
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    callbacks.finishBroadcast()
                }
            }
        }

        override fun unregisterCallback(cb: ISagerNetServiceCallback) {
            callbackIdMap.remove(cb.asBinder())
            callbacks.unregister(cb)
        }

        override fun urlTest(): Int {
            val proxy = data?.proxy
            if (proxy == null || !proxy.isInitialized()) {
                error("core not started")
            }
            try {
                val timeout = proxy.config.testBudget(proxy.activeProfileId, 3000)
                return Libcore.urlTest(proxy.box, DataStore.connectionTestURL, timeout)
            } catch (e: Exception) {
                error(Protocols.sanitizeErrorMessage(e.readableMessage))
            }
        }

        override fun resetTrafficStats(groupId: Long) {
            data?.proxy?.resetGroupTraffic(groupId)
        }

        fun stateChanged(s: State, msg: String?) = launch {
            val profileName = profileName
            broadcast { it.stateChanged(s.ordinal, profileName, msg) }
        }

        fun missingPlugin(pluginName: String) = launch {
            val profileName = profileName
            broadcast { it.missingPlugin(profileName, pluginName) }
        }

        override fun close() {
            callbackIdMap.clear()
            callbacks.kill()
            cancel()
            data = null
        }
    }

    interface Interface {
        val data: Data
        val tag: String
        fun createNotification(profileName: String, notificationId: Int = ServiceNotification.MAIN_ID): ServiceNotification

        fun onBind(intent: Intent): IBinder? =
            if (intent.action == Action.SERVICE) data.binder else null

        fun reload(reason: ReloadReason = ReloadReason.CoreConfigChanged) {
            if (DataStore.selectedProxy == 0L) {
                stopRunner(false, (this as Context).getString(R.string.profile_empty))
                return
            }
            data.serviceScope.launch {
                val s = data.state
                val initialProxy = data.proxy
                Logs.d("reload($reason) state=$s active=${initialProxy?.activeProfileId ?: 0L} selected=${DataStore.selectedProxy}")
                if (!ReloadDecision.requiresFullRebuild(reason) && reason is ReloadReason.SelectorOnly) {
                    var targetProxyRef: ProxyInstance? = null
                    val outcome = data.selectorCoordinator.requestUiSwitch(
                        targetProfileId = reason.profileId,
                        readSnapshot = {
                            targetProxyRef = data.proxy
                            data.currentSelectorSnapshot()
                        },
                        loadTargetAndGroup = { profileId, groupId ->
                            withContext(Dispatchers.IO) {
                                val ent = SagerDatabase.proxyDao.getById(profileId)
                                val group = SagerDatabase.groupDao.getById(groupId)
                                ent to group
                            }
                        },
                        loadProfile = { profileId ->
                            withContext(Dispatchers.IO) {
                                SagerDatabase.proxyDao.getById(profileId)
                            }
                        },
                        selectCoreOutbound = { tag ->
                            val activeProxy = targetProxyRef
                            activeProxy != null && activeProxy === data.proxy && activeProxy.box.selectOutbound(tag)
                        },
                        querySelectedCoreTag = {
                            val activeProxy = targetProxyRef
                            if (activeProxy != null && activeProxy === data.proxy) {
                                activeProxy.box.selectedOutboundTag()
                            } else {
                                ""
                            }
                        },
                        generateTitle = { ent ->
                            withContext(Dispatchers.IO) {
                                ServiceNotification.genTitle(ent)
                            }
                        },
                        commitSelection = { liveId, newTitle ->
                            val activeProxy = targetProxyRef
                            if (activeProxy != null) {
                                data.applySelectorSelection(activeProxy, liveId, newTitle)
                            }
                        },
                        computeTargetDigest = { entity, group ->
                            withContext(Dispatchers.IO) {
                                io.nekohasekai.sagernet.fmt.computeLiveProfileConfigDigestFromDb(entity, group)
                            }
                        },
                    )
                    when (outcome) {
                        is SelectorSwitchOutcome.SkippedAlreadyActive -> {
                            Logs.d("Skip redundant SelectorOnly reload for already active profile ${reason.profileId}")
                            return@launch
                        }
                        is SelectorSwitchOutcome.FastSwitched -> {
                            return@launch
                        }
                        is SelectorSwitchOutcome.RequiresFullReload -> {
                            Logs.d("SelectorOnly falling back to full reload for profile ${reason.profileId}")
                        }
                    }
                }
                val currentState = data.state
                when {
                    currentState == State.Stopped -> startRunner()
                    currentState == State.Stopping -> data.pendingRestart = true
                    currentState.canStop -> stopRunner(true)
                    else -> Logs.w("Illegal state $currentState when invoking use")
                }
            }
        }

        suspend fun startProcesses() {
            data.proxy!!.launch()
        }

        fun startRunner() {
            this as Context
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(Intent(this, javaClass))
            else startService(Intent(this, javaClass))
        }

        fun killProcesses() {
            runCatching { data.proxy?.close() }.onFailure { Logs.w(it) }
            wakeLock?.apply {
                if (isHeld) release()
                wakeLock = null
            }
            runBlocking {
                DefaultNetworkListener.stop(this@Interface)
            }
        }

        fun onDestroyPlatformCleanup() {}

        fun onDestroyPlatformAsyncCleanup() {}

        fun onDestroyCleanup() {
            data.withdrawNetwork()
            if (DataStore.baseService === this) {
                DataStore.baseService = null
            }
            if (DataStore.vpnService === this) {
                DataStore.vpnService = null
            }
            runCatching { onDestroyPlatformCleanup() }.onFailure { Logs.w(it) }
            data.connectingJob?.cancel()
            data.connectingJob = null
            data.notification?.destroy()
            data.notification = null
            if (data.closeReceiverRegistered) {
                runCatching { (this as Context).unregisterReceiver(data.receiver) }
                data.closeReceiverRegistered = false
            }
            val proxyToClose = data.proxy
            data.proxy = null
            val wakeLockToRelease = wakeLock
            wakeLock = null
            data.state = State.Stopped
            if (DataStore.baseService == null) DataStore.serviceState = State.Stopped
            data.close()
            data.binder.close()
            val serviceInterface = this
            // Android calls onDestroy and onStartCommand on the same :bg main thread.
            // Publish the cleanup before returning so another service cannot read old
            // traffic totals while this session is still settling on IO.
            val cleanup = serviceTeardown.track()
            runOnIoDispatcher {
                cleanup.finish {
                    runCatching { proxyToClose?.close() }.onFailure { Logs.w(it) }
                    runCatching { serviceInterface.onDestroyPlatformAsyncCleanup() }.onFailure { Logs.w(it) }
                    runCatching {
                        wakeLockToRelease?.apply {
                            if (isHeld) release()
                        }
                    }.onFailure { Logs.w(it) }
                    runCatching { DefaultNetworkListener.stop(serviceInterface) }.onFailure { Logs.w(it) }
                }
            }
        }

        fun stopRunner(restart: Boolean = false, msg: String? = null) {
            if (data.state == State.Stopping) {
                // WHY: Honor explicit user Stop (`restart = false`) even if a reload had previously
                // set `pendingRestart = true`.
                data.pendingRestart = restart
                return
            }
            data.pendingRestart = restart
            data.notification?.destroy()
            data.notification = null
            this as Service

            data.changeState(State.Stopping)
            data.generation++
            data.withdrawNetwork()

            data.serviceScope.launch {
                data.connectingJob?.cancelAndJoin() // ensure stop connecting first
                // run blocking teardown off the main thread
                withContext(Dispatchers.IO) {
                    runCatching { killProcesses() }.onFailure { Logs.w(it) }
                }
                if (DataStore.vpnService === this@Interface) DataStore.vpnService = null
                val data = data
                if (data.closeReceiverRegistered) {
                    unregisterReceiver(data.receiver)
                    data.closeReceiverRegistered = false
                }
                data.proxy = null
                // Destroy any temporary foreground notification created while State.Stopping.
                data.notification?.destroy()
                data.notification = null

                val shouldRestart = data.pendingRestart
                data.pendingRestart = false
                // change the state
                if (DataStore.baseService === this@Interface) DataStore.baseService = null
                data.changeState(State.Stopped, msg)
                // stop the service if nothing has bound to it
                if (shouldRestart) startRunner() else {
                    stopSelf()
                }
            }
        }

        fun persistStats() {
            val activeProxy = data.proxy ?: return
            runCatching {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(2000L) {
                        activeProxy.persistTrafficNow()
                    }
                }
            }.onFailure { Logs.w(it) }
        }

        suspend fun preInit() {
            val session = data.generation
            val proxy = checkNotNull(data.proxy)
            data.withdrawNetwork()
            val handover = NetworkHandover { epoch ->
                data.serviceScope.launch(Dispatchers.IO) {
                    if (DataStore.baseService !== this@Interface || data.generation != session ||
                        data.state != State.Connected || data.proxy !== proxy ||
                        !DataStore.networkChangeResetConnections
                    ) return@launch
                    runCatching {
                        val applied = proxy.box.recoverNetworkChange(epoch)
                        Logs.d("Network recovery: epoch=$epoch applied=$applied")
                    }.onFailure { Logs.w(it) }
                }
            }
            data.handover = handover
            DefaultNetworkListener.startWithLink(this) { snapshot ->
                val network = snapshot?.network
                val link = snapshot?.link
                val identity = network?.let {
                    NetworkIdentity(
                        if (Build.VERSION.SDK_INT >= 23) it.networkHandle else it.hashCode().toLong(),
                        link?.interfaceName.orEmpty(),
                        link?.linkAddresses.orEmpty().mapNotNull { address ->
                            address.address?.hostAddress
                        }.toSet(),
                    )
                }
                // Validation can lag behind a route change and private networks
                // may never validate. Gate only recovery, never VPN establishment.
                val routed = link?.routes?.any { it.isDefaultRoute } == true
                // Pre-O lacks a guaranteed initial link snapshot. Preserve its
                // address-based fallback when route details are unavailable.
                val legacyLink = Build.VERSION.SDK_INT < 26 && link?.routes.isNullOrEmpty()
                synchronized(data) {
                    if (DataStore.baseService !== this || data.generation != session ||
                        data.handover !== handover || !data.state.started
                    ) return@startWithLink
                    handover.observe(identity, routed || legacyLink)
                    SagerNet.underlyingNetwork = network
                }
                if (this is VpnService) updateUnderlyingNetwork()
                handover.onPublished()
                if (snapshot == null) {
                    Logs.d("Network lost")
                } else {
                    Logs.d("Network available: link=${link != null} route=$routed validated=${snapshot.validated}")
                }
            }
        }

        var wakeLock: PowerManager.WakeLock?
        fun acquireWakeLock()

        suspend fun lateInit() {
            wakeLock?.apply {
                if (isHeld) release()
                wakeLock = null
            }

            if (DataStore.acquireWakeLock) {
                acquireWakeLock()
                data.notification?.postNotificationWakeLockStatus(true)
            } else {
                data.notification?.postNotificationWakeLockStatus(false)
            }
        }

        fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            val owner = DataStore.baseService
            if (owner != null && owner !== this) {
                // Both service classes run on the same :bg main thread.
                createNotification("", ServiceNotification.REJECTED_ID).apply {
                    showImmediate()
                    destroy()
                }
                (this as Service).stopSelf(startId)
                return Service.START_NOT_STICKY
            }
            DataStore.baseService = this

            val data = data
            if (data.state != State.Stopped) {
                // WHY: If `startForegroundService()` was called while `State.Stopping` had already
                // destroyed the previous notification, we MUST call `startForeground()` synchronously
                // before returning so Android 8+ never throws `ForegroundServiceDidNotStartInTimeException`.
                if (data.notification == null) {
                    data.notification = createNotification("").apply { showImmediate() }
                } else {
                    data.notification?.showImmediate()
                }
                if (data.state == State.Stopping) {
                    data.pendingRestart = true
                }
                return Service.START_NOT_STICKY
            }
            this as Context
            // WHY: Satisfy Android 8+/14+ startForeground() synchronously with a lightweight
            // placeholder BEFORE touching Room / SQLite so slow DB I/O on :bg can never trigger
            // ForegroundServiceDidNotStartInTimeException or ANR on the main thread.
            data.notification?.destroy()
            data.notification = createNotification(getString(R.string.app_name)).apply {
                showImmediate()
            }

            if (!data.closeReceiverRegistered) {
                val filter = IntentFilter().apply {
                    addAction(Action.RELOAD)
                    addAction(Intent.ACTION_SHUTDOWN)
                    addAction(Action.CLOSE)
                    // addAction(Action.SWITCH_WAKE_LOCK)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    }
                    addAction(Action.RESET_UPSTREAM_CONNECTIONS)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(
                        data.receiver,
                        filter,
                        "$packageName.SERVICE",
                        null,
                        Context.RECEIVER_EXPORTED
                    )
                } else {
                    registerReceiver(
                        data.receiver,
                        filter,
                        "$packageName.SERVICE",
                        null
                    )
                }
                data.closeReceiverRegistered = true
            }

            data.changeState(State.Connecting)
            val startGeneration = ++data.generation
            val connectingJob = data.serviceScope.launch(start = CoroutineStart.LAZY) {
                try {
                    check(serviceTeardown.awaitIdle()) { getString(R.string.service_previous_session_stopping) }
                    val profile = withContext(Dispatchers.IO) {
                        BootReceiver.enabled = DataStore.persistAcrossReboot
                        SagerDatabase.proxyDao.getById(DataStore.selectedProxy)
                    }
                    if (profile == null) { // gracefully shutdown: https://stackoverflow.com/q/47337857/2245107
                        stopRunner(false, getString(R.string.profile_empty))
                        return@launch
                    }
                    if (startGeneration != data.generation || data.state != State.Connecting) {
                        throw CancellationException("stale service start")
                    }

                    val proxy = ProxyInstance(profile, this@Interface)
                    data.proxy = proxy
                    val title = withContext(Dispatchers.IO) {
                        ServiceNotification.genTitle(profile)
                    }
                    data.notification?.postNotificationTitle(title)

                    Executable.killAll()    // clean up old processes
                    preInit()
                    proxy.init()
                    data.handover?.attachCore(proxy.box::markNetworkChange)
                    DataStore.currentProfile = profile.id

                    proxy.processes = GuardedProcessPool {
                        Logs.w(it)
                        if (startGeneration == data.generation && data.proxy === proxy) {
                            stopRunner(false, Protocols.sanitizeErrorMessage(it.readableMessage))
                        }
                    }

                    startProcesses()
                    if (startGeneration != data.generation || data.state != State.Connecting) {
                        throw CancellationException("stale service start")
                    }
                    data.changeState(State.Connected)
                    data.handover?.onConnected()

                    lateInit()
                } catch (_: CancellationException) { // if the job was cancelled, it is canceller's responsibility to call stopRunner
                } catch (_: UnknownHostException) {
                    stopRunner(false, getString(R.string.invalid_server))
                } catch (e: PluginManager.PluginNotFoundException) {
                    Toast.makeText(this@Interface, e.readableMessage, Toast.LENGTH_SHORT).show()
                    Logs.w(e)
                    data.binder.missingPlugin(e.plugin)
                    stopRunner(false, null)
                } catch (exc: Throwable) {
                    val sanitized = Protocols.sanitizeErrorMessage(exc.readableMessage)
                    if (exc.javaClass.name.endsWith("proxyerror")) {
                        // error from golang
                        Logs.w(sanitized)
                    } else {
                        Logs.w(exc)
                    }
                    stopRunner(
                        false, "${getString(R.string.service_failed)}: $sanitized"
                    )
                } finally {
                    if (data.connectingJob === coroutineContext[Job]) data.connectingJob = null
                }
            }
            data.connectingJob = connectingJob
            connectingJob.start()
            return Service.START_NOT_STICKY
        }
    }

}
