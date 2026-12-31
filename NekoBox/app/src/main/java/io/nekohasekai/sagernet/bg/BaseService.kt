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
import io.nekohasekai.sagernet.database.preference.PublicDatabase
import io.nekohasekai.sagernet.fmt.resolveChainHops
import moe.matsuri.nb4a.proxy.config.ConfigBean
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
import java.util.concurrent.atomic.AtomicLong

class BaseService {

    companion object {
        private const val EXTRA_REASON = "reload_reason"
        private val serviceTeardown = ServiceTeardownBarrier()
        private const val EXTRA_PROFILE_ID = "reload_profile_id"
        private const val NETWORK_RESET_DEBOUNCE_MS = 500L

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
        @Volatile var proxy: ProxyInstance? = null
        @Volatile var notification: ServiceNotification? = null

        val receiver = broadcastReceiver { ctx, intent ->
            when (intent.action) {
                Intent.ACTION_SHUTDOWN -> service.persistStats()
                Action.RELOAD -> service.reload(reloadReasonFrom(intent))
                // Action.SWITCH_WAKE_LOCK -> runOnDefaultDispatcher { service.switchWakeLock() }
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        serviceScope.launch(Dispatchers.IO) {
                            dozeMutex.withLock {
                                val activeProxy = proxy?.takeIf { it.isInitialized() } ?: return@withLock
                                val idle = SagerNet.power.isDeviceIdleMode
                                if (idle) {
                                    runCatching { activeProxy.box.sleep() }.onFailure { Logs.w(it) }
                                } else {
                                    runCatching { activeProxy.box.wake() }.onFailure { Logs.w(it) }
                                    if (DataStore.wakeResetConnections) {
                                        runCatching { Libcore.resetAllConnections(true) }.onFailure { Logs.w(it) }
                                    }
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
        val dozeMutex = Mutex()
        val selectorMutex = Mutex()
        internal val selectorCoordinator = SelectorSwitchCoordinator(selectorMutex)
        @Volatile var connectingJob: Job? = null
        private val serviceJob = SupervisorJob()
        val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)
        @Volatile var generation = 0L
        @Volatile
        var pendingRestart = false
        @Volatile
        var stoppingForShutdown = false
        @Volatile
        var pendingReloadProfileId = 0L
        val uiSwitchSeq = AtomicLong(0L)
        @Volatile
        internal var lastConnectedNetwork: NetworkIdentity? = null
        @Volatile
        internal var hadNetworkLoss = false
        @Volatile
        internal var lastNetworkResetAtMs = 0L
        @Volatile
        internal var pendingNetworkResetJob: Job? = null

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
            updateSelectedProxy: Boolean = true,
            allowCommit: () -> Boolean = { true },
        ) {
            if (proxy !== expectedProxy || !allowCommit()) return
            withContext(Dispatchers.IO) {
                if (proxy !== expectedProxy || !allowCommit()) return@withContext
                if (updateSelectedProxy) {
                    DataStore.selectedProxy = liveId
                }
                DataStore.currentProfile = liveId
            }
            withContext(Dispatchers.Main.immediate) {
                if (proxy !== expectedProxy || !allowCommit()) return@withContext
                expectedProxy.looper?.selectMain(liveId)
                expectedProxy.activeProfileId = liveId
                expectedProxy.displayProfileName = title
                notification?.postNotificationTitle(title)
                if (updateSelectedProxy) {
                    binder.broadcast { b ->
                        b.cbSelectorUpdate(liveId)
                    }
                }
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
                val timeout = proxy.config.testBudget(proxy.activeProfileId, 8000)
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
        fun canRestartInPlace(): Boolean = true

        fun onBind(intent: Intent): IBinder? =
            if (intent.action == Action.SERVICE) data.binder else null

        fun reload(reason: ReloadReason = ReloadReason.CoreConfigChanged) {
            if (shouldIgnoreReload(data.state, data.stoppingForShutdown)) {
                Logs.d("Ignore reload($reason) in state=${data.state} stoppingForShutdown=${data.stoppingForShutdown}")
                return
            }
            val requestedProfileId = (reason as? ReloadReason.SelectorOnly)?.profileId?.takeIf { it > 0L } ?: 0L
            val requestSeq = data.uiSwitchSeq.incrementAndGet()
            if (requestedProfileId > 0L) {
                data.pendingReloadProfileId = requestedProfileId
            }
            data.serviceScope.launch {
                if (shouldIgnoreReload(data.state, data.stoppingForShutdown)) {
                    return@launch
                }
                val selectedInStore = withContext(Dispatchers.IO) { DataStore.selectedProxy }
                if (shouldIgnoreReload(data.state, data.stoppingForShutdown)) {
                    return@launch
                }
                if (requestedProfileId == 0L && selectedInStore == 0L) {
                    stopRunner(false, (this@Interface as Context).getString(R.string.profile_empty))
                    return@launch
                }
                val s = data.state
                val initialProxy = data.proxy
                val initialGeneration = data.generation
                Logs.d("reload($reason) state=$s active=${initialProxy?.activeProfileId ?: 0L} selected=$selectedInStore")
                if (!ReloadDecision.requiresFullRebuild(reason) && reason is ReloadReason.SelectorOnly) {
                    var targetProxyRef: ProxyInstance? = null
                    val outcome = data.selectorCoordinator.requestUiSwitch(
                        targetProfileId = reason.profileId,
                        isLatest = { requestSeq == data.uiSwitchSeq.get() },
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
                            withContext(Dispatchers.IO) {
                                val activeProxy = targetProxyRef
                                requestSeq == data.uiSwitchSeq.get() && activeProxy != null &&
                                    activeProxy === data.proxy && activeProxy.box.selectOutbound(tag)
                            }
                        },
                        querySelectedCoreTag = {
                            withContext(Dispatchers.IO) {
                                val activeProxy = targetProxyRef
                                if (activeProxy != null && activeProxy === data.proxy) {
                                    activeProxy.box.selectedOutboundTag()
                                } else {
                                    ""
                                }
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
                                val stillLatest = requestSeq == data.uiSwitchSeq.get()
                                data.applySelectorSelection(
                                    expectedProxy = activeProxy,
                                    liveId = liveId,
                                    title = newTitle,
                                    updateSelectedProxy = stillLatest,
                                    allowCommit = { requestSeq == data.uiSwitchSeq.get() },
                                )
                            }
                        },
                        computeTargetDigest = { entity, group ->
                            withContext(Dispatchers.IO) {
                                io.nekohasekai.sagernet.fmt.computeLiveProfileConfigDigestFromDb(entity, group)
                            }
                        },
                    )
                    when (outcome) {
                        SelectorSwitchOutcome.Superseded -> return@launch
                        is SelectorSwitchOutcome.SkippedAlreadyActive -> {
                            if (requestSeq == data.uiSwitchSeq.get() && data.pendingReloadProfileId == reason.profileId) {
                                data.pendingReloadProfileId = 0L
                            }
                            Logs.d("Skip redundant SelectorOnly reload for already active profile ${reason.profileId}")
                            return@launch
                        }
                        is SelectorSwitchOutcome.FastSwitched -> {
                            if (requestSeq == data.uiSwitchSeq.get() && data.pendingReloadProfileId == reason.profileId) {
                                data.pendingReloadProfileId = 0L
                            }
                            return@launch
                        }
                        is SelectorSwitchOutcome.RequiresFullReload -> {
                            if (requestSeq != data.uiSwitchSeq.get()) {
                                Logs.d("Drop superseded SelectorOnly reload for profile ${reason.profileId}")
                                return@launch
                            }
                            val active = data.proxy
                            if (s == State.Connected && (initialProxy !== active ||
                                initialGeneration != data.generation || data.state != State.Connected)
                            ) return@launch
                            if (data.state == State.Connected && active != null &&
                                !preflightSelectorRestart(active, reason.profileId, requestSeq)
                            ) return@launch
                            Logs.d("SelectorOnly falling back to full reload for profile ${reason.profileId}")
                        }
                    }
                }
                if (requestSeq != data.uiSwitchSeq.get()) {
                    return@launch
                }
                val currentState = data.state
                if (shouldIgnoreReload(currentState, data.stoppingForShutdown)) {
                    return@launch
                }
                when {
                    currentState == State.Stopping -> data.pendingRestart = true
                    currentState.canStop -> stopRunner(true)
                    else -> Logs.w("Illegal state $currentState when invoking use")
                }
            }
        }

        // Do not allocate a second native core or stop A to discover that B no longer exists.
        // Reuse the builder's chain semantics, including its full-custom-config root exception.
        private suspend fun preflightSelectorRestart(active: ProxyInstance, requested: Long, seq: Long): Boolean {
            val generation = data.generation
            val activeId = active.activeProfileId
            var missingChainErr: io.nekohasekai.sagernet.fmt.MissingChainProxyException? = null
            fun current() = data.generation == generation && data.state == State.Connected &&
                data.proxy === active && active.activeProfileId == activeId &&
                data.uiSwitchSeq.get() == seq && !data.stoppingForShutdown
            return permitSelectorRestart(::current, inspect = {
                withContext(Dispatchers.IO) {
                    SagerDatabase.instance.runInTransaction<SelectorTargetCheck> {
                        checkSelectorTarget({ SagerDatabase.proxyDao.getById(requested) }) { target ->
                            val bean = target.requireBean()
                            if (bean is ConfigBean && bean.type == 0) {
                                check(!bean.config.isNullOrBlank())
                            } else {
                                val group = SagerDatabase.groupDao.getById(target.groupId)
                                try {
                                    resolveChainHops(
                                        root = target,
                                        lookupEntities = { ids -> SagerDatabase.proxyDao.getEntities(ids).associateBy { it.id } },
                                        frontProxyId = group?.frontProxy ?: -1L,
                                        landingProxyId = group?.landingProxy ?: -1L,
                                        ownerGroupName = group?.displayName().orEmpty(),
                                        onWarning = {}, // only report the category, not user-defined node names
                                    )
                                } catch (e: io.nekohasekai.sagernet.fmt.MissingChainProxyException) {
                                    missingChainErr = e
                                    throw e
                                }
                            }
                        }
                    }
                }
            }, keepActive = { problem ->
                if (data.pendingReloadProfileId == requested) data.pendingReloadProfileId = 0L
                val repaired = try {
                    withContext(Dispatchers.IO) {
                        PublicDatabase.instance.runInTransaction<Boolean> {
                            current() && repairRejectedSelection(requested, activeId, DataStore.selectedProxy) {
                                DataStore.selectedProxy = it
                            }
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    Logs.w("Unable to restore selection after rejected switch")
                    false
                }
                if (current() && repaired) {
                    data.binder.broadcast { it.cbSelectorUpdate(activeId) }
                    if (current()) {
                        val ctx = this@Interface as Context
                        val capturedMissing = missingChainErr
                        Logs.w("Rejected SelectorOnly before restart: profile=$requested check=$problem missing=${capturedMissing?.kind}:${capturedMissing?.missingProxyId}")
                        if (capturedMissing != null) {
                            val detail = formatMissingChainProxyDetail(ctx, capturedMissing)
                            Toast.makeText(
                                ctx,
                                ctx.getString(R.string.selector_switch_blocked_prefix, detail),
                                Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            val message = if (problem == SelectorTargetCheck.MISSING) R.string.profile_empty
                                else R.string.selector_target_not_ready
                            Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            })
        }

        suspend fun startProcesses() {
            data.proxy!!.launch()
        }

        fun startRunner() {
            this as Context
            val targetClass = SagerConnection.serviceClass
            if (targetClass == VpnService::class.java && android.net.VpnService.prepare(this) != null) {
                data.pendingRestart = false
                data.stoppingForShutdown = false
                data.pendingReloadProfileId = 0L
                data.changeState(State.Stopped)
                runCatching {
                    startActivity(
                        Intent(this, io.nekohasekai.sagernet.ui.VpnRequestActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure {
                    Logs.w("Failed to launch VpnRequestActivity from service runner", it)
                }
                if (this is Service) {
                    stopSelf()
                }
                return
            }
            try {
                val intent = Intent(this, targetClass)
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent)
                else startService(intent)
                if (targetClass != javaClass && this is Service) {
                    stopSelf()
                }
            } catch (e: Exception) {
                Logs.w("Failed to start service runner", e)
                data.pendingRestart = false
                data.stoppingForShutdown = false
                data.pendingReloadProfileId = 0L
                data.changeState(State.Stopped, Protocols.sanitizeErrorMessage(e.readableMessage))
                if (this is Service) {
                    stopSelf()
                }
            }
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
            SagerNet.underlyingNetwork = null
            upstreamInterfaceName = null
            lastConnectedInterfaceName = null
            data.lastConnectedNetwork = null
            data.hadNetworkLoss = false
            data.lastNetworkResetAtMs = 0L
            data.pendingNetworkResetJob?.cancel()
            data.pendingNetworkResetJob = null
        }

        fun onDestroyPlatformCleanup() {}

        fun onDestroyPlatformAsyncCleanup() {}

        fun onDestroyCleanup() {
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
            SagerNet.underlyingNetwork = null
            upstreamInterfaceName = null
            lastConnectedInterfaceName = null
            data.lastConnectedNetwork = null
            data.hadNetworkLoss = false
            data.lastNetworkResetAtMs = 0L
            data.pendingNetworkResetJob?.cancel()
            data.pendingNetworkResetJob = null
            data.pendingRestart = false
            data.stoppingForShutdown = false
            data.pendingReloadProfileId = 0L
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
                runCatching { proxyToClose?.cancelPendingStartup() }.onFailure { Logs.w(it) }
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
                data.stoppingForShutdown = !restart
                if (!restart) {
                    data.pendingReloadProfileId = 0L
                }
                return
            }
            data.pendingRestart = restart
            data.stoppingForShutdown = !restart
            if (!restart) {
                data.notification?.destroy()
                data.notification = null
            }
            this as Service

            data.changeState(State.Stopping)
            data.generation++

            data.serviceScope.launch {
                val connecting = data.connectingJob
                val proxyToAbort = data.proxy
                if (connecting?.isActive == true && proxyToAbort != null) {
                    withContext(Dispatchers.IO) {
                        runCatching { proxyToAbort.cancelPendingStartup() }.onFailure { Logs.w(it) }
                    }
                }
                connecting?.cancelAndJoin() // ensure stop connecting first
                // run blocking teardown off the main thread
                withContext(Dispatchers.IO) {
                    runCatching { killProcesses() }.onFailure { Logs.w(it) }
                }
                DataStore.vpnService = null
                val data = data
                data.proxy = null

                var shouldRestart = data.pendingRestart
                data.pendingRestart = false
                if (shouldRestart && canRestartInPlace()) {
                    // WHY: Keep the active foreground Service & notification intact during reloads
                    // instead of dropping foreground status and calling startForegroundService()
                    // from the background (which throws ForegroundServiceStartNotAllowedException
                    // on Android 12-15 / targetSdk 35).
                    DataStore.baseService = this@Interface
                    var foregroundReady = true
                    if (data.notification == null) {
                        val created = createNotification(getString(R.string.app_name))
                        if (created.showImmediate()) {
                            data.notification = created
                        } else {
                            created.destroy()
                            foregroundReady = false
                        }
                    } else {
                        data.notification?.postNotificationTitle(getString(R.string.app_name))
                    }
                    if (foregroundReady) {
                        data.stoppingForShutdown = false
                        ensureCloseReceiverRegistered()
                        launchConnectingJob()
                        return@launch
                    }
                    shouldRestart = false
                }

                if (data.closeReceiverRegistered) {
                    runCatching { unregisterReceiver(data.receiver) }
                    data.closeReceiverRegistered = false
                }
                // Destroy any foreground notification kept alive during a cancelled restart or State.Stopping.
                data.notification?.destroy()
                data.notification = null
                if (!shouldRestart) {
                    data.pendingReloadProfileId = 0L
                }
                data.stoppingForShutdown = false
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

        // networks
        var upstreamInterfaceName: String?
        var lastConnectedInterfaceName: String?

        suspend fun preInit() {
            SagerNet.underlyingNetwork = null
            upstreamInterfaceName = null
            lastConnectedInterfaceName = null
            data.lastConnectedNetwork = null
            data.hadNetworkLoss = false
            data.lastNetworkResetAtMs = 0L
            data.pendingNetworkResetJob?.cancel()
            data.pendingNetworkResetJob = null
            DefaultNetworkListener.start(this) { network ->
                val link = network?.let { SagerNet.connectivity.getLinkProperties(it) }
                if (network == null || link == null) {
                    if (data.lastConnectedNetwork != null || upstreamInterfaceName != null) {
                        data.hadNetworkLoss = true
                    }
                    Logs.d("Network lost (previous=${lastConnectedInterfaceName ?: upstreamInterfaceName})")
                    SagerNet.underlyingNetwork = null
                    upstreamInterfaceName = null
                    DataStore.vpnService?.updateUnderlyingNetwork()
                } else {
                    SagerNet.underlyingNetwork = network
                    DataStore.vpnService?.updateUnderlyingNetwork()
                    val newName = link.interfaceName.orEmpty()
                    upstreamInterfaceName = newName.takeIf { it.isNotEmpty() }
                    val handle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        network.networkHandle
                    } else {
                        network.hashCode().toLong()
                    }
                    val ipv6Disabled = DataStore.ipv6Mode == io.nekohasekai.sagernet.IPv6Mode.DISABLE
                    val addresses = filterStableLinkAddresses(
                        link.linkAddresses.mapNotNull { it.address },
                        ipv6Disabled = ipv6Disabled,
                    )
                    val currentIdentity = if (newName.isNotEmpty()) {
                        NetworkIdentity(handle, newName, addresses)
                    } else {
                        null
                    }
                    val previousIdentity = data.lastConnectedNetwork
                    val previousConnected = lastConnectedInterfaceName
                    val hadLoss = data.hadNetworkLoss
                    val isTransition = shouldResetConnectionsForNetworkTransition(
                        previousIdentity,
                        currentIdentity,
                        hadNetworkLoss = hadLoss,
                    ) || shouldResetConnectionsForInterfaceTransition(previousConnected, newName)
                    val canReset = DataStore.networkChangeResetConnections &&
                        (data.state == State.Connected ||
                            (data.state == State.Connecting && data.proxy?.isInitialized() == true))
                    if (!isTransition || canReset || !DataStore.networkChangeResetConnections) {
                        data.hadNetworkLoss = false
                        if (newName.isNotEmpty()) {
                            lastConnectedInterfaceName = newName
                            data.lastConnectedNetwork = currentIdentity
                        }
                    }
                    if (isTransition) {
                        Logs.d("Network available: $previousConnected -> $newName (hadLoss=$hadLoss, canReset=$canReset)")
                        if (canReset) {
                            val now = SystemClock.elapsedRealtime()
                            val delayMs = computeNetworkResetDelayMs(
                                hadLoss = hadLoss,
                                lastResetAtMs = data.lastNetworkResetAtMs,
                                nowMs = now,
                                debounceMs = NETWORK_RESET_DEBOUNCE_MS,
                            )
                            val capturedGeneration = data.generation
                            val capturedProxy = data.proxy
                            data.pendingNetworkResetJob?.cancel()
                            data.pendingNetworkResetJob = data.serviceScope.launch(Dispatchers.IO) {
                                if (delayMs > 0L) {
                                    delay(delayMs)
                                }
                                if (data.generation != capturedGeneration || data.proxy !== capturedProxy) {
                                    return@launch
                                }
                                if (data.state != State.Connected &&
                                    !(data.state == State.Connecting && capturedProxy?.isInitialized() == true)
                                ) {
                                    return@launch
                                }
                                data.lastNetworkResetAtMs = SystemClock.elapsedRealtime()
                                runCatching { Libcore.resetAllConnections(true) }.onFailure { Logs.w(it) }
                            }
                        }
                    }
                }
            }
            // Seed current physical network immediately so cold VPN establishment does not race
            // ahead of the first asynchronous NetworkCallback delivery.
            if (SagerNet.underlyingNetwork == null) {
                DefaultNetworkListener.currentPhysicalNetwork()?.let { net ->
                    if (SagerNet.underlyingNetwork == null) {
                        SagerNet.underlyingNetwork = net
                        DataStore.vpnService?.updateUnderlyingNetwork()
                    }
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

        private fun ensureCloseReceiverRegistered() {
            if (data.closeReceiverRegistered) return
            this as Context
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

        private fun launchConnectingJob() {
            this as Context
            data.changeState(State.Connecting)
            val startGeneration = ++data.generation
            fun ownsStartup() = ownsStartOutcome(startGeneration, data.generation,
                data.state == State.Connecting || data.state == State.Connected)
            val connectingJob = data.serviceScope.launch(start = CoroutineStart.LAZY) {
                try {
                    check(serviceTeardown.awaitIdle()) { getString(R.string.service_previous_session_stopping) }
                    val profile = withContext(Dispatchers.IO) {
                        BootReceiver.enabled = DataStore.persistAcrossReboot
                        val requestedId = data.pendingReloadProfileId.also {
                            if (it > 0L) data.pendingReloadProfileId = 0L
                        }
                        val targetId = if (requestedId > 0L) requestedId else DataStore.selectedProxy
                        if (requestedId > 0L && DataStore.selectedProxy != requestedId) {
                            DataStore.selectedProxy = requestedId
                        }
                        SagerDatabase.proxyDao.getById(targetId)
                    }
                    if (!ownsStartup()) return@launch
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
                    proxy.displayProfileName = title
                    data.notification?.postNotificationTitle(title)

                    // Run heavy startup I/O (proc scan, config build, bbolt/geosite load,
                    // Room writes, TUN establishment, and sing-box start) strictly off :bg main
                    // thread so network/binder/lifecycle callbacks are never starved.
                    withContext(Dispatchers.IO) {
                        Executable.killAll()    // clean up old processes
                        preInit()
                        if (startGeneration != data.generation || data.state != State.Connecting) {
                            throw CancellationException("stale service start")
                        }
                        proxy.init()
                        DataStore.currentProfile = profile.id

                        proxy.processes = GuardedProcessPool {
                            Logs.w(it)
                            if (startGeneration == data.generation && data.proxy === proxy) {
                                stopRunner(false, Protocols.sanitizeErrorMessage(it.readableMessage))
                            }
                        }

                        if (startGeneration != data.generation || data.state != State.Connecting) {
                            throw CancellationException("stale service start")
                        }
                        startProcesses()
                    }
                    if (startGeneration != data.generation || data.state != State.Connecting) {
                        throw CancellationException("stale service start")
                    }
                    data.changeState(State.Connected)

                    lateInit()
                } catch (_: CancellationException) { // if the job was cancelled, it is canceller's responsibility to call stopRunner
                } catch (_: UnknownHostException) {
                    if (!ownsStartup()) return@launch
                    stopRunner(false, getString(R.string.invalid_server))
                } catch (e: PluginManager.PluginNotFoundException) {
                    if (!ownsStartup()) return@launch
                    Toast.makeText(this@Interface, e.readableMessage, Toast.LENGTH_SHORT).show()
                    Logs.w(e)
                    data.binder.missingPlugin(e.plugin)
                    stopRunner(false, null)
                } catch (exc: Throwable) {
                    if (!ownsStartup()) return@launch
                    val sanitized = Protocols.sanitizeErrorMessage(exc.readableMessage)
                    val missingChain = findMissingChainProxyCause(exc)
                    val portInUse = if (missingChain == null) {
                        parsePortInUseDiagnostic(sanitized, DataStore.mixedPort)
                    } else {
                        null
                    }
                    if (exc.javaClass.name.endsWith("proxyerror")) {
                        // error from golang
                        Logs.w(sanitized)
                    } else {
                        Logs.w(exc)
                    }
                    val userMessage = when {
                        missingChain != null -> formatMissingChainProxyDetail(this@Interface, missingChain)
                        portInUse != null -> formatPortInUseDiagnostic(this@Interface, portInUse)
                        else -> "${getString(R.string.service_failed)}: $sanitized"
                    }
                    stopRunner(false, userMessage)
                } finally {
                    if (data.connectingJob === coroutineContext[Job]) data.connectingJob = null
                }
            }
            data.connectingJob = connectingJob
            connectingJob.start()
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
                val foregroundReady = if (data.notification == null) {
                    val created = createNotification("")
                    if (created.showImmediate()) {
                        data.notification = created
                        true
                    } else {
                        created.destroy()
                        false
                    }
                } else {
                    data.notification?.showImmediate() ?: false
                }
                if (data.state == State.Stopping) {
                    if (foregroundReady) {
                        data.stoppingForShutdown = false
                        data.pendingRestart = true
                    } else {
                        data.pendingRestart = false
                    }
                }
                return Service.START_NOT_STICKY
            }
            this as Context
            data.stoppingForShutdown = false
            // WHY: Satisfy Android 8+/14+ startForeground() synchronously with a lightweight
            // placeholder BEFORE touching Room / SQLite so slow DB I/O on :bg can never trigger
            // ForegroundServiceDidNotStartInTimeException or ANR on the main thread.
            data.notification?.destroy()
            val created = createNotification(getString(R.string.app_name))
            if (!created.showImmediate()) {
                created.destroy()
                data.notification = null
                data.pendingRestart = false
                data.pendingReloadProfileId = 0L
                if (DataStore.baseService === this) DataStore.baseService = null
                data.changeState(State.Stopped)
                (this as Service).stopSelf(startId)
                return Service.START_NOT_STICKY
            }
            data.notification = created

            ensureCloseReceiverRegistered()
            launchConnectingJob()
            return Service.START_NOT_STICKY
        }
    }

}

internal data class PortInUseDiagnostic(
    val kind: Kind,
    val port: String,
) {
    enum class Kind { MIXED, CLASH_API, GENERIC }
}

private val PORT_IN_USE_EXTRACT_REGEX = Regex("""(?::|\bport\s+)(\d{1,5})\b""")

internal fun parsePortInUseDiagnostic(
    rawMessage: String,
    defaultMixedPort: Int,
): PortInUseDiagnostic? {
    val lower = rawMessage.lowercase()
    if (!lower.contains("address already in use") && !lower.contains("eaddrinuse")) {
        return null
    }
    val port = PORT_IN_USE_EXTRACT_REGEX.findAll(rawMessage)
        .mapNotNull { it.groupValues.getOrNull(1) }
        .firstOrNull { candidate -> candidate.toIntOrNull()?.let { it in 1..65535 } == true }
        ?: defaultMixedPort.takeIf { it in 1..65535 }?.toString()
        ?: ""
    val kind = when {
        lower.contains("inbound/mixed") || lower.contains("[mixed-in]") -> PortInUseDiagnostic.Kind.MIXED
        lower.contains("clash") || lower.contains("external_controller") -> PortInUseDiagnostic.Kind.CLASH_API
        else -> PortInUseDiagnostic.Kind.GENERIC
    }
    return PortInUseDiagnostic(kind = kind, port = port)
}

internal fun findMissingChainProxyCause(error: Throwable): io.nekohasekai.sagernet.fmt.MissingChainProxyException? {
    var cursor: Throwable? = error
    val seen = HashSet<Throwable>()
    while (cursor != null && seen.add(cursor)) {
        if (cursor is io.nekohasekai.sagernet.fmt.MissingChainProxyException) {
            return cursor
        }
        cursor = cursor.cause
    }
    return null
}

internal fun formatMissingChainProxyDetail(
    context: Context,
    err: io.nekohasekai.sagernet.fmt.MissingChainProxyException,
    hideAddress: Boolean = DataStore.hideNodeAddress,
): String {
    val ownerName = if (hideAddress) {
        io.nekohasekai.sagernet.ipinfo.AddressRedactor.scrub(err.ownerDisplayName)
    } else {
        err.ownerDisplayName
    }
    val missingRef = io.nekohasekai.sagernet.database.ChainProxySnapshotStore.formatReference(
        err.missingProxyId,
        hideAddress,
    )
    return when (err.kind) {
        io.nekohasekai.sagernet.fmt.MissingChainProxyException.Kind.GROUP_FRONT ->
            context.getString(R.string.missing_group_front_proxy_detail, ownerName, missingRef)
        io.nekohasekai.sagernet.fmt.MissingChainProxyException.Kind.GROUP_LANDING ->
            context.getString(R.string.missing_group_landing_proxy_detail, ownerName, missingRef)
        io.nekohasekai.sagernet.fmt.MissingChainProxyException.Kind.CHAIN_HOP ->
            context.getString(R.string.missing_chain_hop_detail, ownerName, missingRef)
    }
}

internal fun formatPortInUseDiagnostic(
    context: Context,
    diag: PortInUseDiagnostic,
): String {
    val res = when (diag.kind) {
        PortInUseDiagnostic.Kind.MIXED -> R.string.port_in_use_mixed
        PortInUseDiagnostic.Kind.CLASH_API -> R.string.port_in_use_clash_api
        PortInUseDiagnostic.Kind.GENERIC -> R.string.port_in_use_generic
    }
    return context.getString(res, diag.port)
}

internal fun shouldIgnoreReload(
    state: BaseService.State,
    stoppingForShutdown: Boolean,
): Boolean = when (state) {
    BaseService.State.Stopped,
    BaseService.State.Idle -> true
    BaseService.State.Stopping -> stoppingForShutdown
    else -> false
}

internal fun computeNetworkResetDelayMs(
    hadLoss: Boolean,
    lastResetAtMs: Long,
    nowMs: Long,
    debounceMs: Long = 500L,
): Long {
    if (hadLoss || lastResetAtMs <= 0L) return 0L
    val elapsed = nowMs - lastResetAtMs
    return if (elapsed >= debounceMs) 0L else (debounceMs - elapsed).coerceAtLeast(1L)
}

