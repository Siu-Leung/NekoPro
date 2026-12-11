package moe.matsuri.nb4a.utils

import android.annotation.SuppressLint
import android.content.Context
import libcore.StringBox
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.Deflater
import java.util.zip.Inflater

object Util {

    /**
     * 取两个文本之间的文本值
     *
     * @param text  源文本 比如：欲取全文本为 12345
     * @param left  文本前面
     * @param right 后面文本
     * @return 返回 String
     */
    fun getSubString(text: String, left: String?, right: String?): String {
        var zLen: Int
        if (left.isNullOrEmpty()) {
            zLen = 0
        } else {
            zLen = text.indexOf(left)
            if (zLen > -1) {
                zLen += left.length
            } else {
                zLen = 0
            }
        }
        var yLen = if (right == null) -1 else text.indexOf(right, zLen)
        if (yLen < 0 || right.isNullOrEmpty()) {
            yLen = text.length
        }
        return text.substring(zLen, yLen)
    }

    // Base64 for all (uses okio.ByteString so it is API 21+ and host-JVM safe without java.util.Base64)

    fun b64EncodeUrlSafe(s: String): String {
        return b64EncodeUrlSafe(s.toByteArray())
    }

    fun b64EncodeUrlSafe(b: ByteArray): String {
        return b.toByteString().base64Url().trimEnd('=')
    }

    // v2rayN Style
    fun b64EncodeOneLine(b: ByteArray): String {
        return b.toByteString().base64()
    }

    fun b64EncodeDefault(b: ByteArray): String {
        if (b.isEmpty()) return ""
        return b.toByteString().base64().chunked(76).joinToString("\n")
    }

    fun b64Decode(b: String): ByteArray {
        // padding 自动处理，不用理
        // URLSafe 需要替换这两个，不要用 URL_SAFE 否则处理非 Safe 的时候会乱码
        val cleaned = b.replace('-', '+').replace('_', '/').filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) {
            return ByteArray(0)
        }
        val unpadded = cleaned.trimEnd('=')
        val trailingPads = cleaned.length - unpadded.length
        if (trailingPads > 2 || unpadded.isEmpty() || unpadded.length % 4 == 1) {
            throw IllegalStateException("Cannot decode base64")
        }
        val pad = (4 - unpadded.length % 4) % 4
        val normalized = if (pad == 0) unpadded else unpadded + "=".repeat(pad)
        return normalized.decodeBase64()?.toByteArray()
            ?: throw IllegalStateException("Cannot decode base64")
    }

    fun zlibCompress(input: ByteArray, level: Int): ByteArray {
        val compressor = Deflater(level)
        val outputStream = ByteArrayOutputStream(maxOf(64, input.size))
        try {
            compressor.setInput(input)
            compressor.finish()
            val buffer = ByteArray(4096)
            while (!compressor.finished()) {
                val count = compressor.deflate(buffer)
                if (count == 0) {
                    if (compressor.needsInput()) break
                    continue
                }
                outputStream.write(buffer, 0, count)
            }
            return outputStream.toByteArray()
        } finally {
            compressor.end()
        }
    }

    private const val MAX_ZLIB_DECOMPRESSED_BYTES = 16 * 1024 * 1024

    fun zlibDecompress(input: ByteArray): ByteArray {
        val inflater = Inflater()
        val outputStream = ByteArrayOutputStream()

        try {
            return outputStream.use {
                val buffer = ByteArray(4096)

                inflater.setInput(input)

                var total = 0
                while (!inflater.finished()) {
                    val count = inflater.inflate(buffer)
                    if (count == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                        continue
                    }
                    total += count
                    if (total > MAX_ZLIB_DECOMPRESSED_BYTES) {
                        throw IllegalArgumentException("Decompressed payload exceeds size limit")
                    }
                    outputStream.write(buffer, 0, count)
                }

                outputStream.toByteArray()
            }
        } finally {
            inflater.end()
        }
    }

    fun map2StringMap(m: Map<*, *>): MutableMap<String, Any?> {
        val o = mutableMapOf<String, Any?>()
        m.forEach {
            if (it.key is String) {
                o[it.key as String] = it.value
            }
        }
        return o
    }

    fun mergeMap(dst: MutableMap<String, Any?>, src: Map<String, Any?>): MutableMap<String, Any?> {
        src.forEach { (k, v) ->
            if (v is Map<*, *> && dst[k] is Map<*, *>) {
                val currentMap = (dst[k] as Map<*, *>).toMutableMap()
                dst[k] = mergeMap(map2StringMap(currentMap), map2StringMap(v))
            } else if (v is List<*>) {
                if (k.startsWith("+")) {  // prepend
                    val dstKey = k.removePrefix("+")
                    var currentList = (dst[dstKey] as? List<*>)?.toMutableList() ?: mutableListOf()
                    currentList = (v + currentList).toMutableList()
                    dst[dstKey] = currentList
                } else if (k.endsWith("+")) {  // append
                    val dstKey = k.removeSuffix("+")
                    var currentList = (dst[dstKey] as? List<*>)?.toMutableList() ?: mutableListOf()
                    currentList = (currentList + v).toMutableList()
                    dst[dstKey] = currentList
                } else {
                    dst[k] = v
                }
            } else {
                dst[k] = v
            }
        }
        return dst
    }

    fun mergeJSON(dst: MutableMap<String, Any?>, j: String) {
        if (j.isBlank()) return
        val src = JavaUtil.gson.fromJson(j, dst.javaClass) ?: return
        mergeMap(dst, src)
    }

    // Format Time

    @SuppressLint("SimpleDateFormat")
    private val sdf1 = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    }

    fun timeStamp2Text(t: Long): String {
        return sdf1.get()!!.format(Date(t))
    }

    fun tryToSetField(o: Any, name: String, value: Any) {
        try {
            o.javaClass.getField(name).set(o, value)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("WrongConstant")
    fun collapseStatusBar(context: Context) {
        try {
            val statusBarManager = context.getSystemService("statusbar")
            val collapse = statusBarManager.javaClass.getMethod("collapsePanels")
            collapse.invoke(statusBarManager)
        } catch (_: Exception) {
        }
    }

    fun getStringBox(b: StringBox?): String {
        if (b != null && b.value != null) {
            return b.value
        }
        return ""
    }

    /**
     * Decodes an RFC 5987 `filename*` parameter from a `Content-Disposition` header.
     * Stops at `;` parameter boundaries and returns `""` on malformed percent-escapes
     * so corrupted headers never abort a successful subscription refresh.
     */
    fun decodeFilename(headerValue: String): String {
        val regex = Regex("""filename\*=[^']*''([^;\r\n]+)""", RegexOption.IGNORE_CASE)
        val match = regex.find(headerValue) ?: return ""
        val encoded = match.groupValues[1].trim().trim('"')
        if (encoded.isEmpty()) return ""
        return runCatching {
            URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
        }.getOrDefault("")
    }
}
