package io.nekohasekai.sagernet.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import android.provider.OpenableColumns
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jakewharton.processphoenix.ProcessPhoenix
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.Executable
import io.nekohasekai.sagernet.database.*
import io.nekohasekai.sagernet.database.preference.KeyValuePair
import io.nekohasekai.sagernet.database.preference.PublicDatabase
import io.nekohasekai.sagernet.databinding.LayoutBackupBinding
import io.nekohasekai.sagernet.databinding.LayoutImportBinding
import io.nekohasekai.sagernet.databinding.LayoutProgressBinding
import io.nekohasekai.sagernet.ktx.*
import kotlinx.coroutines.delay
import moe.matsuri.nb4a.utils.Util
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class BackupFragment : NamedFragment(R.layout.layout_backup) {

    override fun name0() = app.getString(R.string.backup)

    private fun backupFileName(): String {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "nekobox_backup_$timestamp.json"
    }

    var content = ""

    private fun pendingExportFile(): File = File(app.cacheDir, "pending_backup_export.json")

    private fun stagePendingExport(payload: String) {
        content = payload
        val file = pendingExportFile()
        if (!file.exists()) {
            runCatching { file.createNewFile() }
        }
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
        file.writeText(payload, Charsets.UTF_8)
    }

    private val exportSettings =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { data ->
            val stagedFile = pendingExportFile()
            if (data != null) {
                val resolver = context?.contentResolver ?: run {
                    content = ""
                    runCatching { stagedFile.delete() }
                    return@registerForActivityResult
                }
                runOnDefaultDispatcher {
                    try {
                        val payload = content.takeIf { it.isNotBlank() }
                            ?: stagedFile.takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
                        check(payload.isNotBlank()) { "Backup export payload was lost; please try again." }
                        val stream = resolver.openOutputStream(data)
                            ?: throw java.io.IOException("Failed to open output stream")
                        stream.bufferedWriter(Charsets.UTF_8).use {
                            it.write(payload)
                        }
                        onMainDispatcher {
                            if (isAdded) {
                                snackbar(getString(R.string.action_export_msg)).show()
                            }
                        }
                    } catch (e: Exception) {
                        Logs.w(e)
                        onMainDispatcher {
                            if (isAdded) {
                                snackbar(e.readableMessage).show()
                            }
                        }
                    } finally {
                        content = ""
                        runCatching { stagedFile.delete() }
                    }
                }
            } else {
                content = ""
                runCatching { stagedFile.delete() }
            }
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val binding = LayoutBackupBinding.bind(view)

        binding.resetSettings.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                .setMessage(R.string.reset_settings_message)
                .setNegativeButton(R.string.no, null)
                .setPositiveButton(R.string.yes) { _, _ ->
                    DataStore.configurationStore.reset()
                    triggerFullRestart(requireContext())
                }
                .show()
        }

        binding.actionExport.setOnClickListener {
            val backupConfigurations = binding.backupConfigurations.isChecked
            val backupRules = binding.backupRules.isChecked
            val backupSettings = binding.backupSettings.isChecked
            runOnDefaultDispatcher {
                val payload = doBackup(backupConfigurations, backupRules, backupSettings)
                stagePendingExport(payload)
                onMainDispatcher {
                    if (isAdded) {
                        startFilesForResult(
                            exportSettings, backupFileName()
                        )
                    } else {
                        content = ""
                        runCatching { pendingExportFile().delete() }
                    }
                }
            }
        }

        binding.actionShare.setOnClickListener {
            val backupConfigurations = binding.backupConfigurations.isChecked
            val backupRules = binding.backupRules.isChecked
            val backupSettings = binding.backupSettings.isChecked
            runOnDefaultDispatcher {
                content = doBackup(backupConfigurations, backupRules, backupSettings)
                val shareDir = File(app.cacheDir, "share_backup").apply { mkdirs() }
                shareDir.listFiles()?.forEach { it.delete() }
                // Clean any legacy backup files left in root cacheDir from earlier versions.
                app.cacheDir.listFiles { f ->
                    f.isFile && f.name.startsWith("nekobox_backup_") && f.name.endsWith(".json")
                }?.forEach { it.delete() }
                val cacheFile = File(shareDir, backupFileName())
                cacheFile.writeText(content)
                onMainDispatcher {
                    if (!isAdded) {
                        runCatching { cacheFile.delete() }
                        return@onMainDispatcher
                    }
                    startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND).setType("application/json")
                                .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                .putExtra(
                                    Intent.EXTRA_STREAM, FileProvider.getUriForFile(
                                        app, BuildConfig.APPLICATION_ID + ".cache", cacheFile
                                    )
                                ), app.getString(R.string.abc_shareactionprovider_share_with)
                        )
                    )
                }

            }
        }

        binding.actionImportFile.setOnClickListener {
            startFilesForResult(importFile, "*/*")
        }
    }

    fun Parcelable.toBase64Str(): String {
        val parcel = Parcel.obtain()
        try {
            writeToParcel(parcel, 0)
            return Util.b64EncodeUrlSafe(parcel.marshall())
        } finally {
            parcel.recycle()
        }
    }

    fun doBackup(profile: Boolean, rule: Boolean, setting: Boolean): String {
        val out = JSONObject().apply {
            put("version", 1)
            if (profile) {
                put("profiles", JSONArray().apply {
                    SagerDatabase.proxyDao.getAll().forEach {
                        put(it.toBase64Str())
                    }
                })

                put("groups", JSONArray().apply {
                    SagerDatabase.groupDao.allGroups().forEach {
                        put(it.toBase64Str())
                    }
                })
            }
            if (rule) {
                put("rules", JSONArray().apply {
                    SagerDatabase.rulesDao.allRules().forEach {
                        put(it.toBase64Str())
                    }
                })
            }
            if (setting) {
                put("settings", JSONArray().apply {
                    PublicDatabase.kvPairDao.all().forEach {
                        put(it.toBase64Str())
                    }
                })
            }
        }
        return out.toStringPretty()
    }

    val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
        if (file != null) {
            runOnDefaultDispatcher {
                startImport(file)
            }
        }
    }

    suspend fun startImport(file: Uri) {
        val resolver = context?.contentResolver ?: return
        val fileName = resolver.query(file, null, null, null, null)
            ?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
            ?.takeIf { it.isNotBlank() } ?: file.pathSegments.lastOrNull()
            ?.substringAfterLast('/')
            ?.substringAfter(':') ?: ""

        if (!fileName.endsWith(".json")) {
            onMainDispatcher {
                if (isAdded) snackbar(getString(R.string.backup_not_file, fileName)).show()
            }
            return
        }

        suspend fun invalid() = onMainDispatcher {
            if (isAdded) snackbar(getString(R.string.invalid_backup_file)).show()
        }

        val content = try {
            val rawText = (resolver.openInputStream(file) ?: return).use { input ->
                readBoundedBackupText(input, MAX_BACKUP_IMPORT_BYTES)
            }
            JSONObject(rawText)
        } catch (e: Exception) {
            Logs.w(e)
            invalid()
            return
        }
        val version = content.optInt("version", 0)
        if (version < 1 || version > 1) {
            invalid()
            return
        }

        onMainDispatcher {
            val ctx = context ?: return@onMainDispatcher
            if (!isAdded) return@onMainDispatcher
            val import = LayoutImportBinding.inflate(layoutInflater)
            if (!content.has("profiles")) {
                import.backupConfigurations.isVisible = false
            }
            if (!content.has("rules")) {
                import.backupRules.isVisible = false
            }
            if (!content.has("settings")) {
                import.backupSettings.isVisible = false
            }
            val appCtx = ctx.applicationContext
            MaterialAlertDialogBuilder(ctx).setTitle(R.string.backup_import)
                .setView(import.root)
                .setPositiveButton(R.string.backup_import) { _, _ ->
                    if (!isAdded) return@setPositiveButton
                    SagerNet.stopService()

                    val binding = LayoutProgressBinding.inflate(layoutInflater)
                    binding.content.text = getString(R.string.backup_importing)
                    val dialog = AlertDialog.Builder(ctx)
                        .setView(binding.root)
                        .setCancelable(false)
                        .show()
                    val importProfiles = import.backupConfigurations.isChecked
                    val importRules = import.backupRules.isChecked
                    val importSettings = import.backupSettings.isChecked
                    runOnDefaultDispatcher {
                        runCatching {
                            finishImport(
                                content,
                                importProfiles,
                                importRules,
                                importSettings,
                            )
                            triggerFullRestart(appCtx)
                        }.onFailure {
                            Logs.w(it)
                            onMainDispatcher {
                                if (isAdded) alert(it.readableMessage).tryToShow()
                            }
                        }

                        onMainDispatcher {
                            runCatching { dialog.dismiss() }
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private inline fun <T> decodeParcelArray(
        array: JSONArray,
        creator: (Parcel) -> T
    ): List<T> {
        val result = ArrayList<T>(array.length())
        for (i in 0 until array.length()) {
            val encodedEntry = array.optString(i, "")
            require(encodedEntry.isNotEmpty()) { "Backup contains empty entry at index $i" }
            val data = Util.b64Decode(encodedEntry)
            val parcel = Parcel.obtain()
            try {
                parcel.unmarshall(data, 0, data.size)
                parcel.setDataPosition(0)
                result.add(creator(parcel))
            } finally {
                parcel.recycle()
            }
        }
        return result
    }

    /**
     * Strictly decodes a [ProxyEntity] from a backup [Parcel], rejecting truncated or
     * incompatible Kryo payloads and missing protocol beans before any database reset occurs.
     *
     * @param parcel Unmarshalled backup parcel positioned at byte 0.
     * @return Validated [ProxyEntity] with a non-null protocol bean.
     * @throws IllegalArgumentException When the payload is empty, has an unsupported version/type, or lacks a bean.
     * @throws com.esotericsoftware.kryo.KryoException When the outer or inner Kryo stream is corrupted.
     */
    private fun decodeProxyEntityStrict(parcel: Parcel): ProxyEntity {
        val kryoBytes = parcel.createByteArray()
            ?: throw IllegalArgumentException("Backup profile entry has no Kryo payload")
        require(kryoBytes.isNotEmpty()) { "Backup profile entry has empty Kryo payload" }
        val entity = ProxyEntity()
        entity.deserializeFromBufferStrict(com.esotericsoftware.kryo.io.ByteBufferInput(kryoBytes))
        entity.initializeDefaultValues()
        entity.requireBean()
        return entity
    }

    /**
     * Strictly decodes a [ProxyGroup] from a backup [Parcel] without swallowing [com.esotericsoftware.kryo.KryoException].
     *
     * @param parcel Unmarshalled backup parcel positioned at byte 0.
     * @return Validated [ProxyGroup].
     * @throws IllegalArgumentException When the payload is empty or invalid.
     * @throws com.esotericsoftware.kryo.KryoException When the Kryo stream is truncated or corrupted.
     */
    private fun decodeProxyGroupStrict(parcel: Parcel): ProxyGroup {
        val kryoBytes = parcel.createByteArray()
            ?: throw IllegalArgumentException("Backup group entry has no Kryo payload")
        return io.nekohasekai.sagernet.fmt.KryoConverters.deserializeStrict(ProxyGroup(), kryoBytes)
    }

    /**
     * Imports selected sections from a parsed backup JSON object into Room databases atomically.
     *
     * All selected sections are strictly decoded and validated in memory before any table is
     * cleared so a corrupt, truncated, or future-version backup never wipes existing user data.
     *
     * @param content Parsed backup JSON payload (`version == 1`).
     * @param profile Whether to restore profiles and groups.
     * @param rule Whether to restore routing rules.
     * @param setting Whether to restore app settings.
     * @throws IllegalArgumentException When any entry fails strict validation.
     * @throws com.esotericsoftware.kryo.KryoException When any Kryo payload is corrupted.
     */
    suspend fun finishImport(
        content: JSONObject, profile: Boolean, rule: Boolean, setting: Boolean
    ) {
        val formatVersion = content.optInt("version", 0)
        require(formatVersion == 1) { "Unsupported backup format version: $formatVersion" }

        // Parse and strictly validate all selected sections before mutating any database so a
        // malformed entry never leaves existing user data wiped or in a startup crash loop.
        var profiles: List<ProxyEntity>? = null
        var groups: List<ProxyGroup>? = null
        if (profile && content.has("profiles")) {
            require(content.has("groups")) { "Backup with profiles is missing required groups section" }
            profiles = decodeParcelArray(content.getJSONArray("profiles")) { parcel ->
                decodeProxyEntityStrict(parcel)
            }
            groups = decodeParcelArray(content.getJSONArray("groups")) { parcel ->
                decodeProxyGroupStrict(parcel)
            }
        }
        val rules = if (rule && content.has("rules")) {
            decodeParcelArray(content.getJSONArray("rules")) { parcel ->
                ParcelizeBridge.createRule(parcel)
            }
        } else null
        val settings = if (setting && content.has("settings")) {
            decodeParcelArray(content.getJSONArray("settings")) { parcel ->
                KeyValuePair.CREATOR.createFromParcel(parcel)
            }
        } else null

        var restoredProfilesAndGroups = false
        if (profiles != null || rules != null) {
            SagerDatabase.instance.runInTransaction {
                if (profiles != null && groups != null) {
                    SagerDatabase.proxyDao.reset()
                    SagerDatabase.proxyDao.insert(profiles)
                    SagerDatabase.groupDao.reset()
                    SagerDatabase.groupDao.insert(groups)
                    restoredProfilesAndGroups = true
                }
                if (rules != null) {
                    SagerDatabase.rulesDao.reset()
                    SagerDatabase.rulesDao.insert(rules)
                }
            }
        }
        // Delete old subscription snapshot files ONLY AFTER the Room transaction succeeds so a
        // database failure rolls back cleanly without losing existing local subscription edits.
        if (restoredProfilesAndGroups) {
            runCatching {
                io.nekohasekai.sagernet.group.SubscriptionConfigStore.deleteAll()
            }.onFailure { Logs.w(it) }
        }
        if (settings != null) {
            PublicDatabase.instance.runInTransaction {
                PublicDatabase.kvPairDao.reset()
                PublicDatabase.kvPairDao.insert(settings)
            }
        }
        if (restoredProfilesAndGroups || settings != null) {
            runCatching {
                io.nekohasekai.sagernet.bg.SubscriptionUpdater.reconfigureUpdater()
            }.onFailure { Logs.w(it) }
        }
    }

    companion object {
        internal const val MAX_BACKUP_IMPORT_BYTES = 32 * 1024 * 1024
    }

}

internal fun readBoundedBackupText(
    input: java.io.InputStream,
    maxBytes: Int = BackupFragment.MAX_BACKUP_IMPORT_BYTES,
): String {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    var total = 0
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        if (n == 0) continue
        total += n
        if (total > maxBytes) {
            throw IllegalArgumentException("Backup file exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB)")
        }
        out.write(buffer, 0, n)
    }
    return out.toString(Charsets.UTF_8.name())
}