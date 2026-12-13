package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.GroupOrder
import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SubscriptionBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.utils.atomicReplaceFile
import io.nekohasekai.sagernet.widget.formatBinaryByteRate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SubscriptionConfigStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun editorRejectsRefreshDuringDownloadAndAllowsSubsequentOwnWrites() = runBlocking {
        val store = SubscriptionConfigFileStore(tempFolder.newFolder("editor"))
        val coordinator = SubscriptionCommitCoordinator()
        val id = 9L
        store.save(id, "first", "ua", updatedAtMs = 100L)
        val before = store.snapshotToken(id)
        store.save(id, "refresh", "ua", updatedAtMs = 100L)
        var commits = 0
        suspend fun applyDraft(token: SubscriptionSnapshotToken, text: String) {
            coordinator.commitLocalEditAtomically(
                store, id, text, expectedVersion = token.revision to token.updatedAtMs,
            ) { commitDisk ->
                commits++
                commitDisk()
            }
        }
        val conflict = runCatching { applyDraft(before, "stale") }.exceptionOrNull()
        assertTrue(conflict is IllegalStateException)
        assertEquals(0, commits)
        assertEquals("refresh", store.read(id)?.content)
        applyDraft(store.snapshotToken(id), "edit 1")
        applyDraft(store.snapshotToken(id), "edit 2")
        assertEquals(2, commits)
        assertEquals("edit 2", store.read(id)?.content)
    }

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

    @Test
    fun singleTokenProtocolRefusesAutoRefreshOnLocalEditWhileAllowingConfirmedManualOverwrite() = runTest {
        val store = SubscriptionConfigFileStore(tempFolder.newFolder("sub_single_token"))
        val coordinator = SubscriptionCommitCoordinator()
        val groupId = 201L

        val localYaml = "proxies:\n  - { name: edited, type: socks5, server: 1.1.1.1, port: 1080 }"
        store.save(groupId, localYaml, SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT, updatedAtMs = 1_000L)
        var roomNodes = listOf("edited")

        // Single up-front token already carries isLocalEdit == true:
        // background auto-refresh (allowOverwriteLocalEdit = false) MUST refuse even when token matches!
        val singlePreToken = store.snapshotToken(groupId)
        assertTrue(singlePreToken.isLocalEdit)
        val autoOutcome = coordinator.commitRefreshAtomically(
            store = store,
            groupId = groupId,
            preDownloadToken = singlePreToken,
            rawContent = "proxies:\n  - { name: remote, type: socks5, server: 9.9.9.9, port: 1080 }",
            userAgent = "FlClash/v0.9.4",
            allowOverwriteLocalEdit = false,
        ) { commitDisk ->
            roomNodes = listOf("remote")
            commitDisk()
            roomNodes.size
        }
        assertNull(autoOutcome)
        assertEquals(listOf("edited"), roomNodes)
        assertEquals(localYaml, store.read(groupId)?.content)
        assertTrue(store.isLocalEdit(groupId))

        // Even if preDownloadToken was null, live store.isLocalEdit(groupId) still blocks auto-refresh
        val nullTokenAutoOutcome = coordinator.commitRefreshAtomically(
            store = store,
            groupId = groupId,
            preDownloadToken = null,
            rawContent = "proxies:\n  - { name: remote, type: socks5, server: 9.9.9.9, port: 1080 }",
            userAgent = "FlClash/v0.9.4",
            allowOverwriteLocalEdit = false,
        ) { commitDisk ->
            roomNodes = listOf("remote")
            commitDisk()
            roomNodes.size
        }
        assertNull(nullTokenAutoOutcome)
        assertEquals(listOf("edited"), roomNodes)

        // Manual user refresh after confirmation (allowOverwriteLocalEdit = true) with matching token succeeds
        val manualRemoteYaml = "proxies:\n  - { name: confirmed-remote, type: socks5, server: 8.8.8.8, port: 1080 }"
        val manualOutcome = coordinator.commitRefreshAtomically(
            store = store,
            groupId = groupId,
            preDownloadToken = singlePreToken,
            rawContent = manualRemoteYaml,
            userAgent = "FlClash/v0.9.4",
            allowOverwriteLocalEdit = true,
        ) { commitDisk ->
            roomNodes = listOf("confirmed-remote")
            commitDisk()
            roomNodes.size
        }
        assertEquals(1, manualOutcome)
        assertEquals(listOf("confirmed-remote"), roomNodes)
        assertEquals(manualRemoteYaml, store.read(groupId)?.content)
        assertFalse(store.isLocalEdit(groupId))
    }

    @Test
    fun partialTwoFileMetaWriteFailureRollsBackConfAndMetaToExactPriorBackup() = runTest {
        val dir = tempFolder.newFolder("sub_partial_io")
        var failMetaWrites = false
        val store = SubscriptionConfigFileStore(dir) { target: File, bytes: ByteArray ->
            if (failMetaWrites && target.name.endsWith(".meta.json")) {
                throw IOException("Simulated ENOSPC while writing ${target.name}")
            }
            atomicReplaceFile(target = target, bytes = bytes, ownerOnly = true)
        }
        val coordinator = SubscriptionCommitCoordinator()
        val groupId = 303L

        // 1. Seed initial clean v1 (revision 1)
        val v1Yaml = "proxies:\n  - { name: v1-clean, type: socks5, server: 1.1.1.1, port: 1080 }"
        store.save(groupId, v1Yaml, "FlClash/v0.9.4", updatedAtMs = 10_000L)
        var simulatedRoomNodes = listOf("v1-clean")
        assertEquals(1L, store.read(groupId)?.revision)

        // 2. Enable .meta.json failure AFTER .conf succeeds during commitRefreshAtomically
        val preToken = store.snapshotToken(groupId)
        failMetaWrites = true
        val refreshErr = runCatching {
            var stagedNodes = simulatedRoomNodes
            val committed = coordinator.commitRefreshAtomically(
                store = store,
                groupId = groupId,
                preDownloadToken = preToken,
                rawContent = "proxies:\n  - { name: v2-corrupt-partial, type: socks5, server: 2.2.2.2, port: 1080 }",
                userAgent = "clash-meta",
                allowOverwriteLocalEdit = true,
            ) { commitDisk ->
                // Simulates Room withTransaction: if commitDisk() throws, Room tx aborts before committing stagedNodes
                stagedNodes = listOf("v2-corrupt-partial")
                commitDisk()
                simulatedRoomNodes = stagedNodes
                stagedNodes.size
            }
            committed
        }.exceptionOrNull()

        assertTrue("Expected IOException from .meta.json failure, got $refreshErr", refreshErr is IOException)
        val afterFailedRefresh = store.read(groupId)!!
        assertEquals(v1Yaml, afterFailedRefresh.content)
        assertEquals("FlClash/v0.9.4", afterFailedRefresh.userAgent)
        assertEquals(10_000L, afterFailedRefresh.updatedAtMs)
        assertEquals(1L, afterFailedRefresh.revision)
        assertEquals(listOf("v1-clean"), simulatedRoomNodes)

        // 3. Same partial failure during commitLocalEditAtomically ALSO rolls .conf + .meta.json back to v1!
        val localEditErr = runCatching {
            var stagedNodes = simulatedRoomNodes
            coordinator.commitLocalEditAtomically(
                store = store,
                groupId = groupId,
                editedText = "proxies:\n  - { name: v3-partial-local, type: socks5, server: 3.3.3.3, port: 1080 }",
            ) { commitDisk ->
                stagedNodes = listOf("v3-partial-local")
                commitDisk()
                simulatedRoomNodes = stagedNodes
                stagedNodes.size
            }
        }.exceptionOrNull()

        assertTrue("Expected IOException from local edit .meta.json failure, got $localEditErr", localEditErr is IOException)
        val afterFailedLocalEdit = store.read(groupId)!!
        assertEquals(v1Yaml, afterFailedLocalEdit.content)
        assertEquals("FlClash/v0.9.4", afterFailedLocalEdit.userAgent)
        assertEquals(10_000L, afterFailedLocalEdit.updatedAtMs)
        assertEquals(1L, afterFailedLocalEdit.revision)
        assertEquals(listOf("v1-clean"), simulatedRoomNodes)
    }

    @Test
    fun mergeSubscriptionFieldsIntoLiveGroupPreservesUserEditedColumnsAndAbortsOnUrlChange() {
        // Stale pre-download snapshot had old settings, while user edited liveGroup in Room mid-download
        val liveSub = SubscriptionBean().apply {
            initializeDefaultValues()
            link = "https://sub.example.com/api/v1/client?token=abc"
            customUserAgent = "CustomUA/2.0"
            autoUpdate = true
            autoUpdateDelay = 360
            forceResolve = true
            deduplication = true
            updateWhenConnectedOnly = true
            autoAdoptNodeDns = true
            adoptedNodeDns = "https://old-adopted.example/dns-query"
        }
        val liveGroup = ProxyGroup(
            id = 55L,
            userOrder = 9L,
            name = "User-Renamed-Group",
            type = GroupType.SUBSCRIPTION,
            subscription = liveSub,
            order = GroupOrder.BY_DELAY,
            isSelector = true,
            frontProxy = 101L,
            landingProxy = 202L,
        ).apply {
            saveManualNodeDns("https://user-manual.doh.example/dns-query")
        }

        val downloadedSub = SubscriptionBean().apply {
            link = "https://sub.example.com/api/v1/client?token=abc"
            subscriptionUserinfo = "upload=1024; download=2048; total=1048576; expire=1893456000"
            bytesUsed = 3072L
            bytesRemaining = 1045504L
            expiryDate = 1893456000
        }

        val merged = RawUpdater.mergeSubscriptionFieldsIntoLiveGroup(
            liveGroup = liveGroup,
            downloadedSub = downloadedSub,
            adoptedNodeDnsCandidate = listOf("https://fresh-adopted.doh.example/dns-query"),
            clearAdoptedDnsWhenEmpty = false,
            updatedAtEpochSec = 1770000500,
            remoteDispositionName = "Provider-Server-Name",
        )
        assertNotNull(merged)
        merged!!

        // User-owned fields MUST be preserved from liveGroup
        assertEquals("User-Renamed-Group", merged.name)
        assertEquals("https://user-manual.doh.example/dns-query", merged.manualNodeDns())
        assertEquals(listOf("https://user-manual.doh.example/dns-query"), merged.effectiveNodeDnsList())
        assertTrue(merged.isSelector)
        assertEquals(101L, merged.frontProxy)
        assertEquals(202L, merged.landingProxy)
        assertEquals(GroupOrder.BY_DELAY, merged.order)
        assertEquals(9L, merged.userOrder)
        assertEquals("CustomUA/2.0", merged.subscription?.customUserAgent)
        assertEquals(true, merged.subscription?.autoUpdate)
        assertEquals(360, merged.subscription?.autoUpdateDelay)
        assertEquals(true, merged.subscription?.forceResolve)
        assertEquals(true, merged.subscription?.deduplication)
        assertEquals(true, merged.subscription?.updateWhenConnectedOnly)
        assertEquals(true, merged.subscription?.autoAdoptNodeDns)

        // Subscription-refresh-owned metadata MUST be updated
        assertEquals("https://fresh-adopted.doh.example/dns-query", merged.subscription?.adoptedNodeDns)
        assertEquals(1770000500, merged.subscription?.lastUpdated)
        assertEquals(3072L, merged.subscription?.bytesUsed)
        assertEquals(1045504L, merged.subscription?.bytesRemaining)
        assertEquals(1893456000, merged.subscription?.expiryDate)
        assertEquals(
            "upload=1024; download=2048; total=1048576; expire=1893456000",
            merged.subscription?.subscriptionUserinfo,
        )

        // Auto-generated default name "Subscription #..." still adopts Content-Disposition name if unedited
        val uneditedDefaultNameGroup = liveGroup.copy(name = "Subscription #1770000000")
        val mergedAutoNamed = RawUpdater.mergeSubscriptionFieldsIntoLiveGroup(
            liveGroup = uneditedDefaultNameGroup,
            downloadedSub = downloadedSub,
            adoptedNodeDnsCandidate = emptyList(),
            clearAdoptedDnsWhenEmpty = false,
            updatedAtEpochSec = 1770000501,
            remoteDispositionName = "Provider-Server-Name",
        )
        assertEquals("Provider-Server-Name", mergedAutoNamed?.name)

        // If user changed subscription URL in Room while old URL was downloading -> MUST abort (return null)!
        val changedUrlGroup = liveGroup.copy(
            subscription = SubscriptionBean().apply {
                initializeDefaultValues()
                link = "https://new-provider.example.com/sub?token=xyz"
            },
        )
        assertNull(
            RawUpdater.mergeSubscriptionFieldsIntoLiveGroup(
                liveGroup = changedUrlGroup,
                downloadedSub = downloadedSub,
                adoptedNodeDnsCandidate = listOf("https://stale-url-doh.example/dns-query"),
                clearAdoptedDnsWhenEmpty = false,
                updatedAtEpochSec = 1770000502,
            )
        )

        // If user converted group to BASIC while downloading -> MUST abort (return null)!
        assertNull(
            RawUpdater.mergeSubscriptionFieldsIntoLiveGroup(
                liveGroup = liveGroup.copy(type = GroupType.BASIC, subscription = null),
                downloadedSub = downloadedSub,
                adoptedNodeDnsCandidate = emptyList(),
                clearAdoptedDnsWhenEmpty = false,
                updatedAtEpochSec = 1770000503,
            )
        )
    }

    @Test
    fun clashYamlVlessSupportsLegacyPacketAddrAndXudpBooleansWhileExplicitPacketEncodingAlwaysWins() = runBlocking {
        val yaml = """
            proxies:
              - name: vless-packet-addr-only
                type: vless
                server: example.com
                port: 443
                uuid: 00000000-0000-4000-8000-000000000001
                tls: true
                packet-addr: true
              - name: vless-xudp-disabled
                type: vless
                server: example.com
                port: 443
                uuid: 00000000-0000-4000-8000-000000000002
                tls: true
                xudp: false
              - name: vless-both-booleans-xudp-wins
                type: vless
                server: example.com
                port: 443
                uuid: 00000000-0000-4000-8000-000000000003
                tls: true
                packet-addr: true
                xudp: true
              - name: vless-encoding-before-packet-addr
                type: vless
                server: example.com
                port: 443
                uuid: 00000000-0000-4000-8000-000000000004
                tls: true
                packet-encoding: xudp
                packet-addr: true
              - name: vless-packet-addr-before-encoding-none
                type: vless
                server: example.com
                port: 443
                uuid: 00000000-0000-4000-8000-000000000005
                tls: true
                packet-addr: true
                packet-encoding: none
              - name: vless-xudp-before-encoding-packetaddr
                type: vless
                server: example.com
                port: 443
                uuid: 00000000-0000-4000-8000-000000000006
                tls: true
                xudp: true
                packet-encoding: packetaddr
              - name: vmess-default-untouched
                type: vmess
                server: example.com
                port: 443
                uuid: 00000000-0000-4000-8000-000000000007
                alterId: 0
                cipher: auto
        """.trimIndent()

        val parsed = RawUpdater.parseSubscription(yaml)
        assertNotNull(parsed)
        val byName = parsed!!.associate { it.name to (it as VMessBean).packetEncoding }

        assertEquals(1, byName["vless-packet-addr-only"])
        assertEquals(0, byName["vless-xudp-disabled"])
        assertEquals(2, byName["vless-both-booleans-xudp-wins"])
        assertEquals(2, byName["vless-encoding-before-packet-addr"])
        assertEquals(0, byName["vless-packet-addr-before-encoding-none"])
        assertEquals(1, byName["vless-xudp-before-encoding-packetaddr"])
        assertEquals(0, byName["vmess-default-untouched"])
    }
}
