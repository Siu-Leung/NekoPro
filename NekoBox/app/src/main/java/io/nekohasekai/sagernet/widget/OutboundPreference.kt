package io.nekohasekai.sagernet.widget

import android.content.Context
import android.util.AttributeSet
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import moe.matsuri.nb4a.ui.SimpleMenuPreference

class OutboundPreference
@JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = R.attr.dropdownPreferenceStyle
) : SimpleMenuPreference(context, attrs, defStyle, 0) {

    init {
        setEntries(R.array.outbound_entry)
        setEntryValues(R.array.outbound_value)
    }

    override fun getSummary(): CharSequence? {
        if (value == "3") {
            val routeOutbound = DataStore.profileCacheStore.getLong(key + "Long") ?: 0
            if (routeOutbound > 0) {
                ProfileManager.getProfile(routeOutbound)?.let { ent ->
                    return io.nekohasekai.sagernet.ipinfo.AddressRedactor.beanTitle(
                        ent.requireBean(),
                        DataStore.hideNodeAddress,
                    )
                }
                val savedName = io.nekohasekai.sagernet.database.ChainProxySnapshotStore.lookupName(
                    routeOutbound,
                    DataStore.hideNodeAddress,
                )
                return if (savedName != null) {
                    context.getString(R.string.profile_missing_named_summary, savedName, routeOutbound)
                } else {
                    context.getString(R.string.profile_missing_summary, routeOutbound)
                }
            }
        }
        return super.getSummary()
    }

}