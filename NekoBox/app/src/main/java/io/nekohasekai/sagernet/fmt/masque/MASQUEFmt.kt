package io.nekohasekai.sagernet.fmt.masque

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.v2ray.stripPortFromHostAuthority
import io.nekohasekai.sagernet.ktx.linkBuilder
import io.nekohasekai.sagernet.ktx.redactLink
import io.nekohasekai.sagernet.ktx.toLink
import io.nekohasekai.sagernet.ktx.urlSafe
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val MASQUE_SCHEME_REGEX = Regex("^masque://", RegexOption.IGNORE_CASE)

fun parseMasque(url: String): MASQUEBean {
    val trimmed = url.trim()
    require(MASQUE_SCHEME_REGEX.containsMatchIn(trimmed)) {
        "invalid masque link ${url.redactLink()}"
    }
    val afterScheme = trimmed.substringAfter("://")
    val queryOrFragIdx = afterScheme.indexOfAny(charArrayOf('?', '#'))
    val authoritySection = if (queryOrFragIdx >= 0) afterScheme.substring(0, queryOrFragIdx) else afterScheme
    val restSection = if (queryOrFragIdx >= 0) afterScheme.substring(queryOrFragIdx) else ""
    val atIdx = authoritySection.lastIndexOf('@')
    val safeAuthority = if (atIdx > 0) {
        authoritySection.substring(0, atIdx).replace("/", "%2F") + authoritySection.substring(atIdx)
    } else {
        authoritySection
    }
    val link = "https://$safeAuthority$restSection".toHttpUrlOrNull()
        ?: error("invalid masque link ${url.redactLink()}")
    return MASQUEBean().apply {
        serverAddress = link.host.trim().removeSurrounding("[", "]")
        serverPort = link.port
        name = link.fragment ?: ""

        val priv = link.queryParameter("private_key")
            ?: link.queryParameter("private-key")
            ?: link.queryParameter("key")
            ?: link.username.takeIf { it.isNotBlank() }
        privateKey = priv?.trim()?.replace(' ', '+') ?: ""

        val pub = link.queryParameter("public_key")
            ?: link.queryParameter("public-key")
            ?: link.queryParameter("pbk")
            ?: link.queryParameter("peer_public_key")
        publicKey = pub?.trim()?.replace(' ', '+') ?: ""

        localAddress = link.queryParameter("local_address")
            ?: link.queryParameter("ip")
            ?: "172.16.0.2/32"
        localAddressV6 = link.queryParameter("local_address_v6")
            ?: link.queryParameter("ipv6")
            ?: ""
        uri = link.queryParameter("uri") ?: ""
        sni = stripPortFromHostAuthority(link.queryParameter("sni") ?: link.queryParameter("server_name"))
        mtu = link.queryParameter("mtu")?.toIntOrNull() ?: 1280
        network = link.queryParameter("network")?.takeIf { it.isNotBlank() } ?: "h3"
        congestionController = (link.queryParameter("congestion_controller")
            ?: link.queryParameter("congestion_control")
            ?: link.queryParameter("cc"))?.takeIf { it.isNotBlank() } ?: "bbr"
        link.queryParameter("insecure")?.let {
            allowInsecure = it == "1" || it == "true"
        }
        link.queryParameter("allow_insecure")?.let {
            allowInsecure = it == "1" || it == "true"
        }
        link.queryParameter("remote_dns_resolve")?.let {
            remoteDnsResolve = it == "1" || it == "true"
        }
        link.queryParameter("udp")?.let {
            udp = it != "0" && !it.equals("false", ignoreCase = true)
        }
        val dnsEntries = link.queryParameterValues("dns")
            .filterNotNull()
            .flatMap { it.listByLineOrComma() }
        if (dnsEntries.isNotEmpty()) {
            dns = dnsEntries.joinToString("\n")
        }
    }
}

fun MASQUEBean.toUri(): String {
    val cleanHost = (serverAddress ?: "").trim().removeSurrounding("[", "]")
    val builder = linkBuilder()
        .host(cleanHost)
        .port(serverPort ?: 443)

    if (!privateKey.isNullOrBlank()) {
        builder.addQueryParameter("private_key", privateKey)
    }
    if (!publicKey.isNullOrBlank()) {
        builder.addQueryParameter("public_key", publicKey)
    }
    if (!localAddress.isNullOrBlank()) {
        builder.addQueryParameter("ip", localAddress)
    }
    if (!localAddressV6.isNullOrBlank()) {
        builder.addQueryParameter("ipv6", localAddressV6)
    }
    if (!uri.isNullOrBlank()) {
        builder.addQueryParameter("uri", uri)
    }
    val cleanSni = stripPortFromHostAuthority(sni)
    if (cleanSni.isNotBlank()) {
        builder.addQueryParameter("sni", cleanSni)
    }
    if (mtu != null && mtu != 1280) {
        builder.addQueryParameter("mtu", mtu.toString())
    }
    if (!network.isNullOrBlank() && network != "h3") {
        builder.addQueryParameter("network", network)
    }
    if (!congestionController.isNullOrBlank()) {
        builder.addQueryParameter("congestion_controller", congestionController)
    }
    if (allowInsecure == true) {
        builder.addQueryParameter("insecure", "1")
    }
    if (remoteDnsResolve == true) {
        builder.addQueryParameter("remote_dns_resolve", "1")
    }
    if (udp == false) {
        builder.addQueryParameter("udp", "0")
    }
    val dnsList = dns?.listByLineOrComma().orEmpty()
    if (dnsList.isNotEmpty()) {
        builder.addQueryParameter("dns", dnsList.joinToString(","))
    }
    if (!name.isNullOrBlank()) {
        builder.encodedFragment(name!!.urlSafe())
    }
    return builder.toLink("masque")
}

fun buildSingBoxOutboundMasqueBean(bean: MASQUEBean): SingBoxOptions.Outbound_MasqueOptions =
    buildSingBoxOutboundMasqueBean(bean, DataStore.globalAllowInsecure)

internal fun buildSingBoxOutboundMasqueBean(
    bean: MASQUEBean,
    globalAllowInsecure: Boolean,
): SingBoxOptions.Outbound_MasqueOptions {
    return SingBoxOptions.Outbound_MasqueOptions().apply {
        type = "masque"
        server = bean.serverAddress?.trim()?.removeSurrounding("[", "]")
        server_port = bean.serverPort
        private_key = bean.privateKey
        public_key = bean.publicKey
        local_address = bean.localAddress?.takeIf { it.isNotBlank() }
        local_address_v6 = bean.localAddressV6?.takeIf { it.isNotBlank() }
        uri = bean.uri?.takeIf { it.isNotBlank() }
        server_name = stripPortFromHostAuthority(bean.sni).takeIf { it.isNotBlank() }
        mtu = bean.mtu ?: 1280
        val effectiveNetwork = bean.network?.trim()?.takeIf { it.isNotEmpty() } ?: "h3"
        network = effectiveNetwork
        udp = bean.udp != false && !effectiveNetwork.equals("h3-l4proxy", ignoreCase = true)
        congestion_controller = bean.congestionController?.takeIf { it.isNotBlank() }
        skip_cert_verify = bean.allowInsecure == true || globalAllowInsecure
        remote_dns_resolve = bean.remoteDnsResolve == true
        bean.dns?.listByLineOrComma()?.takeIf { it.isNotEmpty() }?.let { dnsList ->
            _hack_config_map["dns"] = dnsList
        }
    }
}
