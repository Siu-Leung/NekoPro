package io.nekohasekai.sagernet.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.preference.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.BootReceiver
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.SpeedTestSettings
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.preference.EditTextPreferenceModifiers
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.utils.Theme
import io.nekohasekai.sagernet.utils.atomicReplaceFile
import libcore.Libcore
import moe.matsuri.nb4a.ui.*
import java.io.ByteArrayInputStream
import java.io.File
import java.security.cert.CertificateFactory

internal const val MIN_LOG_BUF_SIZE_KB = 50
internal const val MAX_LOG_BUF_SIZE_KB = 8192

internal fun clampLogBufSizeKb(parsed: Int?): Int =
    if (parsed == null || parsed <= 0) MIN_LOG_BUF_SIZE_KB else parsed.coerceIn(MIN_LOG_BUF_SIZE_KB, MAX_LOG_BUF_SIZE_KB)

private val GENERIC_SCHEME_URL_REGEX = Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://)([^\s'"`<>]+)""")

private fun redactAnySchemeUrls(text: String): String =
    GENERIC_SCHEME_URL_REGEX.replace(text) { match ->
        val scheme = match.groupValues[1]
        val rest = match.groupValues[2]
        val hostPart = rest.substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
        if (hostPart.isNotEmpty()) "$scheme$hostPart/<redacted>" else "$scheme<redacted>"
    }

internal fun validateDnsPreferenceEntries(raw: String, tag: String): String? {
    val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    if (lines.isEmpty()) {
        return "DNS server list cannot be empty"
    }
    for (entry in lines) {
        val err = runCatching {
            moe.matsuri.nb4a.SingBoxDnsServerParser.parse(
                rawAddress = entry,
                tag = tag,
                defaultDetour = null,
                domainResolver = "dns-local",
            )
        }.exceptionOrNull()
        if (err != null) {
            val safeEntry = redactAnySchemeUrls(moe.matsuri.nb4a.Protocols.sanitizeErrorMessage(entry))
            val safeReason = redactAnySchemeUrls(moe.matsuri.nb4a.Protocols.sanitizeErrorMessage(err.message ?: "unsupported format"))
            return "Invalid DNS server '$safeEntry': $safeReason"
        }
    }
    return null
}

class SettingsPreferenceFragment : PreferenceFragmentCompat() {

    private lateinit var isProxyApps: SwitchPreference

    private lateinit var globalCustomConfig: EditConfigPreference

    private var customRootCaPref: Preference? = null

    private fun customRootCaFile(): File = File(SagerNet.application.filesDir, "ca.pem")

    private fun updateCustomRootCaSummary() {
        val file = customRootCaFile()
        customRootCaPref?.summary = if (file.isFile && file.length() > 0) {
            getString(R.string.custom_root_ca_installed, file.length())
        } else {
            getString(R.string.custom_root_ca_empty)
        }
    }

    private val importCustomRootCa =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            val appContext = context?.applicationContext ?: return@registerForActivityResult
            runOnDefaultDispatcher {
                runCatching {
                    importCustomRootCaFromStream(
                        openStream = { appContext.contentResolver.openInputStream(uri) },
                        targetFile = customRootCaFile(),
                        validateCerts = ::validateX509RootCaBytes,
                        applyToCore = Libcore::updateRootCACerts,
                    )
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        updateCustomRootCaSummary()
                        Toast.makeText(appContext, R.string.custom_root_ca_imported, Toast.LENGTH_SHORT).show()
                        needRestart()
                    }
                }.onFailure { err ->
                    Logs.w(err)
                    onMainDispatcher {
                        if (!isAdded) return@onMainDispatcher
                        Toast.makeText(
                            appContext,
                            getString(R.string.custom_root_ca_invalid, err.readableMessage),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        listView.layoutManager = FixedLinearLayoutManager(listView)
        SurgePreferenceStyler.applyTo(this)
    }

    private val reloadListener = Preference.OnPreferenceChangeListener { _, _ ->
        needReload()
        true
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.preferenceDataStore = DataStore.configurationStore
        DataStore.initGlobal()
        addPreferencesFromResource(R.xml.global_preferences)

        val appTheme = findPreference<ColorPickerPreference>(Key.APP_THEME)!!
        appTheme.setOnPreferenceChangeListener { _, newTheme ->
            if (DataStore.serviceState.started) {
                SagerNet.reloadService()
            }
            val theme = Theme.getTheme(newTheme as Int)
            app.setTheme(theme)
            requireActivity().apply {
                setTheme(theme)
                ActivityCompat.recreate(this)
            }
            true
        }

        val nightTheme = findPreference<SimpleMenuPreference>(Key.NIGHT_THEME)!!
        nightTheme.setOnPreferenceChangeListener { _, newTheme ->
            Theme.currentNightMode = (newTheme as String).toInt()
            Theme.applyNightTheme()
            true
        }
        val mixedPort = findPreference<EditTextPreference>(Key.MIXED_PORT)!!
        val serviceMode = findPreference<Preference>(Key.SERVICE_MODE)!!
        val allowAccess = findPreference<Preference>(Key.ALLOW_ACCESS)!!
        val appendHttpProxy = findPreference<SwitchPreference>(Key.APPEND_HTTP_PROXY)!!

        val showDirectSpeed = findPreference<SwitchPreference>(Key.SHOW_DIRECT_SPEED)!!
        val ipv6Mode = findPreference<Preference>(Key.IPV6_MODE)!!
        val trafficSniffing = findPreference<Preference>(Key.TRAFFIC_SNIFFING)!!

        val bypassLan = findPreference<SwitchPreference>(Key.BYPASS_LAN)!!
        val bypassLanInCore = findPreference<SwitchPreference>(Key.BYPASS_LAN_IN_CORE)!!

        val remoteDns = findPreference<EditTextPreference>(Key.REMOTE_DNS)!!
        val directDns = findPreference<EditTextPreference>(Key.DIRECT_DNS)!!
        val enableDnsRouting = findPreference<SwitchPreference>(Key.ENABLE_DNS_ROUTING)!!
        val enableFakeDns = findPreference<SwitchPreference>(Key.ENABLE_FAKEDNS)!!

        val logLevel = findPreference<LongClickListPreference>(Key.LOG_LEVEL)!!
        val mtu = findPreference<MTUPreference>(Key.MTU)!!
        globalCustomConfig = findPreference(Key.GLOBAL_CUSTOM_CONFIG)!!
        globalCustomConfig.useConfigStore(Key.GLOBAL_CUSTOM_CONFIG)

        logLevel.dialogLayoutResource = R.layout.layout_loglevel_help
        logLevel.setOnPreferenceChangeListener { _, _ ->
            needRestart()
            true
        }
        logLevel.setOnLongClickListener {
            if (context == null) return@setOnLongClickListener true

            val view = EditText(context).apply {
                inputType = EditorInfo.TYPE_CLASS_NUMBER
                filters = arrayOf(InputFilter.LengthFilter(5))
                val size = clampLogBufSizeKb(DataStore.logBufSize.takeIf { it > 0 })
                setText(size.toString())
            }

            MaterialAlertDialogBuilder(requireContext()).setTitle("Log buffer size (kb, 50-8192)")
                .setView(view)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val parsed = view.text.toString().trim().toIntOrNull()
                    DataStore.logBufSize = clampLogBufSizeKb(parsed)
                    needRestart()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }

        mixedPort.setOnBindEditTextListener(EditTextPreferenceModifiers.Port)

        val metedNetwork = findPreference<Preference>(Key.METERED_NETWORK)!!
        if (Build.VERSION.SDK_INT < 28) {
            metedNetwork.remove()
        } else {
            metedNetwork.onPreferenceChangeListener = reloadListener
        }
        findPreference<SwitchPreference>(Key.PERSIST_ACROSS_REBOOT)?.setOnPreferenceChangeListener { _, newValue ->
            BootReceiver.enabled = newValue as Boolean
            true
        }

        isProxyApps = findPreference(Key.PROXY_APPS)!!
        isProxyApps.setOnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as Boolean
            if (enabled) {
                startActivity(Intent(activity, AppManagerActivity::class.java))
            }
            needReload()
            true
        }

        val profileTrafficStatistics =
            findPreference<SwitchPreference>(Key.PROFILE_TRAFFIC_STATISTICS)!!
        val speedInterval = findPreference<SimpleMenuPreference>(Key.SPEED_INTERVAL)!!
        profileTrafficStatistics.isEnabled = speedInterval.value.toString() != "0"
        profileTrafficStatistics.onPreferenceChangeListener = reloadListener
        speedInterval.setOnPreferenceChangeListener { _, newValue ->
            profileTrafficStatistics.isEnabled = newValue.toString() != "0"
            needReload()
            true
        }

        serviceMode.setOnPreferenceChangeListener { pref, newValue ->
            // Do not publish the new mode while the old service owns the ports.
            pref.isEnabled = false
            runOnDefaultDispatcher {
                val stopped = io.nekohasekai.sagernet.bg.ServiceStateObserver.stopAndAwait()
                onMainDispatcher {
                    pref.isEnabled = true
                    if (stopped) (pref as SimpleMenuPreference).value = newValue.toString()
                    else if (isAdded) android.widget.Toast.makeText(requireContext(), R.string.backup_service_busy, android.widget.Toast.LENGTH_LONG).show()
                }
            }
            false
        }

        val tunImplementation = findPreference<SimpleMenuPreference>(Key.TUN_IMPLEMENTATION)!!
        val resolveDestination = findPreference<SwitchPreference>(Key.RESOLVE_DESTINATION)!!
        val acquireWakeLock = findPreference<SwitchPreference>(Key.ACQUIRE_WAKE_LOCK)!!
        val enableClashAPI = findPreference<SwitchPreference>(Key.ENABLE_CLASH_API)!!
        enableClashAPI.setOnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as Boolean
            // WHY: OnPreferenceChangeListener runs before AndroidX Preference writes to Room;
            // persist immediately so the `:bg` reload reads the updated flag instead of the stale value.
            DataStore.enableClashAPI = enabled
            (activity as MainActivity?)?.refreshNavMenu(enabled)
            if (DataStore.serviceState.connected) {
                SagerNet.reloadService(io.nekohasekai.sagernet.bg.ReloadReason.ClashApiChanged)
            } else {
                needReload()
            }
            true
        }

        mixedPort.onPreferenceChangeListener = reloadListener
        appendHttpProxy.onPreferenceChangeListener = reloadListener
        showDirectSpeed.onPreferenceChangeListener = reloadListener
        findPreference<Preference>("showGroupInNotification")?.onPreferenceChangeListener = reloadListener
        trafficSniffing.onPreferenceChangeListener = reloadListener
        bypassLan.onPreferenceChangeListener = reloadListener
        bypassLanInCore.onPreferenceChangeListener = reloadListener
        mtu.onPreferenceChangeListener = reloadListener

        enableFakeDns.onPreferenceChangeListener = reloadListener
        val dnsPrefListener = Preference.OnPreferenceChangeListener { pref, newValue ->
            val raw = newValue?.toString().orEmpty()
            val errorMsg = validateDnsPreferenceEntries(raw, tag = pref.key)
            if (errorMsg != null) {
                Toast.makeText(requireContext(), errorMsg, Toast.LENGTH_LONG).show()
                false
            } else {
                needReload()
                true
            }
        }
        remoteDns.onPreferenceChangeListener = dnsPrefListener
        directDns.onPreferenceChangeListener = dnsPrefListener
        findPreference<Preference>("directDnsSystemFallback")?.onPreferenceChangeListener = reloadListener
        enableDnsRouting.onPreferenceChangeListener = reloadListener
        findPreference<Preference>("domain_strategy_for_remote")?.onPreferenceChangeListener = reloadListener
        findPreference<Preference>("domain_strategy_for_direct")?.onPreferenceChangeListener = reloadListener
        findPreference<Preference>("domain_strategy_for_server")?.onPreferenceChangeListener = reloadListener
        findPreference<Preference>(Key.GLOBAL_ALLOW_INSECURE)?.onPreferenceChangeListener = reloadListener

        ipv6Mode.onPreferenceChangeListener = reloadListener
        allowAccess.onPreferenceChangeListener = reloadListener

        resolveDestination.onPreferenceChangeListener = reloadListener
        tunImplementation.onPreferenceChangeListener = reloadListener
        acquireWakeLock.onPreferenceChangeListener = reloadListener
        globalCustomConfig.onPreferenceChangeListener = reloadListener

        customRootCaPref = findPreference<Preference>(Key.CUSTOM_ROOT_CA)?.apply {
            updateCustomRootCaSummary()
            setOnPreferenceClickListener {
                val file = customRootCaFile()
                val builder = MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.custom_root_ca)
                    .setMessage(R.string.custom_root_ca_dialog_msg)
                    .setPositiveButton(R.string.custom_root_ca_import) { _, _ ->
                        startFilesForResult(importCustomRootCa, "*/*")
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                if (file.isFile) {
                    builder.setNeutralButton(R.string.custom_root_ca_clear) { _, _ ->
                        file.delete()
                        Libcore.updateRootCACerts(ByteArray(0))
                        updateCustomRootCaSummary()
                        Toast.makeText(requireContext(), R.string.custom_root_ca_cleared, Toast.LENGTH_SHORT).show()
                        needRestart()
                    }
                }
                builder.show()
                true
            }
        }

        val speedTestMode = findPreference<SimpleMenuPreference>(Key.SPEED_TEST_MODE)
        val speedTestTimeout = findPreference<EditTextPreference>(Key.SPEED_TEST_TIMEOUT_MS)
        val simpleDownloadURL = findPreference<EditTextPreference>(Key.SIMPLE_DOWNLOAD_URL)

        speedTestMode?.setOnPreferenceChangeListener { _, newValue ->
            SpeedTestSettings.isValidMode(newValue.toString())
        }
        speedTestTimeout?.setOnBindEditTextListener(EditTextPreferenceModifiers.Number)
        speedTestTimeout?.setOnPreferenceChangeListener { _, newValue ->
            val valid = SpeedTestSettings.isValidTimeout(newValue.toString())
            if (!valid) {
                Toast.makeText(requireContext(), R.string.speed_test_timeout_invalid, Toast.LENGTH_SHORT).show()
            }
            valid
        }
        simpleDownloadURL?.setOnBindEditTextListener { editText ->
            editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            editText.setSingleLine()
        }
        simpleDownloadURL?.setOnPreferenceChangeListener { preference, newValue ->
            val value = newValue.toString().trim()
            val valid = SpeedTestSettings.isValidHttpUrl(value)
            if (!valid) {
                Toast.makeText(requireContext(), R.string.speed_test_url_invalid, Toast.LENGTH_SHORT).show()
            } else if (value != newValue) {
                (preference as EditTextPreference).text = value
                return@setOnPreferenceChangeListener false
            }
            valid
        }
    }

    override fun onResume() {
        super.onResume()

        if (::isProxyApps.isInitialized) {
            isProxyApps.isChecked = DataStore.proxyApps
        }
        if (::globalCustomConfig.isInitialized) {
            globalCustomConfig.notifyChanged()
        }
        updateCustomRootCaSummary()
    }

}

internal fun validateX509RootCaBytes(bytes: ByteArray) {
    val certs = CertificateFactory.getInstance("X.509")
        .generateCertificates(ByteArrayInputStream(bytes))
    require(certs.isNotEmpty()) { "No valid X.509 PEM certificate found" }
}

internal fun importCustomRootCaFromStream(
    openStream: () -> java.io.InputStream?,
    targetFile: java.io.File,
    maxBytes: Int = 256 * 1024,
    validateCerts: (ByteArray) -> Unit = ::validateX509RootCaBytes,
    applyToCore: (ByteArray) -> Boolean,
    atomicWrite: (java.io.File, ByteArray) -> Unit = { f, b ->
        atomicReplaceFile(target = f, bytes = b, ownerOnly = true)
    },
): ByteArray {
    require(maxBytes > 0) { "maxBytes must be positive" }
    val stream = openStream() ?: error("Unable to read selected file")
    val bytes = stream.use { input ->
        val limit = maxBytes + 1
        val out = java.io.ByteArrayOutputStream(minOf(limit, 8192))
        val chunk = ByteArray(minOf(limit, 8192))
        var total = 0
        while (total < limit) {
            val toRead = minOf(chunk.size, limit - total)
            val n = input.read(chunk, 0, toRead)
            if (n < 0) break
            if (n == 0) continue
            out.write(chunk, 0, n)
            total += n
        }
        require(total in 1..maxBytes) {
            "Certificate file must be between 1 byte and 256 KiB"
        }
        out.toByteArray()
    }
    validateCerts(bytes)
    val previousBytes = if (targetFile.isFile) targetFile.readBytes() else null
    atomicWrite(targetFile, bytes)
    try {
        check(applyToCore(bytes)) { "Core rejected PEM certificates" }
    } catch (t: Throwable) {
        runCatching {
            if (previousBytes != null) {
                atomicWrite(targetFile, previousBytes)
            } else {
                targetFile.delete()
            }
        }.onFailure { rollbackErr ->
            t.addSuppressed(rollbackErr)
        }
        throw t
    }
    return bytes
}
