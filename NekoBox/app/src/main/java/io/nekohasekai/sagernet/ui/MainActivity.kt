package io.nekohasekai.sagernet.ui

import android.Manifest.permission.POST_NOTIFICATIONS
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.view.KeyEvent
import android.view.MenuItem
import androidx.activity.addCallback
import androidx.annotation.IdRes
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.preference.PreferenceDataStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.navigation.NavigationView
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SubscriptionBean
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.databinding.LayoutMainBinding
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.KryoConverters
import io.nekohasekai.sagernet.fmt.PluginEntry
import io.nekohasekai.sagernet.group.GroupInterfaceAdapter
import io.nekohasekai.sagernet.group.GroupUpdater
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.SubscriptionFoundException
import io.nekohasekai.sagernet.ktx.alert
import io.nekohasekai.sagernet.ktx.isPlay
import io.nekohasekai.sagernet.ktx.isPreview
import io.nekohasekai.sagernet.ktx.launchCustomTab
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.parseProxies
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.CancellationException
import moe.matsuri.nb4a.utils.Util

class MainActivity : ThemedActivity(),
    SagerConnection.Callback,
    OnPreferenceDataStoreChangeListener,
    NavigationView.OnNavigationItemSelectedListener {

    lateinit var binding: LayoutMainBinding
    lateinit var navigation: NavigationView
    private var groupInterfaceAdapter: GroupInterfaceAdapter? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UiSelectedProfileTracker.reset(DataStore.selectedProxy)

        binding = LayoutMainBinding.inflate(layoutInflater)
        binding.fab.initProgress(binding.fabProgress)
        if (themeResId !in intArrayOf(
                R.style.Theme_SagerNet_Black
            )
        ) {
            navigation = binding.navView
            binding.drawerLayout.removeView(binding.navViewBlack)
        } else {
            navigation = binding.navViewBlack
            binding.drawerLayout.removeView(binding.navView)
        }
        navigation.setNavigationItemSelectedListener(this)
        binding.drawerLayout.addDrawerListener(object : androidx.drawerlayout.widget.DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: android.view.View) {
                refreshNavMenu(DataStore.enableClashAPI)
            }
        })

        if (savedInstanceState == null) {
            displayFragmentWithId(R.id.nav_configuration)
        } else {
            activeToolbarFragment()?.let { current ->
                updateBottomBarVisibility(current)
            }
        }
        onBackPressedDispatcher.addCallback {
            if (activeToolbarFragment() is ConfigurationFragment) {
                moveTaskToBack(true)
            } else {
                displayFragmentWithId(R.id.nav_configuration)
            }
        }

        binding.fab.setOnClickListener {
            if (DataStore.serviceState.canStop) SagerNet.stopService() else connect.launch(
                null
            )
        }
        binding.stats.setOnClickListener { if (DataStore.serviceState.connected) binding.stats.testConnection() }

        setContentView(binding.root)
        changeState(DataStore.serviceState)
        connection.connect(this, this)
        DataStore.configurationStore.registerChangeListener(this)
        groupInterfaceAdapter = GroupInterfaceAdapter(this)
        GroupManager.userInterface = groupInterfaceAdapter

        if (savedInstanceState == null) intent?.let(::handleImportIntent)

        refreshNavMenu(DataStore.enableClashAPI)

        // sdk 33 notification
        if (Build.VERSION.SDK_INT >= 33) {
            val checkPermission =
                ContextCompat.checkSelfPermission(this@MainActivity, POST_NOTIFICATIONS)
            if (checkPermission != PackageManager.PERMISSION_GRANTED) {
                //动态申请
                ActivityCompat.requestPermissions(
                    this@MainActivity, arrayOf(POST_NOTIFICATIONS), 0
                )
            }
        }

        if (isPreview) {
            MaterialAlertDialogBuilder(this)
                .setTitle(BuildConfig.PRE_VERSION_NAME)
                .setMessage(R.string.preview_version_hint)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    fun refreshNavMenu(@Suppress("UNUSED_PARAMETER") clashApi: Boolean = true) {
        if (::navigation.isInitialized) {
            // WHY: Dashboard auto-enables Clash API and reloads the controller on demand, so keep
            // the drawer entry permanently accessible without requiring a prior Settings toggle.
            navigation.menu.findItem(R.id.nav_traffic)?.isVisible = true
            val isGlobal = DataStore.routeMode == 1
            val ruleLabel = getString(R.string.route_mode_rule)
            val globalLabel = getString(R.string.route_mode_global)
            navigation.menu.findItem(R.id.nav_mode_rule)?.title = if (!isGlobal) "● $ruleLabel" else "○ $ruleLabel"
            navigation.menu.findItem(R.id.nav_mode_global)?.title = if (isGlobal) "● $globalLabel" else "○ $globalLabel"
        }
    }

    private fun isSubscriptionUri(uri: Uri): Boolean = when (uri.scheme?.lowercase()) {
        "sn" -> uri.host == "subscription"
        "clash" -> uri.host == "install-config"
        else -> false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleImportIntent(intent)
    }

    private fun handleImportIntent(intent: Intent) {
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                runOnDefaultDispatcher {
                    if (isSubscriptionUri(uri)) importSubscription(uri) else importProfile(uri)
                }
            }
            Intent.ACTION_SEND -> {
                if (intent.type != "text/plain") return
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                if (text.isNullOrBlank() || text.length > MAX_SHARED_TEXT_LENGTH) {
                    snackbar(R.string.shared_text_import_failed).show()
                    return
                }
                runOnDefaultDispatcher { importSharedText(text.toString()) }
            }
        }
    }

    private suspend fun importSharedText(text: String) {
        val sharedText = text.trim()
        val candidate = sharedText.toUri()
        if (sharedText.none { it.isWhitespace() } && isSubscriptionUri(candidate)) {
            importSubscription(candidate)
            return
        }
        val profiles = try {
            RawUpdater.parseExternalImport(sharedText).orEmpty()
        } catch (e: SubscriptionFoundException) {
            importSubscription(e.link.toUri())
            return
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        if (profiles.isEmpty()) {
            onMainDispatcher {
                if (!isFinishing && !isDestroyed) snackbar(R.string.shared_text_import_failed).show()
            }
            return
        }
        confirmProfileImport(profiles)
    }

    fun urlTest(): Int {
        if (!DataStore.serviceState.connected || connection.service == null) {
            error("not started")
        }
        return connection.service!!.urlTest()
    }

    suspend fun importSubscription(uri: Uri) {
        val group: ProxyGroup

        val url = uri.getQueryParameter("url")
        if (!url.isNullOrBlank()) {
            group = ProxyGroup(type = GroupType.SUBSCRIPTION, isSelector = true)
            val subscription = SubscriptionBean()
            group.subscription = subscription

            // cleartext format
            subscription.link = url
            group.name = uri.getQueryParameter("name")
        } else {
            val data = uri.encodedQuery.takeIf { !it.isNullOrBlank() } ?: return
            try {
                group = KryoConverters.deserializeStrict(
                    ProxyGroup().apply { export = true }, Util.zlibDecompress(Util.b64Decode(data))
                ).apply {
                    export = false
                    require(type == GroupType.SUBSCRIPTION) {
                        "Invalid subscription group type: $type"
                    }
                    id = 0L
                    ungrouped = false
                    frontProxy = -1L
                    landingProxy = -1L
                }
            } catch (e: Exception) {
                onMainDispatcher {
                    if (!isFinishing && !isDestroyed) alert(e.readableMessage).show()
                }
                return
            }
        }

        val validatedDisplay = validateAndFormatSubscriptionDeepLink(
            groupName = group.name,
            rawLink = group.subscription?.link,
        )
        if (validatedDisplay == null) {
            onMainDispatcher {
                if (!isFinishing && !isDestroyed) alert(getString(R.string.action_import_err)).show()
            }
            return
        }
        group.subscription?.let { sub ->
            sub.link = sub.link?.trim()
        }

        group.name = group.name.takeIf { !it.isNullOrBlank() }
            ?: ("Subscription #" + System.currentTimeMillis())

        onMainDispatcher {
            if (isFinishing || isDestroyed) return@onMainDispatcher

            displayFragmentWithId(R.id.nav_group)

            MaterialAlertDialogBuilder(this@MainActivity).setTitle(R.string.subscription_import)
                .setMessage(getString(R.string.subscription_import_message, validatedDisplay))
                .setPositiveButton(R.string.yes) { _, _ ->
                    runOnDefaultDispatcher {
                        finishImportSubscription(group)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()

        }

    }

    private suspend fun finishImportSubscription(subscription: ProxyGroup) {
        GroupManager.createGroup(subscription)
        GroupUpdater.startUpdate(subscription, true)
    }

    suspend fun importProfile(uri: Uri) {
        val profiles = try {
            RawUpdater.parseExternalProxies(uri.toString()).takeIf { it.isNotEmpty() }
                ?: error(getString(R.string.no_proxies_found))
        } catch (e: Exception) {
            onMainDispatcher {
                if (!isFinishing && !isDestroyed) alert(e.readableMessage).show()
            }
            return
        }

        confirmProfileImport(profiles)
    }

    private suspend fun confirmProfileImport(profiles: List<AbstractBean>) {
        onMainDispatcher {
            if (isFinishing || isDestroyed) return@onMainDispatcher
            val message = if (profiles.size == 1) {
                val title = io.nekohasekai.sagernet.ipinfo.AddressRedactor.beanTitle(
                    profiles.single(),
                    DataStore.hideNodeAddress,
                )
                getString(R.string.profile_import_message, title)
            } else {
                getString(R.string.shared_profiles_import_message, profiles.size)
            }
            MaterialAlertDialogBuilder(this@MainActivity).setTitle(R.string.profile_import)
                .setMessage(message)
                .setPositiveButton(R.string.yes) { _, _ ->
                    runOnDefaultDispatcher {
                        finishImportProfiles(profiles)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

    }

    private suspend fun finishImportProfiles(profiles: List<AbstractBean>) {
        val targetId = DataStore.selectedGroupForImport()

        profiles.forEach { ProfileManager.createProfile(targetId, it) }

        onMainDispatcher {
            if (isFinishing || isDestroyed) return@onMainDispatcher
            displayFragmentWithId(R.id.nav_configuration)

            snackbar(resources.getQuantityString(R.plurals.added, profiles.size, profiles.size)).show()
        }
    }

    override fun missingPlugin(profileName: String, pluginName: String) {
        val pluginEntity = PluginEntry.find(pluginName)

        // unknown exe or neko plugin
        if (pluginEntity == null) {
            snackbar(getString(R.string.plugin_unknown, pluginName)).show()
            return
        }

        val safeName = if (DataStore.hideNodeAddress) {
            io.nekohasekai.sagernet.ipinfo.AddressRedactor.scrub(profileName)
        } else {
            profileName
        }

        MaterialAlertDialogBuilder(this).setTitle(R.string.missing_plugin)
            .setMessage(
                getString(
                    R.string.profile_requiring_plugin, safeName, pluginEntity.displayName
                )
            )
            .setPositiveButton(R.string.action_download) { _, _ ->
                showDownloadDialog(pluginEntity)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.action_learn_more) { _, _ ->
                launchCustomTab("https://matsuridayo.github.io/nb4a-plugin/")
            }
            .show()
    }

    private fun showDownloadDialog(pluginEntry: PluginEntry) {
        var index = 0
        var playIndex = -1
        var fdroidIndex = -1

        val items = mutableListOf<String>()
        if (pluginEntry.downloadSource.playStore) {
            items.add(getString(R.string.install_from_play_store))
            playIndex = index++
        }
        if (pluginEntry.downloadSource.fdroid) {
            items.add(getString(R.string.install_from_fdroid))
            fdroidIndex = index++
        }

        items.add(getString(R.string.download))
        val downloadIndex = index

        MaterialAlertDialogBuilder(this).setTitle(pluginEntry.name)
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    playIndex -> launchCustomTab("https://play.google.com/store/apps/details?id=${pluginEntry.packageName}")
                    fdroidIndex -> launchCustomTab("https://f-droid.org/packages/${pluginEntry.packageName}/")
                    downloadIndex -> launchCustomTab(pluginEntry.downloadSource.downloadLink)
                }
            }
            .show()
    }

    override fun onNavigationItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.nav_mode_rule -> {
                switchRouteMode(0)
                binding.drawerLayout.closeDrawers()
                return true
            }
            R.id.nav_mode_global -> {
                switchRouteMode(1)
                binding.drawerLayout.closeDrawers()
                return true
            }
        }
        if (item.isChecked) binding.drawerLayout.closeDrawers() else {
            return displayFragmentWithId(item.itemId)
        }
        return true
    }

    /**
     * Switches between Rule (`0`) and Global (`1`) routing modes, synchronizes drawer and
     * Surge header UI, and reloads the active VPN service when connecting or connected.
     *
     * @param targetMode Target route mode (`0` = rule, `1` = global).
     */
    fun switchRouteMode(targetMode: Int) {
        DataStore.routeMode = targetMode
        refreshNavMenu(DataStore.enableClashAPI)
        notifyConfigurationSurgeHeader()
        val labelRes = if (targetMode == 1) R.string.route_mode_global else R.string.route_mode_rule
        snackbar(getString(R.string.route_mode_switched, getString(labelRes))).show()
        if (DataStore.serviceState.canStop) {
            SagerNet.reloadService(io.nekohasekai.sagernet.bg.ReloadReason.RouteModeChanged)
        }
    }

    private fun retainedConfigurationFragment(): ConfigurationFragment? {
        return (supportFragmentManager.findFragmentByTag(TAG_CONFIGURATION_FRAGMENT)
            ?: supportFragmentManager.findFragmentById(R.id.fragment_holder)) as? ConfigurationFragment
    }

    private fun activeToolbarFragment(): ToolbarFragment? {
        val secondary = supportFragmentManager.findFragmentByTag(TAG_SECONDARY_FRAGMENT) as? ToolbarFragment
        if (secondary != null && !secondary.isHidden) return secondary
        val config = retainedConfigurationFragment()
        if (config != null && !config.isHidden) return config
        return supportFragmentManager.findFragmentById(R.id.fragment_holder) as? ToolbarFragment
    }

    private fun notifyConfigurationSurgeHeader() {
        retainedConfigurationFragment()?.refreshSurgeStatusHeader()
    }


    private fun updateBottomBarVisibility(fragment: androidx.fragment.app.Fragment) {
        if (fragment is AboutFragment) {
            binding.stats.allowShow = false
            binding.stats.performHide()
            binding.fab.hide()
        } else if (fragment is ConfigurationFragment || DataStore.showBottomBar) {
            binding.stats.allowShow = true
            if (DataStore.serviceState == BaseService.State.Connected) {
                binding.stats.performShow()
            }
            binding.fab.show()
        } else {
            binding.stats.allowShow = false
            binding.stats.performHide()
            binding.fab.hide()
        }
    }

    @SuppressLint("CommitTransaction")
    fun displayFragment(fragment: ToolbarFragment) {
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()
        val existingConfig = fm.findFragmentByTag(TAG_CONFIGURATION_FRAGMENT) as? ConfigurationFragment
        val existingSecondary = fm.findFragmentByTag(TAG_SECONDARY_FRAGMENT)

        if (fragment is ConfigurationFragment) {
            if (existingSecondary != null) {
                tx.remove(existingSecondary)
            }
            val targetConfig = existingConfig ?: fragment
            updateBottomBarVisibility(targetConfig)
            if (existingConfig != null) {
                tx.show(existingConfig)
            } else {
                tx.add(R.id.fragment_holder, fragment, TAG_CONFIGURATION_FRAGMENT)
            }
            tx.commitAllowingStateLoss()
            existingConfig?.refreshSurgeStatusHeader()
        } else {
            updateBottomBarVisibility(fragment)
            if (existingConfig != null && !existingConfig.isHidden) {
                tx.hide(existingConfig)
            }
            if (existingSecondary != null) {
                tx.remove(existingSecondary)
            }
            tx.add(R.id.fragment_holder, fragment, TAG_SECONDARY_FRAGMENT)
            tx.commitAllowingStateLoss()
        }
        binding.drawerLayout.closeDrawers()
    }

    fun displayFragmentWithId(@IdRes id: Int): Boolean {
        when (id) {
            R.id.nav_configuration -> {
                displayFragment(retainedConfigurationFragment() ?: ConfigurationFragment())
            }

            R.id.nav_group -> displayFragment(GroupFragment())
            R.id.nav_route -> displayFragment(RouteFragment())
            R.id.nav_settings -> displayFragment(SettingsFragment())
            R.id.nav_traffic -> displayFragment(WebviewFragment())
            R.id.nav_tools -> displayFragment(ToolsFragment())
            R.id.nav_logcat -> displayFragment(LogcatFragment())
            R.id.nav_about -> displayFragment(AboutFragment())

            else -> return false
        }
        navigation.menu.findItem(id).isChecked = true
        return true
    }

    private fun changeState(
        state: BaseService.State,
        msg: String? = null,
        animate: Boolean = false,
    ) {
        val previousState = DataStore.serviceState
        DataStore.serviceState = state

        binding.fab.changeState(state, previousState, animate)
        binding.stats.changeState(state)
        notifyConfigurationSurgeHeader()
        (activeToolbarFragment() as? WebviewFragment)
            ?.onProxyServiceStateChanged(state)
        if (state == BaseService.State.Connected && previousState != BaseService.State.Connected) {
            retainedConfigurationFragment()?.onActiveNodeConnectedRefreshIp()
        }
        if (msg != null) snackbar(getString(R.string.vpn_error, msg)).show()
    }

    override fun snackbarInternal(text: CharSequence): Snackbar {
        return Snackbar.make(binding.coordinator, text, Snackbar.LENGTH_LONG).apply {
            setTextMaxLines(5)
            if (binding.fab.isShown) {
                anchorView = binding.fab
            }
        }
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        changeState(state, msg, true)
    }

    val connection = SagerConnection(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND, true)
    override fun onServiceConnected(service: ISagerNetService) = changeState(
        try {
            BaseService.State.values()[service.state]
        } catch (_: RemoteException) {
            BaseService.State.Idle
        }
    )

    override fun onServiceDisconnected() = changeState(BaseService.State.Idle)
    override fun onBinderDied() {
        connection.disconnect(this)
        connection.connect(this, this)
    }

    private val connect = registerForActivityResult(VpnRequestActivity.StartService()) {
        if (it) snackbar(R.string.vpn_permission_denied).show()
    }

    // may NOT called when app is in background
    // ONLY do UI update here, write DB in bg process
    override fun cbSpeedUpdate(stats: SpeedDisplayData) {
        binding.stats.updateSpeed(
            txRateProxy = stats.txRateProxy,
            rxRateProxy = stats.rxRateProxy,
            txRateDirect = stats.txRateDirect,
            rxRateDirect = stats.rxRateDirect,
        )
        retainedConfigurationFragment()?.onLiveSpeedSample(stats)
    }

    override fun cbTrafficUpdate(data: TrafficData) {
        runOnDefaultDispatcher {
            ProfileManager.postUpdate(data)
        }
    }

    override fun cbSelectorUpdate(id: Long) {
        runOnDefaultDispatcher {
            val latestSelected = DataStore.selectedProxy
            if (latestSelected > 0L && latestSelected != id) {
                return@runOnDefaultDispatcher
            }
            val refreshIds = UiSelectedProfileTracker.onProfileSelected(id, latestSelected)
            onMainDispatcher {
                notifyConfigurationSurgeHeader()
                if (DataStore.serviceState.connected) {
                    retainedConfigurationFragment()?.onActiveNodeConnectedRefreshIp()
                }
            }
            refreshIds.forEach { profileId ->
                ProfileManager.postUpdate(profileId, true)
            }
        }
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        when (key) {
            Key.SERVICE_MODE -> onBinderDied()
            Key.PROXY_APPS, Key.BYPASS_MODE, Key.INDIVIDUAL, Key.GLOBAL_CUSTOM_CONFIG -> {
                if (DataStore.serviceState.canStop) {
                    snackbar(getString(R.string.need_reload)).setAction(R.string.apply) {
                        SagerNet.reloadService()
                    }.show()
                }
            }
        }
    }

    override fun onStart() {
        connection.updateConnectionId(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
        super.onStart()
        val currentSelected = DataStore.selectedProxy
        val refreshIds = UiSelectedProfileTracker.onProfileSelected(currentSelected)
        if (refreshIds.size > 1) {
            notifyConfigurationSurgeHeader()
            runOnDefaultDispatcher {
                refreshIds.forEach { profileId ->
                    ProfileManager.postUpdate(profileId, true)
                }
            }
        }
    }

    override fun onStop() {
        connection.updateConnectionId(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND)
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (GroupManager.userInterface === groupInterfaceAdapter) {
            GroupManager.userInterface = null
        }
        groupInterfaceAdapter = null
        DataStore.configurationStore.unregisterChangeListener(this)
        connection.disconnect(this)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (super.onKeyDown(keyCode, event)) return true
                binding.drawerLayout.open()
                navigation.requestFocus()
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (binding.drawerLayout.isOpen) {
                    binding.drawerLayout.close()
                    return true
                }
            }
        }

        if (super.onKeyDown(keyCode, event)) return true
        if (binding.drawerLayout.isOpen) return false

        val fragment = activeToolbarFragment()
        return fragment != null && fragment.onKeyDown(keyCode, event)
    }

    companion object {
        private const val MAX_SHARED_TEXT_LENGTH = 256 * 1024
        private const val TAG_CONFIGURATION_FRAGMENT = "fragment_configuration"
        private const val TAG_SECONDARY_FRAGMENT = "fragment_secondary"
    }

}

/**
 * Validates that an externally imported subscription deeplink uses `http://` or `https://` with
 * a non-blank host (rejecting `content://`, `file://`, `javascript:`, etc.) and formats the
 * confirmation label so BOTH any suggested [groupName] and the real target URL are always visible.
 */
internal fun validateAndFormatSubscriptionDeepLink(
    groupName: String?,
    rawLink: String?,
): String? {
    val trimmedLink = rawLink?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val parsed = runCatching { java.net.URI(trimmedLink) }.getOrNull() ?: return null
    val scheme = parsed.scheme?.lowercase(java.util.Locale.ROOT) ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = parsed.host?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val portPart = if (parsed.port > 0) ":${parsed.port}" else ""
    val pathPart = parsed.rawPath?.takeIf { it.isNotEmpty() }.orEmpty()
    val visibleUrl = "$scheme://$host$portPart$pathPart"
    val cleanName = groupName?.trim()?.takeIf { it.isNotEmpty() }
    return if (cleanName != null && cleanName != trimmedLink && cleanName != visibleUrl) {
        "$cleanName\n$visibleUrl"
    } else {
        visibleUrl
    }
}
