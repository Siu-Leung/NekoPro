package io.nekohasekai.sagernet.bg

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.os.PowerManager
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs

class ProxyService : Service(), BaseService.Interface {
    override val data = BaseService.Data(this)
    override val tag: String get() = "SagerNetProxyService"
    override fun createNotification(profileName: String, notificationId: Int): ServiceNotification =
        ServiceNotification(this, profileName, "service-proxy", true, notificationId)

    @Volatile
    override var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    override var upstreamInterfaceName: String? = null
    @Volatile
    override var lastConnectedInterfaceName: String? = null

    override fun canRestartInPlace(): Boolean =
        DataStore.serviceMode != Key.MODE_VPN

    @SuppressLint("WakelockTimeout")
    override fun acquireWakeLock() {
        wakeLock = SagerNet.power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sagernet:proxy")
            .apply { acquire() }
    }

    override fun onBind(intent: Intent) = super.onBind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val owner = DataStore.baseService
        if (owner != null && owner !== this) {
            return super<BaseService.Interface>.onStartCommand(intent, flags, startId)
        }
        if (DataStore.serviceMode == Key.MODE_VPN) {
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
        return super<BaseService.Interface>.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        onDestroyCleanup()
        super.onDestroy()
    }
}
