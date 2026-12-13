package io.nekohasekai.sagernet.fmt.ssh

import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.listByLineOrComma

internal class MissingSshHostKeyException :
    IllegalArgumentException("SSH password authentication requires a server host public key")

fun buildSingBoxOutboundSSHBean(bean: SSHBean): SingBoxOptions.Outbound_SSHOptions {
    return SingBoxOptions.Outbound_SSHOptions().apply {
        type = "ssh"
        server = bean.serverAddress
        server_port = bean.serverPort
        user = bean.username
        val publicKey = bean.publicKey ?: ""
        if (publicKey.isNotBlank()) {
            host_key = publicKey.listByLineOrComma()
        }
        when (bean.authType) {
            SSHBean.AUTH_TYPE_PRIVATE_KEY -> {
                private_key = bean.privateKey
                private_key_passphrase = bean.privateKeyPassphrase
            }
            SSHBean.AUTH_TYPE_PASSWORD -> {
                if (!bean.password.isNullOrEmpty() && host_key.isNullOrEmpty()) {
                    throw MissingSshHostKeyException()
                }
                password = bean.password
            }
        }
    }
}
