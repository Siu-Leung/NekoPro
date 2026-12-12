package io.nekohasekai.sagernet.ui

import java.io.File

internal const val MAX_ASSET_IMPORT_BYTES = 64L * 1024L * 1024L
private val SQLITE_HEADER_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

internal fun copyBoundedAssetStream(
    input: java.io.InputStream,
    target: File,
    maxBytes: Long = MAX_ASSET_IMPORT_BYTES,
): Long {
    var total = 0L
    val buffer = ByteArray(16 * 1024)
    target.outputStream().use { out ->
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) continue
            total += n.toLong()
            if (total > maxBytes) {
                throw IllegalArgumentException("Imported asset exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB)")
            }
            out.write(buffer, 0, n)
        }
    }
    return total
}

/**
 * Select the decoder using the real destination, not the randomized temp name.
 * Validation must succeed before replacing a file or changing its version.
 */
internal fun installValidatedAsset(
    staged: File,
    destination: File,
    validateRule: (String, String) -> Unit,
    validateSQLite: (File) -> Unit,
    rename: (File, File) -> Unit,
) {
    val length = staged.length()
    require(staged.isFile && length in 1L..MAX_ASSET_IMPORT_BYTES) { "Invalid rule asset size" }

    val name = destination.name
    val reserved = name.equals("geoip.db", ignoreCase = true) || name.equals("geosite.db", ignoreCase = true)
    val sqlite = !reserved && length >= SQLITE_HEADER_MAGIC.size &&
        java.io.DataInputStream(staged.inputStream()).use { input ->
            val header = ByteArray(SQLITE_HEADER_MAGIC.size)
            input.readFully(header)
            header.contentEquals(SQLITE_HEADER_MAGIC)
        }
    if (sqlite) {
        validateSQLite(staged)
    } else {
        validateRule(staged.absolutePath, name)
    }
    rename(staged, destination)
}
