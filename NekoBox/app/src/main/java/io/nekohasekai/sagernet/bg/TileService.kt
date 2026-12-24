package io.nekohasekai.sagernet.bg

import android.graphics.drawable.Icon
import android.os.RemoteException
import android.service.quicksettings.Tile
import androidx.annotation.RequiresApi
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnIoDispatcher
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import android.service.quicksettings.TileService as BaseTileService

@RequiresApi(24)
class TileService : BaseTileService(), SagerConnection.Callback {
    private val iconIdle by lazy { Icon.createWithResource(this, R.drawable.ic_service_idle) }
    private val iconBusy by lazy { Icon.createWithResource(this, R.drawable.ic_service_busy) }
    private val iconConnected by lazy {
        Icon.createWithResource(this, R.drawable.ic_service_active)
    }
    private var tapPending = false
    private var isListening = false
    @Volatile
    private var currentServiceState: BaseService.State = BaseService.State.Idle
    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var selectorUpdateJob: Job? = null
    private var reconnectJob: Job? = null

    private val connection = SagerConnection(SagerConnection.CONNECTION_ID_TILE, listenForDeath = true)

    private fun scheduleReconnect() {
        if (!isListening || reconnectJob?.isActive == true) return
        reconnectJob = tileScope.launch {
            retryServiceBinding(
                isReady = { !isListening || connection.service != null },
                bind = {
                    if (isListening) {
                        connection.disconnect(this@TileService)
                        connection.connect(this@TileService, this@TileService)
                    }
                },
            )
        }
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        currentServiceState = state
        if (state != BaseService.State.Connected) {
            selectorUpdateJob?.cancel()
            selectorUpdateJob = null
        }
        updateTile(state, profileName)
    }

    override fun onServiceDisconnected() {
        selectorUpdateJob?.cancel()
        selectorUpdateJob = null
        currentServiceState = BaseService.State.Idle
        updateTile(BaseService.State.Idle, null)
        if (isListening) {
            scheduleReconnect()
        }
    }

    override fun onBinderDied() {
        onServiceDisconnected()
    }

    override fun onServiceConnected(service: ISagerNetService) {
        reconnectJob?.cancel()
        reconnectJob = null
        val stateOrdinal = try {
            service.state
        } catch (e: RemoteException) {
            Logs.w(e)
            return
        }
        val profileTitle = try {
            service.profileName
        } catch (e: RemoteException) {
            Logs.w(e)
            null
        }
        val state = BaseService.State.values().getOrNull(stateOrdinal) ?: BaseService.State.Idle
        currentServiceState = state
        updateTile(state, profileTitle)
        if (tapPending) {
            tapPending = false
            onClick()
        }
    }

    override fun cbSelectorUpdate(id: Long) {
        selectorUpdateJob?.cancel()
        val job = runOnIoDispatcher {
            val profile = SagerDatabase.proxyDao.getById(id) ?: return@runOnIoDispatcher
            val title = ServiceNotification.genTitle(profile)
            runOnMainDispatcher {
                if (connection.service != null && currentServiceState == BaseService.State.Connected) {
                    updateTile(BaseService.State.Connected, title)
                }
            }
        }
        selectorUpdateJob = job
    }

    override fun onStartListening() {
        super.onStartListening()
        isListening = true
        if (connection.needsRebind) connection.disconnect(this)
        connection.connect(this, this)
    }

    override fun onStopListening() {
        isListening = false
        tapPending = false
        reconnectJob?.cancel()
        reconnectJob = null
        selectorUpdateJob?.cancel()
        selectorUpdateJob = null
        currentServiceState = BaseService.State.Idle
        connection.disconnect(this)
        super.onStopListening()
    }

    override fun onDestroy() {
        isListening = false
        tapPending = false
        reconnectJob?.cancel()
        reconnectJob = null
        selectorUpdateJob?.cancel()
        selectorUpdateJob = null
        connection.disconnect(this)
        tileScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        if (isLocked) unlockAndRun(this::toggle) else toggle()
    }

    private fun updateTile(serviceState: BaseService.State, profileName: String?) {
        qsTile?.apply {
            label = null
            when (serviceState) {
                BaseService.State.Connecting -> {
                    icon = iconBusy
                    state = Tile.STATE_ACTIVE
                }

                BaseService.State.Connected -> {
                    icon = iconConnected
                    label = if (profileName != null && io.nekohasekai.sagernet.database.DataStore.hideNodeAddress) {
                        io.nekohasekai.sagernet.ipinfo.AddressRedactor.scrub(profileName)
                    } else {
                        profileName
                    }
                    state = Tile.STATE_ACTIVE
                }

                BaseService.State.Stopping -> {
                    icon = iconBusy
                    state = Tile.STATE_UNAVAILABLE
                }

                BaseService.State.Idle,
                BaseService.State.Stopped -> {
                    icon = iconIdle
                    state = Tile.STATE_INACTIVE
                }
            }
            label = label ?: getString(R.string.app_name)
            updateTile()
        }
    }

    private fun toggle() {
        if (connection.needsRebind) {
            tapPending = true
            connection.disconnect(this)
            connection.connect(this, this)
            return
        }
        val service = connection.service
        if (service == null) {
            tapPending = true
            if (!connection.isConnectionActive && reconnectJob?.isActive != true) {
                connection.connect(this, this)
            }
            return
        }
        val stateOrdinal = try {
            service.state
        } catch (e: RemoteException) {
            Logs.w(e)
            tapPending = true
            scheduleReconnect()
            return
        }
        val state = BaseService.State.values().getOrNull(stateOrdinal) ?: return
        when {
            state.canStop -> SagerNet.stopService()
            state == BaseService.State.Stopped -> {
                if (io.nekohasekai.sagernet.database.DataStore.serviceMode == io.nekohasekai.sagernet.Key.MODE_VPN &&
                    android.net.VpnService.prepare(this) != null
                ) {
                    val intent = android.content.Intent(
                        this,
                        io.nekohasekai.sagernet.ui.VpnRequestActivity::class.java,
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (android.os.Build.VERSION.SDK_INT >= 34) {
                        val pending = android.app.PendingIntent.getActivity(
                            this,
                            0,
                            intent,
                            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                        )
                        startActivityAndCollapse(pending)
                    } else {
                        @Suppress("DEPRECATION")
                        startActivityAndCollapse(intent)
                    }
                } else {
                    runCatching { SagerNet.startService() }.onFailure { Logs.w(it) }
                }
            }
        }
    }
}
