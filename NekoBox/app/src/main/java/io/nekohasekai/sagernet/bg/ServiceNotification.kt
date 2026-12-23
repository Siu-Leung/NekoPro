package io.nekohasekai.sagernet.bg

import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
import android.os.Build
import android.text.format.Formatter
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import io.nekohasekai.sagernet.ui.SwitchActivity
import io.nekohasekai.sagernet.ipinfo.AddressRedactor
import io.nekohasekai.sagernet.utils.Theme
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * User can customize visibility of notification since Android 8.
 * The default visibility:
 *
 * Android 8.x: always visible due to system limitations
 * VPN:         always invisible because of VPN notification/icon
 * Other:       always visible
 *
 * See also: https://github.com/aosp-mirror/platform_frameworks_base/commit/070d142993403cc2c42eca808ff3fafcee220ac4
 */
class ServiceNotification(
    private val service: BaseService.Interface, title: String,
    channel: String, visible: Boolean = false,
    private val notificationId: Int = MAIN_ID,
) : BroadcastReceiver() {
    companion object {
        const val MAIN_ID = 1
        const val REJECTED_ID = 0x4e50
        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        fun genTitle(ent: ProxyEntity): String {
            val safeName = AddressRedactor.beanTitle(
                ent.requireBean(),
                DataStore.hideNodeAddress,
            )
            val gn = if (DataStore.showGroupInNotification)
                SagerDatabase.groupDao.getById(ent.groupId)?.displayName() else null
            return if (gn == null) safeName else "[$gn] $safeName"
        }
    }

    var listenPostSpeed = true

    @Volatile
    private var lastHideNodeAddress = DataStore.hideNodeAddress

    suspend fun postNotificationSpeedUpdate(stats: SpeedDisplayData) {
        val currentHide = DataStore.hideNodeAddress
        val updatedTitle = if (currentHide != lastHideNodeAddress) {
            lastHideNodeAddress = currentHide
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                service.data.proxy?.let { proxy ->
                    val activeEntity = SagerDatabase.proxyDao.getById(proxy.activeProfileId) ?: proxy.profile
                    genTitle(activeEntity)
                }
            }
        } else {
            null
        }
        useBuilder {
            if (updatedTitle != null) {
                it.setContentTitle(updatedTitle)
            }
            if (showDirectSpeed) {
                val speedDetail = (service as Context).getString(
                    R.string.speed_detail, service.getString(
                        R.string.speed, Formatter.formatFileSize(service, stats.txRateProxy)
                    ), service.getString(
                        R.string.speed, Formatter.formatFileSize(service, stats.rxRateProxy)
                    ), service.getString(
                        R.string.speed,
                        Formatter.formatFileSize(service, stats.txRateDirect)
                    ), service.getString(
                        R.string.speed,
                        Formatter.formatFileSize(service, stats.rxRateDirect)
                    )
                )
                it.setStyle(NotificationCompat.BigTextStyle().bigText(speedDetail))
                it.setContentText(speedDetail)
            } else {
                val speedSimple = (service as Context).getString(
                    R.string.traffic, service.getString(
                        R.string.speed, Formatter.formatFileSize(service, stats.txRateProxy)
                    ), service.getString(
                        R.string.speed, Formatter.formatFileSize(service, stats.rxRateProxy)
                    )
                )
                it.setContentText(speedSimple)
            }
            it.setSubText(
                service.getString(
                    R.string.traffic,
                    Formatter.formatFileSize(service, stats.txTotal),
                    Formatter.formatFileSize(service, stats.rxTotal)
                )
            )
        }
        update()
    }

    suspend fun postNotificationTitle(newTitle: String) {
        useBuilder {
            it.setContentTitle(newTitle)
        }
        update()
    }

    suspend fun postNotificationWakeLockStatus(acquired: Boolean) {
        updateActions()
        useBuilder {
            it.priority =
                if (acquired) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW
        }
        update()
    }

    private val showDirectSpeed = DataStore.showDirectSpeed

    private val builder = NotificationCompat.Builder(service as Context, channel)
        .setWhen(0)
        .setTicker(service.getString(R.string.forward_success))
        .setContentTitle(title)
        .setOnlyAlertOnce(true)
        .setContentIntent(SagerNet.configureIntent(service))
        .setSmallIcon(R.drawable.ic_service_active)
        .setLargeIcon(android.graphics.BitmapFactory.decodeResource((service as Context).resources, R.mipmap.ic_launcher))
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(if (visible) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_MIN)

    private val buildLock = Mutex()
    private val stateLock = Any()

    @Volatile
    private var destroyed = false

    private suspend fun useBuilder(f: (NotificationCompat.Builder) -> Unit) {
        buildLock.withLock {
            synchronized(stateLock) {
                f(builder)
            }
        }
    }

    init {
        service as Context

        Theme.apply(app)
        Theme.apply(service)
        builder.color = service.getColorAttr(R.attr.colorPrimary)

        service.registerReceiver(this, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })

        runOnMainDispatcher {
            if (destroyed) return@runOnMainDispatcher
            updateActions()
            show()
        }
    }

    private suspend fun updateActions() {
        service as Context
        useBuilder {
            it.clearActions()

            val closeAction = NotificationCompat.Action.Builder(
                0, service.getText(R.string.stop), PendingIntent.getBroadcast(
                    service, 0, Intent(Action.CLOSE).setPackage(service.packageName), flags
                )
            ).setShowsUserInterface(false).build()
            it.addAction(closeAction)

            val switchAction = NotificationCompat.Action.Builder(
                0, service.getString(R.string.action_switch), PendingIntent.getActivity(
                    service, 0, Intent(service, SwitchActivity::class.java), flags
                )
            ).setShowsUserInterface(false).build()
            it.addAction(switchAction)

            val resetUpstreamAction = NotificationCompat.Action.Builder(
                0, service.getString(R.string.reset_connections),
                PendingIntent.getBroadcast(
                    service, 0, Intent(Action.RESET_UPSTREAM_CONNECTIONS).setPackage(service.packageName), flags
                )
            ).setShowsUserInterface(false).build()
            it.addAction(resetUpstreamAction)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (service.data.state == BaseService.State.Connected) {
            listenPostSpeed = intent.action == Intent.ACTION_SCREEN_ON
        }
    }


    private fun startForegroundCompat(built: android.app.Notification): Boolean {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val fgsType = if (service is VpnService) {
                    FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                } else {
                    FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                try {
                    (service as Service).startForeground(notificationId, built, fgsType)
                } catch (se: SecurityException) {
                    if (isForegroundServiceStartNotAllowed(se)) {
                        Logs.w(se)
                        return false
                    }
                    // WHY: On Android 14+, starting VpnService with `systemExempted` before VPN
                    // consent is granted throws SecurityException; fall back to `specialUse` /
                    // untyped startForeground so immediate shutdown never triggers FGS timeout crash.
                    Logs.w(se)
                    val fallbackResult = runCatching {
                        (service as Service).startForeground(
                            notificationId,
                            built,
                            FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                        )
                    }.recoverCatching {
                        (service as Service).startForeground(notificationId, built)
                    }
                    if (fallbackResult.isFailure) {
                        fallbackResult.exceptionOrNull()?.let { Logs.w(it) }
                        return false
                    }
                }
            } else {
                (service as Service).startForeground(notificationId, built)
            }
            return true
        } catch (e: Exception) {
            Logs.w(e)
            return false
        }
    }

    /**
     * Synchronously satisfies Android 8+ `startForeground()` contract on the main thread.
     *
     * @return `true` if foreground promotion succeeded, or `false` if denied (such as
     * `ForegroundServiceStartNotAllowedException` on Android 12+) or already destroyed.
     */
    fun showImmediate(): Boolean {
        synchronized(stateLock) {
            if (destroyed) return false
            return startForegroundCompat(builder.build())
        }
    }

    private suspend fun show() =
        useBuilder {
            synchronized(stateLock) {
                if (destroyed) return@useBuilder
                startForegroundCompat(it.build())
            }
        }

    private suspend fun update() = useBuilder {
        synchronized(stateLock) {
            if (destroyed) return@useBuilder
            NotificationManagerCompat.from(service as Service).notify(notificationId, it.build())
        }
    }

    fun destroy() {
        synchronized(stateLock) {
            if (destroyed) return
            destroyed = true
            listenPostSpeed = false
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    (service as Service).stopForeground(Service.STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    (service as Service).stopForeground(true)
                }
            }
        }
        runCatching {
            (service as Context).unregisterReceiver(this)
        }
    }
}

internal const val FGS_START_NOT_ALLOWED_CLASS_NAME =
    "android.app.ForegroundServiceStartNotAllowedException"

internal fun isForegroundServiceStartNotAllowedClassName(className: String?): Boolean =
    className == FGS_START_NOT_ALLOWED_CLASS_NAME

internal fun isForegroundServiceStartNotAllowed(error: Throwable): Boolean =
    isForegroundServiceStartNotAllowedClassName(error.javaClass.name)
