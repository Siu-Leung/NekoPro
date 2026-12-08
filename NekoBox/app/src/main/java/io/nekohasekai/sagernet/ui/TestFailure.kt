package io.nekohasekai.sagernet.ui

import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.annotation.StringRes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.mieru.MieruBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import java.util.Locale

internal enum class TestFailure(val code: String, @StringRes val label: Int) {
    DNS("dns", R.string.error_dns_lookup_failed),
    TLS("tls", R.string.test_failure_tls),
    HANDSHAKE("handshake", R.string.test_failure_protocol_handshake),
    TIMEOUT("timeout", R.string.connection_test_timeout),
    SPEED_SERVICE("speed-service", R.string.test_failure_speed_service),
    CONNECTION("connection", R.string.connection_test_refused),
    UNKNOWN("unknown", R.string.unavailable);

    companion object {
        fun fromError(message: String, speedTest: Boolean = false): TestFailure {
            val error = message.lowercase(Locale.ROOT)
            return when {
                error.contains("timeout") || error.contains("timed out") ||
                    error.contains("deadline exceeded") -> TIMEOUT
                error.contains("nxdomain") || error.contains("servfail") ||
                    error.contains("lookup ") || error.contains("no such host") ||
                    error.contains("dns lookup") || error.contains("dns exchange") ||
                    error.contains("unable to resolve host") -> DNS
                error.contains("tls") && error.contains("handshake") || error.contains("tls:") ||
                    error.contains("x509:") || error.contains("certificate") -> TLS
                error.contains("handshake") -> HANDSHAKE
                speedTest && (error.contains("select speed-test server") ||
                    error.contains("unexpected http status") ||
                    error.contains("no speedtest server")) -> SPEED_SERVICE
                error.contains("connection refused") || error.contains("network is unreachable") ||
                    error.contains("connection reset") || error.contains("closed pipe") -> CONNECTION
                else -> UNKNOWN
            }
        }
    }
}

internal fun ProxyEntity.diagnosticProtocol(): String? = when (val bean = requireBean()) {
    is MieruBean -> if (bean.protocol.equals("UDP", ignoreCase = true)) "Mieru / UDP" else "Mieru / TCP"
    is VMessBean -> {
        val transport = when (bean.type) {
            "xhttp", "splithttp" -> "XHTTP"
            "tcp" -> "TCP"
            "ws" -> "WebSocket"
            "http", "h2" -> "HTTP"
            "httpupgrade" -> "HTTP Upgrade"
            "grpc" -> "gRPC"
            "quic" -> "QUIC"
            else -> null
        }
        val encryption = if (bean.isVLESS && !bean.vlessEncryption.isNullOrBlank()) "Encryption" else null
        listOfNotNull(if (bean.isVLESS) "VLESS" else "VMess", transport, encryption).joinToString(" / ")
    }
    else -> null
}

// Only render known codes and version metadata. Raw errors can contain URLs or credentials.
internal fun Context.showTestDiagnostics(
    @StringRes operation: Int,
    counts: Map<TestFailure, Int>,
    openDnsSettings: (() -> Unit)? = null,
    protocol: String? = null,
    phase: String? = null,
) {
    val summary = buildString {
        appendLine("Neko Pro ${BuildConfig.VERSION_NAME} · Android API ${Build.VERSION.SDK_INT}")
        appendLine(getString(operation))
        protocol?.let { appendLine(getString(R.string.test_diagnostics_protocol, it)) }
        phase?.let { appendLine(getString(R.string.test_diagnostics_phase, it)) }
        counts.toSortedMap().forEach { (failure, count) ->
            appendLine("${getString(failure.label)} [${failure.code}] × ${count}")
        }
    }.trimEnd()

    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(R.string.test_diagnostics)
        .setMessage(summary)
        .setPositiveButton(R.string.copy_test_diagnostics, null)
        .setNegativeButton(android.R.string.cancel, null)
    if (openDnsSettings != null) {
        dialog.setNeutralButton(R.string.error_dialog_open_doh_manager) { _, _ -> openDnsSettings() }
    }
    dialog.show().apply {
        getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (SagerNet.trySetPrimaryClip(summary)) {
                dismiss()
            } else {
                Toast.makeText(this@showTestDiagnostics, R.string.action_export_err, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
