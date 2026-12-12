package io.nekohasekai.sagernet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException

class RuleAssetInstallTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun importStreamIsBounded() {
        val file = temp.newFile()
        val err = runCatching {
            copyBoundedAssetStream(ByteArrayInputStream(ByteArray(32)), file, maxBytes = 16)
        }.exceptionOrNull()
        assertTrue(err is IllegalArgumentException)
        assertEquals(16L, copyBoundedAssetStream(ByteArrayInputStream(ByteArray(16)), file, maxBytes = 16))
    }

    @Test
    fun reservedNamesRequireTheTargetDecoderAndKeepThePreviousFileOnFailure() {
        for (name in listOf("geoip.db", "geosite.db", "GeoIp.db")) {
            val target = temp.newFolder().resolve(name).apply { writeText("previous") }
            // Routing token only: real binary payload tests run in libcore.
            val candidate = temp.newFile().apply { writeText("SQLite format 3\u0000") }
            val failure = runCatching {
                installValidatedAsset(
                    candidate, target,
                    validateRule = { path, destination ->
                        assertEquals(candidate.absolutePath, path)
                        assertEquals(name, destination)
                        throw IOException("test decoder unavailable")
                    },
                    validateSQLite = { error("wrong decoder") },
                    rename = { _, _ -> error("must not replace") },
                )
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals("previous", target.readText())
        }
    }

    @Test
    fun customAssetsMustPassTheDecoderBeforeRename() {
        for ((name, token, expected) in listOf(
            Triple("custom.db", "SQLite format 3\u0000", "sqlite"),
            Triple("rules.db", "binary", "core"),
        )) {
            val target = temp.newFile(name)
            val candidate = temp.newFile().apply { writeText(token) }
            val events = mutableListOf<String>()
            installValidatedAsset(
                candidate, target,
                validateRule = { path, dest ->
                    assertEquals(candidate.absolutePath, path)
                    assertEquals(name, dest)
                    events.add("core")
                },
                validateSQLite = { events.add("sqlite") },
                rename = { src, dest ->
                    assertEquals(candidate, src)
                    assertEquals(target, dest)
                    events.add("rename")
                },
            )
            assertEquals(listOf(expected, "rename"), events)
        }
    }
}
