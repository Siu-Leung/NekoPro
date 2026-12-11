package io.nekohasekai.sagernet.ui

import android.os.Bundle
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.ReloadReason
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher

class SwitchActivity : ThemedActivity(R.layout.layout_empty),
    ConfigurationFragment.SelectCallback {

    override val isDialog = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(
                    R.id.fragment_holder,
                    ConfigurationFragment.newInstance(true, null, R.string.action_switch)
                )
                .commitAllowingStateLoss()
        }
    }

    override fun returnProfile(profileId: Long) {
        val refreshIds = UiSelectedProfileTracker.onProfileSelected(profileId, DataStore.selectedProxy)
        DataStore.selectedProxy = profileId
        runOnMainDispatcher {
            refreshIds.forEach { id ->
                ProfileManager.postUpdate(id, true)
            }
        }
        SagerNet.reloadService(ReloadReason.SelectorOnly(profileId))
        finish()
    }
}