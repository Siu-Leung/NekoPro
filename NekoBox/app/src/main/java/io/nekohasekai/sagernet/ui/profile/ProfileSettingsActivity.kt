package io.nekohasekai.sagernet.ui.profile

import android.annotation.SuppressLint
import android.content.DialogInterface
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.component1
import androidx.activity.result.component2
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.LayoutRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import com.github.shadowsocks.plugin.Empty
import com.github.shadowsocks.plugin.fragment.AlertDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.*
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.databinding.LayoutGroupItemBinding
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.ui.ThemedActivity
import io.nekohasekai.sagernet.widget.ListListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.parcelize.Parcelize
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.properties.Delegates

@Suppress("UNCHECKED_CAST")
abstract class ProfileSettingsActivity<T : AbstractBean>(
    @LayoutRes resId: Int = R.layout.layout_config_settings,
) : ThemedActivity(resId), OnPreferenceDataStoreChangeListener {

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                runOnDefaultDispatcher {
                    (requireActivity() as ProfileSettingsActivity<*>).saveAndExit()
                }
            }
            setNegativeButton(R.string.no) { _, _ ->
                requireActivity().finish()
            }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    @Parcelize
    data class ProfileIdArg(val profileId: Long, val groupId: Long) : Parcelable
    class DeleteConfirmationDialogFragment : AlertDialogFragment<ProfileIdArg, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.delete_confirm_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                runOnDefaultDispatcher {
                    ProfileManager.deleteProfile(arg.groupId, arg.profileId)
                }
                requireActivity().finish()
            }
            setNegativeButton(R.string.no, null)
        }
    }

    companion object {
        const val EXTRA_PROFILE_ID = "id"
        const val EXTRA_IS_SUBSCRIPTION = "sub"
        private const val STATE_EDITING_ID = "state_editing_id"
        private const val STATE_EDITING_GROUP = "state_editing_group"
        private const val STATE_IS_SUBSCRIPTION = "state_is_subscription"
        private const val STATE_DIRTY = "state_dirty"
        private const val STATE_SESSION_TOKEN = "state_session_token"
        private const val CACHE_SESSION_TOKEN_KEY = "__profile_editor_session_token"
    }

    abstract fun createEntity(): T
    abstract fun T.init()
    abstract fun T.serialize()

    private var cachedProxyEntity: io.nekohasekai.sagernet.database.ProxyEntity? = null
    private var cachedProxyEntityId: Long = 0L

    val proxyEntity: io.nekohasekai.sagernet.database.ProxyEntity?
        get() {
            val id = DataStore.editingId
            if (id <= 0L) return null
            if (cachedProxyEntity == null || cachedProxyEntityId != id) {
                cachedProxyEntity = SagerDatabase.proxyDao.getById(id)
                cachedProxyEntityId = id
            }
            return cachedProxyEntity
        }

    protected var isSubscription by Delegates.notNull<Boolean>()
    private var editorSessionToken: String = ""
    private var originalEndpoint: ByteArray? = null
    private val isSaving = AtomicBoolean(false)
    protected val initDone = CompletableDeferred<Unit>()
    @Volatile
    private var editingGroupType: Int = GroupType.SUBSCRIPTION
    @Volatile
    private var hasOtherBasicGroup: Boolean = false

    open suspend fun validateBeforeSave(): Boolean = true

    protected open fun onConfigEdited(key: String) {}

    private val editConfigLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { (resultCode, data) ->
        if (resultCode != RESULT_OK) return@registerForActivityResult
        val parsed = ConfigEditActivity.readResultConfig(data) ?: return@registerForActivityResult
        runOnDefaultDispatcher {
            initDone.await()
            DataStore.profileCacheStore.putString(parsed.first, parsed.second)
            DataStore.dirty = true
            onMainDispatcher {
                if (!isFinishing && !isDestroyed) {
                    onConfigEdited(parsed.first)
                }
            }
        }
    }

    protected fun launchConfigEditor(intent: Intent) {
        editConfigLauncher.launch(intent)
    }

    internal fun launchConfigEditorForKey(key: String) {
        editConfigLauncher.launch(
            Intent(this, ConfigEditActivity::class.java).apply {
                putExtra("key", key)
            }
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_EDITING_ID, DataStore.editingId)
        outState.putLong(STATE_EDITING_GROUP, DataStore.editingGroup)
        outState.putBoolean(STATE_IS_SUBSCRIPTION, isSubscription)
        outState.putBoolean(STATE_DIRTY, DataStore.dirty)
        outState.putString(STATE_SESSION_TOKEN, editorSessionToken)
        outState.putByteArray("originalEndpoint", originalEndpoint)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentStarted(
                    fm: androidx.fragment.app.FragmentManager,
                    f: androidx.fragment.app.Fragment,
                ) {
                    if (f is androidx.fragment.app.DialogFragment) {
                        f.dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                }
            },
            true,
        )
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.profile_config)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        isSubscription = savedInstanceState?.getBoolean(
            STATE_IS_SUBSCRIPTION,
            intent.getBooleanExtra(EXTRA_IS_SUBSCRIPTION, false),
        ) ?: intent.getBooleanExtra(EXTRA_IS_SUBSCRIPTION, false)

        val editingId = savedInstanceState?.getLong(
            STATE_EDITING_ID,
            intent.getLongExtra(EXTRA_PROFILE_ID, 0L),
        ) ?: intent.getLongExtra(EXTRA_PROFILE_ID, 0L)

        val savedToken = savedInstanceState?.getString(STATE_SESSION_TOKEN).orEmpty()
        val cacheAlive = savedInstanceState != null &&
            savedToken.isNotEmpty() &&
            DataStore.profileCacheStore.getString(CACHE_SESSION_TOKEN_KEY) == savedToken

        if (cacheAlive) {
            editorSessionToken = savedToken
            originalEndpoint = savedInstanceState?.getByteArray("originalEndpoint")
            DataStore.editingId = editingId
            val savedGroup = savedInstanceState!!.getLong(STATE_EDITING_GROUP, 0L)
            if (savedGroup > 0L) {
                DataStore.editingGroup = savedGroup
            }
            DataStore.dirty = savedInstanceState.getBoolean(STATE_DIRTY, DataStore.dirty)
            initDone.complete(Unit)
            runOnDefaultDispatcher {
                refreshMoveMenuState(editingId, DataStore.editingGroup)
                onMainDispatcher {
                    if (!isFinishing && !isDestroyed) {
                        invalidateOptionsMenu()
                    }
                }
            }
            if (supportFragmentManager.findFragmentById(R.id.settings) == null &&
                !supportFragmentManager.isStateSaved
            ) {
                supportFragmentManager.beginTransaction()
                    .replace(R.id.settings, MyPreferenceFragmentCompat())
                    .commit()
            }
        } else {
            editorSessionToken = java.util.UUID.randomUUID().toString()
            DataStore.editingId = editingId
            val restoredGroup = savedInstanceState?.getLong(STATE_EDITING_GROUP, 0L) ?: 0L
            runOnDefaultDispatcher {
                try {
                    if (editingId == 0L) {
                        DataStore.editingGroup = if (restoredGroup > 0L) {
                            restoredGroup
                        } else {
                            DataStore.selectedGroupForImport()
                        }
                        createEntity().applyDefaultValues().init()
                        DataStore.serverCustom = ""
                        DataStore.serverCustomOutbound = ""
                    } else {
                        val loaded = proxyEntity
                        if (loaded == null) {
                            onMainDispatcher {
                                finish()
                            }
                            return@runOnDefaultDispatcher
                        }
                        DataStore.editingGroup = loaded.groupId
                        originalEndpoint = loaded.endpointDigest()
                        val loadedBean = loaded.requireBean() as T
                        loadedBean.init()
                        DataStore.serverCustom = loadedBean.customConfigJson.orEmpty()
                        DataStore.serverCustomOutbound = loadedBean.customOutboundJson.orEmpty()
                    }
                    refreshMoveMenuState(editingId, DataStore.editingGroup)
                    DataStore.profileCacheStore.putString(CACHE_SESSION_TOKEN_KEY, editorSessionToken)
                    DataStore.dirty = false
                } finally {
                    initDone.complete(Unit)
                }

                onMainDispatcher {
                    if (isFinishing || isDestroyed) {
                        return@onMainDispatcher
                    }
                    invalidateOptionsMenu()
                    if (supportFragmentManager.isStateSaved) {
                        return@onMainDispatcher
                    }
                    supportFragmentManager.beginTransaction()
                        .replace(R.id.settings, MyPreferenceFragmentCompat())
                        .commit()
                }
            }
        }
    }

    private fun refreshMoveMenuState(editingId: Long, groupId: Long) {
        if (editingId == 0L || groupId <= 0L) {
            editingGroupType = GroupType.SUBSCRIPTION
            hasOtherBasicGroup = false
            return
        }
        val group = SagerDatabase.groupDao.getById(groupId)
        editingGroupType = group?.type ?: GroupType.SUBSCRIPTION
        hasOtherBasicGroup = editingGroupType == GroupType.BASIC &&
            SagerDatabase.groupDao.allGroups().count { it.type == GroupType.BASIC } > 1
    }

    open suspend fun saveAndExit() {
        if (!isSaving.compareAndSet(false, true)) return
        var finished = false
        try {
            initDone.await()
            if (!validateBeforeSave()) return

            val editingId = DataStore.editingId
            if (editingId == 0L) {
                val editingGroup = DataStore.editingGroup
                val bean = createEntity().apply {
                    serialize()
                    customConfigJson = DataStore.serverCustom
                    customOutboundJson = DataStore.serverCustomOutbound
                }
                ProfileManager.createProfile(editingGroup, bean)
            } else {
                val edited = SagerDatabase.proxyDao.getById(editingId)
                val expected = originalEndpoint
                val saved = if (edited != null && expected != null && expected.contentEquals(edited.endpointDigest())) {
                    (edited.requireBean() as T).apply {
                        serialize()
                        customConfigJson = DataStore.serverCustom
                        customOutboundJson = DataStore.serverCustomOutbound
                    }
                    ProfileManager.saveEditedProfile(edited, expected)
                } else false
                if (!saved) {
                    onMainDispatcher {
                        android.widget.Toast.makeText(this@ProfileSettingsActivity, R.string.profile_edit_conflict, android.widget.Toast.LENGTH_LONG).show()
                    }
                    return
                }
            }
            finished = true
            onMainDispatcher {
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
        menu.findItem(R.id.action_move)?.apply {
            isVisible = DataStore.editingId != 0L &&
                editingGroupType == GroupType.BASIC &&
                hasOtherBasicGroup
        }
        menu.findItem(R.id.action_create_shortcut)?.apply {
            if (Build.VERSION.SDK_INT >= 26 && DataStore.editingId != 0L) {
                isVisible = true // not new profile
            }
        }
        // shared menu item
        menu.findItem(R.id.action_custom_outbound_json)?.isVisible = true
        menu.findItem(R.id.action_custom_config_json)?.isVisible = true
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            return onSupportNavigateUp()
        }
        return childFragment()?.onOptionsItemSelected(item) == true || super.onOptionsItemSelected(item)
    }

    override fun onBackPressed() {
        if (DataStore.dirty) UnsavedChangesDialogFragment().apply { key() }
            .show(supportFragmentManager, null) else super.onBackPressed()
    }

    override fun onSupportNavigateUp(): Boolean {
        if (DataStore.dirty) {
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

    abstract fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    )

    open fun PreferenceFragmentCompat.viewCreated(view: View, savedInstanceState: Bundle?) {
    }

    open fun PreferenceFragmentCompat.displayPreferenceDialog(preference: Preference): Boolean {
        return false
    }

    class MyPreferenceFragmentCompat : PreferenceFragmentCompat() {

        var activity: ProfileSettingsActivity<*>? = null

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.preferenceDataStore = DataStore.profileCacheStore
            try {
                activity = (requireActivity() as ProfileSettingsActivity<*>).apply {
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

            io.nekohasekai.sagernet.ui.SurgePreferenceStyler.applyTo(this)
            ViewCompat.setOnApplyWindowInsetsListener(listView, ListListener)

            activity?.apply {
                viewCreated(view, savedInstanceState)
                if (savedInstanceState == null) {
                    DataStore.dirty = false
                }
                DataStore.profileCacheStore.registerChangeListener(this)
            }
        }

        @SuppressLint("CheckResult")
        override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
            R.id.action_delete -> {
                if (DataStore.editingId == 0L) {
                    requireActivity().finish()
                } else {
                    DeleteConfirmationDialogFragment().apply {
                        arg(
                            ProfileIdArg(
                                DataStore.editingId, DataStore.editingGroup
                            )
                        )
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

            R.id.action_custom_outbound_json -> {
                (requireActivity() as ProfileSettingsActivity<*>).launchConfigEditorForKey(Key.SERVER_CUSTOM_OUTBOUND)
                true
            }

            R.id.action_custom_config_json -> {
                (requireActivity() as ProfileSettingsActivity<*>).launchConfigEditorForKey(Key.SERVER_CUSTOM)
                true
            }

            R.id.action_create_shortcut -> {
                val activity = requireActivity() as ProfileSettingsActivity<*>
                val ent = activity.proxyEntity ?: return true
                val shortcut = ShortcutInfoCompat.Builder(activity, "shortcut-profile-${ent.id}")
                    .setShortLabel(ent.displayName())
                    .setLongLabel(ent.displayName())
                    .setIcon(
                        IconCompat.createWithResource(
                            activity, R.mipmap.ic_launcher
                        )
                    ).setIntent(Intent(
                        context, QuickToggleShortcut::class.java
                    ).apply {
                        action = Intent.ACTION_MAIN
                        putExtra("profile", ent.id)
                    }).build()
                ShortcutManagerCompat.requestPinShortcut(activity, shortcut, null)
            }

            R.id.action_move -> {
                val activity = requireActivity() as ProfileSettingsActivity<*>
                runOnDefaultDispatcher {
                    val ent = activity.proxyEntity ?: return@runOnDefaultDispatcher
                    val targetGroups = SagerDatabase.groupDao.allGroups()
                        .filter { it.type == GroupType.BASIC && it.id != ent.groupId }
                    onMainDispatcher {
                        val ctx = context ?: return@onMainDispatcher
                        if (!isAdded || activity.isFinishing || activity.isDestroyed) return@onMainDispatcher
                        val view = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL

                            targetGroups.forEach { group ->
                                LayoutGroupItemBinding.inflate(layoutInflater, this, true).apply {
                                    edit.isVisible = false
                                    options.isVisible = false
                                    groupName.text = group.displayName()
                                    groupUpdate.text = getString(R.string.move)
                                    groupUpdate.setOnClickListener {
                                        runOnDefaultDispatcher {
                                            val latest = SagerDatabase.proxyDao.getById(ent.id)
                                                ?: return@runOnDefaultDispatcher
                                            val oldGroupId = latest.groupId
                                            val newGroupId = group.id
                                            ProfileManager.moveProfile(latest.id, oldGroupId, newGroupId)
                                            GroupManager.postUpdate(oldGroupId) // reload
                                            GroupManager.postUpdate(newGroupId)
                                            DataStore.editingGroup = newGroupId // post switch animation
                                            runOnMainDispatcher {
                                                activity.finish()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        val scrollView = ScrollView(ctx).apply {
                            addView(view)
                        }
                        MaterialAlertDialogBuilder(activity).setView(scrollView).show()
                    }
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