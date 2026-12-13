package io.nekohasekai.sagernet.ui

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.ui.profile.chainTransitivelyReaches
import io.nekohasekai.sagernet.ui.profile.isChainHopCandidateAllowed
import io.nekohasekai.sagernet.ui.profile.isVlessEncryptionCompatibleWithTransport
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class Batch4UiAndEditorRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun restoredDraftOnlyAdvancesOverItsOwnLocalSave() {
        val saved = io.nekohasekai.sagernet.group.StoredSubscriptionConfig(1L, "draft", "local-edit", 12L, 2L)
        assertTrue(matchesCommittedDraft(saved, 1L, "draft", true))
        assertFalse(matchesCommittedDraft(saved, 1L, "draft", false))
        assertFalse(matchesCommittedDraft(saved.copy(userAgent = "remote"), 1L, "draft", true))
        assertFalse(matchesCommittedDraft(saved, 1L, "other", true))
        assertFalse(matchesCommittedDraft(saved, 0L, "draft", true))
    }

    private data class OrderedItem(val name: String, var userOrder: Long)

    @Test
    fun dragAndDropRemoveThenInsertProducesADBCWhenDraggingDAboveBAndPreservesMonotonicUserOrders() {
        // Dragging D (index 3) UP above B (index 1) in [A, B, C, D] -> [A, D, B, C]
        val itemsUp = mutableListOf(
            OrderedItem("A", 10L),
            OrderedItem("B", 20L),
            OrderedItem("C", 30L),
            OrderedItem("D", 40L),
        )
        val updatedUp = HashSet<OrderedItem>()
        assertTrue(
            reorderWithUserOrder(
                items = itemsUp,
                fromIndex = 3,
                toIndex = 1,
                resolveEntity = { it },
                getOrder = { it.userOrder },
                setOrder = { item, order -> item.userOrder = order },
                updated = updatedUp,
            )
        )
        assertEquals(listOf("A", "D", "B", "C"), itemsUp.map { it.name })
        assertEquals(listOf(10L, 20L, 30L, 40L), itemsUp.map { it.userOrder })
        assertEquals(setOf("D", "B", "C"), updatedUp.map { it.name }.toSet())

        // Dragging B (index 1) DOWN to D (index 3) in [A, B, C, D] -> [A, C, D, B]
        val itemsDown = mutableListOf(
            OrderedItem("A", 10L),
            OrderedItem("B", 20L),
            OrderedItem("C", 30L),
            OrderedItem("D", 40L),
        )
        val updatedDown = HashSet<OrderedItem>()
        assertTrue(
            reorderWithUserOrder(
                items = itemsDown,
                fromIndex = 1,
                toIndex = 3,
                resolveEntity = { it },
                getOrder = { it.userOrder },
                setOrder = { item, order -> item.userOrder = order },
                updated = updatedDown,
            )
        )
        assertEquals(listOf("A", "C", "D", "B"), itemsDown.map { it.name })
        assertEquals(listOf(10L, 20L, 30L, 40L), itemsDown.map { it.userOrder })

        // Duplicate/tied userOrders are repaired into strictly increasing order slots
        val tiedItems = mutableListOf(
            OrderedItem("A", 5L),
            OrderedItem("B", 5L),
            OrderedItem("C", 5L),
        )
        val updatedTied = HashSet<OrderedItem>()
        assertTrue(
            reorderWithUserOrder(
                items = tiedItems,
                fromIndex = 2,
                toIndex = 0,
                resolveEntity = { it },
                getOrder = { it.userOrder },
                setOrder = { item, order -> item.userOrder = order },
                updated = updatedTied,
            )
        )
        assertEquals(listOf("C", "A", "B"), tiedItems.map { it.name })
        assertEquals(listOf(5L, 6L, 7L), tiedItems.map { it.userOrder })

        // Out-of-bounds and equal indices are safe no-ops
        val plain = mutableListOf("A", "B", "C", "D")
        assertFalse(plain.reorderRemoveInsert(1, 1))
        assertFalse(plain.reorderRemoveInsert(-1, 2))
        assertFalse(plain.reorderRemoveInsert(0, 9))
        assertEquals(listOf("A", "B", "C", "D"), plain)
    }

    @Test
    fun chainCycleDetectionRejectsDirectAndTransitiveReverseCyclesSafely() {
        // Graph:
        // Chain 200 -> [Chain 300]
        // Chain 300 -> [Chain 100, Socks 10]
        // Malformed pre-existing cycle in DB: Chain 800 <-> Chain 801
        val chainGraph = mapOf(
            100L to listOf(10L),
            200L to listOf(300L),
            300L to listOf(100L, 10L),
            400L to listOf(20L),
            800L to listOf(801L),
            801L to listOf(800L),
        )

        assertTrue(chainTransitivelyReaches(200L, 100L, { chainGraph[it] }))
        assertFalse(chainTransitivelyReaches(800L, 100L, { chainGraph[it] })) // terminates on cycle

        // Editing Chain 100: adding self (100) is rejected
        assertFalse(
            isChainHopCandidateAllowed(
                editingChainId = 100L,
                currentHops = listOf(10L to ProxyEntity.TYPE_SOCKS),
                replacingSlotIndex = -1,
                candidateId = 100L,
                candidateType = ProxyEntity.TYPE_CHAIN,
                lookupChainHops = { chainGraph[it] },
            )
        )

        // Editing Chain 100: adding Chain 200 (which reaches 100 via 200 -> 300 -> 100) is REJECTED!
        assertFalse(
            isChainHopCandidateAllowed(
                editingChainId = 100L,
                currentHops = listOf(10L to ProxyEntity.TYPE_SOCKS),
                replacingSlotIndex = -1,
                candidateId = 200L,
                candidateType = ProxyEntity.TYPE_CHAIN,
                lookupChainHops = { chainGraph[it] },
            )
        )

        // Editing Chain 100: adding disjoint Chain 400 is ALLOWED
        assertTrue(
            isChainHopCandidateAllowed(
                editingChainId = 100L,
                currentHops = listOf(10L to ProxyEntity.TYPE_SOCKS),
                replacingSlotIndex = -1,
                candidateId = 400L,
                candidateType = ProxyEntity.TYPE_CHAIN,
                lookupChainHops = { chainGraph[it] },
            )
        )

        // Replacing slot 0 (currently Chain 400) with Chain 400 itself is ALLOWED
        assertTrue(
            isChainHopCandidateAllowed(
                editingChainId = 100L,
                currentHops = listOf(400L to ProxyEntity.TYPE_CHAIN),
                replacingSlotIndex = 0,
                candidateId = 400L,
                candidateType = ProxyEntity.TYPE_CHAIN,
                lookupChainHops = { chainGraph[it] },
            )
        )
    }

    @Test
    fun clipboardAppListParserValidatesHeaderAndPackageNamesStrictlyIncludingSystemAndroidPackage() {
        val valid = parseClipboardAppList("true\r\nandroid\ncom.android.chrome\norg.mozilla.firefox\ncom.android.chrome\nandroid\n")
        assertNotNull(valid)
        assertTrue(valid!!.bypass)
        assertEquals(listOf("android", "com.android.chrome", "org.mozilla.firefox"), valid.packages)

        val emptyPackages = parseClipboardAppList("false\n")
        assertNotNull(emptyPackages)
        assertFalse(emptyPackages!!.bypass)
        assertTrue(emptyPackages.packages.isEmpty())

        // Reject unrelated clipboard contents and arbitrary single-segment non-"android" tokens
        assertNull(parseClipboardAppList(null))
        assertNull(parseClipboardAppList(""))
        assertNull(parseClipboardAppList("vless://00000000-0000-0000-0000-000000000001@example.com:443"))
        assertNull(parseClipboardAppList("com.android.chrome"))
        assertNull(parseClipboardAppList("true\nnot a package"))
        assertNull(parseClipboardAppList("true\nsinglesegment"))
        assertNull(parseClipboardAppList("true\nANDROID"))
        assertNull(parseClipboardAppList("false\ncom.bad/pkg"))
    }

    @Test
    fun vlessEncryptionTransportCompatibilityAllowsOnlyVlessOnTcpOrXhttp() {
        assertTrue(isVlessEncryptionCompatibleWithTransport(isVless = true, transport = "tcp"))
        assertTrue(isVlessEncryptionCompatibleWithTransport(isVless = true, transport = "xhttp"))
        assertTrue(isVlessEncryptionCompatibleWithTransport(isVless = true, transport = "SPLITHTTP"))
        assertTrue(isVlessEncryptionCompatibleWithTransport(isVless = true, transport = ""))

        assertFalse(isVlessEncryptionCompatibleWithTransport(isVless = true, transport = "ws"))
        assertFalse(isVlessEncryptionCompatibleWithTransport(isVless = true, transport = "grpc"))
        assertFalse(isVlessEncryptionCompatibleWithTransport(isVless = true, transport = "httpupgrade"))
        assertFalse(isVlessEncryptionCompatibleWithTransport(isVless = true, transport = "http"))
        assertFalse(isVlessEncryptionCompatibleWithTransport(isVless = true, transport = "quic"))
        assertFalse(isVlessEncryptionCompatibleWithTransport(isVless = false, transport = "tcp"))
    }

    @Test
    fun groupShareExportSkipsChainsFullConfigsAndNekoBeansGracefully() {
        val socks = ProxyEntity(type = ProxyEntity.TYPE_SOCKS).apply {
            putBean(SOCKSBean().apply { initializeDefaultValues() })
        }
        val chain = ProxyEntity(type = ProxyEntity.TYPE_CHAIN).apply {
            putBean(ChainBean().apply { initializeDefaultValues() })
        }
        val fullConfig = ProxyEntity(type = ProxyEntity.TYPE_CONFIG).apply {
            putBean(ConfigBean().apply {
                type = 0
                config = "{}"
                initializeDefaultValues()
            })
        }
        val outboundConfig = ProxyEntity(type = ProxyEntity.TYPE_CONFIG).apply {
            putBean(ConfigBean().apply {
                type = 1
                config = """{"type":"socks","server":"127.0.0.1","server_port":1080}"""
                initializeDefaultValues()
            })
        }
        val neko = ProxyEntity(type = ProxyEntity.TYPE_NEKO)

        assertTrue(isExportableInGroupShare(socks))
        assertTrue(isExportableInGroupShare(outboundConfig))
        assertFalse(isExportableInGroupShare(chain))
        assertFalse(isExportableInGroupShare(fullConfig))
        assertFalse(isExportableInGroupShare(neko))
    }

    @Test
    fun groupDnsDraftVsSubEditorExplicitResultHandlesAllFourCases() {
        // Case 1: Parent edited DNS draft + sub-page exited without saving -> parent draft & dirty preserved
        val case1 = resolveGroupDnsAfterSubEditorReturn(
            resultOk = false,
            currentDraftManualDns = "https://draft.parent.example/dns-query",
            currentSavedAdoptedDns = false,
            wasDirty = true,
            manualDnsSaved = false,
            subSavedManualDns = "",
            adoptedDnsUpdated = false,
            subHasAdoptedDns = false,
        )
        assertEquals("https://draft.parent.example/dns-query", case1.manualNodeDns)
        assertFalse(case1.updateManualDnsPreference)
        assertFalse(case1.savedAdoptedDns)
        assertTrue(case1.dirty)

        // Case 2: Parent clean + sub-page saved manual DNS -> parent DNS updated, dirty stays false
        val case2 = resolveGroupDnsAfterSubEditorReturn(
            resultOk = true,
            currentDraftManualDns = "https://old.room.example/dns-query",
            currentSavedAdoptedDns = true,
            wasDirty = false,
            manualDnsSaved = true,
            subSavedManualDns = "https://extracted.sub.example/dns-query",
            adoptedDnsUpdated = false,
            subHasAdoptedDns = true,
        )
        assertEquals("https://extracted.sub.example/dns-query", case2.manualNodeDns)
        assertTrue(case2.updateManualDnsPreference)
        assertTrue(case2.savedAdoptedDns)
        assertFalse(case2.dirty)

        // Case 3: Parent dirty (e.g. edited group name + DNS draft) + sub-page saved manual DNS ->
        // parent DNS updated to sub-page saved value, dirty stays true
        val case3 = resolveGroupDnsAfterSubEditorReturn(
            resultOk = true,
            currentDraftManualDns = "https://draft.parent.example/dns-query",
            currentSavedAdoptedDns = false,
            wasDirty = true,
            manualDnsSaved = true,
            subSavedManualDns = "https://extracted.sub.example/dns-query",
            adoptedDnsUpdated = false,
            subHasAdoptedDns = false,
        )
        assertEquals("https://extracted.sub.example/dns-query", case3.manualNodeDns)
        assertTrue(case3.updateManualDnsPreference)
        assertFalse(case3.savedAdoptedDns)
        assertTrue(case3.dirty)

        // Case 4: Parent edited manual DNS draft + sub-page applied YAML (adoptedDnsUpdated = true,
        // manualDnsSaved = false) -> savedAdoptedDns updates while parent manual DNS draft stays intact
        val case4 = resolveGroupDnsAfterSubEditorReturn(
            resultOk = true,
            currentDraftManualDns = "https://draft.parent.example/dns-query",
            currentSavedAdoptedDns = false,
            wasDirty = true,
            manualDnsSaved = false,
            subSavedManualDns = "",
            adoptedDnsUpdated = true,
            subHasAdoptedDns = true,
        )
        assertEquals("https://draft.parent.example/dns-query", case4.manualNodeDns)
        assertFalse(case4.updateManualDnsPreference)
        assertTrue(case4.savedAdoptedDns)
        assertTrue(case4.dirty)
    }

    @Test
    fun customRootCaImportEnforcesBoundedReadAndDiskFirstAtomicRollback() {
        val samplePem = """
            -----BEGIN CERTIFICATE-----
            MIIBiDCCAS+gAwIBAgIUB3GJuX0i8wr6zRLxzak77rOspg4wCgYIKoZIzj0EAwIw
            GjEYMBYGA1UEAwwPTmVrb1Byby1UZXN0LUNBMB4XDTI2MTIwOTEwMzgwN1oXDTM2
            MTIwNjEwMzgwN1owGjEYMBYGA1UEAwwPTmVrb1Byby1UZXN0LUNBMFkwEwYHKoZI
            zj0CAQYIKoZIzj0DAQcDQgAEUMR+smJRJpeV9IQBNfT0HaJ8RIbE36Ml23sF2g9V
            qIEr7Q+y5lKIiMDwQNnVUphMWp5ka/05uwzXVwGmi3RUc6NTMFEwHQYDVR0OBBYE
            FAyIeUFEJOI4d/60vKLGO5p6Zu/1MB8GA1UdIwQYMBaAFAyIeUFEJOI4d/60vKLG
            O5p6Zu/1MA8GA1UdEwEB/wQFMAMBAf8wCgYIKoZIzj0EAwIDRwAwRAIgUAXTIHGX
            AEjgf+byb65EAVFCOiVtsWVp1YbJ6Hec4Y4CIC7klIwDi12qY5RDrPTiY/L2E7TG
            solpTRprp6zVUgnt
            -----END CERTIFICATE-----
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val dir = tempFolder.newFolder("custom_ca")
        val targetFile = java.io.File(dir, "ca.pem")
        val maxBytes = 256 * 1024

        // 1. Oversized / infinite stream MUST stop reading after EXACTLY maxBytes + 1 bytes!
        var infiniteBytesRead = 0L
        var infiniteStreamClosed = false
        val infiniteStream = object : InputStream() {
            override fun read(): Int {
                infiniteBytesRead++
                return 'A'.code
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len <= 0) return 0
                for (i in 0 until len) {
                    b[off + i] = 'A'.code.toByte()
                }
                infiniteBytesRead += len
                return len
            }

            override fun close() {
                infiniteStreamClosed = true
            }
        }
        var coreCalled = false
        val oversizeErr = runCatching {
            importCustomRootCaFromStream(
                openStream = { infiniteStream },
                targetFile = targetFile,
                maxBytes = maxBytes,
                validateCerts = ::validateX509RootCaBytes,
                applyToCore = {
                    coreCalled = true
                    true
                },
            )
        }.exceptionOrNull()
        assertTrue("Expected IllegalArgumentException for >256KiB stream, got $oversizeErr", oversizeErr is IllegalArgumentException)
        assertEquals((maxBytes + 1).toLong(), infiniteBytesRead)
        assertTrue(infiniteStreamClosed)
        assertFalse(coreCalled)
        assertFalse(targetFile.exists())

        // 2. Empty (0-byte) stream is rejected with IllegalArgumentException
        val emptyErr = runCatching {
            importCustomRootCaFromStream(
                openStream = { ByteArrayInputStream(ByteArray(0)) },
                targetFile = targetFile,
                maxBytes = maxBytes,
                validateCerts = ::validateX509RootCaBytes,
                applyToCore = {
                    coreCalled = true
                    true
                },
            )
        }.exceptionOrNull()
        assertTrue(emptyErr is IllegalArgumentException)
        assertFalse(coreCalled)

        // 3. First valid import writes ca.pem to disk and applies to core
        var appliedCoreBytes: ByteArray? = null
        importCustomRootCaFromStream(
            openStream = { ByteArrayInputStream(samplePem) },
            targetFile = targetFile,
            maxBytes = maxBytes,
            validateCerts = ::validateX509RootCaBytes,
            applyToCore = { bytes ->
                appliedCoreBytes = bytes
                true
            },
        )
        assertTrue(targetFile.isFile)
        assertArrayEquals(samplePem, targetFile.readBytes())
        assertArrayEquals(samplePem, appliedCoreBytes)

        // 4. Disk write IOException MUST NOT invoke applyToCore and MUST leave prior ca.pem untouched!
        val newPemCandidate = (samplePem.decodeToString() + "\n").toByteArray(Charsets.UTF_8)
        var coreInvokedOnDiskFailure = false
        val diskFailErr = runCatching {
            importCustomRootCaFromStream(
                openStream = { ByteArrayInputStream(newPemCandidate) },
                targetFile = targetFile,
                maxBytes = maxBytes,
                validateCerts = ::validateX509RootCaBytes,
                applyToCore = {
                    coreInvokedOnDiskFailure = true
                    true
                },
                atomicWrite = { _, _ ->
                    throw IOException("Simulated disk full while writing ca.pem")
                },
            )
        }.exceptionOrNull()
        assertTrue(diskFailErr is IOException)
        assertFalse(coreInvokedOnDiskFailure)
        assertArrayEquals(samplePem, targetFile.readBytes())

        // 5. applyToCore failure (returning false) rolls ca.pem back to exact prior bytes!
        val coreRejectErr = runCatching {
            importCustomRootCaFromStream(
                openStream = { ByteArrayInputStream(newPemCandidate) },
                targetFile = targetFile,
                maxBytes = maxBytes,
                validateCerts = ::validateX509RootCaBytes,
                applyToCore = { false },
            )
        }.exceptionOrNull()
        assertTrue(coreRejectErr is IllegalStateException)
        assertArrayEquals(samplePem, targetFile.readBytes())

        // 6. applyToCore failure when no prior ca.pem existed deletes newly written ca.pem!
        val freshTarget = java.io.File(dir, "fresh_ca.pem")
        val freshRejectErr = runCatching {
            importCustomRootCaFromStream(
                openStream = { ByteArrayInputStream(samplePem) },
                targetFile = freshTarget,
                maxBytes = maxBytes,
                validateCerts = ::validateX509RootCaBytes,
                applyToCore = { false },
            )
        }.exceptionOrNull()
        assertTrue(freshRejectErr is IllegalStateException)
        assertFalse(freshTarget.exists())
    }

    @Test
    fun subscriptionEditorAutoLoadDraftGuardAndUnsavedUrlInspectionIsolation() {
        // Cold-cache auto-load populates editor ONLY when user hasn't typed or restored a draft
        assertTrue(
            canPopulateAutoLoadedConfig(
                hasUnsavedEdits = false,
                restoredUnsavedDraft = false,
                startEditGeneration = 0L,
                currentEditGeneration = 0L,
            )
        )
        assertFalse(
            canPopulateAutoLoadedConfig(
                hasUnsavedEdits = true,
                restoredUnsavedDraft = false,
                startEditGeneration = 0L,
                currentEditGeneration = 1L,
            )
        )
        assertFalse(
            canPopulateAutoLoadedConfig(
                hasUnsavedEdits = false,
                restoredUnsavedDraft = true,
                startEditGeneration = 1L,
                currentEditGeneration = 1L,
            )
        )
        assertFalse(
            canPopulateAutoLoadedConfig(
                hasUnsavedEdits = false,
                restoredUnsavedDraft = false,
                startEditGeneration = 0L,
                currentEditGeneration = 2L,
            )
        )

        // Probing an unsaved draft URL in GroupSettingsActivity passes groupId = -1L to prevent cache poisoning
        assertEquals(
            7L,
            resolveInspectionCacheGroupId(
                editingGroupId = 7L,
                currentLink = " https://saved.example.com/sub ",
                savedLink = "https://saved.example.com/sub",
            ),
        )
        assertEquals(
            -1L,
            resolveInspectionCacheGroupId(
                editingGroupId = 7L,
                currentLink = "https://unsaved-draft-b.example.com/sub",
                savedLink = "https://saved.example.com/sub",
            ),
        )
        assertEquals(
            -1L,
            resolveInspectionCacheGroupId(
                editingGroupId = 0L,
                currentLink = "https://new-group.example.com/sub",
                savedLink = "",
            ),
        )
    }
}
