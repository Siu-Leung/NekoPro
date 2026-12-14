package io.nekohasekai.sagernet.ui.profile

import android.os.Bundle
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.preference.EditTextPreferenceModifiers
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.isVlessVisionFlowCompatible
import io.nekohasekai.sagernet.fmt.v2ray.normalizeVlessEncryption
import moe.matsuri.nb4a.proxy.PreferenceBinding
import moe.matsuri.nb4a.proxy.PreferenceBindingManager
import moe.matsuri.nb4a.proxy.Type
import moe.matsuri.nb4a.ui.SimpleMenuPreference

internal fun isVlessEncryptionCompatibleWithTransport(
    isVless: Boolean,
    transport: String?,
): Boolean {
    if (!isVless) return false
    val normalized = transport?.trim()?.lowercase().orEmpty()
    return normalized.isEmpty() ||
        normalized == "tcp" ||
        normalized == "xhttp" ||
        normalized == "splithttp"
}

abstract class StandardV2RaySettingsActivity : ProfileSettingsActivity<StandardV2RayBean>() {

    var tmpBean: StandardV2RayBean? = null

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    private val serverAddress = pbm.add(PreferenceBinding(Type.Text, "serverAddress"))
    private val serverPort = pbm.add(PreferenceBinding(Type.TextToInt, "serverPort"))
    private val uuid = pbm.add(PreferenceBinding(Type.Text, "uuid"))
    private val username = pbm.add(PreferenceBinding(Type.Text, "username"))
    private val password = pbm.add(PreferenceBinding(Type.Text, "password"))
    private val alterId = pbm.add(PreferenceBinding(Type.TextToInt, "alterId"))
    private val encryption = pbm.add(PreferenceBinding(Type.Text, "encryption"))
    private val vlessEncryption = pbm.add(PreferenceBinding(Type.Text, "vlessEncryption"))
    private val type = pbm.add(PreferenceBinding(Type.Text, "type"))
    private val host = pbm.add(PreferenceBinding(Type.Text, "host"))
    private val path = pbm.add(PreferenceBinding(Type.Text, "path"))
    private val xhttpMode = pbm.add(PreferenceBinding(Type.Text, "xhttpMode"))
    private val xhttpExtra = pbm.add(PreferenceBinding(Type.Text, "xhttpExtra"))
    private val packetEncoding = pbm.add(PreferenceBinding(Type.TextToInt, "packetEncoding"))
    private val wsMaxEarlyData = pbm.add(PreferenceBinding(Type.TextToInt, "wsMaxEarlyData"))
    private val earlyDataHeaderName = pbm.add(PreferenceBinding(Type.Text, "earlyDataHeaderName"))
    private val security = pbm.add(PreferenceBinding(Type.Text, "security"))
    private val sni = pbm.add(PreferenceBinding(Type.Text, "sni"))
    private val alpn = pbm.add(PreferenceBinding(Type.Text, "alpn"))
    private val pinnedPeer = pbm.add(PreferenceBinding(Type.Text, "pinnedPeerCertificateSha256"))
    private val certificates = pbm.add(PreferenceBinding(Type.Text, "certificates"))
    private val allowInsecure = pbm.add(PreferenceBinding(Type.Bool, "allowInsecure"))
    private val utlsFingerprint = pbm.add(PreferenceBinding(Type.Text, "utlsFingerprint"))
    private val realityPubKey = pbm.add(PreferenceBinding(Type.Text, "realityPubKey"))
    private val realityShortId = pbm.add(PreferenceBinding(Type.Text, "realityShortId"))

    private val enableECH = pbm.add(PreferenceBinding(Type.Bool, "enableECH"))
    private val echConfig = pbm.add(PreferenceBinding(Type.Text, "echConfig"))

    private val enableMux = pbm.add(PreferenceBinding(Type.Bool, "enableMux"))
    private val muxPadding = pbm.add(PreferenceBinding(Type.Bool, "muxPadding"))
    private val muxType = pbm.add(PreferenceBinding(Type.TextToInt, "muxType"))
    private val muxConcurrency = pbm.add(PreferenceBinding(Type.TextToInt, "muxConcurrency"))

    private fun configureBeanBindings(bean: StandardV2RayBean) {
        if (bean is TrojanBean) {
            this@StandardV2RaySettingsActivity.uuid.fieldName = "password"
            this@StandardV2RaySettingsActivity.password.disable = true
        }
    }

    private fun ensureBeanState(): StandardV2RayBean {
        tmpBean?.let {
            configureBeanBindings(it)
            return it
        }
        val restored = (if (DataStore.editingId != 0L) {
            proxyEntity?.requireBean() as? StandardV2RayBean
        } else {
            null
        } ?: createEntity()).also { bean ->
            configureBeanBindings(bean)
            tmpBean = bean
        }
        return restored
    }

    override fun StandardV2RayBean.init() {
        configureBeanBindings(this)
        tmpBean = this // copy bean
        pbm.writeToCacheAll(this)
    }

    override fun StandardV2RayBean.serialize() {
        configureBeanBindings(this)
        pbm.fromCacheAll(this)
        vlessEncryption = if (isVlessEncryptionCompatibleWithTransport(isVLESS, this.type)) {
            normalizeVlessEncryption(vlessEncryption)
        } else {
            ""
        }
        if (isVLESS && !isVlessVisionFlowCompatible(this.type, vlessEncryption)) {
            encryption = ""
        }
        val normalizedSecurity = this.security?.trim()?.lowercase().orEmpty()
        if (normalizedSecurity.isEmpty() || normalizedSecurity == "none" || "tls" !in normalizedSecurity) {
            sni = ""
            alpn = ""
            certificates = ""
            pinnedPeerCertificateSha256 = ""
            utlsFingerprint = ""
            realityPubKey = ""
            realityShortId = ""
            enableECH = false
            echConfig = ""
            allowInsecure = false
        }
    }

    private lateinit var securityCategory: PreferenceCategory
    private lateinit var tlsCamouflageCategory: PreferenceCategory
    private lateinit var wsCategory: PreferenceCategory
    private lateinit var xhttpCategory: PreferenceCategory
    private lateinit var muxCategory: PreferenceCategory
    private lateinit var echCategory: PreferenceCategory

    override fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.standard_v2ray_preferences)
        pbm.setPreferenceFragment(this)
        securityCategory = findPreference(Key.SERVER_SECURITY_CATEGORY)!!
        tlsCamouflageCategory = findPreference(Key.SERVER_TLS_CAMOUFLAGE_CATEGORY)!!
        echCategory = findPreference(Key.SERVER_ECH_CATEORY)!!
        wsCategory = findPreference(Key.SERVER_WS_CATEGORY)!!
        xhttpCategory = findPreference(Key.SERVER_XHTTP_CATEGORY)!!
        muxCategory = findPreference(Key.SERVER_MUX_CATEGORY)!!

        // Restore bean metadata after configuration changes (e.g., screen rotation).
        val bean = ensureBeanState()
        // vmess/vless/http/trojan
        val isHttp = bean is HttpBean
        val isVmess = bean is VMessBean && !bean.isVLESS
        val isVless = bean.isVLESS

        serverPort.preference.apply {
            this as EditTextPreference
            setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        }

        alterId.preference.apply {
            this as EditTextPreference
            setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        }

        uuid.preference.summaryProvider = PasswordSummaryProvider
        password.preference.summaryProvider = PasswordSummaryProvider

        type.preference.isVisible = !isHttp
        uuid.preference.isVisible = !isHttp
        packetEncoding.preference.isVisible = isVmess || isVless
        alterId.preference.isVisible = isVmess
        encryption.preference.isVisible = isVmess || isVless
        username.preference.isVisible = isHttp
        password.preference.isVisible = isHttp

        if (bean is TrojanBean) {
            uuid.preference.title = resources.getString(R.string.password)
        }

        encryption.preference.apply {
            this as SimpleMenuPreference
            if (isVless) {
                title = resources.getString(R.string.xtls_flow)
                setIcon(R.drawable.ic_baseline_stream_24)
                setEntries(R.array.xtls_flow_value)
                setEntryValues(R.array.xtls_flow_value)
            } else {
                setEntries(R.array.vmess_encryption_value)
                setEntryValues(R.array.vmess_encryption_value)
            }
        }

        // menu with listener

        type.preference.apply {
            this as SimpleMenuPreference
            if (isVless) {
                setEntries(R.array.networks_vless_value)
                setEntryValues(R.array.networks_vless_value)
            } else {
                setEntries(R.array.networks_value)
                setEntryValues(R.array.networks_value)
                if (type.readStringFromCache() == "xhttp") {
                    value = "tcp"
                }
            }
            updateView(type.readStringFromCache())
            setOnPreferenceChangeListener { _, newValue ->
                val nextNetwork = newValue as String
                var nextVlessEnc = vlessEncryption.readStringFromCache()
                if (isVless &&
                    !isVlessEncryptionCompatibleWithTransport(true, nextNetwork) &&
                    normalizeVlessEncryption(nextVlessEnc).isNotEmpty()
                ) {
                    nextVlessEnc = ""
                    (vlessEncryption.preference as? EditTextPreference)?.text = ""
                    DataStore.profileCacheStore.putString("vlessEncryption", "")
                    Toast.makeText(
                        this@StandardV2RaySettingsActivity,
                        R.string.vless_encryption_cleared_for_transport,
                        Toast.LENGTH_LONG,
                    ).show()
                }
                if (isVless &&
                    !isVlessVisionFlowCompatible(nextNetwork, nextVlessEnc) &&
                    encryption.readStringFromCache().isNotBlank()
                ) {
                    (encryption.preference as? SimpleMenuPreference)?.value = ""
                    DataStore.profileCacheStore.putString("encryption", "")
                }
                updateView(nextNetwork, nextVlessEnc)
                true
            }
        }

        vlessEncryption.preference.setOnPreferenceChangeListener { _, newValue ->
            val nextVlessEnc = newValue as? String ?: ""
            val currentNetwork = type.readStringFromCache()
            if (isVless &&
                !isVlessVisionFlowCompatible(currentNetwork, nextVlessEnc) &&
                encryption.readStringFromCache().isNotBlank()
            ) {
                (encryption.preference as? SimpleMenuPreference)?.value = ""
                DataStore.profileCacheStore.putString("encryption", "")
            }
            updateView(currentNetwork, nextVlessEnc)
            true
        }

        security.preference.apply {
            updateTls(security.readStringFromCache())
            this as SimpleMenuPreference
            setOnPreferenceChangeListener { _, newValue ->
                updateTls(newValue as String)
                true
            }
        }
    }

    private fun updateView(
        network: String,
        currentVlessEncryption: String = vlessEncryption.readStringFromCache(),
    ) {
        val isVless = tmpBean?.isVLESS == true
        val vlessEncSupported = isVlessEncryptionCompatibleWithTransport(isVless, network)
        vlessEncryption.preference.isVisible = vlessEncSupported
        vlessEncryption.preference.isEnabled = vlessEncSupported
        if (isVless) {
            val flowSupported = isVlessVisionFlowCompatible(network, currentVlessEncryption)
            encryption.preference.isVisible = flowSupported
            encryption.preference.isEnabled = flowSupported
        }
        host.preference.isVisible = false
        path.preference.isVisible = false
        wsCategory.isVisible = false
        xhttpCategory.isVisible = false
        muxCategory.isVisible = (tmpBean !is HttpBean) && (network != "xhttp")

        when (network) {
            "tcp" -> {
                host.preference.setTitle(R.string.http_host)
                path.preference.setTitle(R.string.http_path)
            }

            "http" -> {
                host.preference.setTitle(R.string.http_host)
                path.preference.setTitle(R.string.http_path)
                host.preference.isVisible = true
                path.preference.isVisible = true
            }

            "ws" -> {
                host.preference.setTitle(R.string.ws_host)
                path.preference.setTitle(R.string.ws_path)
                host.preference.isVisible = true
                path.preference.isVisible = true
                wsCategory.isVisible = true
            }

            "grpc" -> {
                path.preference.setTitle(R.string.grpc_service_name)
                path.preference.isVisible = true
            }

            "httpupgrade" -> {
                host.preference.setTitle(R.string.http_upgrade_host)
                path.preference.setTitle(R.string.http_upgrade_path)
                host.preference.isVisible = true
                path.preference.isVisible = true
            }

            "xhttp" -> {
                host.preference.setTitle(R.string.xhttp_host)
                path.preference.setTitle(R.string.xhttp_path)
                host.preference.isVisible = true
                path.preference.isVisible = true
                xhttpCategory.isVisible = tmpBean?.isVLESS == true
            }
        }
    }

    private fun updateTls(tls: String) {
        val isTLS = "tls" in tls
        securityCategory.isVisible = isTLS
        tlsCamouflageCategory.isVisible = isTLS
        echCategory.isVisible = isTLS
    }

}