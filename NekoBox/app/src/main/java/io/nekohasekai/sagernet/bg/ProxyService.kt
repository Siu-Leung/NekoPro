package io.nekohasekai.sagernet.bg

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.os.PowerManager
import io.nekohasekai.sagernet.SagerNet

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
        io.nekohasekai.sagernet.database.DataStore.serviceMode != io.nekohasekai.sagernet.Key.MODE_VPN

    @SuppressLint("WakelockTimeout")
    override fun acquireWakeLock() {
        wakeLock = SagerNet.power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sagernet:proxy")
            .apply { acquire() }
    }

    override fun onBind(intent: Intent) = super.onBind(intent)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        super<BaseService.Interface>.onStartCommand(intent, flags, startId)

    override fun onDestroy() {
        onDestroyCleanup()
        super.onDestroy()
    }
}
