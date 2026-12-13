package io.nekohasekai.sagernet

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import io.nekohasekai.sagernet.bg.SubscriptionUpdater
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher

class PackageReplacedReceiver : BootReceiver()

open class BootReceiver : BroadcastReceiver() {
    companion object {
        private val componentName by lazy { ComponentName(app, BootReceiver::class.java) }
        var enabled: Boolean
            get() = app.packageManager.getComponentEnabledSetting(componentName) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            set(value) = app.packageManager.setComponentEnabledSetting(
                componentName, if (value) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP
            )
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val pendingResult = goAsync()
        runOnDefaultDispatcher {
            try {
                runCatching {
                    SubscriptionUpdater.reconfigureUpdater()
                }.onFailure { Logs.w(it) }

                enabled = DataStore.persistAcrossReboot && DataStore.selectedProxy > 0L
                if (!DataStore.persistAcrossReboot) {   // sanity check
                    enabled = false
                    return@runOnDefaultDispatcher
                }

                val doStart = when (action) {
                    Intent.ACTION_LOCKED_BOOT_COMPLETED -> false // DataStore.directBootAware
                    Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                        Build.VERSION.SDK_INT < 24 || SagerNet.user.isUserUnlocked
                    else -> false
                } && DataStore.selectedProxy > 0

                if (doStart) {
                    onMainDispatcher {
                        try {
                            SagerNet.startService()
                        } catch (e: SecurityException) {
                            Logs.w("BootReceiver failed to start service (SecurityException)", e)
                        } catch (e: IllegalStateException) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                e is android.app.ForegroundServiceStartNotAllowedException
                            ) {
                                Logs.w("BootReceiver FGS start not allowed on Android 12+", e)
                            } else {
                                Logs.w("BootReceiver failed to start service (IllegalStateException)", e)
                            }
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
