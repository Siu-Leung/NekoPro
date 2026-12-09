package io.nekohasekai.sagernet.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

class AtomicFileReplaceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun createsTempFileInExactSameParentDirectoryAsTargetAndLeavesZeroTmpFiles() {
        val subDir = tempFolder.newFolder("nested", "config_dir")
        val target = File(subDir, "ca.pem")
        var observedSrcParent: File? = null
        var observedSrcName: String? = null
        var observedBytesDuringRename: ByteArray? = null

        val payload = "-----BEGIN CERTIFICATE-----\nTEST\n-----END CERTIFICATE-----\n".encodeToByteArray()
        atomicReplaceFile(
            target = target,
            bytes = payload,
            ownerOnly = true,
            renamer = { src, dst ->
                observedSrcParent = src.parentFile
                observedSrcName = src.name
                observedBytesDuringRename = src.readBytes()
                posixAtomicRename(src, dst)
            },
        )

        assertEquals(subDir.canonicalFile, observedSrcParent?.canonicalFile)
        assertTrue("Expected hidden sibling .tmp name, got $observedSrcName", observedSrcName!!.startsWith(".ca.pem.") && observedSrcName!!.endsWith(".tmp"))
        assertArrayEquals(payload, observedBytesDuringRename)
        assertArrayEquals(payload, target.readBytes())
        assertEquals(emptyList<String>(), subDir.listFiles()?.filter { it.name.endsWith(".tmp") }?.map { it.name }.orEmpty())
    }

    @Test
    fun atomicOverwriteReplacesExistingFileCleanlyAndEnforcesOwnerOnlyPermissions() {
        val dir = tempFolder.newFolder("secrets")
        val target = File(dir, "clash_api.secret")

        val initial = "initial-secret-v1".encodeToByteArray()
        val updated = "updated-secret-v2-longer".encodeToByteArray()

        atomicReplaceFile(target = target, bytes = initial, ownerOnly = true)
        assertArrayEquals(initial, target.readBytes())

        atomicReplaceFile(target = target, bytes = updated, ownerOnly = true)
        assertArrayEquals(updated, target.readBytes())
        assertEquals(emptyList<String>(), dir.listFiles()?.filter { it.name.endsWith(".tmp") }?.map { it.name }.orEmpty())

        val path = target.toPath()
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(path),
            )
        }
    }

    @Test
    fun failedRenamePreservesOriginalTargetContentAndCleansUpSiblingTempFile() {
        val dir = tempFolder.newFolder("atomic_rollback")
        val target = File(dir, "group_1.conf")
        val originalBytes = "proxies:\n  - { name: intact, type: socks5, server: 1.1.1.1, port: 1080 }\n".encodeToByteArray()
        atomicReplaceFile(target = target, bytes = originalBytes, ownerOnly = true)

        var capturedTempFile: File? = null
        val err = runCatching {
            atomicReplaceFile(
                target = target,
                bytes = "corrupted-or-aborted-write".encodeToByteArray(),
                ownerOnly = true,
                renamer = { src, _ ->
                    capturedTempFile = src
                    assertTrue(src.exists())
                    throw IOException("Simulated EXDEV / EACCES rename failure")
                },
            )
        }.exceptionOrNull()

        assertTrue("Expected IOException, got $err", err is IOException)
        assertTrue(target.isFile)
        assertArrayEquals(originalBytes, target.readBytes())
        assertFalse("Temp file must be deleted on rename failure", capturedTempFile!!.exists())
        assertEquals(emptyList<String>(), dir.listFiles()?.filter { it.name.endsWith(".tmp") }?.map { it.name }.orEmpty())
    }
}
