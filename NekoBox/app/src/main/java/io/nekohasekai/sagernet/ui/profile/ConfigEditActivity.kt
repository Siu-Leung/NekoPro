package io.nekohasekai.sagernet.ui.profile

import android.annotation.SuppressLint
import android.content.DialogInterface
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup.MarginLayoutParams
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.widget.addTextChangedListener
import com.blacksquircle.ui.editorkit.insert
import com.blacksquircle.ui.language.json.JsonLanguage
import com.github.shadowsocks.plugin.Empty
import com.github.shadowsocks.plugin.fragment.AlertDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.databinding.LayoutEditConfigBinding
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.getColour
import io.nekohasekai.sagernet.ui.ThemedActivity
import io.nekohasekai.sagernet.utils.atomicReplaceFile
import io.nekohasekai.sagernet.widget.ListListener
import moe.matsuri.nb4a.ui.ExtendedKeyboard
import com.google.gson.GsonBuilder

class ConfigEditActivity : ThemedActivity() {

    companion object {
        private const val STATE_DIRTY = "state_config_edit_dirty"
        private const val STATE_KEY = "state_config_edit_key"
        private const val STATE_USE_CONFIG_STORE = "state_config_edit_use_config_store"
        private const val STATE_DRAFT_ID = "state_config_edit_draft_id"

        const val EXTRA_RESULT_KEY = "result_config_key"
        const val EXTRA_RESULT_VALUE = "result_config_value"
        const val EXTRA_RESULT_DRAFT_PATH = "result_config_draft_path"
        private const val INLINE_RESULT_MAX_BYTES = 128 * 1024

        internal const val DRAFT_DIR_NAME = "config_edit_drafts"

        internal fun resolveValidatedDraftFile(
            draftPath: String,
            expectedDraftDir: java.io.File,
        ): java.io.File? = runCatching {
            val canonicalDir = expectedDraftDir.canonicalFile
            val candidate = java.io.File(draftPath).canonicalFile
            if (candidate.parentFile == canonicalDir && candidate.isFile) candidate else null
        }.getOrNull()

        fun readResultConfig(data: android.content.Intent?): Pair<String, String>? {
            if (data == null) return null
            val key = data.getStringExtra(EXTRA_RESULT_KEY)?.takeIf { it.isNotEmpty() } ?: return null
            val draftPath = data.getStringExtra(EXTRA_RESULT_DRAFT_PATH)
            val value = if (!draftPath.isNullOrEmpty()) {
                val expectedDir = java.io.File(io.nekohasekai.sagernet.ktx.app.cacheDir, DRAFT_DIR_NAME)
                val file = resolveValidatedDraftFile(draftPath, expectedDir) ?: return null
                try {
                    file.readText(Charsets.UTF_8)
                } finally {
                    runCatching { file.delete() }
                }
            } else {
                data.getStringExtra(EXTRA_RESULT_VALUE) ?: return null
            }
            return key to value
        }
    }

    private val configFormatter = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    var dirty = false
    var key = Key.SERVER_CONFIG
    var useConfigStore = false
    private var draftId: String = ""
    private var suppressDirtyTracking = false

    private fun draftFile(): java.io.File {
        val dir = java.io.File(cacheDir, "config_edit_drafts")
        return java.io.File(dir, "draft_$draftId.json")
    }

    private fun deleteDraftFile() {
        if (draftId.isNotEmpty()) {
            runCatching { draftFile().delete() }
        }
    }

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                (requireActivity() as ConfigEditActivity).saveAndExit()
            }
            setNegativeButton(R.string.no) { _, _ ->
                (requireActivity() as? ConfigEditActivity)?.deleteDraftFile()
                requireActivity().finish()
            }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    lateinit var binding: LayoutEditConfigBinding

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_DIRTY, dirty)
        outState.putString(STATE_KEY, key)
        outState.putBoolean(STATE_USE_CONFIG_STORE, useConfigStore)
        outState.putString(STATE_DRAFT_ID, draftId)
        if (::binding.isInitialized && dirty) {
            runCatching {
                atomicReplaceFile(
                    target = draftFile(),
                    bytes = binding.editor.text?.toString().orEmpty().toByteArray(Charsets.UTF_8),
                    ownerOnly = true,
                )
            }
        }
    }

    @SuppressLint("InlinedApi")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)

        intent?.extras?.apply {
            getString("key")?.let { key = it }
            getString("useConfigStore")?.let { useConfigStore = true }
        }
        if (savedInstanceState != null) {
            key = savedInstanceState.getString(STATE_KEY, key)
            useConfigStore = savedInstanceState.getBoolean(STATE_USE_CONFIG_STORE, useConfigStore)
            dirty = savedInstanceState.getBoolean(STATE_DIRTY, false)
            draftId = savedInstanceState.getString(STATE_DRAFT_ID).orEmpty()
        }
        if (draftId.isEmpty()) {
            draftId = java.util.UUID.randomUUID().toString()
        }

        binding = LayoutEditConfigBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.config_settings)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        val restoredDraft = if (savedInstanceState != null && dirty) {
            runCatching { draftFile().takeIf { it.isFile }?.readText() }.getOrNull()
        } else {
            null
        }
        val initialContent = restoredDraft ?: if (useConfigStore) {
            DataStore.configurationStore.getString(key) ?: ""
        } else {
            DataStore.profileCacheStore.getString(key) ?: ""
        }

        binding.editor.apply {
            language = JsonLanguage()
            setHorizontallyScrolling(true)
            suppressDirtyTracking = true
            try {
                setTextContent(initialContent)
            } finally {
                suppressDirtyTracking = false
            }
            addTextChangedListener {
                if (!suppressDirtyTracking && !dirty) {
                    dirty = true
                }
            }
        }

        binding.actionTab.setOnClickListener {
            try {
                binding.editor.insert(binding.editor.tab())
            } catch (e: Exception) {
            }
        }
        binding.actionUndo.setOnClickListener {
            try {
                binding.editor.undo()
            } catch (_: Exception) {
            }
        }
        binding.actionRedo.setOnClickListener {
            try {
                binding.editor.redo()
            } catch (_: Exception) {
            }
        }
        binding.actionFormat.setOnClickListener {
            formatText()?.let {
                binding.editor.setTextContent(it)
            }
        }

        val extendedKeyboard = findViewById<ExtendedKeyboard>(R.id.extended_keyboard)
        extendedKeyboard.setKeyListener { char ->
            try {
                binding.editor.insert(char)
            } catch (e: Exception) {
            }
        }
        extendedKeyboard.setHasFixedSize(true)
        extendedKeyboard.submitList("{},:_\"".map { it.toString() })
        extendedKeyboard.setBackgroundColor(getColour(R.color.surge_canvas))

        val keyboardContainer = findViewById<LinearLayout>(R.id.keyboard_container)
        ViewCompat.setOnApplyWindowInsetsListener(keyboardContainer) { v, windowInsets ->
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val systemBarInsets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime())
            v.updateLayoutParams<MarginLayoutParams> {
                // systemBar insets are applied to the bottom of the keyboard
                if (imeVisible) {
                    bottomMargin = (imeInsets.bottom - systemBarInsets.bottom).coerceAtLeast(0)
                } else {
                    bottomMargin = 0
                }
            }

            WindowInsetsCompat.CONSUMED
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.root, ListListener)
    }

    private fun showSyntaxError(error: ConfigSyntaxError) {
        MaterialAlertDialogBuilder(this).setTitle(R.string.error_title)
            .setMessage(getString(R.string.config_json_error_at, error.line, error.column))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun formatText(): String? {
        val raw = binding.editor.text.toString()
        if (raw.isBlank()) return ""
        val validation = ConfigJsonValidation.parse(raw)
        validation.syntaxError?.let {
            showSyntaxError(it)
            return null
        }
        return configFormatter.toJson(validation.config)
    }

    fun saveAndExit() {
        val raw = binding.editor.text.toString()
        if (raw.isBlank()) {
            saveConfig("")
            return
        }
        val validation = ConfigJsonValidation.parse(raw)
        validation.syntaxError?.let {
            showSyntaxError(it)
            return
        }
        val formatted = configFormatter.toJson(validation.config)
        val referencePath = validation.config?.let(::firstUnknownOutbound)
        if (referencePath == null) {
            saveConfig(formatted)
        } else {
            MaterialAlertDialogBuilder(this).setTitle(R.string.config_json_reference_title)
                .setMessage(getString(R.string.config_json_reference_warning, referencePath))
                .setPositiveButton(R.string.config_json_save_anyway) { _, _ -> saveConfig(formatted) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun saveConfig(formatted: String) {
        if (useConfigStore) {
            DataStore.configurationStore.putString(key, formatted)
        } else {
            DataStore.profileCacheStore.putString(key, formatted)
            DataStore.dirty = true
            val resultIntent = android.content.Intent().putExtra(EXTRA_RESULT_KEY, key)
            val bytes = formatted.toByteArray(Charsets.UTF_8)
            if (bytes.size <= INLINE_RESULT_MAX_BYTES) {
                resultIntent.putExtra(EXTRA_RESULT_VALUE, formatted)
            } else {
                val resultFile = java.io.File(
                    java.io.File(cacheDir, "config_edit_drafts"),
                    "result_${java.util.UUID.randomUUID()}.json",
                )
                runCatching {
                    atomicReplaceFile(target = resultFile, bytes = bytes, ownerOnly = true)
                    resultIntent.putExtra(EXTRA_RESULT_DRAFT_PATH, resultFile.absolutePath)
                }.onFailure {
                    resultIntent.putExtra(EXTRA_RESULT_VALUE, formatted)
                }
            }
            setResult(RESULT_OK, resultIntent)
        }
        dirty = false
        deleteDraftFile()
        finish()
    }

    override fun onBackPressed() {
        if (dirty) UnsavedChangesDialogFragment().apply { key() }
            .show(supportFragmentManager, null) else {
            deleteDraftFile()
            super.onBackPressed()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        if (dirty) {
            UnsavedChangesDialogFragment().apply { key() }.show(supportFragmentManager, null)
            return true
        }
        deleteDraftFile()
        if (!super.onSupportNavigateUp()) finish()
        return true
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.profile_apply_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_apply -> {
                saveAndExit()
                return true
            }
        }
        return super.onOptionsItemSelected(item)
    }
}