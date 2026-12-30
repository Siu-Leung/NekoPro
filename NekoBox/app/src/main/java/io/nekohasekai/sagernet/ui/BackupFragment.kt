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
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.jakewharton.processphoenix.ProcessPhoenix
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.Key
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
import io.nekohasekai.sagernet.utils.atomicWriteFile
import moe.matsuri.nb4a.utils.Util
import com.google.gson.stream.JsonWriter
import java.io.BufferedReader
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.*

class BackupFragment : NamedFragment(R.layout.layout_backup) {

    override fun name0() = app.getString(R.string.backup)

    private fun backupFileName(): String {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "nekobox_backup_$timestamp.json"
    }

    private fun pendingExportFile(): File = File(app.cacheDir, "pending_backup_export.json")

    private val exportSettings =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { data ->
            val stagedFile = pendingExportFile()
            if (data != null) {
                val resolver = context?.contentResolver ?: run {
                    runCatching { stagedFile.delete() }
                    return@registerForActivityResult
                }
                runOnDefaultDispatcher {
                    try {
                        check(stagedFile.length() > 0L) { "Backup export payload was lost; please try again." }
                        val stream = resolver.openOutputStream(data)
                            ?: throw java.io.IOException("Failed to open output stream")
                        stream.use { output -> stagedFile.inputStream().use { it.copyTo(output) } }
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
                        runCatching { stagedFile.delete() }
                    }
                }
            } else {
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
                    val appCtx = requireContext().applicationContext
                    runOnDefaultDispatcher {
                        if (!io.nekohasekai.sagernet.bg.ServiceStateObserver.stopAndAwait()) {
                            onMainDispatcher { if (isAdded) snackbar(getString(R.string.backup_service_busy)).show() }
                            return@runOnDefaultDispatcher
                        }
                        DataStore.configurationStore.reset()
                        io.nekohasekai.sagernet.BootReceiver.enabled = false
                        triggerFullRestart(appCtx)
                    }
                }
                .show()
        }

        binding.actionExport.setOnClickListener {
            val backupConfigurations = binding.backupConfigurations.isChecked
            val backupRules = binding.backupRules.isChecked
            val backupSettings = binding.backupSettings.isChecked
            if (!backupConfigurations && !backupRules && !backupSettings) {
                snackbar(getString(R.string.invalid_backup_file)).show()
                return@setOnClickListener
            }
            runOnDefaultDispatcher {
                if (!writeBackup(pendingExportFile(), backupConfigurations, backupRules, backupSettings)) {
                    return@runOnDefaultDispatcher
                }
                onMainDispatcher {
                    if (isAdded) {
                        startFilesForResult(
                            exportSettings, backupFileName()
                        )
                    } else {
                        runCatching { pendingExportFile().delete() }
                    }
                }
            }
        }

        binding.actionShare.setOnClickListener {
            val backupConfigurations = binding.backupConfigurations.isChecked
            val backupRules = binding.backupRules.isChecked
            val backupSettings = binding.backupSettings.isChecked
            if (!backupConfigurations && !backupRules && !backupSettings) {
                snackbar(getString(R.string.invalid_backup_file)).show()
                return@setOnClickListener
            }
            runOnDefaultDispatcher {
                val shareDir = File(app.cacheDir, "share_backup").apply { mkdirs() }
                shareDir.listFiles()?.forEach { it.delete() }
                // Clean any legacy backup files left in root cacheDir from earlier versions.
                app.cacheDir.listFiles { f ->
                    f.isFile && f.name.startsWith("nekobox_backup_") && f.name.endsWith(".json")
                }?.forEach { it.delete() }
                val cacheFile = File(shareDir, backupFileName())
                if (!writeBackup(cacheFile, backupConfigurations, backupRules, backupSettings)) {
                    return@runOnDefaultDispatcher
                }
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

    private suspend fun writeBackup(target: File, profile: Boolean, rule: Boolean, setting: Boolean): Boolean = try {
        exportSnapshot(target, profile, rule, setting)
        true
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        Logs.w(e)
        onMainDispatcher { if (isAdded) snackbar(e.readableMessage).show() }
        false
    }

    private fun exportSnapshot(target: File, profile: Boolean, rule: Boolean, setting: Boolean) {
        // Keep numeric references and their owners in the same Room snapshot.
        // Do the expensive parcel encoding only after the transaction ends.
        var profiles: List<ProxyEntity> = emptyList()
        var groups: List<ProxyGroup> = emptyList()
        var rules: List<RuleEntity> = emptyList()
        if (profile || rule) {
            SagerDatabase.instance.runInTransaction {
                if (profile) {
                    profiles = SagerDatabase.proxyDao.getAll()
                    groups = SagerDatabase.groupDao.allGroups()
                }
                if (rule) rules = SagerDatabase.rulesDao.allRules()
            }
        }
        atomicWriteFile(target) { stream ->
            val writer = JsonWriter(stream.bufferedWriter(Charsets.UTF_8))
            fun section(name: String, rows: Iterable<Parcelable>) {
                writer.name(name).beginArray()
                for (row in rows) {
                    val entry = row.toBase64Str()
                    // Base64 is ASCII. Match the importer before publishing the file.
                    require(entry.length <= MAX_BACKUP_ENTRY_BYTES) { "Backup entry too large in $name" }
                    writer.value(entry)
                    require(stream.channel.position() <= MAX_BACKUP_IMPORT_TOTAL_BYTES) { "Backup too large" }
                }
                writer.endArray()
            }
            writer.beginObject().name("version").value(1L)
            if (profile) {
                section("profiles", profiles)
                section("groups", groups)
            }
            if (rule) section("rules", rules)
            if (setting) section("settings", PublicDatabase.kvPairDao.all().filterNot { isExcludedBackupSettingKey(it.key) })
            writer.endObject()
            writer.flush()
            require(stream.channel.position() <= MAX_BACKUP_IMPORT_TOTAL_BYTES) { "Backup too large" }
        }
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

        val parsed = try {
            (resolver.openInputStream(file) ?: return).use { input ->
                parseBackupJsonStreaming(input)
            }
        } catch (e: IllegalArgumentException) {
            Logs.w(e)
            onMainDispatcher {
                if (isAdded) {
                    val message = e.message?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.invalid_backup_file)
                    snackbar(message).show()
                }
            }
            return
        } catch (e: Exception) {
            Logs.w(e)
            invalid()
            return
        }
        val version = parsed.version
        if (version < 1 || version > 1) {
            invalid()
            return
        }

        onMainDispatcher {
            val ctx = context ?: return@onMainDispatcher
            if (!isAdded) return@onMainDispatcher
            val import = LayoutImportBinding.inflate(layoutInflater)
            if (parsed.profiles == null) {
                import.backupConfigurations.isVisible = false
            }
            if (parsed.rules == null) {
                import.backupRules.isVisible = false
            }
            if (parsed.settings == null) {
                import.backupSettings.isVisible = false
            }
            val appCtx = ctx.applicationContext
            MaterialAlertDialogBuilder(ctx).setTitle(R.string.backup_import)
                .setView(import.root)
                .setPositiveButton(R.string.backup_import) { _, _ ->
                    if (!isAdded) return@setPositiveButton
                    val importProfiles = parsed.profiles != null && import.backupConfigurations.isChecked
                    val importRules = parsed.rules != null && import.backupRules.isChecked
                    val importSettings = parsed.settings != null && import.backupSettings.isChecked
                    val allowCustomJson = import.backupAllowCustomJson.isChecked
                    if (!importProfiles && !importRules && !importSettings) return@setPositiveButton

                    val binding = LayoutProgressBinding.inflate(layoutInflater)
                    binding.content.text = getString(R.string.backup_importing)
                    val dialog = AlertDialog.Builder(ctx)
                        .setView(binding.root)
                        .setCancelable(false)
                        .show()
                    runOnDefaultDispatcher {
                        runCatching {
                            runBackupRestore(
                                prepare = {
                                    prepareImport(
                                        parsed = parsed,
                                        profile = importProfiles,
                                        rule = importRules,
                                        setting = importSettings,
                                        allowCustomJson = allowCustomJson,
                                    )
                                },
                                stop = {
                                    check(io.nekohasekai.sagernet.bg.ServiceStateObserver.stopAndAwait()) {
                                        app.getString(R.string.backup_service_busy)
                                    }
                                },
                                apply = ::applyImport,
                            )
                            triggerFullRestart(appCtx)
                        }.onFailure {
                            Logs.w(it)
                            onMainDispatcher {
                                val host = activity
                                if (isAdded && host != null && !host.isFinishing && !host.isDestroyed) {
                                    alert(it.readableMessage).show()
                                }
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

    private inline fun <T> decodeParcelEntries(
        entries: List<String>,
        creator: (Parcel) -> T
    ): List<T> {
        val result = ArrayList<T>(entries.size)
        for (i in entries.indices) {
            val encodedEntry = entries[i]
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
     * Prepares only the requested sections without changing the running VPN or either database.
     *
     * All selected sections are strictly decoded and validated in memory before any table is
     * cleared so a corrupt, truncated, or future-version backup never wipes existing user data.
     *
     * @param parsed Streamed backup payload (`version == 1`).
     * @param profile Whether to restore profiles and groups.
     * @param rule Whether to restore routing rules.
     * @param setting Whether to restore app settings.
     * @param allowCustomJson Whether the user explicitly opted in to restoring raw custom JSON / plugin profiles.
     * @throws IllegalArgumentException When any entry fails strict validation.
     * @throws com.esotericsoftware.kryo.KryoException When any Kryo payload is corrupted.
     */
    private fun prepareImport(
        parsed: ParsedBackupJson,
        profile: Boolean,
        rule: Boolean,
        setting: Boolean,
        allowCustomJson: Boolean = false,
    ): PreparedImport {
        val formatVersion = parsed.version
        require(formatVersion == 1) { "Unsupported backup format version: $formatVersion" }

        // Parse and strictly validate all selected sections before mutating any database so a
        // malformed entry never leaves existing user data wiped or in a startup crash loop.
        var profiles: List<ProxyEntity>? = null
        var groups: List<ProxyGroup>? = null
        if (profile && parsed.profiles != null) {
            val rawGroups = requireNotNull(parsed.groups) {
                "Backup with profiles is missing required groups section"
            }
            profiles = decodeParcelEntries(parsed.profiles) { parcel ->
                sanitizeBackupProfile(
                    entity = decodeProxyEntityStrict(parcel),
                    allowCustomJson = allowCustomJson,
                    optInRequiredMessage = { app.getString(R.string.backup_custom_json_requires_opt_in) },
                )
            }
            groups = decodeParcelEntries(rawGroups) { parcel ->
                decodeProxyGroupStrict(parcel)
            }
        }
        val rules = if (rule && parsed.rules != null) {
            decodeParcelEntries(parsed.rules) { parcel ->
                sanitizeBackupRule(
                    entity = ParcelizeBridge.createRule(parcel),
                    allowCustomJson = allowCustomJson,
                    optInRequiredMessage = { app.getString(R.string.backup_custom_json_requires_opt_in) },
                )
            }
        } else null
        val settings = if (setting && parsed.settings != null) {
            val decoded = decodeParcelEntries(parsed.settings) { parcel ->
                KeyValuePair.CREATOR.createFromParcel(parcel)
            }
            val seenKeys = HashSet<String>(decoded.size)
            decoded.mapNotNull { pair ->
                require(pair.key.isNotBlank()) { "Backup settings entry has blank key" }
                require(pair.isPayloadValid()) {
                    "Backup settings entry '${pair.key}' has corrupted payload for valueType=${pair.valueType}"
                }
                require(seenKeys.add(pair.key)) {
                    "Backup settings contains duplicate key '${pair.key}'"
                }
                if (pair.key == Key.SERVICE_MODE) requireBackupServiceMode(pair.string)
                pair.takeUnless { isExcludedBackupSettingKey(it.key, allowCustomJson) }
            }
        } else null

        val profileIds = profiles?.mapTo(HashSet()) { it.id }
        val groupIds = groups?.mapTo(HashSet()) { it.id }
        if (profiles != null && groups != null) {
            require(profileIds != null && profileIds.size == profiles.size && profileIds.all { it > 0L } &&
                groupIds != null && groupIds.size == groups.size && groupIds.all { it > 0L } &&
                profiles.all { it.groupId in groupIds } &&
                validBackupProxyGraphReferences(
                    chainHopIds = profiles.mapNotNull { (it.requireBean() as? io.nekohasekai.sagernet.fmt.internal.ChainBean)?.proxies },
                    groupFrontLandingIds = groups.map { it.frontProxy to it.landingProxy },
                    profileIds = profileIds,
                )
            ) { app.getString(R.string.invalid_backup_file) }
        }

        if (rules != null) {
            require(validBackupRuleIds(rules.map { it.id })) { app.getString(R.string.invalid_backup_file) }
        }
        return PreparedImport(profiles, groups, rules, settings, profileIds, groupIds).also { it.checkRuleTargets() }
    }

    private data class PreparedImport(
        val profiles: List<ProxyEntity>?, val groups: List<ProxyGroup>?,
        val rules: List<RuleEntity>?, val settings: List<KeyValuePair>?,
        val profileIds: Set<Long>?, val groupIds: Set<Long>?,
    ) {
        fun checkRuleTargets() {
            val issue = checkBackupRuleTargets(profileIds, rules?.map { it.outbound }) {
                SagerDatabase.rulesDao.allRules().map { it.outbound }
            }
            when (issue) {
                BackupRuleIssue.PARTIAL -> error(app.getString(R.string.backup_fixed_rule_requires_profiles))
                BackupRuleIssue.MISSING -> error(app.getString(R.string.backup_rule_missing_profile))
                null -> Unit
            }
        }
    }

    private suspend fun applyImport(plan: PreparedImport) {
        val (profiles, groups, rules, settings, profileIds, groupIds) = plan
        fun applySettings() {
            if (settings == null && profiles == null) return
            PublicDatabase.instance.runInTransaction {
                val dao = PublicDatabase.kvPairDao
                val selectionKeys = setOf(Key.PROFILE_ID, Key.PROFILE_CURRENT, Key.PROFILE_GROUP)
                if (settings == null) {
                    // Existing selections cannot follow a replacement profile ID space.
                    selectionKeys.forEach { dao.delete(it) }
                } else {
                    // A settings-only import must keep this installation's selections.
                    val localSelections = if (profiles == null) selectionKeys.mapNotNull { dao[it] } else emptyList()
                    // Always preserve local plugin signing certificate pins across backup restores.
                    val localPluginCertPins = dao.all().filter {
                        it.key.startsWith(moe.matsuri.nb4a.plugin.Plugins.KEY_CERT_PIN_PREFIX)
                    }
                    val incoming = settings.filter { pair ->
                        when (pair.key) {
                            Key.PROFILE_ID, Key.PROFILE_CURRENT -> pair.long?.let { profileIds?.contains(it) } == true
                            Key.PROFILE_GROUP -> pair.long?.let { groupIds?.contains(it) } == true
                            else -> true
                        }
                    }
                    dao.reset()
                    dao.insert(incoming + localSelections + localPluginCertPins)
                }
            }
        }

        if (profiles != null || rules != null) {
            SagerDatabase.instance.runInTransaction {
                // Another writer could change retained rules while the service is stopping.
                plan.checkRuleTargets()
                if (profiles != null && groups != null) {
                    SagerDatabase.proxyDao.reset()
                    SagerDatabase.proxyDao.insert(profiles)
                    SagerDatabase.groupDao.reset()
                    SagerDatabase.groupDao.insert(groups)
                }
                if (rules != null) {
                    SagerDatabase.rulesDao.reset()
                    SagerDatabase.rulesDao.insert(rules)
                }
                // A settings write failure aborts the still-open main transaction.
                // These are separate databases, not a crash-atomic two-phase commit.
                applySettings()
            }
        } else {
            applySettings()
        }
        if (profiles != null) {
            runCatching {
                io.nekohasekai.sagernet.group.SubscriptionConfigStore.deleteAll()
            }.onFailure { Logs.w(it) }
        }
        if (profiles != null || settings != null) {
            io.nekohasekai.sagernet.BootReceiver.enabled = DataStore.persistAcrossReboot && DataStore.selectedProxy > 0L
            runCatching {
                io.nekohasekai.sagernet.bg.SubscriptionUpdater.reconfigureUpdater()
            }.onFailure { Logs.w(it) }
        }
    }

    companion object {
        internal const val MAX_BACKUP_ENTRY_BYTES = 4 * 1024 * 1024
        internal const val MAX_BACKUP_IMPORT_TOTAL_BYTES = 256L * 1024L * 1024L

        internal fun isExcludedBackupSettingKey(key: String, allowCustomJson: Boolean = false): Boolean {
            if (!allowCustomJson && (
                    key == io.nekohasekai.sagernet.Key.GLOBAL_CUSTOM_CONFIG ||
                        key == "yacdURL"
                    )
            ) {
                return true
            }
            return key.startsWith(moe.matsuri.nb4a.plugin.Plugins.KEY_CERT_PIN_PREFIX) ||
                key.startsWith(io.nekohasekai.sagernet.database.ChainProxySnapshotStore.KEY_PREFIX) ||
                key == io.nekohasekai.sagernet.Key.ALLOW_FAKETCP_ROOT ||
                key == io.nekohasekai.sagernet.Key.GLOBAL_ALLOW_INSECURE ||
                key == io.nekohasekai.sagernet.Key.ALLOW_INSECURE_ON_REQUEST ||
                key == io.nekohasekai.sagernet.Key.ALLOW_ACCESS
        }

        internal fun sanitizeBackupRule(
            entity: io.nekohasekai.sagernet.database.RuleEntity,
            allowCustomJson: Boolean,
            optInRequiredMessage: () -> String = { "Backup contains raw custom JSON or plugin profiles" },
        ): io.nekohasekai.sagernet.database.RuleEntity {
            if (!allowCustomJson && entity.config.isNotBlank()) {
                throw IllegalArgumentException(optInRequiredMessage())
            }
            return entity
        }

        internal fun sanitizeBackupProfile(
            entity: ProxyEntity,
            allowCustomJson: Boolean,
            optInRequiredMessage: () -> String = { "Backup contains raw custom JSON or plugin profiles" },
        ): ProxyEntity {
            if (allowCustomJson) return entity
            val bean = entity.requireBean()
            if (bean is moe.matsuri.nb4a.proxy.neko.NekoBean) {
                throw IllegalArgumentException(optInRequiredMessage())
            }
            if (bean is moe.matsuri.nb4a.proxy.config.ConfigBean) {
                if (bean.type != 1) {
                    throw IllegalArgumentException(optInRequiredMessage())
                }
                val rawConfig = bean.config?.trim().orEmpty()
                require(rawConfig.isNotEmpty()) { optInRequiredMessage() }
                io.nekohasekai.sagernet.group.RawUpdater.validateJsonNestingDepth(rawConfig)
                val parsed = com.google.gson.JsonParser.parseString(rawConfig)
                require(parsed.isJsonObject) { optInRequiredMessage() }
                val sanitized = io.nekohasekai.sagernet.group.RawUpdater.sanitizeUntrustedSingBoxOutbound(parsed.asJsonObject)
                    ?: throw IllegalArgumentException(optInRequiredMessage())
                bean.config = sanitized.toString()
            }
            bean.customConfigJson = ""
            bean.customOutboundJson = ""
            return entity
        }
    }

}

internal data class ParsedBackupJson(
    val version: Int,
    val profiles: List<String>?,
    val groups: List<String>?,
    val rules: List<String>?,
    val settings: List<String>?,
)

private class BoundedBackupInputStream(
    input: InputStream,
    private val maxTotalBytes: Long,
) : FilterInputStream(input) {
    private var totalRead = 0L

    private fun recordRead(bytesRead: Int) {
        if (bytesRead <= 0) return
        totalRead += bytesRead.toLong()
        if (totalRead > maxTotalBytes) {
            val limitMiB = (maxTotalBytes / (1024L * 1024L)).coerceAtLeast(1L)
            throw IllegalArgumentException("Backup file exceeds maximum allowed size ($limitMiB MiB)")
        }
    }

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) recordRead(1)
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val count = super.read(b, off, len)
        recordRead(count)
        return count
    }
}

private fun readBoundedBackupStringArray(
    reader: JsonReader,
    sectionName: String,
    maxEntryBytes: Int,
): List<String> {
    if (reader.peek() != JsonToken.BEGIN_ARRAY) {
        throw IllegalArgumentException("Backup section '$sectionName' must be a JSON array")
    }
    reader.beginArray()
    val entries = ArrayList<String>()
    while (reader.hasNext()) {
        if (reader.peek() != JsonToken.STRING) {
            throw IllegalArgumentException("Backup section '$sectionName' contains an invalid non-string entry")
        }
        val entry = reader.nextString()
        val exceedsLimit = entry.length > maxEntryBytes ||
            (entry.length * 4L > maxEntryBytes.toLong() && entry.toByteArray(Charsets.UTF_8).size > maxEntryBytes)
        if (exceedsLimit) {
            val limitMiB = (maxEntryBytes / (1024 * 1024)).coerceAtLeast(1)
            throw IllegalArgumentException("Backup entry in '$sectionName' exceeds maximum allowed size ($limitMiB MiB)")
        }
        entries.add(entry)
    }
    reader.endArray()
    return entries
}

internal fun parseBackupJsonStreaming(
    input: InputStream,
    maxEntryBytes: Int = BackupFragment.MAX_BACKUP_ENTRY_BYTES,
    maxTotalBytes: Long = BackupFragment.MAX_BACKUP_IMPORT_TOTAL_BYTES,
): ParsedBackupJson {
    val bounded = BoundedBackupInputStream(input, maxTotalBytes)
    val reader = JsonReader(BufferedReader(InputStreamReader(bounded, Charsets.UTF_8), 16 * 1024))
    var version = 0
    var profiles: List<String>? = null
    var groups: List<String>? = null
    var rules: List<String>? = null
    var settings: List<String>? = null

    if (reader.peek() != JsonToken.BEGIN_OBJECT) {
        throw IllegalArgumentException("Invalid backup file: expected top-level JSON object")
    }
    reader.beginObject()
    while (reader.hasNext()) {
        when (reader.nextName()) {
            "version" -> {
                if (reader.peek() != JsonToken.NUMBER) {
                    throw IllegalArgumentException("Invalid backup file: version must be an integer")
                }
                version = reader.nextInt()
            }
            "profiles" -> profiles = readBoundedBackupStringArray(reader, "profiles", maxEntryBytes)
            "groups" -> groups = readBoundedBackupStringArray(reader, "groups", maxEntryBytes)
            "rules" -> rules = readBoundedBackupStringArray(reader, "rules", maxEntryBytes)
            "settings" -> settings = readBoundedBackupStringArray(reader, "settings", maxEntryBytes)
            else -> reader.skipValue()
        }
    }
    reader.endObject()
    if (reader.peek() != JsonToken.END_DOCUMENT) {
        throw IllegalArgumentException("Invalid backup file: unexpected trailing JSON tokens")
    }
    return ParsedBackupJson(
        version = version,
        profiles = profiles,
        groups = groups,
        rules = rules,
        settings = settings,
    )
}