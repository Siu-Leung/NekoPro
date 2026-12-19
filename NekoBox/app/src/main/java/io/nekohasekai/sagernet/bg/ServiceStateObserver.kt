package io.nekohasekai.sagernet.bg

import androidx.preference.PreferenceDataStore
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Owned by the UI process, including activities launched without MainActivity. */
internal object ServiceStateObserver : SagerConnection.Callback, OnPreferenceDataStoreChangeListener {
    private val connection = SagerConnection(SagerConnection.CONNECTION_ID_OBSERVER, true)

    fun start() {
        DataStore.configurationStore.registerChangeListener(this)
        connection.connect(app, this)
    }

    override fun onServiceConnected(service: ISagerNetService) {
        DataStore.serviceState = remoteState() ?: BaseService.State.Idle.also { scheduleReconnect() }
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        DataStore.serviceState = state
    }

    private var reconnectPending = false

    private fun scheduleReconnect() {
        if (reconnectPending) return
        reconnectPending = true
        runOnMainDispatcher {
            try {
                retryServiceBinding(
                    isReady = { remoteState() != null },
                    bind = ::rebind,
                )
            } finally {
                reconnectPending = false
            }
        }
    }

    override fun onServiceDisconnected() {
        scheduleReconnect()
        DataStore.serviceState = BaseService.State.Idle
    }

    override fun onBinderDied() = onServiceDisconnected()

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key == Key.SERVICE_MODE) runOnMainDispatcher { rebind() }
    }

    private fun rebind() {
        connection.disconnect(app)
        DataStore.serviceState = BaseService.State.Idle
        connection.connect(app, this)
    }

    private fun remoteState(): BaseService.State? = runCatching {
        connection.service?.state?.let { BaseService.State.values().getOrNull(it) }
    }.getOrNull()

    suspend fun resolveCurrentState(): BaseService.State {
        if (app.isBgProcess) return DataStore.baseService?.data?.state ?: BaseService.State.Stopped
        remoteState()?.takeUnless { it == BaseService.State.Idle }?.let { return it }
        runOnMainDispatcher { scheduleReconnect() }
        return withTimeoutOrNull(5_000L) {
            var state = remoteState()
            while (state == null || state == BaseService.State.Idle) {
                delay(50L)
                state = remoteState()
            }
            state
        } ?: BaseService.State.Idle
    }

    suspend fun awaitState(): BaseService.State = resolveCurrentState()
        .takeUnless { it == BaseService.State.Idle } ?: error("Cannot confirm background service state")

    suspend fun awaitReadyForRequest(): Boolean = awaitRequestServiceReady(::awaitState) { delay(it) }

    // Never accept an unbound or dead binder as evidence that teardown completed.
    suspend fun stopAndAwait(): Boolean {
        SagerNet.stopService()
        return withTimeoutOrNull(15_000L) {
            var state = remoteState()
            while (state != BaseService.State.Stopped) {
                if (state == null) {
                    runOnMainDispatcher { scheduleReconnect() }
                }
                delay(100L)
                state = remoteState()
            }
            true
        } ?: false
    }
}

// A failed bind may synchronously notify the observer. Keep a single retry
// sequence and stop as soon as Android has restored a live binding.
internal suspend fun retryServiceBinding(
    isReady: () -> Boolean,
    bind: () -> Unit,
    pause: suspend (Long) -> Unit = { delay(it) },
) {
    for (wait in listOf(350L, 850L, 1700L)) {
        pause(wait)
        if (isReady()) return
        bind()
        if (isReady()) return
    }
}

/**
 * Only an initially confirmed stopped service permits the caller to consider a
 * direct request. A service that stops while we wait must not change that policy.
 */
internal suspend fun awaitRequestServiceReady(
    readState: suspend () -> BaseService.State,
    pause: suspend (Long) -> Unit,
): Boolean {
    val initial = readState()
    if (initial == BaseService.State.Stopped) return false
    if (initial.connected) return true
    return withTimeoutOrNull(5_000L) {
        var state = initial
        while (!state.connected) {
            pause(100L)
            state = readState()
            check(state != BaseService.State.Stopped) { "Proxy service stopped before the request" }
        }
        true
    } ?: error("Proxy service is not ready")
}
