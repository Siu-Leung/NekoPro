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
        DataStore.serviceState = remoteState() ?: BaseService.State.Idle
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        DataStore.serviceState = state
    }

    override fun onServiceDisconnected() {
        DataStore.serviceState = BaseService.State.Idle
    }

    override fun onBinderDied() = rebind()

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

    suspend fun awaitState(): BaseService.State {
        if (app.isBgProcess) return DataStore.serviceState
        return withTimeoutOrNull(5_000L) {
            var state = remoteState()
            while (state == null || state == BaseService.State.Idle) {
                delay(50L)
                state = remoteState()
            }
            state
        } ?: error("Cannot confirm background service state")
    }

    // Never accept an unbound or dead binder as evidence that teardown completed.
    suspend fun stopAndAwait(): Boolean {
        SagerNet.stopService()
        return withTimeoutOrNull(15_000L) {
            while (remoteState() != BaseService.State.Stopped) delay(100L)
            true
        } ?: false
    }
}
