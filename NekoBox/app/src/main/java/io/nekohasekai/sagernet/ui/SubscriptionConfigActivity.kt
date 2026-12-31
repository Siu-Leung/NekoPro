package io.nekohasekai.sagernet.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup.MarginLayoutParams
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import com.blacksquircle.ui.editorkit.insert
import com.github.shadowsocks.plugin.Empty
import com.github.shadowsocks.plugin.fragment.AlertDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.ServiceStateObserver
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.databinding.LayoutSubscriptionConfigBinding
import io.nekohasekai.sagernet.group.ClashDnsCandidates
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.group.StoredSubscriptionConfig
import io.nekohasekai.sagernet.group.SubscriptionFetchPlan
import io.nekohasekai.sagernet.group.SubscriptionConfigStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.getColour
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.utils.atomicReplaceFile
import io.nekohasekai.sagernet.widget.ListListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.ui.ExtendedKeyboard
import moe.matsuri.nb4a.utils.Util

/**
 * FlClash-inspired viewer and editor for a subscription group's locally persisted raw
 * configuration file (`YAML` / `JSON` / `Surge .conf` / `URI list`).
 *
 * Allows users to:
 * 1. View or edit the downloaded subscription configuration file directly on device.
 * 2. Jump straight to the `dns:` section or preview only the `dns:` snippet.
 * 3. Extract and adopt Private DoH / DNS endpoints into the group's Private DNS setting.
 * 4. Re-fetch the raw configuration with selectable Clash/FlClash User-Agents, or save
 *    edits and re-parse the group's proxy nodes atomically.
 */
class SubscriptionConfigActivity : ThemedActivity() {

    private lateinit var binding: LayoutSubscriptionConfigBinding
    private var groupId: Long = 0L
    private var focusDnsOnLoad: Boolean = false
    private var hasUnsavedEdits: Boolean = false
    private var restoredUnsavedDraft: Boolean = false
    private var isSuppressingDirtyTracking: Boolean = false
    private var editorEditGeneration: Long = 0L
    private var baseRevision = -1L
    private var baseTimestamp = -1L
    private var baseSource: ByteArray? = null

    private fun sourceDigest(group: ProxyGroup): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(group.subscription?.link.orEmpty().toByteArray())

    private fun rememberBase(group: ProxyGroup, stored: StoredSubscriptionConfig?) {
        baseRevision = stored?.revision ?: 0L
        baseTimestamp = stored?.updatedAtMs ?: 0L
        baseSource = sourceDigest(group)
    }
    private var isBusy: Boolean = false
    private var manualDnsSaved: Boolean = false
    private var savedManualDns: String = ""
    private var adoptedDnsUpdated: Boolean = false
    private var hasAdoptedDns: Boolean = false

    private fun publishActivityResultIfNeeded() {
        if (manualDnsSaved || adoptedDnsUpdated) {
            setResult(
                Activity.RESULT_OK,
                Intent().apply {
                    putExtra(EXTRA_MANUAL_DNS_SAVED, manualDnsSaved)
                    putExtra(EXTRA_SAVED_MANUAL_DNS, savedManualDns)
                    putExtra(EXTRA_ADOPTED_DNS_UPDATED, adoptedDnsUpdated)
                    putExtra(EXTRA_HAS_ADOPTED_DNS, hasAdoptedDns)
                },
            )
        }
    }

    private fun draftDir(): java.io.File = java.io.File(cacheDir, "sub_config_drafts")

    private fun draftFile(): java.io.File = java.io.File(draftDir(), "draft_$groupId.tmp")

    private fun pruneStaleDrafts() {
        val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        runCatching {
            val currentName = "draft_$groupId.tmp"
            draftDir().listFiles()?.forEach { file ->
                if (file.isFile && file.name != currentName && file.lastModified() < cutoff) {
                    file.delete()
                }
            }
        }
    }

    private fun persistDraftFile(content: String) {
        pruneStaleDrafts()
        if (groupId > 0L) {
            runCatching {
                atomicReplaceFile(
                    target = draftFile(),
                    bytes = content.toByteArray(Charsets.UTF_8),
                    ownerOnly = true,
                )
            }
        }
    }

    private fun deleteDraftFile() {
        pruneStaleDrafts()
        if (groupId > 0L) {
            runCatching { draftFile().delete() }
        }
    }

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                (requireActivity() as? SubscriptionConfigActivity)?.saveAndApplyEditedConfig()
            }
            setNegativeButton(R.string.no) { _, _ ->
                (requireActivity() as? SubscriptionConfigActivity)?.deleteDraftFile()
                requireActivity().finish()
            }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong("draftRevision", baseRevision)
        outState.putLong("draftTimestamp", baseTimestamp)
        outState.putByteArray("draftSource", baseSource)
        outState.putLong(STATE_GROUP_ID, groupId)
        outState.putBoolean(STATE_HAS_UNSAVED_EDITS, hasUnsavedEdits)
        outState.putBoolean(STATE_MANUAL_DNS_SAVED, manualDnsSaved)
        outState.putString(STATE_SAVED_MANUAL_DNS, savedManualDns)
        outState.putBoolean(STATE_ADOPTED_DNS_UPDATED, adoptedDnsUpdated)
        outState.putBoolean(STATE_HAS_ADOPTED_DNS, hasAdoptedDns)
        if (::binding.isInitialized && hasUnsavedEdits && groupId > 0L) {
            persistDraftFile(binding.editor.text?.toString().orEmpty())
        }
    }

    @SuppressLint("InlinedApi")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Protect credential-bearing subscription URLs, tokens, and private DoH paths.
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        groupId = savedInstanceState?.getLong(
            STATE_GROUP_ID,
            intent.getLongExtra(EXTRA_GROUP_ID, 0L),
        ) ?: intent.getLongExtra(EXTRA_GROUP_ID, 0L)
        manualDnsSaved = savedInstanceState?.getBoolean(STATE_MANUAL_DNS_SAVED, false) ?: false
        savedManualDns = savedInstanceState?.getString(STATE_SAVED_MANUAL_DNS).orEmpty()
        adoptedDnsUpdated = savedInstanceState?.getBoolean(STATE_ADOPTED_DNS_UPDATED, false) ?: false
        hasAdoptedDns = savedInstanceState?.getBoolean(STATE_HAS_ADOPTED_DNS, false) ?: false
        publishActivityResultIfNeeded()
        focusDnsOnLoad = intent.getBooleanExtra(EXTRA_FOCUS_DNS, false)
        if (groupId <= 0L) {
            finish()
            return
        }

        binding = LayoutSubscriptionConfigBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.subscription_config_title)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        setupEditorAndKeyboard()
        setupQuickActions()
        if (savedInstanceState?.getBoolean(STATE_HAS_UNSAVED_EDITS, false) == true) {
            val draftText = runCatching { draftFile().takeIf { it.isFile }?.readText() }.getOrNull()
            if (draftText != null) {
                isSuppressingDirtyTracking = true
                try {
                    binding.editor.setTextContent(draftText)
                } finally {
                    isSuppressingDirtyTracking = false
                }
                hasUnsavedEdits = true
                baseRevision = savedInstanceState.getLong("draftRevision", -1L)
                baseTimestamp = savedInstanceState.getLong("draftTimestamp", -1L)
                baseSource = savedInstanceState.getByteArray("draftSource")
                restoredUnsavedDraft = true
                editorEditGeneration++
            }
        }
        loadInitialSubscriptionConfig()
    }

    private fun setupEditorAndKeyboard() {
        binding.editor.apply {
            setHorizontallyScrolling(true)
            addTextChangedListener {
                if (!isSuppressingDirtyTracking) {
                    hasUnsavedEdits = true
                    editorEditGeneration++
                }
            }
        }

        binding.actionTab.setOnClickListener {
            if (isBusy) return@setOnClickListener
            runCatching { binding.editor.insert("  ") }.onFailure { Logs.w(it) }
        }
        binding.actionUndo.setOnClickListener {
            if (isBusy) return@setOnClickListener
            runCatching { binding.editor.undo() }.onFailure { Logs.w(it) }
        }
        binding.actionRedo.setOnClickListener {
            if (isBusy) return@setOnClickListener
            runCatching { binding.editor.redo() }.onFailure { Logs.w(it) }
        }

        val extendedKeyboard = findViewById<ExtendedKeyboard>(R.id.extended_keyboard)
        extendedKeyboard.setKeyListener { symbol ->
            if (isBusy) return@setKeyListener
            runCatching { binding.editor.insert(symbol) }.onFailure { Logs.w(it) }
        }
        extendedKeyboard.setHasFixedSize(true)
        extendedKeyboard.submitList(listOf(":", "-", "#", "/", ".", "_", "\"", "[", "]", "{", "}"))
        extendedKeyboard.setBackgroundColor(getColour(R.color.surge_canvas))

        val keyboardContainer = findViewById<LinearLayout>(R.id.keyboard_container)
        ViewCompat.setOnApplyWindowInsetsListener(keyboardContainer) { v, windowInsets ->
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val systemBarInsets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            val isImeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime())
            v.updateLayoutParams<MarginLayoutParams> {
                bottomMargin = if (isImeVisible) {
                    (imeInsets.bottom - systemBarInsets.bottom).coerceAtLeast(0)
                } else {
                    0
                }
            }
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root, ListListener)
    }

    private fun setupQuickActions() {
        binding.btnJumpDns.setOnClickListener {
            jumpToDnsSection(showToastWhenMissing = true)
        }
        binding.btnExtractDns.setOnClickListener {
            extractPrivateDnsFromEditor()
        }
        binding.btnPreviewDnsSnippet.setOnClickListener {
            showDnsSnippetDialog()
        }
    }

    private fun setEditorTextCleanly(content: String) {
        isSuppressingDirtyTracking = true
        try {
            binding.editor.setTextContent(content)
            hasUnsavedEdits = false
        } finally {
            isSuppressingDirtyTracking = false
        }
    }

    private fun updateMetaBanner(group: ProxyGroup, stored: StoredSubscriptionConfig?) {
        supportActionBar?.subtitle = group.displayName()
        binding.subscriptionConfigMeta.text = if (stored != null) {
            val formattedSize = Formatter.formatFileSize(this, stored.sizeBytes.toLong())
            val formattedTime = Util.timeStamp2Text(stored.updatedAtMs)
            val uaLabel = stored.userAgent.ifBlank { "auto" }
            getString(R.string.subscription_config_meta_cached, formattedSize, uaLabel, formattedTime)
        } else {
            getString(R.string.subscription_config_meta_uncached)
        }
    }

    private fun loadInitialSubscriptionConfig() {
        lifecycleScope.launch {
            val (group, cached) = withContext(Dispatchers.IO) {
                val grp = SagerDatabase.groupDao.getById(groupId)
                val file = SubscriptionConfigStore.read(groupId)
                grp to file
            }
            if (group == null || group.type != GroupType.SUBSCRIPTION) {
                Toast.makeText(this@SubscriptionConfigActivity, R.string.group_not_subscription, Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            // A rotation can save the draft while a non-cancellable commit is
            // finishing. Only advance a known baseline over matching local data.
            if (!restoredUnsavedDraft || baseRevision < 0L || baseTimestamp < 0L || baseSource == null ||
                matchesCommittedDraft(cached, baseRevision, binding.editor.text.toString(),
                    sourceDigest(group).contentEquals(baseSource))
            ) rememberBase(group, cached)
            updateMetaBanner(group, cached)
            if (restoredUnsavedDraft || hasUnsavedEdits) {
                return@launch
            }
            if (cached != null) {
                setEditorTextCleanly(cached.content)
                if (focusDnsOnLoad) {
                    binding.editor.post { jumpToDnsSection(showToastWhenMissing = false) }
                }
            } else {
                val link = group.subscription?.link.orEmpty()
                val updateWhenConnectedOnly = group.subscription?.updateWhenConnectedOnly == true
                val plan = editorFetchPlan(link, updateWhenConnectedOnly) ?: return@launch
                if (shouldAutoFetchSubscriptionConfig(link, updateWhenConnectedOnly, plan.startedWithProxy)) {
                    // Automatically download the raw configuration on first open if allowed.
                    fetchRemoteSubscriptionConfig(plan, preferredUserAgents = null, isAutoLoad = true)
                } else {
                    Toast.makeText(
                        this@SubscriptionConfigActivity,
                        R.string.update_subscription_warning,
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun jumpToDnsSection(showToastWhenMissing: Boolean) {
        val currentText = binding.editor.text?.toString().orEmpty()
        val offset = SubscriptionConfigStore.findDnsSectionOffset(currentText)
        if (offset < 0) {
            if (showToastWhenMissing) {
                Toast.makeText(this, R.string.subscription_config_dns_not_found, Toast.LENGTH_SHORT).show()
            }
            return
        }
        val safeOffset = offset.coerceIn(0, currentText.length)
        binding.editor.requestFocus()
        binding.editor.setSelection(safeOffset)
        binding.editor.post {
            val layout = binding.editor.layout ?: return@post
            val line = layout.getLineForOffset(safeOffset)
            val targetY = (layout.getLineTop(line) - binding.editor.height / 5).coerceAtLeast(0)
            binding.editor.scrollTo(0, targetY)
        }
    }

    private fun showDnsSnippetDialog() {
        val currentText = binding.editor.text?.toString().orEmpty()
        val snippet = SubscriptionConfigStore.extractDnsSectionSnippet(currentText)
        if (snippet.isNullOrBlank()) {
            Toast.makeText(this, R.string.subscription_config_dns_not_found, Toast.LENGTH_SHORT).show()
            return
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.subscription_config_view_dns_only)
            .setMessage(snippet)
            .setPositiveButton(R.string.subscription_config_extract_dns) { _, _ ->
                extractPrivateDnsFromEditor()
            }
            .setNeutralButton(R.string.action_copy) { _, _ ->
                val copied = SagerNet.trySetPrimaryClip(snippet, sensitive = true)
                Toast.makeText(
                    this,
                    if (copied) R.string.action_export_msg else R.string.action_export_err,
                    Toast.LENGTH_SHORT,
                ).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    private fun extractPrivateDnsFromEditor() {
        if (isBusy) return
        val currentText = binding.editor.text?.toString().orEmpty()
        if (currentText.isBlank()) {
            Toast.makeText(this, R.string.subscription_config_dns_not_found, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val (group, profile) = withContext(Dispatchers.IO) {
                val grp = SagerDatabase.groupDao.getById(groupId)
                val parsed = ClashDnsCandidates.parseOrScanInteractive(currentText)
                grp to parsed
            }
            if (group == null || isFinishing || isDestroyed) return@launch
            if (!profile.hasDns || profile.rows.isEmpty()) {
                Toast.makeText(this@SubscriptionConfigActivity, R.string.group_dns_candidates_no_dns_meta, Toast.LENGTH_LONG).show()
                return@launch
            }
            PrivateDnsDialogHelper.showCandidatePickerDialog(
                context = this@SubscriptionConfigActivity,
                profile = profile,
                initialEndpoints = group.manualNodeDns().orEmpty(),
            ) { selectedEndpoints ->
                lifecycleScope.launch {
                    val savedState = withContext(Dispatchers.IO) {
                        val freshGroup = SagerDatabase.groupDao.getById(groupId) ?: return@withContext null
                        freshGroup.saveManualNodeDns(selectedEndpoints)
                        GroupManager.updateGroup(freshGroup)
                        freshGroup.manualNodeDns().orEmpty() to !freshGroup.subscription?.adoptedNodeDns.isNullOrBlank()
                    } ?: return@launch
                    manualDnsSaved = true
                    savedManualDns = savedState.first
                    hasAdoptedDns = savedState.second
                    publishActivityResultIfNeeded()
                    if (io.nekohasekai.sagernet.bg.ServiceStateObserver.resolveCurrentState().connected) {
                        SagerNet.reloadService()
                    }
                    Toast.makeText(
                        this@SubscriptionConfigActivity,
                        R.string.private_dns_saved_toast,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    private suspend fun editorFetchPlan(link: String, connectedOnly: Boolean): SubscriptionFetchPlan? = try {
        SubscriptionFetchPlan.forEditor(link, connectedOnly, ServiceStateObserver::awaitReadyForRequest)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logs.w(e)
        if (!isFinishing && !isDestroyed) {
            Toast.makeText(this, R.string.group_dns_candidates_failed, Toast.LENGTH_LONG).show()
        }
        null
    }

    private fun fetchRemoteSubscriptionConfig(
        plan: SubscriptionFetchPlan,
        preferredUserAgents: List<String>?,
        isAutoLoad: Boolean,
    ) {
        if (isBusy) return
        isBusy = true
        binding.configLoadingProgress.isVisible = true
        val startEditGeneration = editorEditGeneration
        lifecycleScope.launch {
            try {
                val group = withContext(Dispatchers.IO) { SagerDatabase.groupDao.getById(groupId) }
                val link = group?.subscription?.link.orEmpty()
                if (group == null || link.isBlank()) {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@SubscriptionConfigActivity, R.string.group_dns_candidates_failed, Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                val customUa = group.subscription?.customUserAgent?.trim()?.takeIf { it.isNotEmpty() }
                check(plan.matches(link, group.subscription?.updateWhenConnectedOnly == true)) {
                    "Subscription source or transport policy changed; retry the download"
                }
                if (isAutoLoad) {
                    val (body, stored, seeded) = withContext(Dispatchers.IO) {
                        val preToken = SubscriptionConfigStore.snapshotToken(groupId)
                        val (fetchedBody, winningUa) = RawUpdater.fetchSubscriptionConfigText(
                            fetchPlan = plan,
                            userAgents = preferredUserAgents ?: RawUpdater.DNS_CANDIDATE_USER_AGENTS,
                            customUserAgent = if (preferredUserAgents == null) customUa else null,
                        )
                        val canSeed = withContext(Dispatchers.Main.immediate) {
                            val clean = !isFinishing && !isDestroyed && canPopulateAutoLoadedConfig(
                                hasUnsavedEdits, restoredUnsavedDraft, startEditGeneration, editorEditGeneration,
                            )
                            // Keep typing available during the download. Only lock
                            // input across the cache write and baseline update.
                            if (clean) setEditorInputEnabled(false)
                            clean
                        }
                        val seeded = canSeed && RawUpdater.commitCoordinator.seedInspectionCacheIfEmpty(
                            store = SubscriptionConfigStore.fileStore,
                            groupId = groupId,
                            preInspectToken = preToken,
                            content = fetchedBody,
                            userAgent = winningUa,
                        )
                        Triple(fetchedBody, SubscriptionConfigStore.read(groupId), seeded)
                    }
                    if (!isFinishing && !isDestroyed) {
                        // Advance only over our own first inspection write. Never
                        // adopt a different revision written by a concurrent refresh.
                        if (seeded && baseRevision == 0L && stored?.revision == 1L &&
                            stored.content == body && sourceDigest(group).contentEquals(baseSource)
                        ) rememberBase(group, stored)
                        updateMetaBanner(group, stored)
                        if (canPopulateAutoLoadedConfig(
                                hasUnsavedEdits = hasUnsavedEdits,
                                restoredUnsavedDraft = restoredUnsavedDraft,
                                startEditGeneration = startEditGeneration,
                                currentEditGeneration = editorEditGeneration,
                            )
                        ) {
                            deleteDraftFile()
                            rememberBase(group, stored)
                            setEditorTextCleanly(stored?.content ?: body)
                            if (focusDnsOnLoad) {
                                binding.editor.post { jumpToDnsSection(showToastWhenMissing = false) }
                            }
                        }
                    }
                } else {
                    // Explicit user re-download: stage into editor draft without mutating
                    // SubscriptionConfigStore behind Room's back; disk + Room commit together on Save & Apply.
                    val (body, existingStored) = withContext(Dispatchers.IO) {
                        // Keep the version preceding the download. A refresh during
                        // the request must trigger a conflict when applying the draft.
                        val beforeDownload = SubscriptionConfigStore.read(groupId)
                        val (fetchedBody, _) = RawUpdater.fetchSubscriptionConfigText(
                            fetchPlan = plan,
                            userAgents = preferredUserAgents ?: RawUpdater.DNS_CANDIDATE_USER_AGENTS,
                            customUserAgent = if (preferredUserAgents == null) customUa else null,
                        )
                        fetchedBody to beforeDownload
                    }
                    if (!isFinishing && !isDestroyed && editorEditGeneration == startEditGeneration) {
                        withContext(Dispatchers.IO) {
                            persistDraftFile(body)
                        }
                        if (!isFinishing && !isDestroyed && editorEditGeneration == startEditGeneration) {
                            isSuppressingDirtyTracking = true
                            try {
                                rememberBase(group, existingStored)
                                binding.editor.setTextContent(body)
                            } finally {
                                isSuppressingDirtyTracking = false
                            }
                            hasUnsavedEdits = true
                            restoredUnsavedDraft = true
                            editorEditGeneration++
                            updateMetaBanner(group, existingStored)
                            if (focusDnsOnLoad) {
                                binding.editor.post { jumpToDnsSection(showToastWhenMissing = false) }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@SubscriptionConfigActivity, R.string.group_dns_candidates_failed, Toast.LENGTH_LONG).show()
                }
            } finally {
                isBusy = false
                if (!isFinishing && !isDestroyed) {
                    if (isAutoLoad) setEditorInputEnabled(true)
                    binding.configLoadingProgress.isVisible = false
                }
            }
        }
    }

    private fun confirmNetworkSafetyThenFetch(
        link: String,
        updateWhenConnectedOnly: Boolean,
        preferredUserAgents: List<String>?,
    ) {
        lifecycleScope.launch {
            if (isFinishing || isDestroyed) return@launch
            val plan = editorFetchPlan(link, updateWhenConnectedOnly) ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            if (requiresSubscriptionFetchConfirmation(link, updateWhenConnectedOnly, plan.startedWithProxy)) {
                MaterialAlertDialogBuilder(this@SubscriptionConfigActivity)
                    .setMessage(R.string.update_subscription_warning)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        fetchRemoteSubscriptionConfig(plan, preferredUserAgents, isAutoLoad = false)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            } else {
                fetchRemoteSubscriptionConfig(plan, preferredUserAgents, isAutoLoad = false)
            }
        }
    }

    private fun confirmFetchRemoteSubscriptionConfig(preferredUserAgents: List<String>?) {
        if (isBusy) return
        lifecycleScope.launch {
            val (group, hasLocalEdit) = withContext(Dispatchers.IO) {
                val grp = SagerDatabase.groupDao.getById(groupId)
                val localEdit = hasUnsavedEdits || SubscriptionConfigStore.isLocalEdit(groupId)
                grp to localEdit
            }
            if (isFinishing || isDestroyed) return@launch
            val link = group?.subscription?.link.orEmpty()
            val updateWhenConnectedOnly = group?.subscription?.updateWhenConnectedOnly == true
            if (!hasLocalEdit) {
                confirmNetworkSafetyThenFetch(link, updateWhenConnectedOnly, preferredUserAgents)
                return@launch
            }
            MaterialAlertDialogBuilder(this@SubscriptionConfigActivity)
                .setTitle(R.string.subscription_config_overwrite_title)
                .setMessage(R.string.subscription_config_overwrite_message)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    confirmNetworkSafetyThenFetch(link, updateWhenConnectedOnly, preferredUserAgents)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun showUserAgentPickerForFetch() {
        val labels = arrayOf(
            getString(R.string.group_dns_client_flclash),
            getString(R.string.group_dns_client_verge),
            getString(R.string.group_dns_client_meta),
            getString(R.string.group_dns_client_nekopro),
        )
        val agents = RawUpdater.DNS_CANDIDATE_USER_AGENTS
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.group_dns_candidates_pick_client)
            .setItems(labels) { _, which ->
                val chosen = listOfNotNull(agents.getOrNull(which))
                confirmFetchRemoteSubscriptionConfig(preferredUserAgents = chosen)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun setEditorInputEnabled(enabled: Boolean) {
        binding.editor.isEnabled = enabled
        binding.actionTab.isEnabled = enabled
        binding.actionUndo.isEnabled = enabled
        binding.actionRedo.isEnabled = enabled
        binding.extendedKeyboard.isEnabled = enabled
    }

    fun saveAndApplyEditedConfig() {
        if (isBusy) return
        val editedText = binding.editor.text?.toString().orEmpty()
        if (editedText.isBlank()) {
            Toast.makeText(this, R.string.no_proxies_found_in_subscription, Toast.LENGTH_SHORT).show()
            return
        }
        isBusy = true
        val saveGeneration = editorEditGeneration
        val expectedVersion = baseRevision to baseTimestamp
        val expectedSource = baseSource
        setEditorInputEnabled(false)
        binding.configLoadingProgress.isVisible = true
        lifecycleScope.launch {
            var shouldFinish = false
            try {
                val (committedCount, updatedGroup, savedSnapshot) = withContext(Dispatchers.IO) {
                    val group = SagerDatabase.groupDao.getById(groupId)
                        ?: error("Subscription group no longer exists")
                    check(sourceDigest(group).contentEquals(expectedSource)) { "Subscription source changed; reopen the editor" }
                    val count = RawUpdater.applyEditedSubscriptionConfig(
                        group, editedText, byUser = true, expectedVersion = expectedVersion,
                    )
                    val updatedGroup = SagerDatabase.groupDao.getById(groupId) ?: group
                    Triple(count, updatedGroup, SubscriptionConfigStore.read(groupId))
                }
                adoptedDnsUpdated = true
                hasAdoptedDns = !updatedGroup.subscription?.adoptedNodeDns.isNullOrBlank()
                if (matchesCommittedDraft(savedSnapshot, expectedVersion.first, editedText,
                        sourceDigest(updatedGroup).contentEquals(expectedSource))
                ) rememberBase(updatedGroup, savedSnapshot)
                publishActivityResultIfNeeded()
                val finalized = finalizeEditedConfigSave(
                    saveGeneration = saveGeneration,
                    currentEditGeneration = { editorEditGeneration },
                    deleteDraft = {
                        withContext(Dispatchers.IO) {
                            deleteDraftFile()
                        }
                    },
                    persistLatestDraft = {
                        hasUnsavedEdits = true
                        val latestText = binding.editor.text?.toString().orEmpty()
                        withContext(Dispatchers.IO) {
                            persistDraftFile(latestText)
                        }
                    },
                )
                if (finalized) {
                    hasUnsavedEdits = false
                    restoredUnsavedDraft = false
                }
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this@SubscriptionConfigActivity,
                        getString(R.string.subscription_config_applied_toast, committedCount),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                if (finalized) {
                    shouldFinish = true
                    finish()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                if (!isFinishing && !isDestroyed) {
                    val safeMessage = io.nekohasekai.sagernet.ipinfo.AddressRedactor.scrub(
                        moe.matsuri.nb4a.Protocols.sanitizeErrorMessage(e.readableMessage)
                    )
                    MaterialAlertDialogBuilder(this@SubscriptionConfigActivity)
                        .setTitle(R.string.error_title)
                        .setMessage(safeMessage)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            } finally {
                isBusy = false
                if (!shouldFinish && !isFinishing && !isDestroyed) {
                    setEditorInputEnabled(true)
                    binding.configLoadingProgress.isVisible = false
                }
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.subscription_config_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_fetch_remote_config -> {
                confirmFetchRemoteSubscriptionConfig(preferredUserAgents = null)
                return true
            }
            R.id.action_switch_fetch_ua -> {
                showUserAgentPickerForFetch()
                return true
            }
            R.id.action_apply -> {
                saveAndApplyEditedConfig()
                return true
            }
        }
        return super.onOptionsItemSelected(item)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (hasUnsavedEdits) {
            UnsavedChangesDialogFragment().apply { key() }.show(supportFragmentManager, null)
        } else {
            deleteDraftFile()
            super.onBackPressed()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        if (hasUnsavedEdits) {
            UnsavedChangesDialogFragment().apply { key() }.show(supportFragmentManager, null)
            return true
        }
        deleteDraftFile()
        if (!super.onSupportNavigateUp()) finish()
        return true
    }

    companion object {
        const val EXTRA_GROUP_ID = "group_id"
        const val EXTRA_FOCUS_DNS = "focus_dns"
        const val EXTRA_MANUAL_DNS_SAVED = "extra_manual_dns_saved"
        const val EXTRA_SAVED_MANUAL_DNS = "extra_saved_manual_dns"
        const val EXTRA_ADOPTED_DNS_UPDATED = "extra_adopted_dns_updated"
        const val EXTRA_HAS_ADOPTED_DNS = "extra_has_adopted_dns"
        private const val STATE_GROUP_ID = "state_sub_config_group_id"
        private const val STATE_HAS_UNSAVED_EDITS = "state_sub_config_has_unsaved_edits"
        private const val STATE_MANUAL_DNS_SAVED = "state_sub_config_manual_dns_saved"
        private const val STATE_SAVED_MANUAL_DNS = "state_sub_config_saved_manual_dns"
        private const val STATE_ADOPTED_DNS_UPDATED = "state_sub_config_adopted_dns_updated"
        private const val STATE_HAS_ADOPTED_DNS = "state_sub_config_has_adopted_dns"
    }
}

internal fun canPopulateAutoLoadedConfig(
    hasUnsavedEdits: Boolean,
    restoredUnsavedDraft: Boolean,
    startEditGeneration: Long,
    currentEditGeneration: Long,
): Boolean = !hasUnsavedEdits && !restoredUnsavedDraft && startEditGeneration == currentEditGeneration

internal fun requiresSubscriptionFetchConfirmation(
    link: String,
    updateWhenConnectedOnly: Boolean,
    isConnected: Boolean,
): Boolean {
    val trimmed = link.trim()
    if (trimmed.isEmpty() || trimmed.startsWith("content://", ignoreCase = true)) return false
    val isPlainHttp = trimmed.startsWith("http://", ignoreCase = true)
    return isPlainHttp || (!isConnected && updateWhenConnectedOnly)
}

internal fun shouldFinalizeEditedConfigSave(
    saveGeneration: Long,
    currentEditGeneration: Long,
): Boolean = saveGeneration == currentEditGeneration

internal suspend fun finalizeEditedConfigSave(
    saveGeneration: Long,
    currentEditGeneration: () -> Long,
    deleteDraft: suspend () -> Unit,
    persistLatestDraft: suspend () -> Unit,
): Boolean {
    if (shouldFinalizeEditedConfigSave(saveGeneration, currentEditGeneration())) {
        deleteDraft()
        if (shouldFinalizeEditedConfigSave(saveGeneration, currentEditGeneration())) {
            return true
        }
    }
    persistLatestDraft()
    return false
}

internal fun shouldAutoFetchSubscriptionConfig(
    link: String,
    updateWhenConnectedOnly: Boolean,
    isConnected: Boolean,
): Boolean {
    val trimmed = link.trim()
    if (trimmed.isEmpty()) return false
    return !requiresSubscriptionFetchConfirmation(trimmed, updateWhenConnectedOnly, isConnected)
}

internal fun matchesCommittedDraft(
    stored: StoredSubscriptionConfig?,
    previousRevision: Long,
    draft: String,
    sameSource: Boolean,
): Boolean = sameSource && previousRevision >= 0L && stored != null &&
    stored.revision == previousRevision + 1L &&
    stored.userAgent == SubscriptionConfigStore.LOCAL_EDIT_USER_AGENT && stored.content == draft
