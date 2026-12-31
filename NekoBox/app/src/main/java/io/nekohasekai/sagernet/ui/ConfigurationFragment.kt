package io.nekohasekai.sagernet.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.SpannableStringBuilder
import android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.Toolbar
import androidx.core.net.toUri
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.core.view.size
import androidx.fragment.app.Fragment
import androidx.preference.PreferenceDataStore
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import io.nekohasekai.sagernet.GroupOrder
import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.proto.UrlTest
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.databinding.LayoutProfileListBinding
import io.nekohasekai.sagernet.databinding.LayoutProgressListBinding
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.toUniversalLink
import io.nekohasekai.sagernet.group.GroupUpdater
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.FixedLinearLayoutManager
import io.nekohasekai.sagernet.ipinfo.AddressRedactor
import io.nekohasekai.sagernet.ipinfo.IpInfoStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.SubscriptionFoundException
import io.nekohasekai.sagernet.ktx.alert
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.getColour
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ktx.runOnLifecycleDispatcher
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import io.nekohasekai.sagernet.ktx.scrollTo
import io.nekohasekai.sagernet.ktx.showAllowingStateLoss
import io.nekohasekai.sagernet.ktx.snackbar
import io.nekohasekai.sagernet.ktx.startFilesForResult
import io.nekohasekai.sagernet.ktx.tryToShow
import io.nekohasekai.sagernet.plugin.PluginManager
import io.nekohasekai.sagernet.ui.profile.ChainSettingsActivity
import io.nekohasekai.sagernet.ui.profile.HttpSettingsActivity
import io.nekohasekai.sagernet.ui.profile.HysteriaSettingsActivity
import io.nekohasekai.sagernet.ui.profile.MieruSettingsActivity
import io.nekohasekai.sagernet.ui.profile.NaiveSettingsActivity
import io.nekohasekai.sagernet.ui.profile.SSHSettingsActivity
import io.nekohasekai.sagernet.ui.profile.ShadowsocksSettingsActivity
import io.nekohasekai.sagernet.ui.profile.SocksSettingsActivity
import io.nekohasekai.sagernet.ui.profile.TrojanGoSettingsActivity
import io.nekohasekai.sagernet.ui.profile.TrojanSettingsActivity
import io.nekohasekai.sagernet.ui.profile.TuicSettingsActivity
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.SpeedTestDirection
import io.nekohasekai.sagernet.SpeedTestOutcome
import io.nekohasekai.sagernet.bg.proto.AndroidSpeedTestSession
import io.nekohasekai.sagernet.bg.proto.SpeedTestQueueRunner
import io.nekohasekai.sagernet.bg.proto.SpeedTestSnapshot
import io.nekohasekai.sagernet.bg.proto.completedSpeedTestCount
import io.nekohasekai.sagernet.ui.profile.JuicitySettingsActivity
import io.nekohasekai.sagernet.ui.profile.VMessSettingsActivity
import io.nekohasekai.sagernet.ui.profile.WireGuardSettingsActivity
import io.nekohasekai.sagernet.widget.QRCodeDialog
import io.nekohasekai.sagernet.widget.UndoSnackbarManager
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.Protocols.getProtocolColor
import moe.matsuri.nb4a.proxy.anytls.AnyTLSSettingsActivity
import moe.matsuri.nb4a.proxy.config.ConfigSettingActivity
import moe.matsuri.nb4a.proxy.shadowtls.ShadowTLSSettingsActivity
import moe.matsuri.nb4a.ui.ConnectionTestNotification
import okhttp3.internal.closeQuietly
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

class ConfigurationFragment() : ToolbarFragment(R.layout.layout_group_list),
    PopupMenu.OnMenuItemClickListener,
    Toolbar.OnMenuItemClickListener,
    SearchView.OnQueryTextListener,
    OnPreferenceDataStoreChangeListener {

    constructor(
        select: Boolean,
        selectedItem: ProxyEntity? = null,
        titleRes: Int = 0,
    ) : this() {
        arguments = buildArguments(select, selectedItem, titleRes)
    }

    val select: Boolean
        get() = arguments?.getBoolean(ARG_SELECT, false) ?: false

    @Suppress("DEPRECATION")
    val selectedItem: ProxyEntity?
        get() = arguments?.getParcelable(ARG_SELECTED_ITEM)

    val titleRes: Int
        get() = arguments?.getInt(ARG_TITLE_RES, 0) ?: 0

    interface SelectCallback {
        fun returnProfile(profileId: Long)
    }

    lateinit var adapter: GroupPagerAdapter
    lateinit var tabLayout: TabLayout
    lateinit var groupPager: ViewPager2
    internal val profileAccess = Mutex()
    private val profileReloadCoordinator = CoalescingProfileReloadCoordinator()

    internal suspend fun requestSelectedProfileReload(profileId: Long) {
        profileReloadCoordinator.requestReload(profileId) { targetId ->
            if (DataStore.serviceState.canStop) {
                try {
                    val latestTarget = DataStore.selectedProxy.takeIf { it > 0L } ?: targetId
                    SagerNet.reloadService(io.nekohasekai.sagernet.bg.ReloadReason.SelectorOnly(latestTarget))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logs.w(e)
                }
            }
        }
    }

    /**
     * Tracks the currently running test (speed, TCPing, or URL test) so forced restarts
     * and Fragment teardown cancel any active test type without leaking dialogs, jobs,
     * or notifications.
     */
    private class ActiveTestHandle(
        val token: Int,
        @Volatile var dialog: AlertDialog? = null,
        @Volatile var notification: ConnectionTestNotification? = null,
        @Volatile var isHidden: Boolean = false,
        private val onCancel: () -> Unit,
    ) {
        private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)

        fun cancel(dismissDialog: Boolean = true) {
            if (!cancelled.compareAndSet(false, true)) return
            runCatching { onCancel() }.onFailure { Logs.w(it) }
            runCatching { notification?.updateNotification(0, 0, true) }.onFailure { Logs.w(it) }
            notification = null
            if (dismissDialog) {
                runCatching { dialog?.dismiss() }.onFailure { Logs.w(it) }
            }
            dialog = null
            isHidden = false
        }

        fun restoreIfHidden() {
            if (!isHidden || cancelled.get()) return
            isHidden = false
            runCatching { notification?.updateNotification(0, 0, true) }.onFailure { Logs.w(it) }
            notification = null
            runCatching { dialog?.show() }.onFailure { Logs.w(it) }
        }
    }

    @Volatile
    private var activeTestHandle: ActiveTestHandle? = null

    companion object {
        private const val ARG_SELECT = "arg_select"
        private const val ARG_SELECTED_ITEM = "arg_selected_item"
        private const val ARG_TITLE_RES = "arg_title_res"
        private const val GROUP_IP_PROBE_CONCURRENCY = 3
        private const val DNS_PROBE_TIMEOUT_MS = 6_000
        private const val OWNER_PROBE_TIMEOUT_MS = 8_000
        private const val EXIT_PROBE_TIMEOUT_MS = 10_000
        private const val AUTO_PROBE_FAILURE_COOLDOWN_MS = 5 * 60_000L
        private const val MAX_AUTO_PROBE_FAILURE_CACHE_SIZE = 512
        private const val STATE_PENDING_EXPORT_PROFILE_ID = "state_pending_export_profile_id"
        private val autoProbeFailureAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()

        private fun buildArguments(
            select: Boolean,
            selectedItem: ProxyEntity?,
            titleRes: Int,
        ): Bundle = Bundle().apply {
            putBoolean(ARG_SELECT, select)
            if (selectedItem != null) {
                putParcelable(ARG_SELECTED_ITEM, selectedItem)
            }
            putInt(ARG_TITLE_RES, titleRes)
        }

        fun newInstance(
            select: Boolean = false,
            selectedItem: ProxyEntity? = null,
            titleRes: Int = 0,
        ): ConfigurationFragment = ConfigurationFragment().apply {
            arguments = buildArguments(select, selectedItem, titleRes)
        }
    }

    private var ipInfoJob: Job? = null
    private var ipInfoDialog: AlertDialog? = null
    private var lastHideNodeAddress: Boolean? = null
    private var pendingExportProfileId: Long? = null
    private val headerRefreshGen = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    internal var probingProxyId: Long? = null

    private var groupTabDivider: View? = null
    private var surgeSearchBar: View? = null
    private var surgeSearchInput: android.widget.EditText? = null
    private var surgeSearchClose: View? = null
    private var surgeStatusCard: View? = null
    private var surgeStatusDot: View? = null
    private var surgeActiveProfile: TextView? = null
    private var surgeActiveIpSummary: TextView? = null
    private var surgeRouteModeChip: TextView? = null

    val alwaysShowAddress by lazy { DataStore.alwaysShowAddress }

    private fun activeGroupFragments(): List<GroupFragment> {
        val managed = if (isAdded) {
            childFragmentManager.fragments.filterIsInstance<GroupFragment>()
        } else {
            emptyList()
        }
        if (managed.isNotEmpty()) return managed
        return if (::adapter.isInitialized) adapter.groupFragments.values.toList() else emptyList()
    }

    private fun findGroupFragment(groupId: Long): GroupFragment? {
        if (isAdded) {
            (childFragmentManager.findFragmentByTag("f$groupId") as? GroupFragment)?.let { return it }
            childFragmentManager.fragments.filterIsInstance<GroupFragment>()
                .firstOrNull { it.isGroupInitialized() && it.proxyGroup.id == groupId }
                ?.let { return it }
        }
        return if (::adapter.isInitialized) adapter.groupFragments[groupId] else null
    }

    internal fun detachGroupFragment(groupId: Long, fragment: GroupFragment) {
        if (!::adapter.isInitialized) return
        if (adapter.groupFragments[groupId] === fragment) {
            adapter.groupFragments.remove(groupId)
        }
    }

    fun getCurrentGroupFragment(): GroupFragment? {
        return try {
            // Resolve by the visible ViewPager2 page so picker mode (select=true, where
            // DataStore.selectedGroup is intentionally not updated) filters the tab on screen.
            val visibleId = if (::groupPager.isInitialized && ::adapter.isInitialized) {
                adapter.groupList.getOrNull(groupPager.currentItem)?.id
            } else {
                null
            }
            findGroupFragment(visibleId ?: DataStore.selectedGroup)
        } catch (e: Exception) {
            Logs.e(e)
            null
        }
    }

    private val filterCurrentTabOnPageSelected = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) {
            val activeQuery = surgeSearchInput?.text?.toString().orEmpty()
            val visibleFragment = if (::adapter.isInitialized) {
                adapter.groupList.getOrNull(position)?.let { findGroupFragment(it.id) }
            } else {
                null
            }
            val currentAdapter = (visibleFragment ?: getCurrentGroupFragment())?.adapter ?: return
            if (activeQuery.isNotEmpty() || currentAdapter.isFilterActive) {
                currentAdapter.filter(activeQuery)
            }
        }
    }

    val updateSelectedCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageScrolled(
            position: Int, positionOffset: Float, positionOffsetPixels: Int
        ) {
            if (adapter.groupList.size > position) {
                DataStore.selectedGroup = adapter.groupList[position].id
            }
        }

        override fun onPageSelected(position: Int) {
            if (adapter.groupList.size > position) {
                DataStore.selectedGroup = adapter.groupList[position].id
            }
            updateSubscriptionMenuItem(position)
            filterCurrentTabOnPageSelected.onPageSelected(position)
        }
    }

    override fun onQueryTextChange(query: String): Boolean {
        getCurrentGroupFragment()?.adapter?.filter(query)
        return false
    }

    override fun onQueryTextSubmit(query: String): Boolean = false

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingExportProfileId?.let { outState.putLong(STATE_PENDING_EXPORT_PROFILE_ID, it) }
    }

    @SuppressLint("DetachAndAttachSameFragment")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingExportProfileId = savedInstanceState?.getLong(STATE_PENDING_EXPORT_PROFILE_ID)?.takeIf { it > 0L }

        // WHY: Pre-rc3 builds could have legacy unverified exitIp strings in SQLite; scrub once
        // so every persisted exitIp/exitProvider is guaranteed to come from strict proxy probing.
        if (!DataStore.ipExitStrictMigrationDone) {
            runOnDefaultDispatcher {
                runCatching {
                    SagerDatabase.proxyDao.clearLegacyExitIpInfo()
                    DataStore.ipExitStrictMigrationDone = true
                }.onFailure { Logs.w(it) }
            }
        }

        if (savedInstanceState != null) {
            parentFragmentManager.beginTransaction()
                .setReorderingAllowed(false)
                .detach(this)
                .attach(this)
                .commit()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        if (!select) {
            toolbar.inflateMenu(R.menu.add_profile_menu)
            toolbar.setOnMenuItemClickListener(this)
            updatePrivacyMaskMenuItem()
        } else {
            if (titleRes != 0) {
                toolbar.setTitle(titleRes)
            }
            toolbar.setNavigationIcon(R.drawable.ic_navigation_close)
            toolbar.setNavigationOnClickListener {
                requireActivity().finish()
            }
        }

        surgeSearchBar = view.findViewById(R.id.surge_search_bar)
        surgeSearchInput = view.findViewById(R.id.surge_search_input)
        surgeSearchClose = view.findViewById(R.id.surge_search_close)
        surgeSearchInput?.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                val query = s?.toString().orEmpty()
                if (query.isEmpty()) {
                    getCurrentGroupFragment()?.adapter?.filter("")
                    activeGroupFragments().forEach { frag ->
                        val listAdapter = frag.adapter ?: return@forEach
                        if (listAdapter.isFilterActive) listAdapter.filter("")
                    }
                } else {
                    getCurrentGroupFragment()?.adapter?.filter(query)
                }
            }
        })
        surgeSearchClose?.setOnClickListener {
            if (select && !surgeSearchInput?.text.isNullOrEmpty()) {
                surgeSearchInput?.setText("")
            } else {
                closeInlineNodeSearch()
            }
        }
        // In profile-picker mode (`select == true`), keep the inline search bar readily available.
        surgeSearchBar?.isVisible = select

        groupPager = view.findViewById(R.id.group_pager)
        tabLayout = view.findViewById(R.id.group_tab)
        groupTabDivider = view.findViewById(R.id.group_tab_divider)
        surgeStatusCard = view.findViewById(R.id.surge_status_card)
        surgeStatusDot = view.findViewById(R.id.surge_status_dot)
        surgeActiveProfile = view.findViewById(R.id.surge_active_profile)
        surgeActiveIpSummary = view.findViewById(R.id.surge_active_ip_summary)
        surgeRouteModeChip = view.findViewById(R.id.surge_route_mode_chip)

        surgeStatusCard?.isGone = select
        if (!select) {
            surgeRouteModeChip?.setOnClickListener {
                val nextMode = if (DataStore.routeMode == 1) 0 else 1
                (activity as? MainActivity)?.switchRouteMode(nextMode)
            }
            surgeStatusCard?.setOnClickListener {
                handleSurgeStatusCardClick()
            }
            surgeStatusCard?.setOnLongClickListener {
                val selectedId = DataStore.selectedProxy
                if (selectedId > 0L) {
                    confirmNodeIpInfo(selectedId)
                    true
                } else {
                    false
                }
            }
            refreshSurgeStatusHeader()
        }

        adapter = GroupPagerAdapter()
        ProfileManager.addListener(adapter)
        GroupManager.addListener(adapter)

        groupPager.adapter = adapter
        groupPager.offscreenPageLimit = 2

        TabLayoutMediator(tabLayout, groupPager) { tab, position ->
            if (adapter.groupList.size > position) {
                tab.text = adapter.groupList[position].displayName()
            }
            tab.view.setOnLongClickListener { // clear toast
                true
            }
        }.attach()

        toolbar.setOnClickListener {
            scrollToSelectedProfile()
        }

        DataStore.profileCacheStore.registerChangeListener(this)
    }

    private fun scrollToSelectedProfile() {
        val fragment = getCurrentGroupFragment() ?: return
        val listAdapter = fragment.adapter ?: return
        val selectedProxy = selectedItem?.id ?: DataStore.selectedProxy
        val selectedProfileIndex = listAdapter.configurationIdList.indexOf(selectedProxy)
        if (selectedProfileIndex != -1) {
            val layoutManager = fragment.layoutManager
            val first = layoutManager.findFirstVisibleItemPosition()
            val last = layoutManager.findLastVisibleItemPosition()

            if (selectedProfileIndex !in first..last) {
                fragment.configurationListView.scrollTo(selectedProfileIndex, true)
                return
            }
        }
        fragment.configurationListView.scrollTo(0)
    }

    private fun handleSurgeStatusCardClick() {
        val selectedId = DataStore.selectedProxy
        if (selectedId > 0L) {
            val entity = SagerDatabase.proxyDao.getById(selectedId)
            if (entity != null && supportsCardIpProbe(entity) && shouldOfferHeaderQuickProbe(entity)) {
                confirmNodeIpInfo(selectedId)
                return
            }
        }
        scrollToSelectedProfile()
    }

    private fun shouldOfferHeaderQuickProbe(entity: ProxyEntity): Boolean =
        entity.exitIp.isBlank() && (!supportsCardEntry(entity) || entity.entryProvider.isBlank())

    /**
     * Refreshes the compact Surge status strip above the node list with live connection
     * state, active proxy name, Entry/Exit IP + ISP telemetry, and active route mode.
     */
    fun refreshSurgeStatusHeader() {
        if (select || !isAdded) return
        val dot = surgeStatusDot ?: return
        val titleView = surgeActiveProfile ?: return
        val ipSummaryView = surgeActiveIpSummary ?: return
        val modeChip = surgeRouteModeChip ?: return
        val ctx = context ?: return

        val state = DataStore.serviceState
        val dotColorRes = when (state) {
            BaseService.State.Connected -> R.color.surge_green
            BaseService.State.Connecting, BaseService.State.Stopping -> R.color.surge_amber
            else -> R.color.surge_status_idle
        }
        dot.backgroundTintList = android.content.res.ColorStateList.valueOf(ctx.getColour(dotColorRes))

        val isGlobal = DataStore.routeMode == 1
        modeChip.text = getString(if (isGlobal) R.string.route_mode_global else R.string.route_mode_rule)

        val selectedId = DataStore.selectedProxy
        val hideAddress = DataStore.hideNodeAddress
        val isProbingSelected = selectedId > 0L && probingProxyId == selectedId
        val refreshGen = headerRefreshGen.incrementAndGet()
        runOnDefaultDispatcher {
            val entity = if (selectedId > 0L) SagerDatabase.proxyDao.getById(selectedId) else null
            val displayTitle = if (entity != null) {
                val bean = entity.requireBean()
                val safeName = AddressRedactor.cardTitle(
                    entity.displayName(),
                    bean.name,
                    bean.serverAddress.orEmpty(),
                    ctx.getString(R.string.card_hidden_title),
                    hideAddress,
                )
                when (state) {
                    BaseService.State.Connected -> safeName
                    BaseService.State.Connecting -> "${ctx.getString(R.string.connecting)} · $safeName"
                    BaseService.State.Stopping -> "${ctx.getString(R.string.stopping)} · $safeName"
                    else -> "${ctx.getString(R.string.not_connected)} · $safeName"
                }
            } else {
                when (state) {
                    BaseService.State.Connected -> ctx.getString(R.string.vpn_connected)
                    BaseService.State.Connecting -> ctx.getString(R.string.connecting)
                    BaseService.State.Stopping -> ctx.getString(R.string.stopping)
                    else -> ctx.getString(R.string.surge_status_idle_hint)
                }
            }
            val headerIpText: CharSequence? = when {
                entity == null || !supportsCardIpProbe(entity) -> null
                isProbingSelected -> ctx.getString(R.string.card_ip_probe_started)
                else -> formatIpInfoSpannable(ctx, entity, hideAddress)
                    ?: ctx.getString(R.string.surge_ip_tap_to_probe)
            }
            onMainDispatcher {
                if (isAdded && surgeActiveProfile === titleView && headerRefreshGen.get() == refreshGen) {
                    titleView.text = displayTitle
                    ipSummaryView.text = headerIpText ?: ""
                    ipSummaryView.isVisible = !headerIpText.isNullOrBlank()
                }
            }
        }
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        runOnMainDispatcher {
            if (!isAdded || view == null || !::adapter.isInitialized || !::groupPager.isInitialized) {
                return@runOnMainDispatcher
            }
            // editingGroup
            if (key == Key.PROFILE_GROUP) {
                val targetId = DataStore.editingGroup
                if (targetId > 0 && targetId != DataStore.selectedGroup) {
                    DataStore.selectedGroup = targetId
                    val targetIndex = adapter.groupList.indexOfFirst { it.id == targetId }
                    if (targetIndex >= 0) {
                        groupPager.setCurrentItem(targetIndex, false)
                        updateSubscriptionMenuItem(targetIndex)
                    } else {
                        adapter.reload()
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        DataStore.profileCacheStore.unregisterChangeListener(this)
        if (::groupPager.isInitialized) {
            groupPager.unregisterOnPageChangeCallback(updateSelectedCallback)
            groupPager.unregisterOnPageChangeCallback(filterCurrentTabOnPageSelected)
        }
        if (::adapter.isInitialized) {
            GroupManager.removeListener(adapter)
            ProfileManager.removeListener(adapter)
        }
        runCatching { ipInfoDialog?.dismiss() }.onFailure { Logs.w(it) }
        ipInfoDialog = null
        // Dismiss active test dialog to prevent WindowLeaked when view detaches.
        activeTestHandle?.let { handle ->
            runCatching { handle.dialog?.dismiss() }.onFailure { Logs.w(it) }
            handle.dialog = null
        }
        groupTabDivider = null
        surgeSearchBar = null
        surgeSearchInput = null
        surgeSearchClose = null
        surgeStatusCard = null
        surgeStatusDot = null
        surgeActiveProfile = null
        surgeActiveIpSummary = null
        surgeRouteModeChip = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        cancelOwnActiveTest()
        DataStore.profileCacheStore.unregisterChangeListener(this)

        if (::adapter.isInitialized) {
            GroupManager.removeListener(adapter)
            ProfileManager.removeListener(adapter)
        }

        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        val currentHidden = DataStore.hideNodeAddress
        if (lastHideNodeAddress != currentHidden) {
            lastHideNodeAddress = currentHidden
            activeGroupFragments().forEach { fragment ->
                val listAdapter = fragment.adapter ?: return@forEach
                if (listAdapter.isFilterActive) {
                    listAdapter.filter(listAdapter.activeFilterQuery)
                } else {
                    listAdapter.notifyDataSetChanged()
                }
            }
        }
        updatePrivacyMaskMenuItem()
        updateSubscriptionMenuItem()
        refreshSurgeStatusHeader()
        activeTestHandle?.restoreIfHidden()
    }

    /**
     * Synchronizes the top-right toolbar Eye / Eye-Off icon and active tint with [DataStore.hideNodeAddress].
     */
    private fun updatePrivacyMaskMenuItem() {
        if (select || !isAdded) return
        val item = toolbar.menu?.findItem(R.id.action_toggle_privacy_mask) ?: return
        val isHidden = DataStore.hideNodeAddress
        val ctx = context ?: return
        val iconRes = if (isHidden) {
            R.drawable.ic_baseline_visibility_off_24
        } else {
            R.drawable.ic_baseline_visibility_24
        }
        val drawable = androidx.core.content.ContextCompat.getDrawable(ctx, iconRes)?.mutate()
        if (drawable != null) {
            val tintColor = if (isHidden) {
                ctx.getColorAttr(R.attr.selectedColorPrimary)
            } else {
                ctx.getColour(R.color.surge_text_primary)
            }
            androidx.core.graphics.drawable.DrawableCompat.setTint(drawable, tintColor)
            item.icon = drawable
        } else {
            item.setIcon(iconRes)
        }
        item.setTitle(
            if (isHidden) R.string.privacy_mask_restore_addresses
            else R.string.hide_node_address
        )
    }

    /**
     * Hides [R.id.action_update_subscription] when the visible group tab is not [GroupType.SUBSCRIPTION].
     */
    private fun updateSubscriptionMenuItem(position: Int? = null) {
        if (select || !isAdded) return
        val item = toolbar.menu?.findItem(R.id.action_update_subscription) ?: return
        val visibleGroup = if (::groupPager.isInitialized && ::adapter.isInitialized) {
            val idx = position ?: groupPager.currentItem
            adapter.groupList.getOrNull(idx)
        } else {
            null
        } ?: return
        item.isVisible = visibleGroup.type == GroupType.SUBSCRIPTION
    }

    private fun toggleScreenshotPrivacyMask() {
        val nextHidden = !DataStore.hideNodeAddress
        DataStore.hideNodeAddress = nextHidden
        lastHideNodeAddress = nextHidden
        updatePrivacyMaskMenuItem()
        activeGroupFragments().forEach { fragment ->
            val listAdapter = fragment.adapter ?: return@forEach
            if (listAdapter.isFilterActive) {
                listAdapter.filter(listAdapter.activeFilterQuery)
            } else {
                listAdapter.notifyDataSetChanged()
            }
        }
        refreshSurgeStatusHeader()
        snackbar(
            if (nextHidden) R.string.privacy_mask_enabled_toast
            else R.string.privacy_mask_disabled_toast
        ).show()
    }

    private fun toggleInlineNodeSearch() {
        val bar = surgeSearchBar ?: return
        val input = surgeSearchInput ?: return
        if (bar.isVisible) {
            closeInlineNodeSearch()
            return
        }
        bar.isVisible = true
        input.requestFocus()
        val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    private fun closeInlineNodeSearch() {
        val bar = surgeSearchBar ?: return
        val input = surgeSearchInput
        input?.setText("")
        input?.clearFocus()
        val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        if (input != null) {
            imm?.hideSoftInputFromWindow(input.windowToken, 0)
        }
        if (!select) {
            bar.isVisible = false
        }
        getCurrentGroupFragment()?.adapter?.filter("")
        activeGroupFragments().forEach { frag ->
            val listAdapter = frag.adapter ?: return@forEach
            if (listAdapter.isFilterActive) listAdapter.filter("")
        }
    }

    /**
     * Hook invoked on live foreground speed ticks from [MainActivity.cbSpeedUpdate].
     */
    fun onLiveSpeedSample(@Suppress("UNUSED_PARAMETER") stats: io.nekohasekai.sagernet.aidl.SpeedDisplayData) = Unit

    override fun onKeyDown(ketCode: Int, event: KeyEvent): Boolean {
        val fragment = getCurrentGroupFragment()
        fragment?.configurationListView?.apply {
            if (!hasFocus()) requestFocus()
        }
        return super.onKeyDown(ketCode, event)
    }

    private fun readBoundedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException("Import file exceeds size limit")
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private val importFile =
        registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
            if (file != null) {
                val resolver = context?.contentResolver ?: return@registerForActivityResult
                runOnDefaultDispatcher {
                    try {
                        val fileName =
                            resolver.query(file, null, null, null, null)
                                ?.use { cursor ->
                                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                    if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
                                }
                        val proxies = mutableListOf<AbstractBean>()
                        if (fileName != null && fileName.endsWith(".zip", ignoreCase = true)) {
                            // try parse wireguard zip (bounded against zip bombs)
                            val maxEntries = 256
                            val maxEntryBytes = 2 * 1024 * 1024
                            val maxTotalBytes = 16 * 1024 * 1024
                            val inputStream = resolver.openInputStream(file)
                                ?: throw java.io.IOException("Failed to open selected archive")
                            ZipInputStream(inputStream).use { zip ->
                                var entryCount = 0
                                var totalBytes = 0
                                while (true) {
                                    val entry = zip.nextEntry ?: break
                                    try {
                                        if (entry.isDirectory) continue
                                        entryCount++
                                        if (entryCount > maxEntries) {
                                            throw IllegalArgumentException("Zip archive contains too many entries")
                                        }
                                        val remaining = (maxTotalBytes - totalBytes).coerceAtMost(maxEntryBytes)
                                        val bytes = readBoundedBytes(zip, remaining)
                                        totalBytes += bytes.size
                                        val fileText = String(bytes, Charsets.UTF_8)
                                        RawUpdater.parseExternalImport(fileText, entry.name)
                                            ?.let { pl -> proxies.addAll(pl) }
                                    } finally {
                                        zip.closeEntry()
                                    }
                                }
                            }
                        } else {
                            val inputStream = resolver.openInputStream(file)
                                ?: throw java.io.IOException("Failed to open selected file")
                            val fileText = inputStream.use {
                                String(readBoundedBytes(it, 16 * 1024 * 1024), Charsets.UTF_8)
                            }
                            RawUpdater.parseExternalImport(fileText, fileName ?: "")
                                ?.let { pl -> proxies.addAll(pl) }
                        }
                        if (proxies.isEmpty()) onMainDispatcher {
                            if (!isAdded) return@onMainDispatcher
                            snackbar(getString(R.string.no_proxies_found_in_file)).show()
                        } else import(proxies)
                    } catch (e: SubscriptionFoundException) {
                        onMainDispatcher {
                            (activity as? MainActivity)?.importSubscription(e.link.toUri())
                        }
                    } catch (e: Exception) {
                        Logs.w(e)
                        onMainDispatcher {
                            if (!isAdded) return@onMainDispatcher
                            snackbar(Protocols.sanitizeErrorMessage(e.readableMessage)).show()
                        }
                    }
                }
            }
        }

    suspend fun import(proxies: List<AbstractBean>) {
        val targetId = DataStore.selectedGroupForImport()
        for (proxy in proxies) {
            ProfileManager.createProfile(targetId, proxy)
        }
        onMainDispatcher {
            DataStore.editingGroup = targetId
            val ctx = context ?: return@onMainDispatcher
            if (!isAdded) return@onMainDispatcher
            snackbar(
                ctx.resources.getQuantityString(
                    R.plurals.added, proxies.size, proxies.size
                )
            ).show()
        }

    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_toggle_privacy_mask -> {
                toggleScreenshotPrivacyMask()
            }

            R.id.action_search_nodes -> {
                toggleInlineNodeSearch()
            }

            R.id.action_scan_qr_code -> {
                startActivity(Intent(context, ScannerActivity::class.java))
            }

            R.id.action_import_clipboard -> {
                val text = SagerNet.readClipboardForManualImport()
                if (text.isBlank()) {
                    snackbar(getString(R.string.clipboard_empty)).show()
                } else runOnDefaultDispatcher {
                    try {
                        val proxies = RawUpdater.parseExternalImport(text)
                        if (proxies.isNullOrEmpty()) onMainDispatcher {
                            if (!isAdded) return@onMainDispatcher
                            snackbar(getString(R.string.no_proxies_found_in_clipboard)).show()
                        } else import(proxies)
                    } catch (e: SubscriptionFoundException) {
                        onMainDispatcher {
                            (activity as? MainActivity)?.importSubscription(e.link.toUri())
                        }
                    } catch (e: Exception) {
                        Logs.w(e)

                        onMainDispatcher {
                            if (!isAdded) return@onMainDispatcher
                            snackbar(Protocols.sanitizeErrorMessage(e.readableMessage)).show()
                        }
                    }
                }
            }

            R.id.action_import_file -> {
                startFilesForResult(importFile, "*/*")
            }

            R.id.action_new_socks -> {
                startActivity(Intent(requireActivity(), SocksSettingsActivity::class.java))
            }

            R.id.action_new_http -> {
                startActivity(Intent(requireActivity(), HttpSettingsActivity::class.java))
            }

            R.id.action_new_ss -> {
                startActivity(Intent(requireActivity(), ShadowsocksSettingsActivity::class.java))
            }

            R.id.action_new_vmess -> {
                startActivity(Intent(requireActivity(), VMessSettingsActivity::class.java))
            }

            R.id.action_new_vless -> {
                startActivity(Intent(requireActivity(), VMessSettingsActivity::class.java).apply {
                    putExtra("vless", true)
                })
            }

            R.id.action_new_trojan -> {
                startActivity(Intent(requireActivity(), TrojanSettingsActivity::class.java))
            }

            R.id.action_new_trojan_go -> {
                startActivity(Intent(requireActivity(), TrojanGoSettingsActivity::class.java))
            }

            R.id.action_new_mieru -> {
                startActivity(Intent(requireActivity(), MieruSettingsActivity::class.java))
            }

            R.id.action_new_naive -> {
                startActivity(Intent(requireActivity(), NaiveSettingsActivity::class.java))
            }

            R.id.action_new_hysteria -> {
                startActivity(Intent(requireActivity(), HysteriaSettingsActivity::class.java))
            }

            R.id.action_new_tuic -> {
                startActivity(Intent(requireActivity(), TuicSettingsActivity::class.java))
            }

            R.id.action_new_juicity -> {
                startActivity(Intent(requireActivity(), JuicitySettingsActivity::class.java))
            }

            R.id.action_new_masque -> {
                startActivity(Intent(requireActivity(), io.nekohasekai.sagernet.ui.profile.MASQUESettingsActivity::class.java))
            }

            R.id.action_new_ssh -> {
                startActivity(Intent(requireActivity(), SSHSettingsActivity::class.java))
            }

            R.id.action_new_wg -> {
                startActivity(Intent(requireActivity(), WireGuardSettingsActivity::class.java))
            }

            R.id.action_new_shadowtls -> {
                startActivity(Intent(requireActivity(), ShadowTLSSettingsActivity::class.java))
            }

            R.id.action_new_anytls -> {
                startActivity(Intent(requireActivity(), moe.matsuri.nb4a.proxy.anytls.AnyTLSSettingsActivity::class.java))
            }
            R.id.action_new_snell -> {
                startActivity(Intent(requireActivity(), moe.matsuri.nb4a.proxy.snell.SnellSettingsActivity::class.java))
            }

            R.id.action_new_config -> {
                startActivity(Intent(requireActivity(), ConfigSettingActivity::class.java))
            }

            R.id.action_new_chain -> {
                startActivity(Intent(requireActivity(), ChainSettingsActivity::class.java))
            }

            R.id.action_update_subscription -> {
                val group = DataStore.currentGroup()
                if (group.type != GroupType.SUBSCRIPTION) {
                    snackbar(R.string.group_not_subscription).show()
                    Logs.d("onMenuItemClick: Group(${group.displayName()}) is not subscription")
                } else {
                    runOnLifecycleDispatcher {
                        GroupUpdater.startUpdate(group, true)
                    }
                }
            }

            R.id.action_group_private_dns -> {
                openDohManagerFromMainMenu()
            }

            R.id.action_edit_subscription_config -> {
                openSubscriptionConfigFromMainMenu()
            }

            R.id.action_clear_traffic_statistics -> {
                runOnDefaultDispatcher {
                    val groupId = DataStore.currentGroupId()
                    runCatching {
                        (activity as? MainActivity)?.connection?.service?.resetTrafficStats(groupId)
                    }.onFailure { Logs.w(it) }
                    SagerDatabase.proxyDao.clearTrafficByGroup(groupId)
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        activeGroupFragments().forEach { fragment ->
                            fragment.adapter?.apply {
                                var changed = false
                                configurationList.values.forEach { profile ->
                                    if (profile.groupId == groupId && (profile.tx != 0L || profile.rx != 0L)) {
                                        profile.tx = 0L
                                        profile.rx = 0L
                                        changed = true
                                    }
                                }
                                if (changed) notifyDataSetChanged()
                            }
                        }
                    }
                }
            }

            R.id.action_connection_test_clear_results -> {
                runOnDefaultDispatcher {
                    val groupId = DataStore.currentGroupId()
                    SagerDatabase.proxyDao.clearTestResults(groupId)
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        activeGroupFragments().forEach { fragment ->
                            fragment.adapter?.apply {
                                configurationList.values.forEach { profile ->
                                    if (profile.groupId == groupId) {
                                        profile.status = 0
                                        profile.ping = 0
                                        profile.error = null
                                        profile.speedTestMode = ""
                                        profile.speedTestDownloadBitsPerSecond = 0L
                                        profile.speedTestUploadBitsPerSecond = 0L
                                    }
                                }
                                notifyDataSetChanged()
                            }
                        }
                    }
                }
            }

            R.id.action_connection_test_delete_unavailable -> {
                runOnDefaultDispatcher {
                    val targetGroupId = DataStore.currentGroupId()
                    val profiles = SagerDatabase.proxyDao.getByGroup(targetGroupId)
                    val serviceCanStop = DataStore.serviceState.canStop
                    val selectedId = DataStore.selectedProxy
                    val currentId = DataStore.currentProfile
                    val toClear = mutableListOf<ProxyEntity>()
                    if (profiles.isNotEmpty()) for (profile in profiles) {
                        if (isProtectedActiveProfile(profile.id, serviceCanStop, selectedId, currentId)) {
                            continue
                        }
                        val hasSpeedResult = profile.speedTestDownloadBitsPerSecond > 0L || profile.speedTestUploadBitsPerSecond > 0L
                        if (profile.status != 0 && profile.status != 1 && !hasSpeedResult) {
                            toClear.add(profile)
                        }
                    }
                    if (toClear.isNotEmpty()) {
                        onMainDispatcher {
                            val ctx = context ?: return@onMainDispatcher
                            if (!isAdded) return@onMainDispatcher
                            MaterialAlertDialogBuilder(ctx).setTitle(R.string.confirm)
                                .setMessage(R.string.delete_confirm_prompt)
                                .setPositiveButton(R.string.yes) { _, _ ->
                                    runOnDefaultDispatcher {
                                        val expected = toClear.associate { it.id to it.endpointFingerprint() }
                                        ProfileManager.deleteProfiles(targetGroupId, expected.keys) { live ->
                                            val protected = buildSet {
                                                add(DataStore.selectedProxy)
                                                if (DataStore.serviceState.canStop) add(DataStore.currentProfile)
                                            }
                                            val candidates = live.filter { p ->
                                                p.status !in 0..1 && p.speedTestDownloadBitsPerSecond <= 0L &&
                                                    p.speedTestUploadBitsPerSecond <= 0L
                                            }
                                            candidates.filter { it.id !in protected && expected[it.id] == it.endpointFingerprint() }
                                                .mapTo(hashSetOf()) { it.id }
                                        }
                                        GroupManager.postReload(targetGroupId)
                                    }
                                }
                                .setNegativeButton(R.string.no, null)
                                .show()
                        }
                    }
                }
            }

            R.id.action_remove_duplicate -> {
                runOnDefaultDispatcher {
                    val targetGroupId = DataStore.currentGroupId()
                    val profiles = SagerDatabase.proxyDao.getByGroup(targetGroupId)
                    val protectedIds = buildSet {
                        if (DataStore.selectedProxy > 0L) add(DataStore.selectedProxy)
                        if (DataStore.serviceState.canStop && DataStore.currentProfile > 0L) {
                            add(DataStore.currentProfile)
                        }
                    }
                    val toClear = selectDuplicateProfilesToDelete(
                        profiles = profiles,
                        keyOf = { Protocols.Deduplication(it.requireBean(), it.displayType()) },
                        idOf = { it.id },
                        protectedIds = protectedIds,
                    )
                    if (toClear.isNotEmpty()) {
                        onMainDispatcher {
                            val ctx = context ?: return@onMainDispatcher
                            if (!isAdded) return@onMainDispatcher
                            val hideAddress = DataStore.hideNodeAddress
                            MaterialAlertDialogBuilder(ctx).setTitle(R.string.confirm)
                                .setMessage(
                                    getString(R.string.delete_confirm_prompt) + "\n" +
                                            toClear.mapIndexedNotNull { index, proxyEntity ->
                                                if (index < 20) {
                                                    AddressRedactor.beanTitle(
                                                        proxyEntity.requireBean(),
                                                        hideAddress,
                                                    )
                                                } else if (index == 20) {
                                                    "......"
                                                } else {
                                                    null
                                                }
                                            }.joinToString("\n")
                                )
                                .setPositiveButton(R.string.yes) { _, _ ->
                                    runOnDefaultDispatcher {
                                        val expected = toClear.associate { it.id to it.endpointFingerprint() }
                                        ProfileManager.deleteProfiles(targetGroupId, expected.keys) { live ->
                                            val protected = buildSet {
                                                add(DataStore.selectedProxy)
                                                if (DataStore.serviceState.canStop) add(DataStore.currentProfile)
                                            }
                                            val candidates = selectDuplicateProfilesToDelete(
                                                profiles = live,
                                                keyOf = { Protocols.Deduplication(it.requireBean(), it.displayType()) },
                                                idOf = { it.id },
                                                protectedIds = protected,
                                            )
                                            candidates.filter { it.id !in protected && expected[it.id] == it.endpointFingerprint() }
                                                .mapTo(hashSetOf()) { it.id }
                                        }
                                        GroupManager.postReload(targetGroupId)
                                    }
                                }
                                .setNegativeButton(R.string.no, null)
                                .show()
                        }
                    }
                }
            }

            R.id.action_connection_tcp_ping -> {
                pingTest(false)
            }

            R.id.action_connection_url_test -> {
                urlTest()
            }

            R.id.action_speed_test_group -> {
                confirmSpeedTest()
            }

            R.id.action_speed_test_retry_failed -> {
                retryFailedSpeedTest()
            }

            R.id.action_probe_group_ip_info -> {
                confirmGroupIpInfo()
            }
        }
        return true
    }

    private fun confirmSpeedTest() {
        if (!isAdded) return
        if (DataStore.runningTest) {
            showForceTestDialog { speedTest(force = true) }
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.speed_test_confirm_title)
            .setMessage(R.string.speed_test_confirm_message)
            .setPositiveButton(R.string.speed_test_group) { _, _ -> speedTest() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showForceTestDialog(onForce: () -> Unit) {
        runOnMainDispatcher {
            if (!isAdded) return@runOnMainDispatcher
            MaterialAlertDialogBuilder(requireContext())
                .setMessage(R.string.connection_test_running_force)
                .setPositiveButton(R.string.connection_test_force) { _, _ -> onForce() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    internal fun supportsCardEntry(entity: ProxyEntity): Boolean = when (entity.type) {
        ProxyEntity.TYPE_CONFIG, ProxyEntity.TYPE_CHAIN, ProxyEntity.TYPE_NEKO -> false
        else -> true
    }

    internal fun supportsCardExit(entity: ProxyEntity): Boolean =
        entity.type != ProxyEntity.TYPE_NEKO && !entity.needExternal()

    internal fun supportsCardIpProbe(entity: ProxyEntity): Boolean =
        supportsCardEntry(entity) || supportsCardExit(entity)

    /**
     * Builds a Surge-styled two-line `CharSequence` rendering both Entry IP + ISP (`入口`)
     * and verified Exit IP + ISP (`出口`) with semantic badge colors and screenshot redaction.
     *
     * @param ctx Android context used to resolve Surge theme colors and localized badge strings.
     * @param entity Proxy profile entity whose persisted/literal Entry and Exit metadata is read.
     * @param hide When `true`, masks IP octets/hextets and scrubs raw server hostnames.
     * @return Formatted `CharSequence` when at least one Entry or Exit IP is available, or `null`.
     */
    internal fun formatIpInfoSpannable(
        ctx: android.content.Context,
        entity: ProxyEntity,
        hide: Boolean,
    ): CharSequence? {
        if (!supportsCardIpProbe(entity)) return null
        val canReadEntry = supportsCardEntry(entity)
        val rawHost = if (canReadEntry) entity.requireBean().serverAddress.orEmpty() else ""
        val literalEntry = if (canReadEntry) {
            rawHost.trim().removeSurrounding("[", "]").takeIf(IpInfoStore::isIpLiteral)
        } else {
            null
        }
        val entryIp = literalEntry ?: entity.entryIp.takeIf { canReadEntry && IpInfoStore.isIpLiteral(it) }
        val entryProviderRaw = if (entryIp != null &&
            (entity.entryIp.isBlank() || IpInfoStore.sameIp(entity.entryIp, entryIp))
        ) {
            entity.entryProvider
        } else {
            ""
        }
        val exitIp = entity.exitIp.takeIf(IpInfoStore::isIpLiteral)
        val exitProviderRaw = entity.exitProvider
        if (entryIp == null && exitIp == null) return null

        val entryBadgeColor = ctx.getColorAttr(R.attr.primaryOrTextPrimary)
        val exitBadgeColor = ctx.getColour(R.color.surge_green)
        val relayTagColor = ctx.getColour(R.color.surge_amber)
        val ipTextColor = ctx.getColour(R.color.surge_text_primary)
        val metaTextColor = ctx.getColour(R.color.surge_text_secondary)

        fun appendTelemetryRow(
            builder: SpannableStringBuilder,
            badgeText: String,
            badgeColor: Int,
            rawIp: String,
            rawProvider: String,
            fallbackHint: String?,
            topologyModeTag: String? = null,
            topologyModeColor: Int = exitBadgeColor,
        ) {
            if (builder.isNotEmpty()) builder.append('\n')
            val badgeStart = builder.length
            builder.append(badgeText)
            builder.setSpan(ForegroundColorSpan(badgeColor), badgeStart, builder.length, SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                badgeStart,
                builder.length,
                SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            builder.append("  ")

            val maskedIp = AddressRedactor.maskIp(rawIp, hide)
            val ipStart = builder.length
            builder.append(maskedIp)
            builder.setSpan(ForegroundColorSpan(ipTextColor), ipStart, builder.length, SPAN_EXCLUSIVE_EXCLUSIVE)

            val scrubbedProvider = (if (hide) AddressRedactor.scrub(rawProvider, rawHost) else rawProvider).trim()
            val detail = scrubbedProvider.ifBlank { fallbackHint.orEmpty() }
            if (detail.isNotBlank()) {
                val metaStart = builder.length
                builder.append(" · ").append(detail)
                builder.setSpan(ForegroundColorSpan(metaTextColor), metaStart, builder.length, SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (!topologyModeTag.isNullOrBlank()) {
                builder.append(' ')
                val modeStart = builder.length
                builder.append(topologyModeTag)
                builder.setSpan(
                    ForegroundColorSpan(topologyModeColor),
                    modeStart,
                    builder.length,
                    SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }

        val builder = SpannableStringBuilder()
        if (entryIp != null) {
            val unprobedLiteralHint = if (entryProviderRaw.isBlank() && exitIp == null) {
                ctx.getString(R.string.card_ip_tap_isp_hint)
            } else {
                null
            }
            appendTelemetryRow(
                builder = builder,
                badgeText = ctx.getString(R.string.card_entry_badge),
                badgeColor = entryBadgeColor,
                rawIp = entryIp,
                rawProvider = entryProviderRaw,
                fallbackHint = unprobedLiteralHint,
            )
        }
        if (exitIp != null) {
            val isDirectTopology = entryIp != null && IpInfoStore.sameIp(entryIp, exitIp)
            val modeTag = when {
                entryIp == null -> null
                isDirectTopology -> ctx.getString(R.string.topology_mode_direct)
                else -> ctx.getString(R.string.topology_mode_relay)
            }
            val modeColor = if (isDirectTopology) exitBadgeColor else relayTagColor
            appendTelemetryRow(
                builder = builder,
                badgeText = ctx.getString(R.string.card_exit_badge),
                badgeColor = exitBadgeColor,
                rawIp = exitIp,
                rawProvider = exitProviderRaw,
                fallbackHint = null,
                topologyModeTag = modeTag,
                topologyModeColor = modeColor,
            )
        }
        return builder.takeIf { it.isNotEmpty() }
    }

    private fun sameProbeProfile(a: ProxyEntity, b: ProxyEntity): Boolean =
        a.id == b.id && a.groupId == b.groupId && a.type == b.type && a.requireBean() == b.requireBean()

    private fun sameProbeGroup(a: ProxyGroup, b: ProxyGroup): Boolean =
        a.id == b.id && a.frontProxy == b.frontProxy && a.landingProxy == b.landingProxy &&
            a.effectiveNodeDnsList() == b.effectiveNodeDnsList()

    private fun ensureTopologyDisplayEnabled() = Unit

    private fun applyTopologyOutcomeOnMain(id: Long, outcome: IpCardProbeOutcome?) {
        activeGroupFragments().forEach { fragment ->
            if (outcome != null) {
                fragment.adapter?.updateTopologyResult(
                    profileId = id,
                    entryIp = outcome.entryIp,
                    entryProvider = outcome.entryProvider,
                    exitIp = outcome.exitIp,
                    exitProvider = outcome.exitProvider,
                    updatedAt = outcome.updatedAt,
                )
            } else {
                val idx = fragment.adapter?.configurationIdList?.indexOf(id) ?: -1
                if (idx >= 0) fragment.adapter?.notifyItemChanged(idx)
            }
        }
    }

    private fun confirmNodeIpInfo(id: Long) {
        if (!isResumed || ipInfoDialog?.isShowing == true) return
        if (ipInfoJob?.isActive == true) {
            snackbar(R.string.card_ip_probe_busy).show()
            return
        }
        if (DataStore.ipProbeConsentGranted) {
            requestNodeIpInfo(id, isSilent = false)
            return
        }
        ipInfoDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.card_ip_probe)
            .setMessage(R.string.card_ip_probe_disclosure)
            .setPositiveButton(R.string.card_ip_probe) { _, _ ->
                DataStore.ipProbeConsentGranted = true
                requestNodeIpInfo(id, isSilent = false)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Automatically refreshes Entry/Exit IP & ISP for the currently connected proxy node when
     * the user has already granted one-time probe consent and the node lacks cached telemetry.
     */
    fun onActiveNodeConnectedRefreshIp() {
        if (select || !isAdded || !DataStore.ipProbeConsentGranted) return
        val selectedId = DataStore.selectedProxy
        if (selectedId <= 0L || ipInfoJob?.isActive == true || DataStore.runningTest) return
        val lastFail = autoProbeFailureAt[selectedId] ?: 0L
        if (lastFail > 0L && System.currentTimeMillis() - lastFail < AUTO_PROBE_FAILURE_COOLDOWN_MS) {
            return
        }
        runOnDefaultDispatcher {
            val entity = SagerDatabase.proxyDao.getById(selectedId) ?: return@runOnDefaultDispatcher
            val isMissingTelemetry = entity.exitIp.isBlank() ||
                (supportsCardEntry(entity) && entity.entryProvider.isBlank())
            if (!isMissingTelemetry || !supportsCardIpProbe(entity)) return@runOnDefaultDispatcher
            onMainDispatcher {
                if (isAdded && ipInfoJob?.isActive != true && !DataStore.runningTest) {
                    requestNodeIpInfo(selectedId, isSilent = true)
                }
            }
        }
    }

    private fun cancelActiveSingleIpProbe() {
        ipInfoJob?.cancel()
        ipInfoJob = null
        val oldProbingId = probingProxyId
        if (oldProbingId != null) {
            probingProxyId = null
            val refreshCard = {
                if (isAdded) {
                    applyTopologyOutcomeOnMain(oldProbingId, null)
                    refreshSurgeStatusHeader()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                refreshCard()
            } else {
                runOnMainDispatcher { refreshCard() }
            }
        }
    }

    private fun requestNodeIpInfo(id: Long, isSilent: Boolean = false) {
        if (view == null || ipInfoJob?.isActive == true) return
        if (DataStore.runningTest) {
            if (!isSilent && isResumed) {
                showForceTestDialog {
                    cancelAllTests(releaseToken = true)
                    requestNodeIpInfo(id, isSilent = false)
                }
            }
            return
        }
        probingProxyId = id
        applyTopologyOutcomeOnMain(id, null)
        refreshSurgeStatusHeader()
        if (!isSilent && isResumed) snackbar(R.string.card_ip_probe_started).show()
        val launchedJob = viewLifecycleOwner.lifecycleScope.launch {
            var outcome: IpCardProbeOutcome? = null
            var wasCancelled = false
            try {
                outcome = withContext(Dispatchers.IO) {
                    probeAndPersistNodeIpInfo(id)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                wasCancelled = true
                throw e
            } catch (e: Exception) {
                Logs.w(e)
            } finally {
                if (outcome?.hasVerifiedExit == true) {
                    autoProbeFailureAt.remove(id)
                } else if (!wasCancelled) {
                    recordBoundedProbeFailure(
                        cache = autoProbeFailureAt,
                        profileId = id,
                        nowMs = System.currentTimeMillis(),
                        cooldownMs = AUTO_PROBE_FAILURE_COOLDOWN_MS,
                        maxEntries = MAX_AUTO_PROBE_FAILURE_CACHE_SIZE,
                    )
                }
                if (probingProxyId == id) {
                    probingProxyId = null
                }
                if (ipInfoJob === coroutineContext[Job]) {
                    ipInfoJob = null
                }
                withContext(Dispatchers.Main.immediate + NonCancellable) {
                    applyTopologyOutcomeOnMain(id, outcome)
                    refreshSurgeStatusHeader()
                }
                withContext(NonCancellable + Dispatchers.IO) {
                    ProfileManager.postUpdate(id, true)
                }
            }
            if (!isSilent && isResumed) {
                snackbar(
                    getString(
                        when {
                            outcome == null -> R.string.card_ip_probe_failed
                            !outcome.hasVerifiedExit -> R.string.card_ip_probe_entry_only
                            else -> R.string.card_ip_probe_complete
                        }
                    )
                ).show()
            }
        }
        ipInfoJob = launchedJob
    }

    private data class IpCardProbeOutcome(
        val entryIp: String,
        val entryProvider: String,
        val exitIp: String,
        val exitProvider: String,
        val updatedAt: Long,
    ) {
        val hasEntry: Boolean get() = entryIp.isNotBlank()
        val hasVerifiedExit: Boolean get() = exitIp.isNotBlank()
    }

    /**
     * Resolves a node's Entry IP + ISP and verified Exit IP + ISP inside a single isolated
     * `BoxInstance` lifecycle, then atomically persists both to Room SQLite.
     *
     * WHY: Running DNS lookup, exit verification (`probeExitViaBox`), and entry ASN lookup
     * (`ownerViaBox`) over the same in-memory `BoxInstance` supports every sing-box DNS transport
     * (`https`, `h3`, `tls`, `quic`, `udp`), supports WireGuard endpoints and proxy chains, and
     * bypasses carrier censorship against GeoIP endpoints even when the main VPN service is stopped.
     */
    private suspend fun probeAndPersistNodeIpInfo(id: Long): IpCardProbeOutcome? {
        val dao = SagerDatabase.proxyDao
        val profile = dao.getById(id) ?: return null
        val group = SagerDatabase.groupDao.getById(profile.groupId) ?: return null
        if (!supportsCardIpProbe(profile)) return null

        val canReadEntry = supportsCardEntry(profile)
        val canTestExit = supportsCardExit(profile)
        val host = if (canReadEntry) profile.requireBean().serverAddress.orEmpty().trim() else ""
        val resolvers = group.effectiveNodeDnsList()

        val generated = if (canTestExit) {
            runCatching { io.nekohasekai.sagernet.fmt.buildConfig(profile, forTest = true) }
                .onFailure { Logs.w(it) }
                .getOrNull()
        } else {
            null
        }
        val canStartBox = generated != null && generated.externalIndex.none { it.chain.isNotEmpty() }

        var resolvedEntry: String? = null
        var entryOwnerLabel = ""
        var exitOwner: io.nekohasekai.sagernet.ipinfo.IpOwner? = null

        val box = if (canStartBox) {
            runCatching {
                libcore.Libcore.newTestSingBoxInstance(
                    generated!!.config,
                    moe.matsuri.nb4a.net.LocalResolverImpl,
                )
            }.onFailure { Logs.w(it) }.getOrNull()
        } else {
            null
        }

        val cancellation = box?.let { io.nekohasekai.sagernet.ktx.cancelPendingBoxOperationsOnCancellation(it) }
        try {
            val isBoxStarted = if (box != null) {
                runCatching { box.start(); true }.onFailure { Logs.w(it) }.getOrDefault(false)
            } else {
                false
            }
            val activeBox = if (isBoxStarted) box else null

            if (canReadEntry && host.isNotEmpty()) {
                resolvedEntry = resolveNodeEntryIp(host, group.id, resolvers, activeBox)
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()

            if (activeBox != null) {
                exitOwner = IpInfoStore.probeExitViaBox(activeBox, EXIT_PROBE_TIMEOUT_MS)
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()

            if (resolvedEntry != null) {
                entryOwnerLabel = if (exitOwner != null &&
                    IpInfoStore.sameIp(resolvedEntry, exitOwner.ip) &&
                    exitOwner.label().isNotBlank()
                ) {
                    exitOwner.label()
                } else {
                    // WHY: Only reuse activeBox for entry GeoIP if exitOwner succeeded; if the node
                    // itself timed out, pass null so ownerViaBox falls back immediately without
                    // waiting for dead-tunnel timeouts.
                    IpInfoStore.ownerViaBox(
                        box = if (exitOwner != null) activeBox else null,
                        ip = resolvedEntry,
                        timeoutMs = OWNER_PROBE_TIMEOUT_MS,
                    )?.label().orEmpty()
                }
            }
        } finally {
            cancellation?.dispose()
            runCatching { box?.close() }
        }

        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val hideInLogs = DataStore.hideNodeAddress
        if (resolvedEntry == null && exitOwner == null) {
            runCatching {
                val safeTitle = if (hideInLogs) "#$id" else profile.displayName()
                libcore.Libcore.nekoLogPrintln("WARN [topology] $safeTitle: no entry or exit resolved")
            }
            return null
        }

        val now = System.currentTimeMillis()
        val persisted = SagerDatabase.instance.runInTransaction<IpCardProbeOutcome?> {
            val current = dao.getById(id) ?: return@runInTransaction null
            val currentGroup = SagerDatabase.groupDao.getById(current.groupId) ?: return@runInTransaction null
            if (!sameProbeProfile(profile, current) || !sameProbeGroup(group, currentGroup)) {
                return@runInTransaction null
            }

            val finalEntryIp = resolvedEntry ?: current.entryIp
            val finalEntryProvider = when {
                entryOwnerLabel.isNotBlank() -> entryOwnerLabel
                resolvedEntry != null && IpInfoStore.sameIp(current.entryIp, resolvedEntry) -> current.entryProvider
                resolvedEntry == null -> current.entryProvider
                else -> ""
            }
            val finalExitIp = exitOwner?.ip.orEmpty()
            val finalExitProvider = exitOwner?.label().orEmpty()

            dao.updateIpInfo(
                proxyId = id,
                entryIp = finalEntryIp,
                entryProvider = finalEntryProvider,
                exitIp = finalExitIp,
                exitProvider = finalExitProvider,
                updatedAt = now,
            )
            IpCardProbeOutcome(
                entryIp = finalEntryIp,
                entryProvider = finalEntryProvider,
                exitIp = finalExitIp,
                exitProvider = finalExitProvider,
                updatedAt = now,
            )
        }
        if (persisted != null) {
            runCatching {
                val safeTitle = if (hideInLogs) "#$id" else profile.displayName()
                val inIp = AddressRedactor.maskIp(persisted.entryIp, hideInLogs).ifBlank { "-" }
                val outIp = AddressRedactor.maskIp(persisted.exitIp, hideInLogs).ifBlank { "-" }
                libcore.Libcore.nekoLogPrintln(
                    "INFO [topology] $safeTitle: IN=$inIp (${persisted.entryProvider.ifBlank { "-" }}) -> OUT=$outIp (${persisted.exitProvider.ifBlank { "-" }})"
                )
            }
        }
        return persisted
    }

    private suspend fun resolveNodeEntryIp(
        host: String,
        groupId: Long,
        resolvers: List<String>,
        activeBox: libcore.BoxInstance?,
    ): String? {
        if (IpInfoStore.isIpLiteral(host)) {
            return IpInfoStore.resolveEntry(host, emptyList())
        }
        if (activeBox != null) {
            val transportTag = if (resolvers.isNotEmpty()) "dns-group-$groupId" else "dns-direct"
            val viaBox = withContext(Dispatchers.IO) {
                runCatching {
                    activeBox.lookupDomainWithTag(host, transportTag, DNS_PROBE_TIMEOUT_MS)
                }.getOrNull()
            }?.takeIf(IpInfoStore::isUsableEntryIp)
            if (viaBox != null) return viaBox
        }
        return IpInfoStore.resolveEntry(host, resolvers)
    }

    private fun confirmGroupIpInfo() {
        if (!isAdded) return
        ensureTopologyDisplayEnabled()
        if (DataStore.ipProbeConsentGranted) {
            probeGroupIpInfo(force = false)
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.action_probe_group_ip_info)
            .setMessage(R.string.card_ip_probe_disclosure)
            .setPositiveButton(R.string.card_ip_probe) { _, _ ->
                DataStore.ipProbeConsentGranted = true
                probeGroupIpInfo(force = false)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Batch-probes node topology (Entry/Exit IP, ASN/ISP, and Relay/Direct mode) across all
     * supported nodes in the active group with bounded concurrency ([GROUP_IP_PROBE_CONCURRENCY]),
     * live in-memory card updates, and minimize/cancel controls unified under [ActiveTestHandle].
     */
    fun probeGroupIpInfo(force: Boolean = false) {
        if (!isAdded) return
        ensureTopologyDisplayEnabled()
        val testToken = acquireOrPromptTestToken(force) {
            probeGroupIpInfo(force = true)
        }
        if (testToken == 0) return
        cancelActiveSingleIpProbe()

        val group = DataStore.currentGroup()
        val titleText = "${group.displayName()} · ${getString(R.string.card_ip_probe_short)}"
        val binding = LayoutProgressListBinding.inflate(layoutInflater)
        binding.progressCircular.isGone = true
        binding.progressLinear.isVisible = true
        binding.progressLinear.max = 1
        binding.progressLinear.setProgressCompat(0, false)

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(titleText)
            .setView(binding.root)
            .setPositiveButton(R.string.minimize, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setCancelable(false)
            .show()

        val workerJobs = java.util.Collections.synchronizedList(mutableListOf<Job>())
        var coordinatorJob: Job? = null
        val handle = ActiveTestHandle(token = testToken, dialog = dialog) {
            coordinatorJob?.cancel()
            synchronized(workerJobs) { workerJobs.toList() }.forEach { it.cancel() }
        }
        activeTestHandle = handle

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!DataStore.isTestTokenActive(testToken)) return@setOnClickListener
            handle.isHidden = true
            handle.notification = ConnectionTestNotification(dialog.context, titleText)
            dialog.hide()
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            handle.cancel(dismissDialog = true)
        }

        coordinatorJob = runOnDefaultDispatcher {
            var totalCount = 0
            val successCount = AtomicInteger(0)
            var wasCompletedNormally = false
            try {
                val targets = SagerDatabase.proxyDao.getByGroup(group.id).filter(::supportsCardIpProbe)
                if (targets.isEmpty()) return@runOnDefaultDispatcher
                totalCount = targets.size
                val completedCount = AtomicInteger(0)
                val queue = ConcurrentLinkedQueue(targets)

                onMainDispatcher {
                    if (!DataStore.isTestTokenActive(testToken)) return@onMainDispatcher
                    binding.progressLinear.max = totalCount
                    binding.progressLinear.setProgressCompat(0, false)
                    binding.progress.text = "0 / $totalCount"
                }

                val workerCount = minOf(GROUP_IP_PROBE_CONCURRENCY, totalCount)
                repeat(workerCount) {
                    workerJobs.add(launch(Dispatchers.IO) {
                        while (isActive && DataStore.isTestTokenActive(testToken)) {
                            val item = queue.poll() ?: break
                            val safeItemName = AddressRedactor.beanTitle(
                                item.requireBean(),
                                DataStore.hideNodeAddress,
                            )
                            onMainDispatcher {
                                if (!handle.isHidden && isAdded && DataStore.isTestTokenActive(testToken)) {
                                    binding.nowTesting.text = getString(
                                        R.string.group_ip_probe_testing,
                                        safeItemName,
                                    )
                                }
                            }
                            val outcome = runCatching { probeAndPersistNodeIpInfo(item.id) }
                                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                                .getOrNull()
                            if (outcome != null) {
                                successCount.incrementAndGet()
                            }
                            if (!isActive || !DataStore.isTestTokenActive(testToken)) break
                            val done = completedCount.incrementAndGet()
                            val notifName = AddressRedactor.beanTitle(
                                item.requireBean(),
                                DataStore.hideNodeAddress,
                            )
                            onMainDispatcher {
                                if (!isAdded || !DataStore.isTestTokenActive(testToken)) return@onMainDispatcher
                                if (outcome != null) {
                                    applyTopologyOutcomeOnMain(item.id, outcome)
                                }
                                handle.notification?.updateNotification(done, totalCount, done >= totalCount, notifName)
                                if (!handle.isHidden) {
                                    binding.progress.text = "$done / $totalCount"
                                    binding.progressLinear.setProgressCompat(done, true)
                                }
                                if (item.id == DataStore.selectedProxy) {
                                    refreshSurgeStatusHeader()
                                }
                            }
                        }
                    })
                }
                synchronized(workerJobs) { workerJobs.toList() }.joinAll()
                wasCompletedNormally = DataStore.isTestTokenActive(testToken)
            } finally {
                withContext(Dispatchers.Main.immediate + NonCancellable) {
                    if (dialog.isShowing) {
                        runCatching { dialog.dismiss() }
                    }
                    handle.notification?.updateNotification(0, 0, true)
                    handle.notification = null
                    handle.dialog = null
                    handle.isHidden = false
                    if (activeTestHandle === handle) {
                        activeTestHandle = null
                    }
                    refreshSurgeStatusHeader()
                    if (wasCompletedNormally && isResumed && totalCount > 0) {
                        snackbar(getString(R.string.group_topology_complete, successCount.get(), totalCount)).show()
                    }
                }
                DataStore.releaseTestToken(testToken)
            }
        }
    }

    /**
     * Cancels only the test owned by *this* [ConfigurationFragment] instance without
     * invalidating a global [DataStore] test token owned by another [ConfigurationFragment]
     * (such as a minimized group test on the main screen when a `select = true` picker closes).
     */
    private fun cancelOwnActiveTest() {
        cancelActiveSingleIpProbe()
        val previous = activeTestHandle ?: return
        activeTestHandle = null
        previous.cancel(dismissDialog = true)
        DataStore.releaseTestToken(previous.token)
    }

    /**
     * Cancels whichever group/node test (speedTest, pingTest, or urlTest) is currently
     * tracked by [activeTestHandle], dismisses its dialog, and clears its notification.
     *
     * @param releaseToken When `true`, also invalidates and releases [DataStore]'s test token.
     * Pass `false` when immediately claiming a replacement token via [DataStore.forceTestToken].
     */
    private fun cancelAllTests(releaseToken: Boolean = true) {
        cancelActiveSingleIpProbe()
        val previous = activeTestHandle
        activeTestHandle = null
        previous?.cancel(dismissDialog = true)
        if (releaseToken) {
            // Invalidate any stale token (even if a cancelled run stalled before finally) and release.
            DataStore.releaseTestToken(DataStore.forceTestToken())
        }
    }

    /**
     * Acquires an exclusive test token or prompts the user to force-replace a running test.
     *
     * When [force] is `true`, cancels the previous active test and atomically swaps to a new
     * token without momentarily releasing the slot to `0`.
     */
    private fun acquireOrPromptTestToken(force: Boolean, onForceConfirm: () -> Unit): Int {
        if (force) {
            cancelAllTests(releaseToken = false)
            return DataStore.forceTestToken()
        }
        val token = DataStore.acquireTestToken()
        if (token == 0) {
            showForceTestDialog(onForceConfirm)
        }
        return token
    }

    private fun retryFailedSpeedTest(force: Boolean = false) {
        if (!isAdded) return
        val preToken = acquireOrPromptTestToken(force) { retryFailedSpeedTest(force = true) }
        if (preToken == 0) return
        cancelActiveSingleIpProbe()
        val group = DataStore.currentGroup()
        runOnDefaultDispatcher {
            val allProfiles = SagerDatabase.proxyDao.getByGroup(group.id)
            val failedProfiles = allProfiles.filter { p -> p.hasFailedSpeedTest() }
            onMainDispatcher {
                if (!isAdded) {
                    DataStore.releaseTestToken(preToken)
                    return@onMainDispatcher
                }
                if (failedProfiles.isEmpty()) {
                    DataStore.releaseTestToken(preToken)
                    android.widget.Toast.makeText(
                        requireContext(),
                        R.string.speed_test_no_failed_nodes,
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                } else {
                    speedTest(targetProfiles = failedProfiles, force = force, preAcquiredToken = preToken)
                }
            }
        }
    }

    fun speedTest(
        targetProfile: ProxyEntity? = null,
        targetProfiles: List<ProxyEntity>? = null,
        force: Boolean = false,
        preAcquiredToken: Int = 0,
    ) {
        if (!isAdded) {
            if (preAcquiredToken != 0) DataStore.releaseTestToken(preAcquiredToken)
            return
        }
        val testToken = if (preAcquiredToken != 0) {
            preAcquiredToken
        } else {
            acquireOrPromptTestToken(force) {
                speedTest(targetProfile, targetProfiles, force = true)
            }
        }
        if (testToken == 0) return
        cancelActiveSingleIpProbe()

        val group = DataStore.currentGroup()
        val isSingle = targetProfile != null
        val titleText = when {
            isSingle -> AddressRedactor.beanTitle(
                targetProfile!!.requireBean(),
                DataStore.hideNodeAddress,
            )
            targetProfiles != null -> getString(R.string.speed_test_retry_failed)
            else -> getString(R.string.speed_test_group)
        }

        val binding = LayoutProgressListBinding.inflate(layoutInflater)
        binding.progressCircular.isGone = true
        binding.progressLinear.isVisible = true
        binding.progressLinear.max = 1
        binding.progressLinear.setProgressCompat(0, false)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(titleText)
            .setView(binding.root)
            .setPositiveButton(R.string.minimize, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setCancelable(false)
            .show()

        val runner = SpeedTestQueueRunner<ProxyEntity>(
            sessionFactory = { AndroidSpeedTestSession(it, measureLoadedLatency = isSingle) },
            failureSnapshot = { profile, error ->
                SpeedTestSnapshot(
                    profileId = profile.id,
                    profileName = AddressRedactor.beanTitle(
                        profile.requireBean(),
                        DataStore.hideNodeAddress,
                    ),
                    mode = DataStore.speedTestMode,
                    stage = SpeedTestQueueRunner.STAGE_ERROR,
                    error = Protocols.sanitizeErrorMessage(error.readableMessage),
                    done = true,
                )
            },
        )

        var workerJob: Job? = null
        val handle = ActiveTestHandle(token = testToken, dialog = dialog) {
            runner.cancel()
            workerJob?.cancel()
        }
        activeTestHandle = handle

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!DataStore.isTestTokenActive(testToken)) return@setOnClickListener
            handle.isHidden = true
            handle.notification = ConnectionTestNotification(
                dialog.context,
                "[$titleText] ${getString(R.string.speed_test_group)}",
            )
            dialog.hide()
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            handle.cancel(dismissDialog = true)
        }

        workerJob = runOnDefaultDispatcher {
            val failures = mutableMapOf<Long, TestFailure>()
            var testFailure: TestFailure? = null
            var singleResult: SpeedTestSnapshot? = null
            try {
                val profiles = targetProfiles ?: if (targetProfile != null) listOf(targetProfile) else SagerDatabase.proxyDao.getByGroup(group.id)
                if (profiles.isEmpty()) {
                    return@runOnDefaultDispatcher
                }
                val profilesById = profiles.associateBy { it.id }
                val endpoints = profiles.associate { it.id to (it.groupId to it.endpointFingerprint()) }
                fun persistIfCurrent(id: Long, update: () -> Int): Boolean =
                    SagerDatabase.instance.runInTransaction(java.util.concurrent.Callable {
                        val row = SagerDatabase.proxyDao.getById(id) ?: return@Callable false
                        DataStore.isTestTokenActive(testToken) &&
                            endpoints[id] == (row.groupId to row.endpointFingerprint()) && update() > 0
                    })
                onMainDispatcher {
                    if (!DataStore.isTestTokenActive(testToken)) return@onMainDispatcher
                    binding.progressLinear.max = profiles.size
                    binding.progressLinear.setProgressCompat(0, false)
                    binding.progress.text = "0 / ${profiles.size}"
                }
                runner.run(profiles) { index, total, sample ->
                    if (!DataStore.isTestTokenActive(testToken)) return@run
                    if (isSingle && sample.done && !sample.cancelled) singleResult = sample
                    if (sample.done && !sample.cancelled && sample.error.isNotBlank()) {
                        failures[sample.profileId] = TestFailure.fromError(sample.error, speedTest = true)
                    }
                    val sanitizedSampleError = if (sample.error.isNotBlank()) {
                        Protocols.sanitizeErrorMessage(sample.error)
                    } else {
                        ""
                    }
                    val outcome = SpeedTestOutcome.completedOrNull(
                        mode = sample.mode,
                        stage = sample.stage,
                        done = sample.done,
                        cancelled = sample.cancelled,
                        error = sanitizedSampleError,
                        downloadBitsPerSecond = sample.downloadBitsPerSecond,
                        uploadBitsPerSecond = sample.uploadBitsPerSecond,
                    )
                    val measuredLatencyMs = sample.latencyMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                    if (outcome != null && persistIfCurrent(sample.profileId) {
                        SagerDatabase.proxyDao.updateSpeedTestResult(
                            proxyId = sample.profileId,
                            mode = outcome.mode,
                            downloadBitsPerSecond = outcome.downloadBitsPerSecond,
                            uploadBitsPerSecond = outcome.uploadBitsPerSecond,
                            latencyMs = measuredLatencyMs,
                        )
                    }) {
                        runOnMainDispatcher {
                            if (!DataStore.isTestTokenActive(testToken)) return@runOnMainDispatcher
                            activeGroupFragments().forEach { fragment ->
                                fragment.adapter?.updateSpeedTestResult(sample.profileId, outcome, measuredLatencyMs)
                            }
                        }
                    } else if (sample.done && !sample.cancelled && sanitizedSampleError.isNotBlank() &&
                        persistIfCurrent(sample.profileId) {
                            SagerDatabase.proxyDao.updateSpeedTestFailure(sample.profileId, sanitizedSampleError)
                        }
                    ) {
                        runOnMainDispatcher {
                            if (!DataStore.isTestTokenActive(testToken)) return@runOnMainDispatcher
                            activeGroupFragments().forEach { fragment ->
                                fragment.adapter?.configurationList?.get(sample.profileId)?.let { p ->
                                    p.speedTestMode = SpeedTestOutcome.MODE_FAILED
                                    p.speedTestDownloadBitsPerSecond = 0L
                                    p.speedTestUploadBitsPerSecond = 0L
                                    if (p.status != 1) {
                                        p.status = 2
                                        p.error = sanitizedSampleError
                                    }
                                    val idx = fragment.adapter?.configurationIdList?.indexOf(sample.profileId) ?: -1
                                    if (idx >= 0) fragment.adapter?.notifyItemChanged(idx)
                                }
                            }
                        }
                    }
                    runOnMainDispatcher {
                        if (!isAdded || !DataStore.isTestTokenActive(testToken)) return@runOnMainDispatcher
                        val hideNow = DataStore.hideNodeAddress
                        val profileEntity = profilesById[sample.profileId]
                        val safeProfileName = when {
                            profileEntity != null -> AddressRedactor.beanTitle(profileEntity.requireBean(), hideNow)
                            hideNow -> AddressRedactor.scrub(sample.profileName)
                            else -> sample.profileName
                        }
                        val stageLabel = speedTestStageLabel(sample.stage)
                        val compactLabel = "$safeProfileName · $stageLabel"
                        val detail = formatSpeedTestSnapshot(sample, safeProfileName, hideNow)
                        (activity as? MainActivity)?.binding?.stats?.updateLiveSpeedTest(
                            statusLabel = compactLabel,
                            downloadBitsPerSecond = sample.downloadBitsPerSecond,
                            uploadBitsPerSecond = sample.uploadBitsPerSecond,
                        )
                        handle.notification?.updateNotification(index + 1, total, false, compactLabel)
                        if (!handle.isHidden && isAdded) {
                            val completed = completedSpeedTestCount(index, total, sample.done)
                            binding.nowTesting.text = detail
                            binding.progress.text = "$completed / $total"
                            binding.progressLinear.setProgressCompat(completed, true)
                        }
                    }
                }
                if (DataStore.isTestTokenActive(testToken) &&
                    (group.order == GroupOrder.BY_DOWNLOAD_SPEED || group.order == GroupOrder.BY_UPLOAD_SPEED)
                ) {
                    GroupManager.postReload(group.id)
                }
                delay(800)
            } catch (_: kotlinx.coroutines.CancellationException) {
                runOnMainDispatcher {
                    if (!handle.isHidden && isAdded && DataStore.isTestTokenActive(testToken)) {
                        binding.nowTesting.text = getString(R.string.speed_test_stage_cancelled)
                    }
                }
            } catch (e: Exception) {
                Logs.w(e)
                testFailure = TestFailure.fromError(e.readableMessage, speedTest = true)
            } finally {
                withContext(Dispatchers.Main.immediate + NonCancellable) {
                    (activity as? MainActivity)?.binding?.stats?.clearLiveSpeedTest()
                    if (dialog.isShowing) {
                        runCatching { dialog.dismiss() }
                    }
                    handle.notification?.updateNotification(0, 0, true)
                    handle.notification = null
                    handle.dialog = null
                    handle.isHidden = false
                    // Only clear the shared active handle if this run still owns it;
                    // never clobber a newly forced run's state.
                    if (activeTestHandle === handle) {
                        activeTestHandle = null
                    }
                    if (isAdded && DataStore.isTestTokenActive(testToken)) {
                        val counts = failures.values.groupingBy { it }.eachCount().toMutableMap()
                        testFailure?.let { counts[it] = counts.getOrDefault(it, 0) + 1 }
                        if (counts.isNotEmpty()) {
                            val phase = singleResult?.failureStage?.takeIf { it.isNotBlank() }
                            showSpeedTestFailures(
                                counts, targetProfile?.diagnosticProtocol(), phase?.let(::speedTestStageLabel),
                            )
                        } else if (singleResult?.let { it.downloadLatencyMs > 0 || it.uploadLatencyMs > 0 } == true) {
                            showLoadedSpeedResult(requireNotNull(singleResult), targetProfile)
                        }
                    }
                }
                DataStore.releaseTestToken(testToken)
                if (shouldAutoTriggerSingleSpeedTestIpProbe(
                        isSingle = isSingle,
                        hasTargetProfile = targetProfile != null,
                        consentGranted = DataStore.ipProbeConsentGranted,
                        hasFailures = failures.isNotEmpty(),
                        hasTestFailure = testFailure != null,
                        singleResult = singleResult,
                    )
                ) {
                    val refreshed = SagerDatabase.proxyDao.getById(targetProfile!!.id)
                    if (refreshed != null && refreshed.exitIp.isBlank() && supportsCardIpProbe(refreshed)) {
                        onMainDispatcher {
                            if (isAdded && ipInfoJob?.isActive != true && !DataStore.runningTest) {
                                requestNodeIpInfo(refreshed.id, isSilent = true)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Opens the DoH Manager from the top-right toolbar menu.
     *
     * When the active tab is a subscription group, launches [PrivateDnsDialogHelper.showManagerForGroup]
     * directly with `autoInspectDns = true` so users land straight in subscription DoH detection/management.
     * When on a basic group (e.g. "My group") while subscription groups exist, lets the user either
     * configure manual DoH for the current group or jump straight into any subscription's DoH detector.
     */
    private fun openDohManagerFromMainMenu(targetGroupId: Long? = null) {
        val hostActivity = activity as? androidx.appcompat.app.AppCompatActivity ?: return
        if (targetGroupId != null && targetGroupId > 0L) {
            PrivateDnsDialogHelper.showManagerForGroup(
                activity = hostActivity,
                groupId = targetGroupId,
                autoInspectDns = true,
            )
            return
        }
        runOnDefaultDispatcher {
            val currentGroup = DataStore.currentGroup()
            if (currentGroup.type == GroupType.SUBSCRIPTION) {
                onMainDispatcher {
                    if (!isAdded || hostActivity.isFinishing || hostActivity.isDestroyed) return@onMainDispatcher
                    PrivateDnsDialogHelper.showManagerForGroup(
                        activity = hostActivity,
                        groupId = currentGroup.id,
                        autoInspectDns = true,
                    )
                }
                return@runOnDefaultDispatcher
            }
            val subscriptionGroups = SagerDatabase.groupDao.allGroups()
                .filter { it.type == GroupType.SUBSCRIPTION }
            onMainDispatcher {
                if (!isAdded || hostActivity.isFinishing || hostActivity.isDestroyed) return@onMainDispatcher
                if (subscriptionGroups.isEmpty()) {
                    PrivateDnsDialogHelper.showManagerForGroup(
                        activity = hostActivity,
                        groupId = currentGroup.id,
                        autoInspectDns = false,
                    )
                    return@onMainDispatcher
                }
                val targets = ArrayList<ProxyGroup>(subscriptionGroups.size + 1).apply {
                    add(currentGroup)
                    addAll(subscriptionGroups)
                }
                val labels = Array(targets.size) { index ->
                    val grp = targets[index]
                    if (index == 0) {
                        getString(R.string.doh_manager_current_group_item, grp.displayName())
                    } else {
                        getString(R.string.doh_manager_subscription_item, grp.displayName())
                    }
                }
                MaterialAlertDialogBuilder(hostActivity)
                    .setTitle(R.string.doh_manager_pick_target)
                    .setItems(labels) { _, which ->
                        val chosen = targets.getOrNull(which) ?: return@setItems
                        PrivateDnsDialogHelper.showManagerForGroup(
                            activity = hostActivity,
                            groupId = chosen.id,
                            autoInspectDns = chosen.type == GroupType.SUBSCRIPTION,
                        )
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun openSubscriptionConfigFromMainMenu() {
        runOnDefaultDispatcher {
            val currentGroup = DataStore.currentGroup()
            if (currentGroup.type == GroupType.SUBSCRIPTION) {
                onMainDispatcher {
                    if (!isAdded) return@onMainDispatcher
                    startActivity(
                        Intent(requireContext(), SubscriptionConfigActivity::class.java).apply {
                            putExtra(SubscriptionConfigActivity.EXTRA_GROUP_ID, currentGroup.id)
                        }
                    )
                }
                return@runOnDefaultDispatcher
            }
            val subscriptionGroups = SagerDatabase.groupDao.allGroups()
                .filter { it.type == GroupType.SUBSCRIPTION }
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                when {
                    subscriptionGroups.isEmpty() -> snackbar(R.string.group_not_subscription).show()
                    subscriptionGroups.size == 1 -> {
                        startActivity(
                            Intent(requireContext(), SubscriptionConfigActivity::class.java).apply {
                                putExtra(SubscriptionConfigActivity.EXTRA_GROUP_ID, subscriptionGroups.single().id)
                            }
                        )
                    }
                    else -> {
                        val names = subscriptionGroups.map { it.displayName() }.toTypedArray()
                        MaterialAlertDialogBuilder(requireContext())
                            .setTitle(R.string.subscription_config_view_edit)
                            .setItems(names) { _, which ->
                                val chosen = subscriptionGroups.getOrNull(which) ?: return@setItems
                                startActivity(
                                    Intent(requireContext(), SubscriptionConfigActivity::class.java).apply {
                                        putExtra(SubscriptionConfigActivity.EXTRA_GROUP_ID, chosen.id)
                                    }
                                )
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                }
            }
        }
    }

    private fun speedTestStageLabel(stage: String): String = when (stage) {
        SpeedTestQueueRunner.STAGE_DISCOVERY -> getString(R.string.speed_test_stage_discovery)
        SpeedTestQueueRunner.STAGE_LATENCY -> getString(R.string.speed_test_stage_latency)
        SpeedTestQueueRunner.STAGE_DOWNLOAD -> getString(R.string.speed_test_stage_download)
        SpeedTestQueueRunner.STAGE_UPLOAD -> getString(R.string.speed_test_stage_upload)
        SpeedTestQueueRunner.STAGE_COMPLETE -> getString(R.string.speed_test_stage_complete)
        SpeedTestQueueRunner.STAGE_CANCELLED -> getString(R.string.speed_test_stage_cancelled)
        SpeedTestQueueRunner.STAGE_ERROR -> getString(R.string.speed_test_stage_error)
        else -> getString(R.string.speed_test_stage_pending)
    }

    private fun showSpeedTestFailures(
        failures: Map<TestFailure, Int>,
        protocol: String?,
        phase: String?,
    ) {
        val label = failures.keys.singleOrNull()?.label ?: R.string.speed_test_stage_error
        snackbar(label).setAction(R.string.test_diagnostics) {
            context?.showTestDiagnostics(R.string.speed_test_group, failures, protocol = protocol, phase = phase)
        }.show()
    }

    private fun showLoadedSpeedResult(snapshot: SpeedTestSnapshot, profile: ProxyEntity?) {
        snackbar(R.string.speed_test_stage_complete).setAction(R.string.speed_test_loaded_details) {
            val ctx = context ?: return@setAction
            val hideNow = DataStore.hideNodeAddress
            val name = profile?.let { AddressRedactor.beanTitle(it.requireBean(), hideNow) }
                ?: if (hideNow) AddressRedactor.scrub(snapshot.profileName) else snapshot.profileName
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.speed_test_loaded_details)
                .setMessage(formatSpeedTestSnapshot(snapshot, name, hideNow))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }.show()
    }

    private fun formatSpeedTestSnapshot(
        snapshot: SpeedTestSnapshot,
        safeProfileName: String,
        hideAddress: Boolean,
    ): String {
        val stage = speedTestStageLabel(snapshot.stage)
        val ctx = context ?: app
        return buildString {
            append(safeProfileName).append(" — ").append(stage)
            if (snapshot.downloadBitsPerSecond > 0) append('\n').append(
                getString(
                    R.string.speed_test_download_format,
                    getString(R.string.speed_test_rate_mbps, snapshot.downloadBitsPerSecond / 1_000_000.0),
                    Formatter.formatFileSize(ctx, snapshot.downloadBytes),
                )
            )
            if (snapshot.uploadBitsPerSecond > 0) append('\n').append(
                getString(
                    R.string.speed_test_upload_format,
                    getString(R.string.speed_test_rate_mbps, snapshot.uploadBitsPerSecond / 1_000_000.0),
                    Formatter.formatFileSize(ctx, snapshot.uploadBytes),
                )
            )
            if (snapshot.latencyMs > 0) append('\n').append(
                getString(R.string.speed_test_latency_format, snapshot.latencyMs)
            )
            if (snapshot.downloadLatencyMs > 0) append('\n').append(
                getString(R.string.speed_test_download_latency, snapshot.downloadLatencyMs)
            )
            if (snapshot.uploadLatencyMs > 0) append('\n').append(
                getString(R.string.speed_test_upload_latency, snapshot.uploadLatencyMs)
            )
            val server = listOf(snapshot.serverName, snapshot.serverCountry)
                .filter { it.isNotBlank() }
                .joinToString(", ")
                .let { if (hideAddress) AddressRedactor.scrub(it) else it }
            if (server.isNotBlank()) append('\n').append(getString(R.string.speed_test_server_format, server))
            if (snapshot.error.isNotBlank()) {
                append('\n').append(getString(TestFailure.fromError(snapshot.error, speedTest = true).label))
            }
        }
    }

    inner class TestDialog(private val testToken: Int) {
        val binding = LayoutProgressListBinding.inflate(layoutInflater).apply {
            progressCircular.isGone = true
            progressLinear.isVisible = true
            progressLinear.max = 1
            progressLinear.setProgressCompat(0, false)
        }
        val builder = MaterialAlertDialogBuilder(requireContext()).setView(binding.root)
            .setPositiveButton(R.string.minimize) { _, _ ->
                minimize()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                cancel()
            }
            .setCancelable(false)

        lateinit var cancel: () -> Unit
        lateinit var minimize: () -> Unit

        val dialogStatus = AtomicInteger(0) // 1: hidden 2: cancelled
        @Volatile
        var notification: ConnectionTestNotification? = null

        val results: MutableSet<ProxyEntity> = ConcurrentHashMap.newKeySet()
        @Volatile
        var proxyN = 0
        val finishedN = AtomicInteger(0)

        fun update(profile: ProxyEntity) {
            if (!DataStore.isTestTokenActive(testToken)) return
            if (dialogStatus.get() != 2) {
                results.add(profile)
            }
            runOnMainDispatcher {
                if (!DataStore.isTestTokenActive(testToken)) return@runOnMainDispatcher
                val context = context ?: return@runOnMainDispatcher
                val progress = finishedN.addAndGet(1)
                val status = dialogStatus.get()
                val hideAddress = DataStore.hideNodeAddress
                val safeName = AddressRedactor.beanTitle(profile.requireBean(), hideAddress)
                notification?.updateNotification(
                    progress,
                    proxyN,
                    progress >= proxyN || status == 2,
                    safeName,
                )
                if (status >= 1) return@runOnMainDispatcher
                if (!isAdded) return@runOnMainDispatcher

                // refresh dialog

                var profileStatusText: String? = null
                var profileStatusColor = 0

                when (profile.status) {
                    -1 -> {
                        val raw = Protocols.sanitizeErrorMessage(profile.error.orEmpty())
                        profileStatusText = if (hideAddress) AddressRedactor.scrub(raw) else raw
                        profileStatusColor = context.getColorAttr(android.R.attr.textColorSecondary)
                    }

                    0 -> {
                        profileStatusText = getString(R.string.connection_test_testing)
                        profileStatusColor = context.getColorAttr(android.R.attr.textColorSecondary)
                    }

                    1 -> {
                        profileStatusText = getString(R.string.available, profile.ping)
                        profileStatusColor = context.getColour(R.color.material_green_500)
                    }

                    2 -> {
                        val raw = Protocols.sanitizeErrorMessage(profile.error.orEmpty())
                        profileStatusText = if (hideAddress) AddressRedactor.scrub(raw) else raw
                        profileStatusColor = context.getColour(R.color.material_red_500)
                    }

                    3 -> {
                        val err = profile.error ?: ""
                        val msg = Protocols.genFriendlyMsg(err)
                        val displayMsg = if (msg != err) msg else getString(R.string.unavailable)
                        profileStatusText = if (hideAddress) AddressRedactor.scrub(displayMsg) else displayMsg
                        profileStatusColor = context.getColour(R.color.material_red_500)
                    }
                }

                val text = SpannableStringBuilder().apply {
                    append("\n" + safeName)
                    append("\n")
                    append(
                        profile.displayType(),
                        ForegroundColorSpan(context.getProtocolColor(profile.type)),
                        SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    append(" ")
                    append(
                        profileStatusText ?: "",
                        ForegroundColorSpan(profileStatusColor),
                        SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    append("\n")
                }

                binding.nowTesting.text = text
                binding.progress.text = "$progress / $proxyN"
                if (proxyN > 0) {
                    binding.progressLinear.max = proxyN
                    binding.progressLinear.setProgressCompat(progress.coerceAtMost(proxyN), true)
                }
            }
        }

    }

    @OptIn(DelicateCoroutinesApi::class)
    @Suppress("EXPERIMENTAL_API_USAGE")
    fun pingTest(icmpPing: Boolean, force: Boolean = false) {
        if (!isAdded) return
        val testToken = acquireOrPromptTestToken(force) {
            pingTest(icmpPing, force = true)
        }
        if (testToken == 0) return
        cancelActiveSingleIpProbe()

        val test = TestDialog(testToken)
        val dialog = test.builder.show()
        val testJobs = java.util.Collections.synchronizedList(mutableListOf<Job>())
        val group = DataStore.currentGroup()
        val groupDns = group.effectiveNodeDnsList()

        var mainJob: Job? = null
        val handle = ActiveTestHandle(token = testToken, dialog = dialog) {
            test.dialogStatus.set(2)
            mainJob?.cancel()
            synchronized(testJobs) { testJobs.toList() }.forEach { it.cancel() }
        }
        activeTestHandle = handle

        test.cancel = {
            handle.cancel(dismissDialog = true)
        }
        test.minimize = {
            if (DataStore.isTestTokenActive(testToken)) {
                test.dialogStatus.set(1)
                val safeGroupName = if (DataStore.hideNodeAddress) {
                    AddressRedactor.scrub(group.displayName())
                } else {
                    group.displayName()
                }
                val notif = ConnectionTestNotification(
                    dialog.context,
                    "[$safeGroupName] ${getString(R.string.connection_test)}"
                )
                test.notification = notif
                handle.notification = notif
                handle.isHidden = true
                dialog.hide()
            }
        }

        mainJob = runOnDefaultDispatcher {
            var initialFingerprints: Map<Long, String> = emptyMap()
            try {
                val profilesList = SagerDatabase.proxyDao.getByGroup(group.id).filter {
                    if (icmpPing) {
                        it.requireBean().canICMPing()
                    } else {
                        it.requireBean().canTCPing()
                    }
                }
                initialFingerprints = profilesList.associate { it.id to it.endpointFingerprint() }
                test.proxyN = profilesList.size
                if (profilesList.isEmpty()) {
                    return@runOnDefaultDispatcher
                }
                onMainDispatcher {
                    if (isAdded && DataStore.isTestTokenActive(testToken)) {
                        test.binding.progressLinear.max = profilesList.size
                        test.binding.progressLinear.setProgressCompat(0, false)
                        test.binding.progress.text = "0 / ${profilesList.size}"
                    }
                }
                val profiles = ConcurrentLinkedQueue(profilesList)
                val workerCount = minOf(DataStore.connectionTestConcurrent.coerceAtLeast(1), profilesList.size)
                repeat(workerCount) {
                    testJobs.add(launch(Dispatchers.IO) {
                        while (isActive && DataStore.isTestTokenActive(testToken)) {
                            val profile = profiles.poll() ?: break

                            profile.status = 0
                            var address = profile.requireBean().serverAddress.orEmpty()
                            if (!address.isIpAddress()) {
                                // Honor group-level DNS when configured; otherwise resolve via
                                // underlyingNetwork with FakeIP rejection to avoid TUN poisoning.
                                val resolved = if (groupDns.isNotEmpty() || !group.requiresNodeDnsAdoption()) {
                                    runCatching { IpInfoStore.resolveEntry(address, groupDns) }.getOrNull()
                                } else {
                                    null
                                }
                                if (resolved != null) {
                                    address = resolved
                                }
                            }
                            if (!isActive || !DataStore.isTestTokenActive(testToken)) break
                            if (!address.isIpAddress()) {
                                profile.status = 2
                                profile.error = app.getString(R.string.connection_test_domain_not_found)
                                test.update(profile)
                                continue
                            }
                            try {
                                if (icmpPing) {
                                    // ICMP ping disabled in favor of TCPing/URLTest.
                                } else {
                                    val socket =
                                        SagerNet.underlyingNetwork?.socketFactory?.createSocket()
                                            ?: Socket()
                                    try {
                                        socket.soTimeout = 3000
                                        socket.bind(InetSocketAddress(0))
                                        val start = SystemClock.elapsedRealtime()
                                        socket.connect(
                                            InetSocketAddress(
                                                address, profile.requireBean().serverPort!!
                                            ), 3000
                                        )
                                        if (!isActive || !DataStore.isTestTokenActive(testToken)) break
                                        profile.status = 1
                                        profile.ping = (SystemClock.elapsedRealtime() - start).toInt()
                                        test.update(profile)
                                    } finally {
                                        socket.closeQuietly()
                                    }
                                }
                            } catch (e: Exception) {
                                if (!isActive || !DataStore.isTestTokenActive(testToken)) break
                                val message = Protocols.sanitizeErrorMessage(e.readableMessage)

                                if (icmpPing) {
                                    profile.status = 2
                                    profile.error = app.getString(R.string.connection_test_unreachable)
                                } else {
                                    profile.status = 2
                                    when {
                                        !message.contains("failed:") -> profile.error =
                                            app.getString(R.string.connection_test_timeout)

                                        else -> when {
                                            message.contains("ECONNREFUSED") -> {
                                                profile.error =
                                                    app.getString(R.string.connection_test_refused)
                                            }

                                            message.contains("ENETUNREACH") -> {
                                                profile.error =
                                                    app.getString(R.string.connection_test_unreachable)
                                            }

                                            else -> {
                                                profile.status = 3
                                                profile.error = message
                                            }
                                        }
                                    }
                                }
                                test.update(profile)
                            }
                        }
                    })
                }

                synchronized(testJobs) { testJobs.toList() }.joinAll()
            } finally {
                withContext(NonCancellable) {
                    // Persist results only if this test token was NOT superseded by a forced newer run.
                    if (DataStore.isTestTokenActive(testToken)) {
                        persistBatchConnectivityResults(group, test.results, initialFingerprints)
                    }
                    withContext(Dispatchers.Main.immediate) {
                        test.dialogStatus.set(2)
                        runCatching { dialog.dismiss() }
                        test.notification?.updateNotification(0, 0, true)
                        test.notification = null
                        handle.notification = null
                        handle.dialog = null
                        handle.isHidden = false
                        if (activeTestHandle === handle) {
                            activeTestHandle = null
                        }
                    }
                    DataStore.releaseTestToken(testToken)
                }
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun urlTest(force: Boolean = false) {
        if (!isAdded) return
        val testToken = acquireOrPromptTestToken(force) {
            urlTest(force = true)
        }
        if (testToken == 0) return
        cancelActiveSingleIpProbe()

        val test = TestDialog(testToken)
        val dialog = test.builder.show()
        val testJobs = java.util.Collections.synchronizedList(mutableListOf<Job>())
        val group = DataStore.currentGroup()

        var mainJob: Job? = null
        val handle = ActiveTestHandle(token = testToken, dialog = dialog) {
            test.dialogStatus.set(2)
            mainJob?.cancel()
            synchronized(testJobs) { testJobs.toList() }.forEach { it.cancel() }
        }
        activeTestHandle = handle

        test.cancel = {
            handle.cancel(dismissDialog = true)
        }
        test.minimize = {
            if (DataStore.isTestTokenActive(testToken)) {
                test.dialogStatus.set(1)
                val safeGroupName = if (DataStore.hideNodeAddress) {
                    AddressRedactor.scrub(group.displayName())
                } else {
                    group.displayName()
                }
                val notif = ConnectionTestNotification(
                    dialog.context,
                    "[$safeGroupName] ${getString(R.string.connection_test)}"
                )
                test.notification = notif
                handle.notification = notif
                handle.isHidden = true
                dialog.hide()
            }
        }

        mainJob = runOnDefaultDispatcher {
            var initialFingerprints: Map<Long, String> = emptyMap()
            try {
                val profilesList = SagerDatabase.proxyDao.getByGroup(group.id)
                initialFingerprints = profilesList.associate { it.id to it.endpointFingerprint() }
                test.proxyN = profilesList.size
                if (profilesList.isEmpty()) {
                    return@runOnDefaultDispatcher
                }
                onMainDispatcher {
                    if (isAdded && DataStore.isTestTokenActive(testToken)) {
                        test.binding.progressLinear.max = profilesList.size
                        test.binding.progressLinear.setProgressCompat(0, false)
                        test.binding.progress.text = "0 / ${profilesList.size}"
                    }
                }
                val profiles = ConcurrentLinkedQueue(profilesList)
                val workerCount = minOf(DataStore.connectionTestConcurrent.coerceAtLeast(1), profilesList.size)
                repeat(workerCount) {
                    testJobs.add(launch(Dispatchers.IO) {
                        val urlTest = UrlTest() // note: this is NOT in bg process
                        while (isActive && DataStore.isTestTokenActive(testToken)) {
                            val profile = profiles.poll() ?: break
                            profile.status = 0

                            try {
                                val result = urlTest.doTest(profile)
                                profile.status = 1
                                profile.ping = result
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: PluginManager.PluginNotFoundException) {
                                profile.status = 2
                                profile.error = Protocols.sanitizeErrorMessage(e.readableMessage)
                            } catch (e: Exception) {
                                profile.status = 3
                                profile.error = Protocols.sanitizeErrorMessage(e.readableMessage)
                            }

                            test.update(profile)
                        }
                    })
                }

                synchronized(testJobs) { testJobs.toList() }.joinAll()
            } finally {
                withContext(NonCancellable) {
                    // Only write back results when this run still owns the active token;
                    // superseded runs must never overwrite newer test results in Room.
                    if (DataStore.isTestTokenActive(testToken)) {
                        persistBatchConnectivityResults(group, test.results, initialFingerprints)
                    }
                    withContext(Dispatchers.Main.immediate) {
                        test.dialogStatus.set(2)
                        runCatching { dialog.dismiss() }
                        test.notification?.updateNotification(0, 0, true)
                        test.notification = null
                        handle.notification = null
                        handle.dialog = null
                        handle.isHidden = false
                        if (activeTestHandle === handle) {
                            activeTestHandle = null
                        }
                    }
                    DataStore.releaseTestToken(testToken)
                }
            }
        }
    }

    inner class GroupPagerAdapter : FragmentStateAdapter(this),
        ProfileManager.Listener,
        GroupManager.Listener {

        var selectedGroupIndex = 0
        var groupList: ArrayList<ProxyGroup> = ArrayList()
        @Volatile
        private var groupListSnapshot: List<ProxyGroup> = emptyList()
        var groupFragments: HashMap<Long, GroupFragment> = HashMap()

        private fun updateGroupTabVisibility() {
            val hideTab = groupList.size < 2
            tabLayout.isGone = hideTab
            groupTabDivider?.isGone = hideTab
        }

        fun reload(now: Boolean = false) {

            if (!select && ::groupPager.isInitialized) {
                groupPager.unregisterOnPageChangeCallback(updateSelectedCallback)
            }

            runOnDefaultDispatcher {
                var newGroupList = ArrayList(SagerDatabase.groupDao.allGroups())
                if (newGroupList.isEmpty()) {
                    DataStore.ensureDefaultGroup()
                    newGroupList = ArrayList(SagerDatabase.groupDao.allGroups())
                }
                newGroupList.find { it.ungrouped }?.let {
                    if (SagerDatabase.proxyDao.countByGroup(it.id) == 0L) {
                        newGroupList.remove(it)
                    }
                }

                val currentGroups = groupListSnapshot
                var selectedGroup = selectedItem?.groupId ?: DataStore.currentGroupId()
                var set = false
                if (selectedGroup > 0L) {
                    selectedGroupIndex = newGroupList.indexOfFirst { it.id == selectedGroup }
                    set = selectedGroupIndex >= 0
                } else if (currentGroups.size == 1) {
                    selectedGroup = currentGroups[0].id
                    if (DataStore.selectedGroup != selectedGroup) {
                        DataStore.selectedGroup = selectedGroup
                    }
                }

                val runFunc = if (now) {
                    activity?.let { it::runOnUiThread }
                } else if (::groupPager.isInitialized) {
                    groupPager::post
                } else {
                    null
                }
                if (runFunc != null) {
                    runFunc {
                        if (!isAdded || view == null || !::groupPager.isInitialized || !::tabLayout.isInitialized) {
                            return@runFunc
                        }
                        groupList = newGroupList
                        groupListSnapshot = newGroupList.toList()
                        notifyDataSetChanged()
                        if (set && selectedGroupIndex in groupList.indices) {
                            groupPager.setCurrentItem(selectedGroupIndex, false)
                        }
                        updateGroupTabVisibility()
                        updateSubscriptionMenuItem()
                        toolbar.elevation = 0F
                        groupPager.unregisterOnPageChangeCallback(updateSelectedCallback)
                        groupPager.unregisterOnPageChangeCallback(filterCurrentTabOnPageSelected)
                        if (!select) {
                            groupPager.registerOnPageChangeCallback(updateSelectedCallback)
                        } else {
                            // Picker mode keeps the inline search bar visible too: re-apply
                            // the active query when switching group tabs without mutating
                            // the main screen's persisted selectedGroup.
                            groupPager.registerOnPageChangeCallback(filterCurrentTabOnPageSelected)
                        }
                    }
                }
            }
        }

        init {
            reload(true)
        }

        override fun getItemCount(): Int {
            return groupList.size
        }

        override fun createFragment(position: Int): Fragment {
            return GroupFragment().apply {
                proxyGroup = groupList[position]
                groupFragments[proxyGroup.id] = this
                if (position == selectedGroupIndex) {
                    selected = true
                }
            }
        }

        override fun getItemId(position: Int): Long {
            return groupList[position].id
        }

        override fun containsItem(itemId: Long): Boolean {
            return groupList.any { it.id == itemId }
        }

        override suspend fun groupAdd(group: ProxyGroup) {
            tabLayout.post {
                if (!isAdded || view == null) return@post
                groupList.add(group)
                groupListSnapshot = groupList.toList()
                notifyItemInserted(groupList.size - 1)
                updateGroupTabVisibility()
                tabLayout.getTabAt(groupList.size - 1)?.select()
                updateSubscriptionMenuItem()
            }
        }

        override suspend fun groupRemoved(groupId: Long) {
            tabLayout.post {
                if (!isAdded || view == null) return@post
                val index = groupList.indexOfFirst { it.id == groupId }
                if (index < 0) return@post
                groupList.removeAt(index)
                groupListSnapshot = groupList.toList()
                groupFragments.remove(groupId)
                notifyItemRemoved(index)
                updateGroupTabVisibility()
                updateSubscriptionMenuItem()
            }
        }

        override suspend fun groupUpdated(group: ProxyGroup) {
            tabLayout.post {
                if (!isAdded || view == null) return@post
                val index = groupList.indexOfFirst { it.id == group.id }
                if (index < 0) return@post
                groupList[index] = group
                groupListSnapshot = groupList.toList()
                tabLayout.getTabAt(index)?.text = group.displayName()
                updateSubscriptionMenuItem()
            }
        }

        override suspend fun groupUpdated(groupId: Long) = Unit

        override suspend fun onAdd(profile: ProxyEntity) {
            if (groupListSnapshot.find { it.id == profile.groupId } == null) {
                DataStore.selectedGroup = profile.groupId
                reload()
            }
        }

        override suspend fun onUpdated(data: TrafficData) = Unit

        override suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean) = Unit

        override suspend fun onRemoved(groupId: Long, profileId: Long) {
            val group = groupListSnapshot.find { it.id == groupId } ?: return
            if (group.ungrouped && SagerDatabase.proxyDao.countByGroup(groupId) == 0L) {
                reload()
            }
        }
    }

    class GroupFragment : Fragment() {

        lateinit var proxyGroup: ProxyGroup
        @Volatile
        private var pendingGroupOrder: Int? = null
        var selected = false

        fun isGroupInitialized(): Boolean = ::proxyGroup.isInitialized

        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?,
        ): View {
            return LayoutProfileListBinding.inflate(inflater).root
        }

        lateinit var undoManager: UndoSnackbarManager<ProxyEntity>
        var adapter: ConfigurationAdapter? = null

        override fun onSaveInstanceState(outState: Bundle) {
            super.onSaveInstanceState(outState)

            if (::proxyGroup.isInitialized) {
                outState.putParcelable("proxyGroup", proxyGroup)
            }
        }

        override fun onViewStateRestored(savedInstanceState: Bundle?) {
            super.onViewStateRestored(savedInstanceState)

            savedInstanceState?.getParcelable<ProxyGroup>("proxyGroup")?.also {
                proxyGroup = it
                onViewCreated(requireView(), null)
            }
        }

        private val isEnabled: Boolean
            get() {
                return DataStore.serviceState.let { it.canStop || it == BaseService.State.Stopped }
            }

        lateinit var layoutManager: LinearLayoutManager
        lateinit var configurationListView: RecyclerView

        val select by lazy {
            try {
                (parentFragment as ConfigurationFragment).select
            } catch (e: Exception) {
                Logs.e(e)
                false
            }
        }
        val selectedItem by lazy {
            try {
                (parentFragment as ConfigurationFragment).selectedItem
            } catch (e: Exception) {
                Logs.e(e)
                null
            }
        }

        override fun onResume() {
            super.onResume()
            if (!::proxyGroup.isInitialized) return

            if (::configurationListView.isInitialized && configurationListView.size == 0) {
                configurationListView.adapter = adapter
                runOnDefaultDispatcher {
                    adapter?.reloadProfiles()
                }
            } else if (!::configurationListView.isInitialized) {
                view?.let { onViewCreated(it, null) }
            }
            if (!::proxyGroup.isInitialized || !::configurationListView.isInitialized) return
            checkOrderMenu()
            configurationListView.requestFocus()
        }

        fun applyLayoutMode() {
            if (!::configurationListView.isInitialized) return
            val mode = DataStore.profileLayoutMode
            layoutManager = if (mode == 1) {
                androidx.recyclerview.widget.GridLayoutManager(context, 2)
            } else {
                FixedLinearLayoutManager(configurationListView)
            }
            configurationListView.layoutManager = layoutManager
            adapter?.notifyDataSetChanged()
        }

        fun checkOrderMenu() {
            if (select) return

            val pf = requireParentFragment() as? ToolbarFragment ?: return
            val menu = pf.toolbar.menu
            val origin = menu.findItem(R.id.action_order_origin)
            val byName = menu.findItem(R.id.action_order_by_name)
            val byDelay = menu.findItem(R.id.action_order_by_delay)
            val byDownload = menu.findItem(R.id.action_order_by_download_speed)
            val byUpload = menu.findItem(R.id.action_order_by_upload_speed)
            when (pendingGroupOrder ?: proxyGroup.order) {
                GroupOrder.ORIGIN -> {
                    origin?.isChecked = true
                }

                GroupOrder.BY_NAME -> {
                    byName?.isChecked = true
                }

                GroupOrder.BY_DELAY -> {
                    byDelay?.isChecked = true
                }

                GroupOrder.BY_DOWNLOAD_SPEED -> {
                    byDownload?.isChecked = true
                }

                GroupOrder.BY_UPLOAD_SPEED -> {
                    byUpload?.isChecked = true
                }
            }

            val layoutSingle = menu.findItem(R.id.action_layout_single)
            val layoutDouble = menu.findItem(R.id.action_layout_double)
            if (DataStore.profileLayoutMode == 1) {
                layoutDouble?.isChecked = true
            } else {
                layoutSingle?.isChecked = true
            }

            fun updateTo(order: Int) {
                val currentOrder = pendingGroupOrder ?: proxyGroup.order
                if (currentOrder == order) return
                pendingGroupOrder = order
                proxyGroup.order = order
                val groupId = proxyGroup.id
                runOnDefaultDispatcher {
                    dbWriteMutex.withLock {
                        val targetOrder = pendingGroupOrder ?: return@withLock
                        val freshGroup = SagerDatabase.groupDao.getById(groupId)?.apply {
                            this.order = targetOrder
                        } ?: proxyGroup.apply {
                            this.order = targetOrder
                        }
                        proxyGroup = freshGroup
                        try {
                            GroupManager.updateGroup(freshGroup)
                        } finally {
                            if (pendingGroupOrder == targetOrder) {
                                pendingGroupOrder = null
                            }
                        }
                    }
                }
            }

            fun updateLayout(mode: Int) {
                if (DataStore.profileLayoutMode == mode) return
                DataStore.profileLayoutMode = mode
                // Apply to all active group fragments in parent
                (parentFragment as? ConfigurationFragment)?.childFragmentManager?.fragments?.forEach { frag ->
                    (frag as? GroupFragment)?.applyLayoutMode()
                }
            }

            origin?.setOnMenuItemClickListener {
                it.isChecked = true
                updateTo(GroupOrder.ORIGIN)
                true
            }
            byName?.setOnMenuItemClickListener {
                it.isChecked = true
                updateTo(GroupOrder.BY_NAME)
                true
            }
            byDelay?.setOnMenuItemClickListener {
                it.isChecked = true
                updateTo(GroupOrder.BY_DELAY)
                true
            }
            byDownload?.setOnMenuItemClickListener {
                it.isChecked = true
                updateTo(GroupOrder.BY_DOWNLOAD_SPEED)
                true
            }
            byUpload?.setOnMenuItemClickListener {
                it.isChecked = true
                updateTo(GroupOrder.BY_UPLOAD_SPEED)
                true
            }
            layoutSingle?.setOnMenuItemClickListener {
                it.isChecked = true
                updateLayout(0)
                true
            }
            layoutDouble?.setOnMenuItemClickListener {
                it.isChecked = true
                updateLayout(1)
                true
            }
        }

        private var itemTouchHelper: ItemTouchHelper? = null

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            if (!::proxyGroup.isInitialized) return

            adapter?.let {
                ProfileManager.removeListener(it)
                GroupManager.removeListener(it)
            }
            itemTouchHelper?.attachToRecyclerView(null)
            itemTouchHelper = null
            configurationListView = view.findViewById(R.id.configuration_list)
            applyLayoutMode()
            adapter = ConfigurationAdapter()
            ProfileManager.addListener(adapter!!)
            GroupManager.addListener(adapter!!)
            configurationListView.adapter = adapter
            configurationListView.setItemViewCacheSize(20)

            if (!select) {
                val hostActivity = activity as? MainActivity ?: return
                undoManager = UndoSnackbarManager(hostActivity, adapter!!)

                itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
                    ItemTouchHelper.UP or ItemTouchHelper.DOWN, ItemTouchHelper.START
                ) {
                    override fun getSwipeDirs(
                        recyclerView: RecyclerView,
                        viewHolder: RecyclerView.ViewHolder,
                    ): Int {
                        return 0
                    }

                    override fun getDragDirs(
                        recyclerView: RecyclerView,
                        viewHolder: RecyclerView.ViewHolder,
                    ): Int {
                        val canDrag = isEnabled &&
                            ::proxyGroup.isInitialized &&
                            (pendingGroupOrder ?: proxyGroup.order) == GroupOrder.ORIGIN &&
                            adapter?.isFilterActive != true
                        return if (canDrag) super.getDragDirs(recyclerView, viewHolder) else 0
                    }

                    override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                    }

                    override fun onMove(
                        recyclerView: RecyclerView,
                        viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder,
                    ): Boolean {
                        if (!::proxyGroup.isInitialized ||
                            (pendingGroupOrder ?: proxyGroup.order) != GroupOrder.ORIGIN ||
                            adapter?.isFilterActive == true
                        ) {
                            return false
                        }
                        val from = viewHolder.bindingAdapterPosition
                        val to = target.bindingAdapterPosition
                        if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) {
                            return false
                        }
                        adapter?.move(from, to)
                        return true
                    }

                    override fun clearView(
                        recyclerView: RecyclerView,
                        viewHolder: RecyclerView.ViewHolder,
                    ) {
                        super.clearView(recyclerView, viewHolder)
                        adapter?.commitMove()
                    }
                }).also {
                    it.attachToRecyclerView(configurationListView)
                }

            }

        }

        private fun detachFromParentGroupMap() {
            if (!::proxyGroup.isInitialized) return
            (parentFragment as? ConfigurationFragment)?.detachGroupFragment(proxyGroup.id, this)
        }

        override fun onDestroyView() {
            itemTouchHelper?.attachToRecyclerView(null)
            itemTouchHelper = null
            adapter?.let {
                ProfileManager.removeListener(it)
                GroupManager.removeListener(it)
            }
            if (::undoManager.isInitialized) {
                undoManager.flush()
            }
            super.onDestroyView()
        }

        override fun onDestroy() {
            itemTouchHelper?.attachToRecyclerView(null)
            itemTouchHelper = null
            adapter?.let {
                ProfileManager.removeListener(it)
                GroupManager.removeListener(it)
            }
            detachFromParentGroupMap()

            super.onDestroy()

            if (!::undoManager.isInitialized) return
            undoManager.flush()
        }

        inner class ConfigurationAdapter : RecyclerView.Adapter<ConfigurationHolder>(),
            ProfileManager.Listener,
            GroupManager.Listener,
            UndoSnackbarManager.Interface<ProxyEntity> {

            init {
                setHasStableIds(true)
            }

            var configurationIdList: MutableList<Long> = mutableListOf()
            val allOrderedIds = ArrayList<Long>()
            val configurationList = HashMap<Long, ProxyEntity>()

            fun updateSpeedTestResult(profileId: Long, outcome: SpeedTestOutcome, latencyMs: Int = 0) {
                val profile = configurationList[profileId] ?: return
                profile.speedTestMode = outcome.mode
                profile.speedTestDownloadBitsPerSecond = outcome.downloadBitsPerSecond
                profile.speedTestUploadBitsPerSecond = outcome.uploadBitsPerSecond
                if (latencyMs > 0) {
                    profile.ping = latencyMs
                    profile.status = 1
                    profile.error = null
                } else if (profile.status != 1) {
                    profile.status = 0
                    profile.error = null
                }
                val index = configurationIdList.indexOf(profileId)
                if (index >= 0) notifyItemChanged(index)
            }

            /**
             * Updates cached topology fields in-place on the adapter's live [ProxyEntity]
             * reference and triggers an immediate item rebind so concurrent traffic ticks
             * (`cbTrafficUpdate`) never overwrite the card with stale topology state.
             */
            fun updateTopologyResult(
                profileId: Long,
                entryIp: String,
                entryProvider: String,
                exitIp: String,
                exitProvider: String,
                updatedAt: Long,
            ) {
                val profile = configurationList[profileId] ?: return
                profile.entryIp = entryIp
                profile.entryProvider = entryProvider
                profile.exitIp = exitIp
                profile.exitProvider = exitProvider
                profile.ipInfoUpdatedAt = updatedAt
                val index = configurationIdList.indexOf(profileId)
                if (index >= 0) {
                    val holder = layoutManager.findViewByPosition(index)
                        ?.let { configurationListView.getChildViewHolder(it) } as? ConfigurationHolder
                    if (holder != null && holder.entity.id == profileId) {
                        holder.bind(profile)
                    } else {
                        notifyItemChanged(index)
                    }
                }
            }

            private fun getItem(profileId: Long): ProxyEntity {
                var profile = configurationList[profileId]
                if (profile == null) {
                    profile = ProfileManager.getProfile(profileId)
                    if (profile != null) {
                        configurationList[profileId] = profile
                    }
                }
                return profile!!
            }

            private fun getItemAt(index: Int) = getItem(configurationIdList[index])

            override fun onCreateViewHolder(
                parent: ViewGroup,
                viewType: Int,
            ): ConfigurationHolder {
                return ConfigurationHolder(
                    LayoutInflater.from(parent.context)
                        .inflate(R.layout.layout_profile, parent, false)
                )
            }

            override fun getItemId(position: Int): Long {
                return configurationIdList[position]
            }

            override fun onBindViewHolder(holder: ConfigurationHolder, position: Int) {
                try {
                    holder.bind(getItemAt(position))
                } catch (ignored: NullPointerException) { // when group deleted
                }
            }

            override fun getItemCount(): Int {
                return configurationIdList.size
            }

            private val updatedOrders = LinkedHashMap<Long, Long>()
            @Volatile
            var activeFilterQuery: String = ""
                private set
            @Volatile
            var isFilterActive: Boolean = false
                private set

            fun filter(name: String) {
                if (name.isEmpty()) {
                    activeFilterQuery = ""
                    isFilterActive = false
                    configurationIdList.clear()
                    configurationIdList.addAll(allOrderedIds)
                    notifyDataSetChanged()
                    return
                }
                activeFilterQuery = name
                isFilterActive = true
                val filtered = filterOrderedProfileIds(
                    allOrderedIds = allOrderedIds,
                    profilesById = configurationList,
                    query = name,
                    hideAddress = DataStore.hideNodeAddress,
                )
                configurationIdList.clear()
                configurationIdList.addAll(filtered)
                notifyDataSetChanged()
            }

            fun move(from: Int, to: Int) {
                if (isFilterActive || !::proxyGroup.isInitialized || (pendingGroupOrder ?: proxyGroup.order) != GroupOrder.ORIGIN) {
                    return
                }
                val moved = synchronized(updatedOrders) {
                    reorderWithUserOrderById(
                        items = configurationIdList,
                        fromIndex = from,
                        toIndex = to,
                        resolveEntity = ::getItem,
                        getId = { it.id },
                        getOrder = { it.userOrder },
                        setOrder = { entity, order -> entity.userOrder = order },
                        updatedOrders = updatedOrders,
                    )
                }
                if (moved) {
                    allOrderedIds.clear()
                    allOrderedIds.addAll(configurationIdList)
                    notifyItemMoved(from, to)
                }
            }

            private val pendingUndoDeleteIds = java.util.Collections.synchronizedSet(HashSet<Long>())

            fun markPendingUndoDelete(profileId: Long) {
                pendingUndoDeleteIds.add(profileId)
            }

            fun commitMove() = runOnDefaultDispatcher {
                dbWriteMutex.withLock {
                    val toSave = synchronized(updatedOrders) {
                        if (updatedOrders.isEmpty()) return@withLock
                        LinkedHashMap(updatedOrders).also { updatedOrders.clear() }
                    }
                    SagerDatabase.instance.runInTransaction {
                        toSave.forEach { (proxyId, order) ->
                            SagerDatabase.proxyDao.updateUserOrder(proxyId, order)
                        }
                    }
                }
            }

            fun remove(pos: Int) {
                if (pos !in configurationIdList.indices) return
                val removedId = configurationIdList.removeAt(pos)
                allOrderedIds.remove(removedId)
                notifyItemRemoved(pos)
            }

            override fun undo(actions: List<Pair<Int, ProxyEntity>>) {
                val restoredIds = actions.map { it.second.id }
                pendingUndoDeleteIds.removeAll(restoredIds)
                for ((index, item) in actions) {
                    configurationListView.post {
                        configurationList[item.id] = item
                        if (item.id !in allOrderedIds) {
                            val safeAllIndex = index.coerceIn(0, allOrderedIds.size)
                            allOrderedIds.add(safeAllIndex, item.id)
                        }
                        val matches = !isFilterActive || matchesProfileSearchQuery(
                            entity = item,
                            lowerQuery = activeFilterQuery.lowercase(),
                            hideAddress = DataStore.hideNodeAddress,
                        )
                        if (matches && item.id !in configurationIdList) {
                            val safeIndex = index.coerceIn(0, configurationIdList.size)
                            configurationIdList.add(safeIndex, item.id)
                            notifyItemInserted(safeIndex)
                        }
                    }
                }
            }

            override fun commit(actions: List<Pair<Int, ProxyEntity>>) {
                val profiles = actions.map { it.second }
                val deletedIds = profiles.map { it.id }
                runOnDefaultDispatcher {
                    try {
                        profiles.groupBy { it.groupId }.forEach { (gid, groupProfiles) ->
                            ProfileManager.deleteProfiles(gid, groupProfiles.map { it.id })
                        }
                    } finally {
                        pendingUndoDeleteIds.removeAll(deletedIds)
                    }
                }
            }

            override suspend fun onAdd(profile: ProxyEntity) {
                if (profile.groupId != proxyGroup.id) return

                configurationListView.post {
                    if (::undoManager.isInitialized) {
                        undoManager.flush()
                    }
                    configurationList[profile.id] = profile
                    if (profile.id !in allOrderedIds) {
                        allOrderedIds.add(profile.id)
                    }
                    val matches = !isFilterActive || matchesProfileSearchQuery(
                        entity = profile,
                        lowerQuery = activeFilterQuery.lowercase(),
                        hideAddress = DataStore.hideNodeAddress,
                    )
                    if (matches && profile.id !in configurationIdList) {
                        val pos = itemCount
                        configurationIdList.add(profile.id)
                        notifyItemInserted(pos)
                    }
                }
            }

            override suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean) {
                if (profile.groupId != proxyGroup.id) return
                configurationListView.post {
                    val oldProfile = configurationList[profile.id]
                    if (oldProfile == null && profile.id !in allOrderedIds) return@post
                    if (::undoManager.isInitialized) {
                        undoManager.flush()
                    }
                    // WHY: Preserve live rx/tx counters directly on the new entity before binding
                    // instead of scheduling a second TrafficData callback that could re-bind a
                    // recycled or not-yet-swapped holder.entity with stale fields.
                    if (noTraffic && oldProfile != null) {
                        profile.rx = oldProfile.rx
                        profile.tx = oldProfile.tx
                    }
                    configurationList[profile.id] = profile
                    val index = configurationIdList.indexOf(profile.id)
                    if (index >= 0) {
                        if (isFilterActive && !matchesProfileSearchQuery(
                                entity = profile,
                                lowerQuery = activeFilterQuery.lowercase(),
                                hideAddress = DataStore.hideNodeAddress,
                            )
                        ) {
                            configurationIdList.removeAt(index)
                            notifyItemRemoved(index)
                        } else {
                            val holder = layoutManager.findViewByPosition(index)
                                ?.let { configurationListView.getChildViewHolder(it) } as? ConfigurationHolder
                            if (holder != null && holder.entity.id == profile.id) {
                                holder.bind(profile)
                            } else {
                                notifyItemChanged(index)
                            }
                        }
                    } else if (isFilterActive && profile.id in allOrderedIds && matchesProfileSearchQuery(
                            entity = profile,
                            lowerQuery = activeFilterQuery.lowercase(),
                            hideAddress = DataStore.hideNodeAddress,
                        )
                    ) {
                        val filtered = filterOrderedProfileIds(
                            allOrderedIds = allOrderedIds,
                            profilesById = configurationList,
                            query = activeFilterQuery,
                            hideAddress = DataStore.hideNodeAddress,
                        )
                        configurationIdList.clear()
                        configurationIdList.addAll(filtered)
                        notifyDataSetChanged()
                    }
                }
            }

            override suspend fun onUpdated(data: TrafficData) {
                try {
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        val latestEntity = configurationList[data.id]
                        if (latestEntity != null) {
                            latestEntity.rx = data.rx
                            latestEntity.tx = data.tx
                        }
                        val index = configurationIdList.indexOf(data.id)
                        if (index < 0) return@onMainDispatcher
                        val holder = layoutManager.findViewByPosition(index)
                            ?.let { configurationListView.getChildViewHolder(it) } as? ConfigurationHolder
                        if (holder != null && holder.entity.id == data.id) {
                            holder.bind(latestEntity ?: holder.entity, data)
                        }
                    }
                } catch (e: Exception) {
                    Logs.w(e)
                }
            }

            override suspend fun onRemoved(groupId: Long, profileId: Long) {
                if (groupId != proxyGroup.id) return
                configurationListView.post {
                    allOrderedIds.remove(profileId)
                    configurationList.remove(profileId)
                    val index = configurationIdList.indexOf(profileId)
                    if (index >= 0) {
                        configurationIdList.removeAt(index)
                        notifyItemRemoved(index)
                    }
                }
            }

            override suspend fun groupAdd(group: ProxyGroup) = Unit
            override suspend fun groupRemoved(groupId: Long) = Unit

            override suspend fun groupUpdated(group: ProxyGroup) {
                if (group.id != proxyGroup.id) return
                proxyGroup = group
                reloadProfiles()
            }

            override suspend fun groupUpdated(groupId: Long) {
                if (groupId != proxyGroup.id) return
                proxyGroup = SagerDatabase.groupDao.getById(groupId) ?: return
                reloadProfiles()
            }

            fun reloadProfiles() {
                val pendingDeletes = synchronized(pendingUndoDeleteIds) { HashSet(pendingUndoDeleteIds) }
                var newProfiles = SagerDatabase.proxyDao.getByGroup(proxyGroup.id)
                    .filterNot { it.id in pendingDeletes }
                when (proxyGroup.order) {
                    GroupOrder.BY_NAME -> {
                        newProfiles = newProfiles.sortedBy { it.displayName() }
                    }

                    GroupOrder.BY_DELAY -> {
                        newProfiles =
                            newProfiles.sortedBy { if (it.status == 1) it.ping else 114514 }
                    }

                    GroupOrder.BY_DOWNLOAD_SPEED -> {
                        newProfiles =
                            newProfiles.sortedByDescending { it.speedTestDownloadBitsPerSecond }
                    }

                    GroupOrder.BY_UPLOAD_SPEED -> {
                        newProfiles =
                            newProfiles.sortedByDescending { it.speedTestUploadBitsPerSecond }
                    }
                }

                val newProfileMap = newProfiles.associateBy { it.id }
                val newProfileIds = newProfiles.map { it.id }
                val selectedProxyId = if (selected) {
                    selectedItem?.id ?: DataStore.selectedProxy
                } else {
                    0L
                }

                configurationListView.post {
                    allOrderedIds.clear()
                    allOrderedIds.addAll(newProfileIds)
                    configurationList.clear()
                    configurationList.putAll(newProfileMap)

                    val parentSearchInput = (parentFragment as? ConfigurationFragment)
                        ?.surgeSearchInput
                    val effectiveQuery = parentSearchInput?.text?.toString() ?: activeFilterQuery
                    activeFilterQuery = effectiveQuery
                    isFilterActive = effectiveQuery.isNotEmpty()

                    configurationIdList.clear()
                    if (isFilterActive) {
                        configurationIdList.addAll(
                            filterOrderedProfileIds(
                                allOrderedIds = allOrderedIds,
                                profilesById = configurationList,
                                query = effectiveQuery,
                                hideAddress = DataStore.hideNodeAddress,
                            )
                        )
                    } else {
                        configurationIdList.addAll(allOrderedIds)
                    }
                    notifyDataSetChanged()

                    val selectedProfileIndex = if (selected && selectedProxyId != 0L) {
                        configurationIdList.indexOf(selectedProxyId)
                    } else {
                        -1
                    }
                    if (selectedProfileIndex != -1) {
                        configurationListView.scrollTo(selectedProfileIndex, true)
                    } else if (configurationIdList.isNotEmpty()) {
                        configurationListView.scrollTo(0, true)
                    }
                }
            }

        }

        private val dbWriteMutex = Mutex()

        inner class ConfigurationHolder(val view: View) : RecyclerView.ViewHolder(view),
            PopupMenu.OnMenuItemClickListener {

            lateinit var entity: ProxyEntity

            val cardView = view as? com.google.android.material.card.MaterialCardView
            val profileName: TextView = view.findViewById(R.id.profile_name)
            val profileType: TextView = view.findViewById(R.id.profile_type)
            val profileAddress: TextView = view.findViewById(R.id.profile_address)
            val profileStatus: TextView = view.findViewById(R.id.profile_status)
            val profileIpInfo: TextView = view.findViewById(R.id.profile_ip_info)
            val profileIpProbe: TextView = view.findViewById(R.id.profile_ip_probe)
            val profileSpeedTest: TextView = view.findViewById(R.id.profile_speed_test)
            val profileActionDivider: View = view.findViewById(R.id.profile_action_divider)
            val profileActionRow: View = view.findViewById(R.id.profile_action_row)

            val trafficText: TextView = view.findViewById(R.id.traffic_text)
            val selectedView: View = view.findViewById(R.id.selected_view)
            val editButton: ImageView = view.findViewById(R.id.edit)
            val shareLayout: LinearLayout = view.findViewById(R.id.share)
            val shareLayer: LinearLayout = view.findViewById(R.id.share_layer)
            val shareButton: ImageView = view.findViewById(R.id.shareIcon)
            val removeButton: ImageView = view.findViewById(R.id.remove)

            private fun speedTestResultText(proxyEntity: ProxyEntity): String? {
                val outcome = SpeedTestOutcome(
                    mode = proxyEntity.speedTestMode,
                    downloadBitsPerSecond = proxyEntity.speedTestDownloadBitsPerSecond,
                    uploadBitsPerSecond = proxyEntity.speedTestUploadBitsPerSecond,
                )
                val rates = outcome.rates()
                if (rates.isEmpty()) return null
                return rates.joinToString("  ") { rate ->
                    val direction = when (rate.direction) {
                        SpeedTestDirection.DOWNLOAD -> "↓"
                        SpeedTestDirection.UPLOAD -> "↑"
                    }
                    "$direction ${getString(R.string.speed_test_rate_mbps, rate.bitsPerSecond / 1_000_000.0)}"
                }
            }

            fun bind(proxyEntity: ProxyEntity, trafficData: TrafficData? = null) {
                val pf = parentFragment as? ConfigurationFragment ?: return
                val isDualColumn = DataStore.profileLayoutMode == 1

                entity = proxyEntity

                if (select) {
                    view.setOnClickListener {
                        (activity as? SelectCallback)?.returnProfile(proxyEntity.id)
                    }
                } else {
                    view.setOnClickListener {
                        runOnDefaultDispatcher {
                            var update: Boolean
                            var deselectedIds: List<Long>
                            pf.profileAccess.withLock {
                                val previousInStore = DataStore.selectedProxy
                                val refreshIds = UiSelectedProfileTracker.onProfileSelected(
                                    proxyEntity.id,
                                    previousInStore,
                                )
                                deselectedIds = refreshIds.filter { it != proxyEntity.id }
                                update = previousInStore != proxyEntity.id || deselectedIds.isNotEmpty()
                                DataStore.selectedProxy = proxyEntity.id
                                onMainDispatcher {
                                    if (!isAdded) return@onMainDispatcher
                                    if (entity.id == proxyEntity.id) {
                                        selectedView.visibility = View.VISIBLE
                                        cardView?.strokeColor = requireContext().getColorAttr(R.attr.selectedColorPrimary)
                                    }
                                    pf.refreshSurgeStatusHeader()
                                }
                            }

                            if (update) {
                                deselectedIds.forEach { oldId ->
                                    ProfileManager.postUpdate(oldId, true)
                                }
                                if (DataStore.serviceState.canStop) {
                                    pf.requestSelectedProfileReload(proxyEntity.id)
                                }
                            } else if (SagerNet.isTv) {
                                if (DataStore.serviceState.started) {
                                    SagerNet.stopService()
                                } else {
                                    SagerNet.startService()
                                }
                            }
                        }
                    }

                    // 测速改为下方显式按钮；长按不再触发，避免与入口查询/滑动冲突。
                }

                val bean = proxyEntity.requireBean()
                val hideAddress = DataStore.hideNodeAddress
                val host = bean.serverAddress.orEmpty()
                profileName.text = AddressRedactor.cardTitle(proxyEntity.displayName(), bean.name, host,
                    getString(R.string.card_hidden_title), hideAddress)
                profileType.text = proxyEntity.displayType()
                profileType.setTextColor(requireContext().getProtocolColor(proxyEntity.type))

                var rx = proxyEntity.rx
                var tx = proxyEntity.tx
                if (trafficData != null) {
                    // use new data
                    tx = trafficData.tx
                    rx = trafficData.rx
                }

                val showTraffic = rx + tx != 0L
                trafficText.isVisible = showTraffic
                if (showTraffic) {
                    trafficText.text = view.context.getString(
                        R.string.traffic,
                        Formatter.formatFileSize(view.context, tx),
                        Formatter.formatFileSize(view.context, rx)
                    )
                }

                val rawAddress = proxyEntity.displayAddress()
                val address = when {
                    bean.name.isNullOrBlank() || !pf.alwaysShowAddress || isDualColumn -> ""
                    hideAddress -> AddressRedactor.redactAddress(rawAddress)
                    showTraffic && rawAddress.length >= 30 -> rawAddress.take(27) + "..."
                    else -> rawAddress
                }
                val stTextForRow = speedTestResultText(proxyEntity)
                val moveTrafficToStatus = showTraffic && proxyEntity.status <= 0 && stTextForRow == null
                profileAddress.text = address
                (trafficText.parent as View).isGone = (!showTraffic || moveTrafficToStatus) && address.isBlank()

                val canProbeIp = !select && pf.supportsCardIpProbe(proxyEntity)
                val ipInfoText = pf.formatIpInfoSpannable(view.context, proxyEntity, hideAddress)
                profileIpInfo.text = ipInfoText ?: ""
                profileIpInfo.isVisible = !ipInfoText.isNullOrBlank()
                profileIpInfo.setOnClickListener(if (canProbeIp && profileIpInfo.isVisible) View.OnClickListener {
                    pf.confirmNodeIpInfo(proxyEntity.id)
                } else null)

                profileSpeedTest.isVisible = !select
                profileSpeedTest.setOnClickListener(if (select) null else View.OnClickListener {
                    pf.speedTest(proxyEntity)
                })
                profileIpProbe.isVisible = canProbeIp
                val isProbingThis = pf.probingProxyId == proxyEntity.id
                profileIpProbe.text = getString(
                    if (isProbingThis) R.string.card_ip_probe_probing else R.string.card_ip_probe_short
                )
                profileIpProbe.setOnClickListener(if (canProbeIp) View.OnClickListener {
                    pf.confirmNodeIpInfo(proxyEntity.id)
                } else null)

                val showActionRow = profileSpeedTest.isVisible || profileIpProbe.isVisible
                profileActionDivider.isVisible = showActionRow
                profileActionRow.isVisible = showActionRow

                val stText = speedTestResultText(proxyEntity)

                if (proxyEntity.status <= 0) {
                    if (stText != null) {
                        profileStatus.text = stText
                        profileStatus.setTextColor(requireContext().getColour(R.color.surge_text_secondary))
                    } else if (showTraffic) {
                        profileStatus.text = trafficText.text
                        profileStatus.setTextColor(requireContext().getColour(R.color.surge_text_secondary))
                        trafficText.text = ""
                    } else {
                        profileStatus.text = ""
                    }
                } else if (proxyEntity.status == 1) {
                    val pingText = getString(R.string.available, proxyEntity.ping)
                    profileStatus.text = if (stText != null) "$pingText\n$stText" else pingText
                    val latencyColorRes = when {
                        proxyEntity.ping <= 150 -> R.color.surge_green
                        proxyEntity.ping <= 350 -> R.color.surge_amber
                        else -> R.color.surge_red
                    }
                    profileStatus.setTextColor(requireContext().getColour(latencyColorRes))
                } else {
                    profileStatus.setTextColor(requireContext().getColour(R.color.surge_red))
                    val rawError = proxyEntity.error.orEmpty()
                    val reason = TestFailure.fromError(rawError)
                    val baseErr = getString(reason.label)
                    profileStatus.text = if (stText != null) "$baseErr\n$stText" else baseErr
                    profileStatus.setOnClickListener(
                        if (rawError.isBlank()) {
                            null
                        } else {
                            View.OnClickListener {
                                val ctx = context ?: return@OnClickListener
                                ctx.showTestDiagnostics(
                                    R.string.connection_test,
                                    mapOf(reason to 1),
                                    if (reason == TestFailure.DNS) {
                                        { pf.openDohManagerFromMainMenu(proxyEntity.groupId) }
                                    } else null,
                                    protocol = proxyEntity.diagnosticProtocol(),
                                )
                            }
                        }
                    )
                }
                if (proxyEntity.status <= 1) {
                    profileStatus.setOnClickListener(null)
                }

                editButton.setOnClickListener {
                    it.context.startActivity(
                        proxyEntity.settingIntent(
                            it.context, proxyGroup.type == GroupType.SUBSCRIPTION
                        )
                    )
                }

                removeButton.setOnClickListener {
                    adapter?.let { listAdapter ->
                        val index = listAdapter.configurationIdList.indexOf(proxyEntity.id)
                        if (index >= 0) {
                            listAdapter.markPendingUndoDelete(proxyEntity.id)
                            listAdapter.remove(index)
                            undoManager.remove(index to proxyEntity)
                        }
                    }
                }

                val selectOrChain = select || proxyEntity.type == ProxyEntity.TYPE_CHAIN || isDualColumn
                shareLayout.isGone = selectOrChain
                editButton.isGone = select
                removeButton.isGone = select || isDualColumn

                proxyEntity.nekoBean?.apply {
                    shareLayout.isGone = true
                }

                val boundEntityId = proxyEntity.id
                runOnDefaultDispatcher {
                    val selected = (selectedItem?.id ?: DataStore.selectedProxy) == boundEntityId
                    if (!select && selected) {
                        UiSelectedProfileTracker.seedIfUnset(boundEntityId)
                    }
                    val started =
                        selected && DataStore.serviceState.started && DataStore.currentProfile == boundEntityId
                    onMainDispatcher {
                        // Guard against fast-scroll ViewHolder recycling or detached Fragment before mutating state.
                        val ctx = context ?: return@onMainDispatcher
                        if (!isAdded || entity.id != boundEntityId) return@onMainDispatcher
                        editButton.isEnabled = !started
                        removeButton.isEnabled = !started
                        selectedView.visibility = if (selected) View.VISIBLE else View.INVISIBLE
                        cardView?.strokeColor = if (selected) {
                            ctx.getColorAttr(R.attr.selectedColorPrimary)
                        } else {
                            ctx.getColour(R.color.card_stroke)
                        }
                    }

                    fun showShare(anchor: View, targetProfile: ProxyEntity) {
                        val ctx = context ?: return
                        val popup = PopupMenu(ctx, anchor)
                        popup.menuInflater.inflate(R.menu.profile_share_menu, popup.menu)

                        when {
                            !targetProfile.haveStandardLink() -> {
                                popup.menu.findItem(R.id.action_group_qr).subMenu?.removeItem(R.id.action_standard_qr)
                                popup.menu.findItem(R.id.action_group_clipboard).subMenu?.removeItem(
                                    R.id.action_standard_clipboard
                                )
                            }

                            !targetProfile.haveLink() -> {
                                popup.menu.removeItem(R.id.action_group_qr)
                                popup.menu.removeItem(R.id.action_group_clipboard)
                            }
                        }

                        if (targetProfile.nekoBean != null) {
                            popup.menu.removeItem(R.id.action_group_configuration)
                        }

                        popup.setOnMenuItemClickListener { menuItem ->
                            handleShareMenuItemClick(menuItem, targetProfile)
                        }
                        popup.show()
                    }

                    if (!(select || proxyEntity.type == ProxyEntity.TYPE_CHAIN)) {
                        onMainDispatcher {
                            val ctx = context ?: return@onMainDispatcher
                            if (!isAdded || entity.id != boundEntityId) return@onMainDispatcher
                            shareLayer.setBackgroundColor(Color.TRANSPARENT)
                            shareButton.setImageResource(R.drawable.ic_social_share)
                            shareButton.setColorFilter(ctx.getColour(R.color.card_icon_tint))
                            shareButton.isVisible = true

                            shareLayout.setOnClickListener {
                                if (isAdded && entity.id == boundEntityId) {
                                    showShare(it, proxyEntity)
                                }
                            }
                        }
                    }
                }

            }

            /** Resolve only via the saved group DNS; never reuse card IPs or call an attribution API. */
            private fun <T> exportWithResolvedIp(
                profile: ProxyEntity,
                render: (ProxyEntity, String?) -> T,
                publish: (T) -> Unit,
            ) {
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val (result, unresolved) = withContext(Dispatchers.IO) {
                            val groupDns = SagerDatabase.groupDao.getById(profile.groupId)?.effectiveNodeDnsList().orEmpty()
                            val snapshot = io.nekohasekai.sagernet.ipinfo.NodeShareExport(groupDns)
                            render(profile, snapshot.entryAddress(profile)) to snapshot.unresolvedCount
                        }
                        if (!isAdded) return@launch
                        publish(result)
                        if (unresolved != 0) {
                            (activity as? MainActivity)?.snackbar(R.string.share_entry_ip_unavailable)?.show()
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        (activity as? MainActivity)?.snackbar(R.string.action_export_err)?.show()
                    }
                }
            }

            fun showCode(link: String, name: String) {
                QRCodeDialog(link, name).showAllowingStateLoss(parentFragmentManager)
            }

            fun export(link: String) {
                val success = SagerNet.trySetPrimaryClip(link, sensitive = true)
                (activity as? MainActivity)?.snackbar(
                    if (success) R.string.action_export_msg else R.string.action_export_err
                )?.show()
            }

            /**
             * Confirms with the user if an exported sing-box JSON still embeds private
             * `dns-group-*` server URLs (which may contain subscription tokens/paths).
             */
            private fun confirmConfigExportIfPrivateDns(configText: String, onProceed: () -> Unit) {
                if (!configText.contains("\"dns-group-")) {
                    onProceed()
                    return
                }
                val ctx = context ?: return
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.action_export_file)
                    .setMessage(R.string.export_config_private_dns_warning)
                    .setPositiveButton(android.R.string.ok) { _, _ -> onProceed() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }

            override fun onMenuItemClick(item: MenuItem): Boolean {
                return handleShareMenuItemClick(item, entity)
            }

            private fun handleShareMenuItemClick(item: MenuItem, targetProfile: ProxyEntity): Boolean {
                val targetProfileId = targetProfile.id
                try {
                    when (item.itemId) {
                        R.id.action_standard_qr, R.id.action_universal_qr -> {
                            val name = AddressRedactor.beanTitle(
                                targetProfile.requireBean(),
                                DataStore.hideNodeAddress,
                            )
                            val universal = item.itemId == R.id.action_universal_qr
                            exportWithResolvedIp(targetProfile, { profile, ip -> profile.exportLink(universal, ip) }) {
                                showCode(it, name)
                            }
                        }
                        R.id.action_standard_clipboard, R.id.action_universal_clipboard -> {
                            val universal = item.itemId == R.id.action_universal_clipboard
                            exportWithResolvedIp(targetProfile, { profile, ip -> profile.exportLink(universal, ip) }, ::export)
                        }
                        R.id.action_config_export_clipboard -> exportWithResolvedIp(targetProfile, ProxyEntity::exportConfig) { config ->
                            confirmConfigExportIfPrivateDns(config.first) {
                                export(config.first)
                            }
                        }
                        R.id.action_config_export_file -> exportWithResolvedIp(targetProfile, ProxyEntity::exportConfig) { config ->
                            confirmConfigExportIfPrivateDns(config.first) {
                                (parentFragment as? ConfigurationFragment)?.launchExportProfileConfig(
                                    profileId = targetProfileId,
                                    fileName = config.second,
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    Logs.w(e)
                    (activity as? MainActivity)?.snackbar(Protocols.sanitizeErrorMessage(e.readableMessage))?.show()
                    return true
                }
                return true
            }
        }

    }

    internal fun launchExportProfileConfig(profileId: Long, fileName: String) {
        pendingExportProfileId = profileId
        startFilesForResult(exportConfig, fileName)
    }

    private val exportConfig =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { data ->
            val profileId = pendingExportProfileId
            pendingExportProfileId = null
            if (data == null || profileId == null || profileId <= 0L) return@registerForActivityResult
            val resolver = context?.contentResolver ?: return@registerForActivityResult
            runOnDefaultDispatcher {
                try {
                    val profile = SagerDatabase.proxyDao.getById(profileId)
                        ?: throw IllegalStateException("The selected profile no longer exists")
                    val groupDns = SagerDatabase.groupDao.getById(profile.groupId)
                        ?.effectiveNodeDnsList().orEmpty()
                    val snapshot = io.nekohasekai.sagernet.ipinfo.NodeShareExport(groupDns)
                    val (configText, _) = profile.exportConfig(snapshot.entryAddress(profile))
                    check(configText.isNotBlank()) { "Exported configuration is empty" }
                    val stream = resolver.openOutputStream(data)
                        ?: throw java.io.IOException("Failed to open output stream")
                    stream.bufferedWriter(Charsets.UTF_8).use {
                        it.write(configText)
                    }
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        snackbar(getString(R.string.action_export_msg)).show()
                    }
                } catch (e: Exception) {
                    Logs.w(e)
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        snackbar(Protocols.sanitizeErrorMessage(e.readableMessage)).show()
                    }
                }
            }
        }

    /**
     * Persists batch TCP/URL connectivity test outcomes using targeted `status`/`ping`/`error`
     * column updates inside a single Room transaction so concurrent node edits, subscription
     * refreshes, speedtest metrics, IP topology, and traffic counters are never overwritten.
     */
    private suspend fun persistBatchConnectivityResults(
        group: ProxyGroup,
        results: Collection<ProxyEntity>,
        initialFingerprints: Map<Long, String>,
    ) {
        if (results.isEmpty()) return
        val snapshot = results.toList()
        val appliedOutcomes = ArrayList<Triple<Long, Int, Pair<Int, String?>>>(snapshot.size)
        runCatching {
            SagerDatabase.instance.runInTransaction {
                val latestById = SagerDatabase.proxyDao.getByGroup(group.id).associateBy { it.id }
                for (tested in snapshot) {
                    val current = latestById[tested.id] ?: continue
                    val expectedFp = initialFingerprints[tested.id]
                    if (expectedFp != null && current.endpointFingerprint() != expectedFp) {
                        // Skip overwriting status on a node whose endpoint/credentials changed mid-test.
                        continue
                    }
                    val finalPing = if (tested.status == 1) tested.ping else 0
                    val finalError = if (tested.status == 1) null else tested.error
                    SagerDatabase.proxyDao.updateConnectivityTestResult(
                        proxyId = tested.id,
                        status = tested.status,
                        ping = finalPing,
                        error = finalError,
                    )
                    appliedOutcomes.add(Triple(tested.id, tested.status, finalPing to finalError))
                }
            }
        }.onFailure { Logs.w(it) }

        if (group.order == GroupOrder.BY_DELAY) {
            GroupManager.postReload(group.id)
        } else if (appliedOutcomes.isNotEmpty()) {
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                activeGroupFragments().forEach { fragment ->
                    val listAdapter = fragment.adapter ?: return@forEach
                    for ((profileId, statusVal, pingAndError) in appliedOutcomes) {
                        val item = listAdapter.configurationList[profileId] ?: continue
                        item.status = statusVal
                        item.ping = pingAndError.first
                        item.error = pingAndError.second
                        val idx = listAdapter.configurationIdList.indexOf(profileId)
                        if (idx >= 0) listAdapter.notifyItemChanged(idx)
                    }
                }
            }
        }
    }

}

internal fun <T> selectDuplicateProfilesToDelete(
    profiles: List<T>,
    keyOf: (T) -> Any,
    idOf: (T) -> Long,
    protectedIds: Set<Long>,
): List<T> {
    val keptByKey = LinkedHashMap<Any, T>()
    val toDelete = ArrayList<T>()
    for (profile in profiles) {
        val key = keyOf(profile)
        val existing = keptByKey[key]
        if (existing == null) {
            keptByKey[key] = profile
        } else if (idOf(profile) in protectedIds && idOf(existing) !in protectedIds) {
            keptByKey[key] = profile
            toDelete.add(existing)
        } else if (idOf(profile) !in protectedIds) {
            toDelete.add(profile)
        }
    }
    return toDelete
}

internal fun isProtectedActiveProfile(
    profileId: Long,
    serviceCanStop: Boolean,
    selectedProxyId: Long,
    currentProfileId: Long,
): Boolean = serviceCanStop && profileId > 0L && (profileId == selectedProxyId || profileId == currentProfileId)

internal fun recordBoundedProbeFailure(
    cache: MutableMap<Long, Long>,
    profileId: Long,
    nowMs: Long,
    cooldownMs: Long,
    maxEntries: Int = 512,
) {
    cache[profileId] = nowMs
    if (cache.size <= maxEntries) return
    val expiredKeys = cache.entries
        .filter { (_, ts) -> nowMs - ts >= cooldownMs }
        .map { it.key }
    expiredKeys.forEach(cache::remove)
    if (cache.size <= maxEntries) return
    val excess = cache.size - maxEntries
    cache.entries
        .sortedBy { it.value }
        .take(excess)
        .map { it.key }
        .forEach(cache::remove)
}

internal class CoalescingProfileReloadCoordinator {
    private val stateLock = Any()
    private var pendingProfileId: Long? = null
    private var inFlight = false

    suspend fun requestReload(
        profileId: Long,
        reloadAction: suspend (Long) -> Unit,
    ) {
        val shouldStart = synchronized(stateLock) {
            pendingProfileId = profileId
            if (inFlight) {
                false
            } else {
                inFlight = true
                true
            }
        }
        if (!shouldStart) return

        try {
            while (true) {
                val nextId = synchronized(stateLock) {
                    val candidate = pendingProfileId
                    if (candidate == null) {
                        inFlight = false
                        null
                    } else {
                        pendingProfileId = null
                        candidate
                    }
                } ?: return
                reloadAction(nextId)
            }
        } finally {
            synchronized(stateLock) {
                if (inFlight) {
                    inFlight = false
                }
            }
        }
    }
}

internal fun filterOrderedProfileIds(
    allOrderedIds: List<Long>,
    profilesById: Map<Long, ProxyEntity>,
    query: String,
    hideAddress: Boolean,
    matchesQuery: (ProxyEntity, String, Boolean) -> Boolean = ::matchesProfileSearchQuery,
): List<Long> {
    if (query.isEmpty()) return ArrayList(allOrderedIds)
    val lower = query.lowercase()
    val result = ArrayList<Long>(allOrderedIds.size)
    for (id in allOrderedIds) {
        val entity = profilesById[id] ?: continue
        if (matchesQuery(entity, lower, hideAddress)) {
            result.add(id)
        }
    }
    return result
}

internal fun matchesProfileSearchQuery(
    entity: ProxyEntity,
    lowerQuery: String,
    hideAddress: Boolean,
): Boolean {
    if (lowerQuery.isEmpty()) return true
    return if (hideAddress) {
        val safeTitle = AddressRedactor.beanTitle(entity.requireBean(), true)
        safeTitle.lowercase().contains(lowerQuery) ||
            entity.displayType().lowercase().contains(lowerQuery)
    } else {
        entity.displayName().lowercase().contains(lowerQuery) ||
            entity.displayType().lowercase().contains(lowerQuery) ||
            entity.displayAddress().lowercase().contains(lowerQuery)
    }
}

internal fun shouldAutoTriggerSingleSpeedTestIpProbe(
    isSingle: Boolean,
    hasTargetProfile: Boolean,
    consentGranted: Boolean,
    hasFailures: Boolean,
    hasTestFailure: Boolean,
    singleResult: SpeedTestSnapshot?,
): Boolean {
    if (!isSingle || !hasTargetProfile || !consentGranted) return false
    if (hasFailures || hasTestFailure) return false
    val result = singleResult ?: return false
    return result.done && !result.cancelled && result.error.isNullOrBlank()
}
