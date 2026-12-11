package io.nekohasekai.sagernet.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import moe.matsuri.nb4a.ui.ViewListenerOwnershipTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.parsers.DocumentBuilderFactory

class V154UiAndResourcesRegressionTest {

    /**
     * Memory-efficient streaming JSON generator producing a synthetic >32 MiB backup payload
     * without allocating a single monolithic 34+ MiB String in heap.
     */
    private class LargeBackupJsonInputStream(
        private val profileCount: Int,
        private val entryBody: String,
    ) : InputStream() {
        private val prefix = "{\"version\":1,\"profiles\":[".toByteArray(Charsets.UTF_8)
        private val entryBytes = "\"$entryBody\"".toByteArray(Charsets.UTF_8)
        private val commaEntryBytes = ",\"$entryBody\"".toByteArray(Charsets.UTF_8)
        private val suffix = "],\"groups\":[\"Z3JvdXA=\"],\"rules\":[\"cnVsZQ==\"],\"settings\":[\"c2V0\"]}".toByteArray(Charsets.UTF_8)

        private var stage = 0 // 0=prefix, 1=entries, 2=suffix, 3=eof
        private var currentChunk: ByteArray = prefix
        private var chunkPos = 0
        private var emittedEntries = 0

        private fun advanceChunk(): Boolean {
            chunkPos = 0
            when (stage) {
                0 -> {
                    stage = 1
                    if (profileCount == 0) {
                        stage = 2
                        currentChunk = suffix
                    } else {
                        emittedEntries = 1
                        currentChunk = entryBytes
                    }
                    return true
                }
                1 -> {
                    if (emittedEntries < profileCount) {
                        emittedEntries++
                        currentChunk = commaEntryBytes
                        return true
                    }
                    stage = 2
                    currentChunk = suffix
                    return true
                }
                2 -> {
                    stage = 3
                    return false
                }
                else -> return false
            }
        }

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n < 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (stage == 3) return -1
            if (len == 0) return 0
            if (chunkPos >= currentChunk.size && !advanceChunk()) return -1
            val available = currentChunk.size - chunkPos
            val toCopy = minOf(len, available)
            System.arraycopy(currentChunk, chunkPos, b, off, toCopy)
            chunkPos += toCopy
            return toCopy
        }
    }

    @Test
    fun backupStreamingParserHandlesPayloadsLargerThan32MiB() {
        // 35,000 entries x ~1,024 bytes each ~= 35.8 MiB (> 32 MiB legacy String cap).
        val entryBody = "A".repeat(1024)
        val entryCount = 35_000
        val stream = LargeBackupJsonInputStream(entryCount, entryBody)

        val parsed = parseBackupJsonStreaming(stream)

        assertEquals(1, parsed.version)
        assertEquals(entryCount, parsed.profiles?.size)
        assertEquals(entryBody, parsed.profiles?.first())
        assertEquals(entryBody, parsed.profiles?.last())
        assertEquals(listOf("Z3JvdXA="), parsed.groups)
        assertEquals(listOf("cnVsZQ=="), parsed.rules)
        assertEquals(listOf("c2V0"), parsed.settings)
    }

    @Test
    fun backupStreamingParserRejectsOversizedSingleEntryAndOversizedTotal() {
        val oversizedEntryJson = "{\"version\":1,\"profiles\":[\"" + "B".repeat(129) + "\"]}"
        val entryError = runCatching {
            parseBackupJsonStreaming(
                input = ByteArrayInputStream(oversizedEntryJson.toByteArray(Charsets.UTF_8)),
                maxEntryBytes = 128,
                maxTotalBytes = 1024L,
            )
        }.exceptionOrNull()
        assertTrue(entryError is IllegalArgumentException)
        assertTrue(entryError?.message?.contains("profiles") == true)

        val oversizedTotalJson = "{\"version\":1,\"profiles\":[\"" + "C".repeat(64) + "\",\"" + "C".repeat(64) + "\"]}"
        val totalError = runCatching {
            parseBackupJsonStreaming(
                input = ByteArrayInputStream(oversizedTotalJson.toByteArray(Charsets.UTF_8)),
                maxEntryBytes = 128,
                maxTotalBytes = 100L,
            )
        }.exceptionOrNull()
        assertTrue(totalError is IllegalArgumentException)
        assertTrue(totalError?.message?.contains("maximum allowed size") == true)
    }

    @Test
    fun computeAutoSelectedProxyUidsMaintainsStrictSharedUidComplementarity() {
        val installed = listOf(
            "android" to 1000,
            "com.android.settings" to 1000,
            // Shared UID 10050: one package in autoProxyPackages, sibling package NOT in it.
            "com.example.proxyapp" to 10050,
            "com.example.proxyapp.helper" to 10050,
            // Direct-only single UID 10060
            "com.example.direct" to 10060,
            // Direct-only shared UID 10070
            "com.example.direct.a" to 10070,
            "com.example.direct.b" to 10070,
        )
        val autoProxyPackages = setOf("com.example.proxyapp")
        val allUids = installed.map { it.second }.toSet()

        val proxyModeUids = computeAutoSelectedProxyUids(installed, autoProxyPackages, bypass = false)
        val bypassModeUids = computeAutoSelectedProxyUids(installed, autoProxyPackages, bypass = true)

        assertEquals(setOf(1000, 10050), proxyModeUids)
        assertEquals(setOf(10060, 10070), bypassModeUids)
        assertTrue(
            "Proxy mode and bypass mode UID sets must be strictly disjoint even for shared UIDs",
            proxyModeUids.intersect(bypassModeUids).isEmpty(),
        )
        assertEquals(
            "Proxy mode and bypass mode UID sets must partition all installed UIDs",
            allUids,
            proxyModeUids.union(bypassModeUids),
        )
    }

    @Test
    fun serializedRuleToggleQueueRapidOnOffAlwaysEndsOnOffEvenWhenScheduledOutOfOrder() = runTest {
        val queue = SerializedRuleToggleQueue()
        val persistedWrites = mutableListOf<Boolean>()
        val ruleId = 42L

        // Case 1: User toggles ON -> OFF, and OFF coroutine reaches DB lock BEFORE ON coroutine.
        val genOn = queue.recordToggle(ruleId, true)
        val genOff = queue.recordToggle(ruleId, false)

        val offPersisted = queue.persistIfLatest(ruleId, genOff) { _, enabled ->
            persistedWrites.add(enabled)
        }
        val onPersisted = queue.persistIfLatest(ruleId, genOn) { _, enabled ->
            persistedWrites.add(enabled)
        }

        assertTrue(offPersisted)
        assertFalse("Stale ON write must be dropped after newer OFF toggle", onPersisted)
        assertEquals(listOf(false), persistedWrites)

        // Case 2: ON write is already executing inside mutex when OFF arrives -> OFF runs after ON.
        persistedWrites.clear()
        val inFlightStarted = CompletableDeferred<Unit>()
        val releaseInFlight = CompletableDeferred<Unit>()
        val gen2On = queue.recordToggle(ruleId, true)

        val jobOn = launch {
            queue.persistIfLatest(ruleId, gen2On) { _, enabled ->
                inFlightStarted.complete(Unit)
                releaseInFlight.await()
                persistedWrites.add(enabled)
            }
        }
        inFlightStarted.await()

        val gen2Off = queue.recordToggle(ruleId, false)
        val jobOff = launch {
            queue.persistIfLatest(ruleId, gen2Off) { _, enabled ->
                persistedWrites.add(enabled)
            }
        }

        releaseInFlight.complete(Unit)
        jobOn.join()
        jobOff.join()

        assertEquals(listOf(true, false), persistedWrites)
        assertEquals(false, persistedWrites.last())
    }

    @Test
    fun subscriptionConfigSaveGenerationGuardPreventsDiscardingPostSaveEdits() = runTest {
        assertTrue(shouldFinalizeEditedConfigSave(saveGeneration = 7L, currentEditGeneration = 7L))
        assertFalse(shouldFinalizeEditedConfigSave(saveGeneration = 7L, currentEditGeneration = 8L))

        // Case 1: No edits before or during draft deletion -> finalize and allow finish().
        var gen = 7L
        var deletedCount = 0
        var persistedCount = 0
        assertTrue(
            finalizeEditedConfigSave(
                saveGeneration = 7L,
                currentEditGeneration = { gen },
                deleteDraft = { deletedCount++ },
                persistLatestDraft = { persistedCount++ },
            )
        )
        assertEquals(1, deletedCount)
        assertEquals(0, persistedCount)

        // Case 2: New edit occurred before draft deletion -> skip delete, persist latest, do not finish().
        gen = 8L
        deletedCount = 0
        persistedCount = 0
        assertFalse(
            finalizeEditedConfigSave(
                saveGeneration = 7L,
                currentEditGeneration = { gen },
                deleteDraft = { deletedCount++ },
                persistLatestDraft = { persistedCount++ },
            )
        )
        assertEquals(0, deletedCount)
        assertEquals(1, persistedCount)

        // Case 3: New edit occurred DURING draft deletion -> post-delete re-check aborts finish() and re-persists draft.
        gen = 7L
        deletedCount = 0
        persistedCount = 0
        assertFalse(
            finalizeEditedConfigSave(
                saveGeneration = 7L,
                currentEditGeneration = { gen },
                deleteDraft = {
                    deletedCount++
                    gen = 8L
                },
                persistLatestDraft = { persistedCount++ },
            )
        )
        assertEquals(1, deletedCount)
        assertEquals(1, persistedCount)
    }

    @Test
    fun appSelectionColdLoadStateHandlesClearImportOrderingAndClearRace() {
        // Case 1: Clear during cold load must NOT trigger UI re-sort of empty list and stays cleared after reload.
        val clearOnly = AppSelectionColdLoadState()
        clearOnly.onLoadStarted()
        assertFalse("Clear before appsLoaded must not launch empty-list UI re-sort", clearOnly.onClearSelections())
        assertTrue(clearOnly.userMutatedSelections)
        assertNull(clearOnly.pendingImportedText)
        assertNull(clearOnly.consumeSelectionSourceForReload("com.persisted.old"))
        assertNull(clearOnly.finishLoadAndConsumeLateImport())
        assertTrue("Clear after appsLoaded should launch UI re-sort", clearOnly.onClearSelections())

        // Case 2: Clear -> Import during cold load must apply the imported text once reload finishes.
        val clearThenImport = AppSelectionColdLoadState()
        clearThenImport.onLoadStarted()
        assertFalse(clearThenImport.onClearSelections())
        assertFalse(clearThenImport.onImportClipboard("com.imported.a\ncom.imported.b"))
        assertFalse(clearThenImport.userMutatedSelections)
        assertEquals("com.imported.a\ncom.imported.b", clearThenImport.pendingImportedText)
        assertEquals(
            "com.imported.a\ncom.imported.b",
            clearThenImport.consumeSelectionSourceForReload("com.persisted.old"),
        )
        assertNull(clearThenImport.pendingImportedText)
        assertNull(clearThenImport.finishLoadAndConsumeLateImport())

        // Case 3: Import -> Clear during cold load must drop pending import and remain cleared.
        val importThenClear = AppSelectionColdLoadState()
        importThenClear.onLoadStarted()
        assertFalse(importThenClear.onImportClipboard("com.imported.a"))
        assertFalse(importThenClear.onClearSelections())
        assertNull(importThenClear.pendingImportedText)
        assertNull(importThenClear.consumeSelectionSourceForReload("com.persisted.old"))
        assertNull(importThenClear.finishLoadAndConsumeLateImport())

        // Case 4: Import arriving after reload consumption but before appsLoaded=true is still consumed.
        val lateImport = AppSelectionColdLoadState()
        lateImport.onLoadStarted()
        assertEquals("com.persisted.old", lateImport.consumeSelectionSourceForReload("com.persisted.old"))
        assertFalse(lateImport.onImportClipboard("com.imported.late"))
        assertEquals("com.imported.late", lateImport.finishLoadAndConsumeLateImport())
        assertTrue(lateImport.appsLoaded)
        assertNull(lateImport.pendingImportedText)
    }

    @Test
    fun viewListenerOwnershipTrackerDoesNotClobberRecycledViewHolderBoundToAnotherPreference() {
        class FakeView {
            var listenerTag: String? = null
        }

        val tracker = ViewListenerOwnershipTracker<FakeView, Any>()
        val prefA = Any()
        val prefB = Any()
        val prefNoListener = Any()
        val view1 = FakeView()
        val view2 = FakeView()

        // Pref A binds view1
        tracker.bind(
            owner = prefA,
            previousView = null,
            itemView = view1,
            hasListener = true,
            applyListener = { it.listenerTag = "A" },
            clearListener = { it.listenerTag = null },
        )
        assertEquals("A", view1.listenerTag)
        assertTrue(tracker.ownerOf(view1) === prefA)

        // RecyclerView recycles view1 to Pref B
        tracker.bind(
            owner = prefB,
            previousView = null,
            itemView = view1,
            hasListener = true,
            applyListener = { it.listenerTag = "B" },
            clearListener = { it.listenerTag = null },
        )
        assertEquals("B", view1.listenerTag)
        assertTrue(tracker.ownerOf(view1) === prefB)

        // Pref A rebinds to view2 with stale previousView == view1: must NOT clobber Pref B on view1!
        tracker.bind(
            owner = prefA,
            previousView = view1,
            itemView = view2,
            hasListener = true,
            applyListener = { it.listenerTag = "A" },
            clearListener = { it.listenerTag = null },
        )
        assertEquals("B", view1.listenerTag)
        assertTrue(tracker.ownerOf(view1) === prefB)
        assertEquals("A", view2.listenerTag)
        assertTrue(tracker.ownerOf(view2) === prefA)

        // Pref A detaching with stale reference to view1 must NOT clear Pref B's listener on view1.
        tracker.clearIfOwned(prefA, view1) { it.listenerTag = null }
        assertEquals("B", view1.listenerTag)
        assertTrue(tracker.ownerOf(view1) === prefB)

        // Pref A detaching its currently owned view2 DOES clear view2.
        tracker.clearIfOwned(prefA, view2) { it.listenerTag = null }
        assertNull(view2.listenerTag)
        assertNull(tracker.ownerOf(view2))

        // Recycling view1 to a preference without a long-click listener clears Pref B's stale listener.
        tracker.bind(
            owner = prefNoListener,
            previousView = null,
            itemView = view1,
            hasListener = false,
            applyListener = { it.listenerTag = "NONE" },
            clearListener = { it.listenerTag = null },
        )
        assertNull(view1.listenerTag)
        assertNull(tracker.ownerOf(view1))
    }

    @Test
    fun coalescingProfileReloadCoordinatorAppliesLatestTargetAndRecoversFromErrors() = runTest {
        val coordinator = CoalescingProfileReloadCoordinator()
        val applied = mutableListOf<Long>()
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val firstJob = async {
            coordinator.requestReload(101L) { id ->
                applied.add(id)
                if (id == 101L) {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
            }
        }
        firstStarted.await()

        // Rapid A(101) -> B(102) -> C(103) while 101 is in flight must coalesce to 103.
        coordinator.requestReload(102L) { id -> applied.add(id) }
        coordinator.requestReload(103L) { id -> applied.add(id) }

        releaseFirst.complete(Unit)
        firstJob.await()

        assertEquals(listOf(101L, 103L), applied)

        // Ensure exceptions never leak the in-flight lock.
        val threw = AtomicBoolean(false)
        try {
            coordinator.requestReload(201L) {
                throw IllegalStateException("simulated reload error")
            }
        } catch (_: IllegalStateException) {
            threw.set(true)
        }
        assertTrue(threw.get())

        val recovered = mutableListOf<Long>()
        coordinator.requestReload(202L) { id -> recovered.add(id) }
        assertEquals(listOf(202L), recovered)
    }

    private fun resolveStringsXml(relativePath: String): File {
        val candidates = listOf(
            File("src/main/res/$relativePath"),
            File("app/src/main/res/$relativePath"),
            File("NekoBox/app/src/main/res/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Unable to locate res/$relativePath from ${File(".").absolutePath}")
    }

    private fun findStringResource(xmlFile: File, name: String): String {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        val nodes = doc.getElementsByTagName("string")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            if (el.getAttribute("name") == name) {
                return el.textContent.trim()
            }
        }
        error("String resource '$name' not found in ${xmlFile.path}")
    }

    @Test
    fun localizedStringsDoNotContainInvertedOrMisleadingClaims() {
        val zhStrings = resolveStringsXml("values-zh-rCN/strings.xml")
        val enStrings = resolveStringsXml("values/strings.xml")

        val zhBackupSummary = findStringResource(zhStrings, "backup_summary")
        assertTrue(
            "zh-rCN backup_summary must warn when rules are NOT backed up with configurations: $zhBackupSummary",
            zhBackupSummary.contains("不与配置一起备份"),
        )

        val zhForceResolve = findStringResource(zhStrings, "force_resolve_sum")
        assertTrue(
            "zh-rCN force_resolve_sum must say 自动附加: $zhForceResolve",
            zhForceResolve.contains("自动附加"),
        )
        assertFalse(
            "zh-rCN force_resolve_sum must not say 自动覆盖: $zhForceResolve",
            zhForceResolve.contains("自动覆盖"),
        )

        val zhDashboardHint = findStringResource(zhStrings, "dashboard_custom_url_secret_hint")
        assertTrue(
            "zh-rCN dashboard_custom_url_secret_hint must clarify external panels do not receive auto-injected secrets: $zhDashboardHint",
            zhDashboardHint.contains("不会自动注入") && zhDashboardHint.contains("复制 API 密钥"),
        )
        assertFalse(
            "zh-rCN dashboard_custom_url_secret_hint must not falsely claim auto-injection: $zhDashboardHint",
            zhDashboardHint.contains("已自动"),
        )

        val enDashboardHint = findStringResource(enStrings, "dashboard_custom_url_secret_hint")
        assertTrue(
            "values/strings.xml dashboard_custom_url_secret_hint must clarify manual secret copy: $enDashboardHint",
            enDashboardHint.contains("do not receive auto-injected secrets") && enDashboardHint.contains("Copy API Secret"),
        )
        assertFalse(
            "values/strings.xml dashboard_custom_url_secret_hint must not falsely claim auto-injection: $enDashboardHint",
            enDashboardHint.contains("Automatically injected"),
        )
    }
}
