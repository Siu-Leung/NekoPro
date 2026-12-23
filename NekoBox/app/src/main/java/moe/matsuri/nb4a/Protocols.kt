package moe.matsuri.nb4a

import android.content.Context
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.TYPE_NEKO
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.getColorAttr
import moe.matsuri.nb4a.proxy.config.ConfigBean

// Settings for all protocols, built-in or plugin
object Protocols {

    // Deduplication

    class Deduplication(
        val bean: AbstractBean, val type: String
    ) {

        fun hash(): String {
            if (bean is ConfigBean) {
                return bean.config!!
            }
            // Use Gson representation with name ignored
            val copy = moe.matsuri.nb4a.utils.JavaUtil.gson.toJsonTree(bean).asJsonObject
            copy.remove("name")
            return copy.toString() + "|" + type
        }

        /**
         * Computes endpoint identity for subscription refresh matching, ignoring `"name"`,
         * `"customOutboundJson"`, and `"customConfigJson"` so local user JSON overrides do
         * not break provider rename matching.
         */
        fun subscriptionHash(): String {
            if (bean is ConfigBean) {
                return bean.config!!
            }
            val copy = moe.matsuri.nb4a.utils.JavaUtil.gson.toJsonTree(bean).asJsonObject
            copy.remove("name")
            copy.remove("customOutboundJson")
            copy.remove("customConfigJson")
            return copy.toString() + "|" + type
        }

        override fun hashCode(): Int {
            return hash().toByteArray().contentHashCode()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as Deduplication

            return hash() == other.hash()
        }

    }

    // Display

    fun Context.getProtocolColor(type: Int): Int {
        return when (type) {
            TYPE_NEKO -> getColorAttr(android.R.attr.textColorPrimary)
            else -> getColorAttr(R.attr.accentOrTextSecondary)
        }
    }

    // Test

    private val SENSITIVE_URL_REGEX = Regex(
        """(?i)\b((?:https?|h3|tls|quic)(?:\+local)?|vless|vmess|trojan(?:-go)?|ssr?|hy2|hysteria2?|tuic|mierus?|snell|anytls|juicity|naive\+(?:https|quic)|masque|wg|wireguard|socks(?:4a?|5)?|brook|sn|clash)://[^\s"'<>]+"""
    )
    private val BEARER_TOKEN_REGEX = Regex("""(?i)\b(Authorization\s*:\s*Bearer\s+)[^\s"',;]+""")
    private val QUERY_SECRET_REGEX = Regex("""(?i)((?:^|[?&\s(,;])(?:token|secret|password|key|auth)\s*=)(?:"[^"]*"|'[^']*'|[^&\s"'#,)]+)""")
    private val JSON_SECRET_REGEX = Regex(
        """(?i)("(?:[^"]*(?:password|passwd|token|secret|uuid|private_key|pre_shared_key|preshared_key|psk|auth|auth_str|userkey|obfs_password|obfs-password|authorization)[^"]*)"\s*:\s*")([^"\\]*(?:\\.[^"\\]*)*)(")"""
    )
    private val KV_SECRET_REGEX = Regex(
        """(?im)(^|[\s,;(])((?:private_key|preshared_key|pre_shared_key|private-key|preshared-key|obfs_password|obfs-password|password|passwd|psk|auth|auth_str|token|uuid)\s*=\s*)(?:"[^"]*"|'[^']*'|[^\s"',;)]+)"""
    )
    private val USERINFO_PASSWORD_REGEX = Regex("""(?<![A-Za-z0-9_])([^\s:/@]{1,64}):([^\s@]{1,256})@(?=[A-Za-z0-9\[][^\s]*)""")

    /**
     * Strips credentials, paths, queries, and Bearer/API tokens from URLs inside runtime error
     * messages and exported logs so private DoH endpoints, proxy links, and Clash API secrets
     * are never leaked.
     */
    fun sanitizeErrorMessage(msg: String): String {
        var result = SENSITIVE_URL_REGEX.replace(msg) { match ->
            val scheme = match.groupValues[1]
            "$scheme://[REDACTED]"
        }
        result = BEARER_TOKEN_REGEX.replace(result) { match ->
            "${match.groupValues[1]}[REDACTED]"
        }
        result = QUERY_SECRET_REGEX.replace(result) { match ->
            "${match.groupValues[1]}[REDACTED]"
        }
        result = JSON_SECRET_REGEX.replace(result) { match ->
            "${match.groupValues[1]}[REDACTED]${match.groupValues[3]}"
        }
        result = KV_SECRET_REGEX.replace(result) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}[REDACTED]"
        }
        result = USERINFO_PASSWORD_REGEX.replace(result) { match ->
            "${match.groupValues[1]}:[REDACTED]@"
        }
        return result
    }

    fun sanitizeLogText(raw: String): String = sanitizeErrorMessage(raw)

    fun genFriendlyMsg(msg: String): String {
        val msgL = msg.lowercase()
        return when {
            msgL.contains("timeout") || msgL.contains("deadline") -> {
                app.getString(R.string.connection_test_timeout)
            }

            msgL.contains("refused") || msgL.contains("closed pipe") -> {
                app.getString(R.string.connection_test_refused)
            }

            else -> sanitizeErrorMessage(msg)
        }
    }

}