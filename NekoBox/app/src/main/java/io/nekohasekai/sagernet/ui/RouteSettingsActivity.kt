package io.nekohasekai.sagernet.ui

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.activity.result.component1
import androidx.activity.result.component2
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.LayoutRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import com.github.shadowsocks.plugin.Empty
import com.github.shadowsocks.plugin.fragment.AlertDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.fmt.parseRulePortFilter
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.utils.PackageCache
import io.nekohasekai.sagernet.widget.AppListPreference
import io.nekohasekai.sagernet.widget.ListListener
import io.nekohasekai.sagernet.widget.OutboundPreference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.parcelize.Parcelize
import moe.matsuri.nb4a.ui.EditConfigPreference
import java.util.concurrent.atomic.AtomicBoolean

@Suppress("UNCHECKED_CAST")
class RouteSettingsActivity(
    @LayoutRes resId: Int = R.layout.layout_settings_activity,
) : ThemedActivity(resId),
    OnPreferenceDataStoreChangeListener {

    fun init(packageName: String?) {
        RuleEntity().apply {
            if (!packageName.isNullOrBlank()) {
                packages = setOf(packageName)
                name = app.getString(R.string.route_for, PackageCache.loadLabel(packageName))
            }
        }.init()
    }

    fun RuleEntity.init() {
        DataStore.routeName = name
        DataStore.serverConfig = config
        DataStore.routeDomain = domains
        DataStore.routeIP = ip
        DataStore.routePort = port
        DataStore.routeSourcePort = sourcePort
        DataStore.routeNetwork = network
        DataStore.routeSource = source
        DataStore.routeProtocol = protocol
        DataStore.routeOutboundRule = outbound
        DataStore.routeOutbound = when (outbound) {
            0L -> 0
            -1L -> 1
            -2L -> 2
            else -> 3
        }
        DataStore.routePackages = packages.joinToString("\n")
    }

    fun RuleEntity.serialize() {
        name = DataStore.routeName
        config = DataStore.serverConfig
        domains = DataStore.routeDomain
        ip = DataStore.routeIP
        port = DataStore.routePort
        sourcePort = DataStore.routeSourcePort
        network = DataStore.routeNetwork
        source = DataStore.routeSource
        protocol = DataStore.routeProtocol
        outbound = when (DataStore.routeOutbound) {
            0 -> 0L
            1 -> -1L
            2 -> -2L
            else -> DataStore.routeOutboundRule
        }
        packages = DataStore.routePackages.split("\n").filter { it.isNotBlank() }.toSet()

        if (DataStore.editingId == 0L) {
            enabled = true
        }
    }

    private lateinit var editConfigPreference: EditConfigPreference

    private fun hasRuleContent(): Boolean {
        return DataStore.routeDomain.isNotBlank() ||
            DataStore.routeIP.isNotBlank() ||
            DataStore.routePort.isNotBlank() ||
            DataStore.routeSourcePort.isNotBlank() ||
            DataStore.routeNetwork.isNotBlank() ||
            DataStore.routeSource.isNotBlank() ||
            DataStore.routeProtocol.isNotBlank() ||
            DataStore.routePackages.isNotBlank() ||
            DataStore.serverConfig.isNotBlank()
    }

    fun needSave(): Boolean {
        return DataStore.dirty || (DataStore.editingId == 0L && hasRuleContent())
    }

    val editConfigLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { (resultCode, data) ->
        if (resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val parsed = io.nekohasekai.sagernet.ui.profile.ConfigEditActivity.readResultConfig(data)
            ?: return@registerForActivityResult
        runOnDefaultDispatcher {
            initDone.await()
            DataStore.profileCacheStore.putString(parsed.first, parsed.second)
            DataStore.dirty = true
            onMainDispatcher {
                if (!isFinishing && !isDestroyed && ::editConfigPreference.isInitialized) {
                    editConfigPreference.notifyChanged()
                }
            }
        }
    }

    fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.route_preferences)

        editConfigPreference = findPreference(Key.SERVER_CONFIG)!!
        editConfigPreference.onLaunchEditor = { editConfigLauncher.launch(it) }
    }

    override fun onResume() {
        super.onResume()

        if (::editConfigPreference.isInitialized) {
            editConfigPreference.notifyChanged()
        }
    }

    val selectProfileForAdd = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { (resultCode, data) ->
        if (resultCode == Activity.RESULT_OK) runOnDefaultDispatcher {
            val profileId = data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
            val profile = ProfileManager.getProfile(profileId) ?: return@runOnDefaultDispatcher
            DataStore.routeOutboundRule = profile.id
            onMainDispatcher {
                if (!isFinishing && !isDestroyed && ::outbound.isInitialized) {
                    outbound.value = "3"
                }
            }
        }
    }

    val selectAppList = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { (_, _) ->
        if (::apps.isInitialized) {
            apps.postUpdate()
        }
    }

    lateinit var outbound: OutboundPreference
    lateinit var apps: AppListPreference

    fun PreferenceFragmentCompat.viewCreated(view: View, savedInstanceState: Bundle?) {
        outbound = findPreference(Key.ROUTE_OUTBOUND)!!
        apps = findPreference(Key.ROUTE_PACKAGES)!!

        outbound.setOnPreferenceChangeListener { _, newValue ->
            if (newValue.toString() == "3") {
                selectProfileForAdd.launch(
                    Intent(
                        this@RouteSettingsActivity, ProfileSelectActivity::class.java
                    )
                )
                false
            } else {
                true
            }
        }

        apps.setOnPreferenceClickListener {
            selectAppList.launch(
                Intent(
                    this@RouteSettingsActivity, AppListActivity::class.java
                )
            )
            true
        }
    }

    fun displayPreferenceDialog(preference: Preference): Boolean {
        return false
    }

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                runOnDefaultDispatcher {
                    (requireActivity() as RouteSettingsActivity).saveAndExit()
                }
            }
            setNegativeButton(R.string.no) { _, _ ->
                requireActivity().finish()
            }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    @Parcelize
    data class ProfileIdArg(val ruleId: Long) : Parcelable
    class DeleteConfirmationDialogFragment : AlertDialogFragment<ProfileIdArg, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.delete_route_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                val hostActivity = requireActivity()
                hostActivity.setResult(RESULT_OK, Intent())
                runOnDefaultDispatcher {
                    ProfileManager.deleteRule(arg.ruleId)
                }
                hostActivity.finish()
            }
            setNegativeButton(R.string.no, null)
        }
    }

    companion object {
        const val EXTRA_ROUTE_ID = "id"
        const val EXTRA_PACKAGE_NAME = "pkg"
        const val EXTRA_TARGET_HOST = "targetHost"
        const val EXTRA_TARGET_IP = "targetIp"
        const val EXTRA_TARGET_PORT = "targetPort"
        private const val STATE_EDITING_ID = "state_route_editing_id"
        private const val STATE_DIRTY = "state_route_dirty"
        private const val STATE_SESSION_TOKEN = "state_route_session_token"
        private const val CACHE_SESSION_TOKEN_KEY = "__route_editor_session_token"
    }

    private var editorSessionToken: String = ""
    private val isSaving = AtomicBoolean(false)
    private val initDone = CompletableDeferred<Unit>()

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_EDITING_ID, DataStore.editingId)
        outState.putBoolean(STATE_DIRTY, DataStore.dirty)
        outState.putString(STATE_SESSION_TOKEN, editorSessionToken)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.cag_route)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        val editingId = savedInstanceState?.getLong(
            STATE_EDITING_ID,
            intent.getLongExtra(EXTRA_ROUTE_ID, 0L),
        ) ?: intent.getLongExtra(EXTRA_ROUTE_ID, 0L)

        val savedToken = savedInstanceState?.getString(STATE_SESSION_TOKEN).orEmpty()
        val cacheAlive = savedInstanceState != null &&
            savedToken.isNotEmpty() &&
            DataStore.profileCacheStore.getString(CACHE_SESSION_TOKEN_KEY) == savedToken

        if (!cacheAlive) {
            editorSessionToken = java.util.UUID.randomUUID().toString()
            DataStore.editingId = editingId
            runOnDefaultDispatcher {
                try {
                    if (editingId == 0L) {
                        val draft = ConnectionRuleDraft.fromTarget(
                            intent.getStringExtra(EXTRA_TARGET_HOST),
                            intent.getStringExtra(EXTRA_TARGET_IP),
                            intent.getIntExtra(EXTRA_TARGET_PORT, 0),
                        )
                        if (draft == null) {
                            init(intent.getStringExtra(EXTRA_PACKAGE_NAME))
                        } else {
                            draft.toRuleEntity().init()
                        }
                    } else {
                        val ruleEntity = SagerDatabase.rulesDao.getById(editingId)
                        if (ruleEntity == null) {
                            onMainDispatcher {
                                finish()
                            }
                            return@runOnDefaultDispatcher
                        }
                        ruleEntity.init()
                    }
                    DataStore.profileCacheStore.putString(CACHE_SESSION_TOKEN_KEY, editorSessionToken)
                    DataStore.dirty = false
                } finally {
                    initDone.complete(Unit)
                }

                onMainDispatcher {
                    if (isFinishing || isDestroyed || supportFragmentManager.isStateSaved) {
                        return@onMainDispatcher
                    }
                    supportFragmentManager.beginTransaction()
                        .replace(R.id.settings, MyPreferenceFragmentCompat())
                        .commit()

                    DataStore.profileCacheStore.registerChangeListener(this@RouteSettingsActivity)
                }
            }

        } else {
            editorSessionToken = savedToken
            DataStore.editingId = editingId
            DataStore.dirty = savedInstanceState!!.getBoolean(STATE_DIRTY, DataStore.dirty)
            initDone.complete(Unit)
            DataStore.profileCacheStore.registerChangeListener(this)
            if (supportFragmentManager.findFragmentById(R.id.settings) == null &&
                !supportFragmentManager.isStateSaved
            ) {
                supportFragmentManager.beginTransaction()
                    .replace(R.id.settings, MyPreferenceFragmentCompat())
                    .commit()
            }
        }

    }

    suspend fun saveAndExit() {
        if (!isSaving.compareAndSet(false, true)) return
        var finished = false
        try {
            initDone.await()

            if (DataStore.editingId == 0L && !hasRuleContent()) {
                onMainDispatcher {
                    if (!isFinishing && !isDestroyed) {
                        MaterialAlertDialogBuilder(this@RouteSettingsActivity).setTitle(R.string.empty_route)
                            .setMessage(R.string.empty_route_notice)
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                }
                return
            }

            if (!needSave()) {
                finished = true
                onMainDispatcher {
                    finish()
                }
                return
            }

            val editingId = DataStore.editingId
            val entity = if (editingId == 0L) RuleEntity() else SagerDatabase.rulesDao.getById(editingId)
            if (entity == null) {
                finished = true
                onMainDispatcher { finish() }
                return
            }
            val previousPort = entity.port
            val previousSourcePort = entity.sourcePort
            entity.serialize()
            // Do not rewrite or invalidate an untouched imported/legacy filter.
            // Any new or changed token, however, must be valid before it is saved.
            if ((entity.port != previousPort && !parseRulePortFilter(entity.port, strict = true).valid) ||
                (entity.sourcePort != previousSourcePort && !parseRulePortFilter(entity.sourcePort, strict = true).valid)
            ) {
                onMainDispatcher {
                    if (!isFinishing && !isDestroyed) {
                        MaterialAlertDialogBuilder(this@RouteSettingsActivity)
                            .setMessage(R.string.route_port_filter_invalid)
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                }
                return
            }
            if (editingId == 0L) ProfileManager.createRule(entity) else ProfileManager.updateRule(entity)
            finished = true
            onMainDispatcher {
                setResult(RESULT_OK, Intent())
                finish()
            }
        } finally {
            if (!finished) {
                isSaving.set(false)
            }
        }
    }

    private fun childFragment(): MyPreferenceFragmentCompat? =
        supportFragmentManager.findFragmentById(R.id.settings) as? MyPreferenceFragmentCompat

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.profile_config_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            return onSupportNavigateUp()
        }
        return childFragment()?.onOptionsItemSelected(item) == true || super.onOptionsItemSelected(item)
    }

    override fun onBackPressed() {
        if (needSave()) {
            UnsavedChangesDialogFragment().apply { key() }.show(supportFragmentManager, null)
        } else super.onBackPressed()
    }

    override fun onSupportNavigateUp(): Boolean {
        if (needSave()) {
            UnsavedChangesDialogFragment().apply { key() }.show(supportFragmentManager, null)
        } else if (!super.onSupportNavigateUp()) {
            finish()
        }
        return true
    }

    override fun onDestroy() {
        DataStore.profileCacheStore.unregisterChangeListener(this)
        super.onDestroy()
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key != Key.PROFILE_DIRTY && key != CACHE_SESSION_TOKEN_KEY) {
            DataStore.dirty = true
        }
    }

    class MyPreferenceFragmentCompat : PreferenceFragmentCompat() {

        var activity: RouteSettingsActivity? = null

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.preferenceDataStore = DataStore.profileCacheStore
            try {
                activity = (requireActivity() as RouteSettingsActivity).apply {
                    createPreferences(savedInstanceState, rootKey)
                }
            } catch (e: Exception) {
                Toast.makeText(
                    SagerNet.application,
                    "Error on createPreferences, please try again.",
                    Toast.LENGTH_SHORT
                ).show()
                Logs.e(e)
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)

            SurgePreferenceStyler.applyTo(this)
            ViewCompat.setOnApplyWindowInsetsListener(listView, ListListener)

            activity?.apply {
                viewCreated(view, savedInstanceState)
            }
        }

        override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
            R.id.action_delete -> {
                if (DataStore.editingId == 0L) {
                    requireActivity().finish()
                } else {
                    DeleteConfirmationDialogFragment().apply {
                        arg(ProfileIdArg(DataStore.editingId))
                        key()
                    }.show(parentFragmentManager, null)
                }
                true
            }

            R.id.action_apply -> {
                runOnDefaultDispatcher {
                    activity?.saveAndExit()
                }
                true
            }

            else -> false
        }

        override fun onDisplayPreferenceDialog(preference: Preference) {
            activity?.apply {
                if (displayPreferenceDialog(preference)) return
            }
            super.onDisplayPreferenceDialog(preference)
        }

    }

    object PasswordSummaryProvider : Preference.SummaryProvider<EditTextPreference> {

        override fun provideSummary(preference: EditTextPreference): CharSequence {
            val text = preference.text
            return if (text.isNullOrBlank()) {
                preference.context.getString(androidx.preference.R.string.not_set)
            } else {
                "\u2022".repeat(text.length)
            }
        }

    }

}