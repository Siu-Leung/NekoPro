package io.nekohasekai.sagernet.fmt

/**
 * Parses and normalizes leaf X.509 certificate SHA-256 pins from hex (`64` hex chars or colon-separated
 * `AA:BB:...`) or Base64/Base64URL (`32` decoded bytes, with optional `sha256/` or `sha256:` prefix)
 * into sing-box's canonical standard Base64 representation while staying compatible with API 21 DEX.
 */
private const val STD_B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
private const val LOWER_HEX_CHARS = "0123456789abcdef"
private val PIN_LIST_SPLIT_REGEX = Regex("""[\s,;]+""")
private val SHA256_PREFIX_REGEX = Regex("""^sha-?256[:/]""", RegexOption.IGNORE_CASE)

private fun encodeStdBase64(bytes: ByteArray): String {
    val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i].toInt() and 0xFF
        val rem = bytes.size - i
        if (rem >= 3) {
            val b1 = bytes[i + 1].toInt() and 0xFF
            val b2 = bytes[i + 2].toInt() and 0xFF
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(STD_B64_ALPHABET[(triple ushr 18) and 0x3F])
            sb.append(STD_B64_ALPHABET[(triple ushr 12) and 0x3F])
            sb.append(STD_B64_ALPHABET[(triple ushr 6) and 0x3F])
            sb.append(STD_B64_ALPHABET[triple and 0x3F])
            i += 3
        } else if (rem == 2) {
            val b1 = bytes[i + 1].toInt() and 0xFF
            val pair = (b0 shl 16) or (b1 shl 8)
            sb.append(STD_B64_ALPHABET[(pair ushr 18) and 0x3F])
            sb.append(STD_B64_ALPHABET[(pair ushr 12) and 0x3F])
            sb.append(STD_B64_ALPHABET[(pair ushr 6) and 0x3F])
            sb.append('=')
            i += 2
        } else {
            val single = b0 shl 16
            sb.append(STD_B64_ALPHABET[(single ushr 18) and 0x3F])
            sb.append(STD_B64_ALPHABET[(single ushr 12) and 0x3F])
            sb.append("==")
            i += 1
        }
    }
    return sb.toString()
}

private fun decodeBase64FlexibleOrNull(token: String): ByteArray? {
    val clean = token.trimEnd('=')
    if (clean.isEmpty() || clean.length % 4 == 1) return null
    val sextets = IntArray(clean.length)
    for (idx in clean.indices) {
        val v = when (val c = clean[idx]) {
            in 'A'..'Z' -> c - 'A'
            in 'a'..'z' -> c - 'a' + 26
            in '0'..'9' -> c - '0' + 52
            '+', '-' -> 62
            '/', '_' -> 63
            else -> return null
        }
        sextets[idx] = v
    }
    val outLen = (clean.length * 3) / 4
    val out = ByteArray(outLen)
    var inIdx = 0
    var outIdx = 0
    while (inIdx + 4 <= clean.length) {
        val v = (sextets[inIdx] shl 18) or
            (sextets[inIdx + 1] shl 12) or
            (sextets[inIdx + 2] shl 6) or
            sextets[inIdx + 3]
        out[outIdx++] = ((v ushr 16) and 0xFF).toByte()
        out[outIdx++] = ((v ushr 8) and 0xFF).toByte()
        out[outIdx++] = (v and 0xFF).toByte()
        inIdx += 4
    }
    when (clean.length - inIdx) {
        2 -> {
            if ((sextets[inIdx + 1] and 0x0F) != 0) return null
            val v = (sextets[inIdx] shl 18) or (sextets[inIdx + 1] shl 12)
            out[outIdx] = ((v ushr 16) and 0xFF).toByte()
        }
        3 -> {
            if ((sextets[inIdx + 2] and 0x03) != 0) return null
            val v = (sextets[inIdx] shl 18) or (sextets[inIdx + 1] shl 12) or (sextets[inIdx + 2] shl 6)
            out[outIdx++] = ((v ushr 16) and 0xFF).toByte()
            out[outIdx] = ((v ushr 8) and 0xFF).toByte()
        }
    }
    return out
}

private fun decodeSingleCertSha256PinBytesOrNull(rawToken: String): ByteArray? {
    val stripped = SHA256_PREFIX_REGEX.replace(rawToken.trim(), "").trim()
    if (stripped.isEmpty()) return null

    val hexCandidate = if (stripped.length == 95 && stripped.contains(':')) {
        val parts = stripped.split(':')
        if (parts.size == 32 && parts.all { it.length == 2 }) parts.joinToString("") else ""
    } else {
        stripped
    }
    if (hexCandidate.length == 64 && hexCandidate.all { Character.digit(it, 16) >= 0 }) {
        val out = ByteArray(32)
        for (i in 0 until 32) {
            val hi = Character.digit(hexCandidate[i * 2], 16)
            val lo = Character.digit(hexCandidate[i * 2 + 1], 16)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    if (stripped.length in 43..44) {
        val decoded = decodeBase64FlexibleOrNull(stripped)
        if (decoded != null && decoded.size == 32) {
            return decoded
        }
    }
    return null
}

fun parseCertSha256PinList(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    val result = LinkedHashSet<String>()
    for (token in PIN_LIST_SPLIT_REGEX.split(raw.trim())) {
        if (token.isEmpty()) continue
        val bytes = decodeSingleCertSha256PinBytesOrNull(token) ?: continue
        result.add(encodeStdBase64(bytes))
    }
    return result.toList()
}

/**
 * Fail-closed certificate SHA-256 pin parser: returns [emptyList] only when [raw] is null or blank,
 * and throws [IllegalArgumentException] if any non-blank token fails to decode into an exact
 * 32-byte SHA-256 digest so malformed pins never silently degrade into unpinned TLS connections.
 */
fun parseCertSha256PinListStrict(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    val result = LinkedHashSet<String>()
    for (token in PIN_LIST_SPLIT_REGEX.split(raw.trim())) {
        if (token.isEmpty()) continue
        val bytes = decodeSingleCertSha256PinBytesOrNull(token)
            ?: throw IllegalArgumentException("Invalid certificate SHA-256 pin")
        result.add(encodeStdBase64(bytes))
    }
    if (result.isEmpty()) {
        throw IllegalArgumentException("Invalid certificate SHA-256 pin")
    }
    return result.toList()
}

fun firstCertSha256PinAsHexOrNull(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    for (token in PIN_LIST_SPLIT_REGEX.split(raw.trim())) {
        if (token.isEmpty()) continue
        val bytes = decodeSingleCertSha256PinBytesOrNull(token) ?: continue
        val chars = CharArray(64)
        for (i in 0 until 32) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = LOWER_HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = LOWER_HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }
    return null
}

/**
 * Single choke-point rule for outbound TLS `insecure`: per-profile `allowInsecure`
 * is suppressed whenever explicit trust anchors (leaf SHA-256 pins or custom CA PEM)
 * are configured, while the explicit global debug override (`globalAllowInsecure`)
 * continues to take effect.
 */
fun resolveEffectiveTlsInsecure(
    allowInsecure: Boolean?,
    globalAllowInsecure: Boolean,
    hasCertPin: Boolean,
    hasCustomCa: Boolean,
): Boolean = (!hasCertPin && !hasCustomCa && allowInsecure == true) || globalAllowInsecure

