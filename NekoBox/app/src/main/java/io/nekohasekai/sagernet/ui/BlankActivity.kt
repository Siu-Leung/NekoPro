package io.nekohasekai.sagernet.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import moe.matsuri.nb4a.utils.SendLog

class BlankActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Process crash log off the main thread using applicationContext so finish() does not
        // cancel the share chooser via SendLog's Activity.isFinishing guard.
        val logTitle = intent?.getStringExtra("sendLog")
        if (!logTitle.isNullOrEmpty()) {
            val appCtx = applicationContext
            runOnDefaultDispatcher {
                SendLog.sendLog(appCtx, logTitle)
            }
        }

        finish()
    }

}