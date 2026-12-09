package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.widget.formatBinaryByteRate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class SubscriptionConfigStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun savesReadsAndDeletesSubscriptionConfigAtomically() {
        val store = SubscriptionConfigFileStore(tempFolder.newFolder("sub_configs"))
        val sampleYaml = """
            dns:
              enable: true
              proxy-server-nameserver:
                - https://private.doh.example/dns-query#DIRECT
            proxies:
              - { name: HK-01, type: anytls, server: entry.example, port: 443 }
        """.trimIndent()

        store.save(groupId = 7L, content = sampleYaml, userAgent = "FlClash/v0.9.4", updatedAtMs = 1700000000000L)
        assertTrue(store.exists(7L))
        assertTrue(!store.isLocalEdit(7L))

        val loaded = store.read(7L)
        assertNotNull(loaded)
        assertEquals(sampleYaml, loaded!!.content)
        assertEquals("FlClash/v0.9.4", loaded.userAgent)
        assertEquals(1700000000000L, loaded.updatedAtMs)

        store.save(groupId = 7L, content = sampleYaml, userAgent = SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT)
        assertTrue(store.isLocalEdit(7L))

        store.save(groupId = 8L, content = sampleYaml, userAgent = "clash-meta")
        store.deleteAll()
        assertNull(store.read(7L))
        assertNull(store.read(8L))
    }

    @Test
    fun locatesAndExtractsDnsSnippetAcrossYamlAndSurgeFormats() {
        val yaml = """
            mixed-port: 7890
            dns:
              enable: true
              proxy-server-nameserver:
                - https://private-doh.example/dns-query
            proxies:
              - { name: HK, type: ss, server: 1.2.3.4, port: 8388 }
        """.trimIndent()

        assertTrue(SubscriptionConfigStore.findDnsSectionOffset(yaml) > 0)
        val snippet = SubscriptionConfigStore.extractDnsSectionSnippet(yaml)
        assertNotNull(snippet)
        assertTrue(snippet!!.contains("proxy-server-nameserver"))
        assertTrue(!snippet.contains("proxies:"))
    }

    @Test
    fun formatsBinaryByteRatesConsistently() {
        assertEquals("0 B/s", formatBinaryByteRate(0L))
        assertEquals("512 B/s", formatBinaryByteRate(512L))
        assertEquals("1.0 KB/s", formatBinaryByteRate(1024L))
        assertEquals("10.00 MB/s", formatBinaryByteRate(10L * 1024L * 1024L))
    }

    @Test
    fun saveIfUnchangedProtectsConcurrentLocalEditsAndEnforcesOwnerOnlyPermissions() {
        val dir = tempFolder.newFolder("sub_cas")
        val store = SubscriptionConfigFileStore(dir)

        // Initial network snapshot -> revision 1
        val initialToken = store.snapshotToken(12L)
        assertEquals(0L, initialToken.revision)
        assertTrue(
            store.saveIfUnchanged(
                groupId = 12L,
                expectedToken = initialToken,
                content = "proxies:\n  - {name: old, type: socks5, server: 1.1.1.1, port: 1080}",
                userAgent = "FlClash/v0.9.4",
                updatedAtMs = 1000L,
            )
        )
        assertEquals(1L, store.read(12L)?.revision)

        // Background HTTP refresh starts and captures token at revision 1
        val preDownloadToken = store.snapshotToken(12L)
        assertEquals(1L, preDownloadToken.revision)

        // While HTTP download is in flight, user saves a local edit -> revision advances to 2
        val editedContent = "proxies:\n  - {name: local-custom, type: socks5, server: 2.2.2.2, port: 1080}"
        store.save(
            groupId = 12L,
            content = editedContent,
            userAgent = SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT,
            updatedAtMs = 2000L,
        )

        // Stale HTTP refresh finishes and attempts saveIfUnchanged -> MUST return false and preserve local edit
        val committedStale = store.saveIfUnchanged(
            groupId = 12L,
            expectedToken = preDownloadToken,
            content = "proxies:\n  - {name: stale-remote, type: socks5, server: 3.3.3.3, port: 1080}",
            userAgent = "FlClash/v0.9.4",
            updatedAtMs = 3000L,
        )
        org.junit.Assert.assertFalse(committedStale)
        val preserved = store.read(12L)!!
        assertEquals(editedContent, preserved.content)
        assertEquals(SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT, preserved.userAgent)
        assertEquals(2L, preserved.revision)

        // Verify POSIX 0600 owner-only permissions on Linux/POSIX filesystems
        val confPath = dir.resolve("group_12.conf").toPath()
        if (java.nio.file.Files.getFileStore(confPath).supportsFileAttributeView("posix")) {
            val perms = java.nio.file.Files.getPosixFilePermissions(confPath)
            assertEquals(
                setOf(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                ),
                perms,
            )
        }
    }

    @Test
    fun localEditSavedDuringDoUpdateDownloadOrForceResolveWindowAbortsRefreshInBothFileAndRoom() = runTest {
        val store = SubscriptionConfigFileStore(tempFolder.newFolder("sub_coord_race"))
        val coordinator = SubscriptionCommitCoordinator()
        val groupId = 42L

        val initialYaml = "proxies:\n  - { name: v1, type: socks5, server: 1.1.1.1, port: 1080 }"
        store.save(groupId, initialYaml, "FlClash/v0.9.4", updatedAtMs = 1000L)
        var simulatedRoomNodes = listOf("v1")

        // 1. doUpdate captures preDownloadToken (revision = 1) before HTTP download + forceResolve
        val preDownloadToken = store.snapshotToken(groupId)
        assertEquals(1L, preDownloadToken.revision)

        val enteredForceResolve = CompletableDeferred<Unit>()
        val allowFinishForceResolve = CompletableDeferred<Unit>()

        val refreshJob = async {
            // Simulate network download + forceResolve window BEFORE entering commitRefreshAtomically
            enteredForceResolve.complete(Unit)
            allowFinishForceResolve.await()

            coordinator.commitRefreshAtomically(
                store = store,
                groupId = groupId,
                preDownloadToken = preDownloadToken,
                rawContent = "proxies:\n  - { name: stale-v2, type: socks5, server: 9.9.9.9, port: 1080 }",
                userAgent = "FlClash/v0.9.4",
            ) { commitDisk ->
                simulatedRoomNodes = listOf("stale-v2")
                commitDisk()
                simulatedRoomNodes.size
            }
        }

        enteredForceResolve.await()

        // 2. User saves a local edit while doUpdate is suspended in forceResolve
        val localEditYaml = "proxies:\n  - { name: user-edited, type: socks5, server: 2.2.2.2, port: 1080 }"
        val localCount = coordinator.commitLocalEditAtomically(
            store = store,
            groupId = groupId,
            editedText = localEditYaml,
        ) { commitDisk ->
            simulatedRoomNodes = listOf("user-edited")
            commitDisk()
            simulatedRoomNodes.size
        }
        assertEquals(1, localCount)

        // 3. Resume doUpdate -> commitRefreshAtomically MUST abort (return null) without touching Room or Disk
        allowFinishForceResolve.complete(Unit)
        val refreshOutcome = refreshJob.await()
        assertNull(refreshOutcome)

        val stored = store.read(groupId)!!
        assertEquals(localEditYaml, stored.content)
        assertEquals(SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT, stored.userAgent)
        assertEquals(2L, stored.revision)
        assertEquals(listOf("user-edited"), simulatedRoomNodes)
    }

    @Test
    fun roomTransactionFailureRollsBackDiskSnapshotSoFileAndRoomNeverDiverge() = runTest {
        val store = SubscriptionConfigFileStore(tempFolder.newFolder("sub_coord_rollback"))
        val coordinator = SubscriptionCommitCoordinator()
        val groupId = 77L

        // Case A: First-ever refresh (initial revision 0) fails in Room AFTER commitDisk() wrote disk
        val tokenRev0 = store.snapshotToken(groupId)
        assertEquals(0L, tokenRev0.revision)
        var simulatedRoomVersion = "empty"

        val firstErr = runCatching {
            coordinator.commitRefreshAtomically(
                store = store,
                groupId = groupId,
                preDownloadToken = tokenRev0,
                rawContent = "proxies:\n  - { name: broken-commit, type: socks5, server: 1.1.1.1, port: 1080 }",
                userAgent = "FlClash/v0.9.4",
            ) { commitDisk ->
                commitDisk()
                assertTrue("Disk was written inside tx before failure", store.exists(groupId))
                throw IOException("Simulated SQLiteDiskIOException on Room transaction end")
            }
        }.exceptionOrNull()
        assertTrue(firstErr is IOException)
        assertNull("Rollback to rev 0 must remove newly written disk snapshot", store.read(groupId))
        assertEquals(0L, store.snapshotToken(groupId).revision)
        assertEquals("empty", simulatedRoomVersion)

        // Seed clean v1 in both Room and Disk
        val v1Yaml = "proxies:\n  - { name: clean-v1, type: socks5, server: 1.1.1.1, port: 1080 }"
        store.save(groupId, v1Yaml, "FlClash/v0.9.4", updatedAtMs = 5000L)
        simulatedRoomVersion = "clean-v1"
        assertEquals(1L, store.read(groupId)?.revision)

        // Case B: Local edit writes disk (advancing to rev 2), then Room commit throws -> restores rev 1!
        val editErr = runCatching {
            coordinator.commitLocalEditAtomically(
                store = store,
                groupId = groupId,
                editedText = "proxies:\n  - { name: failed-v2, type: socks5, server: 2.2.2.2, port: 1080 }",
            ) { commitDisk ->
                commitDisk()
                assertEquals(2L, store.read(groupId)?.revision)
                throw IllegalStateException("Simulated Room constraint/commit failure")
            }
        }.exceptionOrNull()
        assertTrue(editErr is IllegalStateException)

        val restored = store.read(groupId)!!
        assertEquals(v1Yaml, restored.content)
        assertEquals("FlClash/v0.9.4", restored.userAgent)
        assertEquals(5000L, restored.updatedAtMs)
        assertEquals(1L, restored.revision)
        assertEquals("clean-v1", simulatedRoomVersion)
    }

    @Test
    fun inspectSubscriptionDnsCacheSeedingNeverOverwritesExistingRevisionOrConcurrentLocalEdit() {
        val store = SubscriptionConfigFileStore(tempFolder.newFolder("sub_inspect_seed"))
        val coordinator = SubscriptionCommitCoordinator()

        // 1. Cold group (revision 0) with no concurrent edit -> seeds revision 1
        val coldGroupId = 101L
        val preInspectCold = store.snapshotToken(coldGroupId)
        assertEquals(0L, preInspectCold.revision)
        assertTrue(
            coordinator.seedInspectionCacheIfEmpty(
                store = store,
                groupId = coldGroupId,
                preInspectToken = preInspectCold,
                content = "dns:\n  enable: true\nproxies: []",
                userAgent = "FlClash/v0.9.4",
            )
        )
        assertEquals(1L, store.read(coldGroupId)?.revision)

        // 2. Existing cached revision (revision 1) -> inspectSubscriptionDns MUST NOT overwrite it
        val preInspectWarm = store.snapshotToken(coldGroupId)
        assertEquals(1L, preInspectWarm.revision)
        assertFalse(
            coordinator.seedInspectionCacheIfEmpty(
                store = store,
                groupId = coldGroupId,
                preInspectToken = preInspectWarm,
                content = "dns:\n  enable: false\nproxies:\n  - { name: drift, type: socks5, server: 8.8.8.8, port: 1080 }",
                userAgent = "clash-meta",
            )
        )
        assertEquals(1L, store.read(coldGroupId)?.revision)
        assertEquals("FlClash/v0.9.4", store.read(coldGroupId)?.userAgent)

        // 3. Cold group (revision 0 when inspection started), but concurrent local edit saved before inspection finished
        val racedGroupId = 102L
        val preInspectBeforeEdit = store.snapshotToken(racedGroupId)
        assertEquals(0L, preInspectBeforeEdit.revision)

        val localEdit = "proxies:\n  - { name: local-node, type: socks5, server: 1.2.3.4, port: 1080 }"
        store.save(racedGroupId, localEdit, SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT)

        assertFalse(
            coordinator.seedInspectionCacheIfEmpty(
                store = store,
                groupId = racedGroupId,
                preInspectToken = preInspectBeforeEdit,
                content = "dns:\n  enable: true\nproxies: []",
                userAgent = "FlClash/v0.9.4",
            )
        )
        assertEquals(localEdit, store.read(racedGroupId)?.content)
        assertTrue(store.isLocalEdit(racedGroupId))
    }
}
