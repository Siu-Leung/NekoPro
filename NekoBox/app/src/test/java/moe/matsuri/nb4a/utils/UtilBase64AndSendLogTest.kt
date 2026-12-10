package moe.matsuri.nb4a.utils

import moe.matsuri.nb4a.Protocols
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UtilBase64AndSendLogTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun base64EncodeAndDecodeWorkInPureJvmWithoutJavaUtilBase64() {
        val sample = "hello world! 12345 ?/+_-\u4e2d\u6587".toByteArray(Charsets.UTF_8)

        val urlSafe = Util.b64EncodeUrlSafe(sample)
        assertFalse(urlSafe.contains('+'))
        assertFalse(urlSafe.contains('/'))
        assertFalse(urlSafe.contains('='))
        assertArrayEquals(sample, Util.b64Decode(urlSafe))

        val oneLine = Util.b64EncodeOneLine(sample)
        assertFalse(oneLine.contains('\n'))
        assertArrayEquals(sample, Util.b64Decode(oneLine))

        val multiline = Util.b64EncodeDefault("a".repeat(120).toByteArray(Charsets.UTF_8))
        assertTrue(multiline.contains('\n'))
        assertEquals("a".repeat(120), String(Util.b64Decode(multiline), Charsets.UTF_8))

        // Unpadded & whitespace-padded inputs
        assertEquals("Hello", String(Util.b64Decode("  SGVs\nbG8  "), Charsets.UTF_8))
        assertArrayEquals(ByteArray(0), Util.b64Decode(""))
        assertArrayEquals(ByteArray(0), Util.b64Decode("   \r\n "))

        // Invalid length / characters must fail closed
        assertThrows(IllegalStateException::class.java) { Util.b64Decode("A") }
        assertThrows(IllegalStateException::class.java) { Util.b64Decode("SGVs!G8=") }
        assertThrows(IllegalStateException::class.java) { Util.b64Decode("====") }
    }

    @Test
    fun sendLogMergesRotatedLogBeforeCurrentLogWithinBudget() {
        val dir = tempFolder.newFolder("logs")
        File(dir, "neko.log.1").writeText("old-line-1\nold-line-2\n")
        File(dir, "neko.log").writeText("new-line-1\nnew-line-2\n")

        val merged = String(SendLog.readCombinedNekoLogs(dir, 1024L), Charsets.UTF_8)
        assertEquals("old-line-1\nold-line-2\nnew-line-1\nnew-line-2\n", merged)

        // When current log alone exceeds budget, only current log tail is returned
        val currentOnly = String(SendLog.readCombinedNekoLogs(dir, 15L), Charsets.UTF_8)
        assertFalse(currentOnly.contains("old-line"))
        assertTrue(currentOnly.contains("new-line-2"))
    }

    @Test
    fun protocolsSanitizeRedactsJsonCredentialsAndQuerySecrets() {
        val raw = """
            error parsing outbound {"type":"trojan","password":"super-secret-pw","uuid":"1111-2222","private_key":"priv123","psk":"mypsk","token":"tok99"}
            GET /api?token=abc&password=xyz&secret=999
        """.trimIndent()
        val sanitized = Protocols.sanitizeErrorMessage(raw)
        assertFalse(sanitized.contains("super-secret-pw"))
        assertFalse(sanitized.contains("1111-2222"))
        assertFalse(sanitized.contains("priv123"))
        assertFalse(sanitized.contains("mypsk"))
        assertFalse(sanitized.contains("tok99"))
        assertFalse(sanitized.contains("=abc"))
        assertFalse(sanitized.contains("=xyz"))
        assertFalse(sanitized.contains("=999"))
        assertTrue(sanitized.contains("[REDACTED]"))
    }
}
