package io.nekohasekai.sagernet.ui

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.ui.profile.isHysteriaAuthPayloadVisible
import io.nekohasekai.sagernet.ui.profile.normalizeHysteriaProtocolForVersion
import io.nekohasekai.sagernet.ui.profile.resolveChainHopItems
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class Rc4UiAndResourcesRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private data class MutableOrderedEntity(val id: Long, var userOrder: Long)

    @Test
    fun webViewInjectedJsIsApi21To25CompatibleWithoutObjectSpreadOrAsyncAwait() {
        val syncScript = buildLocalSecretSyncScript("secret-token", isPostFinishFallback = false)
        val swScript = serviceWorkerNeutralizationScript("/panel/metacubexd/sw.js")
        val registerSwScript = serviceWorkerNeutralizationScript("/panel/metacubexd/registerSW.js")

        assertFalse("Injected sync JS must not use ES2018 object spread", syncScript.contains("...entry"))
        assertTrue("Injected sync JS should use Object.assign", syncScript.contains("Object.assign({}, entry"))

        val asyncKeyword = Regex("""\basync\b""")
        val awaitKeyword = Regex("""\bawait\b""")
        for (script in listOf(syncScript, swScript, registerSwScript)) {
            assertFalse("Injected JS must not use async syntax", asyncKeyword.containsMatchIn(script))
            assertFalse("Injected JS must not use await syntax", awaitKeyword.containsMatchIn(script))
        }
    }

    @Test
    fun webViewCookieSeedingAndBootstrapNavigationChecksGateExternalOrigins() {
        assertTrue(shouldSeedLocalAuthCookie("http://127.0.0.1:9090/panel/metacubexd/"))
        assertTrue(shouldSeedLocalAuthCookie("http://localhost:9090/panel/yacd/"))
        assertFalse(shouldSeedLocalAuthCookie("https://d.metacubex.one/"))
        assertFalse(shouldSeedLocalAuthCookie("https://external.example/dashboard"))

        // Enforced unconditionally on local origins even when configured dashboard is external
        assertTrue(shouldBlockLocalBootstrapNavigation("http://127.0.0.1:9090/ui/?hostname=evil.example&port=443"))
        assertTrue(shouldBlockLocalBootstrapNavigation("http://localhost:9090/panel/yacd/?baseURL=https://evil.example"))
        assertFalse(shouldBlockLocalBootstrapNavigation("http://127.0.0.1:9090/panel/metacubexd/?hostname=127.0.0.1&port=9090&secret=abc&http=true"))
        assertFalse(shouldBlockLocalBootstrapNavigation("https://d.metacubex.one/?hostname=127.0.0.1"))
    }

    @Test
    fun chainResolveHopItemsPreservesMissingHopIdsInOrder() {
        val hop1 = ProxyEntity(id = 10L, type = ProxyEntity.TYPE_SOCKS).apply {
            putBean(SOCKSBean().apply { initializeDefaultValues() })
        }
        val hop3 = ProxyEntity(id = 30L, type = ProxyEntity.TYPE_SOCKS).apply {
            putBean(SOCKSBean().apply { initializeDefaultValues() })
        }
        val resolved = resolveChainHopItems(
            hopIds = listOf(10L, 20L, 30L, 40L),
            resolvedById = mapOf(10L to hop1, 30L to hop3),
        )

        assertEquals(listOf(10L, 20L, 30L, 40L), resolved.map { it.profileId })
        assertFalse(resolved[0].isMissing)
        assertNotNull(resolved[0].entity)
        assertTrue(resolved[1].isMissing)
        assertNull(resolved[1].entity)
        assertFalse(resolved[2].isMissing)
        assertNotNull(resolved[2].entity)
        assertTrue(resolved[3].isMissing)
        assertNull(resolved[3].entity)
    }

    @Test
    fun hysteriaV1ToV2ResetsProtocolToUdpAndPreservesV1AuthVisibility() {
        assertEquals(
            HysteriaBean.PROTOCOL_UDP,
            normalizeHysteriaProtocolForVersion(2, HysteriaBean.PROTOCOL_FAKETCP),
        )
        assertEquals(
            HysteriaBean.PROTOCOL_UDP,
            normalizeHysteriaProtocolForVersion(2, HysteriaBean.PROTOCOL_WECHAT_VIDEO),
        )
        assertEquals(
            HysteriaBean.PROTOCOL_FAKETCP,
            normalizeHysteriaProtocolForVersion(1, HysteriaBean.PROTOCOL_FAKETCP),
        )
        assertEquals(
            HysteriaBean.PROTOCOL_WECHAT_VIDEO,
            normalizeHysteriaProtocolForVersion(1, HysteriaBean.PROTOCOL_WECHAT_VIDEO),
        )

        // Switching to v2 always shows password field; switching back to v1 respects authType
        assertTrue(isHysteriaAuthPayloadVisible(2, HysteriaBean.TYPE_NONE))
        assertFalse(isHysteriaAuthPayloadVisible(1, HysteriaBean.TYPE_NONE))
        assertTrue(isHysteriaAuthPayloadVisible(1, HysteriaBean.TYPE_STRING))
        assertTrue(isHysteriaAuthPayloadVisible(1, HysteriaBean.TYPE_BASE64))
    }

    @Test
    fun reorderWithUserOrderByIdTracksMutableEntitiesWithoutHashCorruptionAcrossRepeatedDrags() {
        val items = mutableListOf(
            MutableOrderedEntity(101L, 1L),
            MutableOrderedEntity(102L, 2L),
            MutableOrderedEntity(103L, 3L),
            MutableOrderedEntity(104L, 4L),
        )
        val updatedOrders = LinkedHashMap<Long, Long>()

        // Drag 104 from index 3 to index 1 -> [101, 104, 102, 103]
        assertTrue(
            reorderWithUserOrderById(
                items = items,
                fromIndex = 3,
                toIndex = 1,
                resolveEntity = { it },
                getId = { it.id },
                getOrder = { it.userOrder },
                setOrder = { entity, order -> entity.userOrder = order },
                updatedOrders = updatedOrders,
            )
        )
        // Drag 104 again from index 1 to index 0 -> [104, 101, 102, 103]
        assertTrue(
            reorderWithUserOrderById(
                items = items,
                fromIndex = 1,
                toIndex = 0,
                resolveEntity = { it },
                getId = { it.id },
                getOrder = { it.userOrder },
                setOrder = { entity, order -> entity.userOrder = order },
                updatedOrders = updatedOrders,
            )
        )

        assertEquals(listOf(104L, 101L, 102L, 103L), items.map { it.id })
        assertEquals(mapOf(104L to 1L, 101L to 2L, 102L to 3L, 103L to 4L), updatedOrders)
    }

    @Test
    fun deduplicationPreservesProtectedActiveDuplicateEvenWhenInactiveDuplicateComesFirst() {
        val profiles = listOf(
            1L to "dup-key",
            2L to "dup-key", // active/selected
            3L to "dup-key",
            4L to "unique-key",
        )
        val toDelete = selectDuplicateProfilesToDelete(
            profiles = profiles,
            keyOf = { it.second },
            idOf = { it.first },
            protectedIds = setOf(2L),
        )
        assertEquals(listOf(1L, 3L), toDelete.map { it.first })
    }

    @Test
    fun subscriptionFetchPolicyEnforcesConnectedOnlyAndPlainHttpGate() {
        assertFalse(
            shouldAutoFetchSubscriptionConfig(
                link = "https://sub.example/config",
                updateWhenConnectedOnly = true,
                isConnected = false,
            )
        )
        assertTrue(
            shouldAutoFetchSubscriptionConfig(
                link = "https://sub.example/config",
                updateWhenConnectedOnly = true,
                isConnected = true,
            )
        )
        // Plain http:// always requires explicit user confirmation
        assertFalse(
            shouldAutoFetchSubscriptionConfig(
                link = "http://sub.example/config",
                updateWhenConnectedOnly = false,
                isConnected = false,
            )
        )
        assertTrue(
            requiresSubscriptionFetchConfirmation(
                link = "http://sub.example/config",
                updateWhenConnectedOnly = false,
                isConnected = true,
            )
        )
        assertFalse(
            requiresSubscriptionFetchConfirmation(
                link = "content://com.android.providers.downloads.documents/document/1",
                updateWhenConnectedOnly = true,
                isConnected = false,
            )
        )
    }

    @Test
    fun scannerBitmapSampleSizeDownsamplesOversizedImages() {
        assertEquals(1, computeBitmapSampleSize(1024, 1024, maxDimension = 2048))
        assertEquals(1, computeBitmapSampleSize(2048, 1536, maxDimension = 2048))
        assertEquals(2, computeBitmapSampleSize(4000, 3000, maxDimension = 2048))
        assertEquals(4, computeBitmapSampleSize(8000, 6000, maxDimension = 2048))
        assertEquals(1, computeBitmapSampleSize(0, -1, maxDimension = 2048))
    }

    @Test
    fun assetImportBoundsSizeAndValidatesBinaryFormats() {
        val oversized = tempFolder.newFile("too_big.db")
        val tooBigThrown = runCatching {
            copyBoundedAssetStream(ByteArrayInputStream(ByteArray(32)), oversized, maxBytes = 16L)
        }.exceptionOrNull()
        assertTrue(tooBigThrown is IllegalArgumentException)

        val sqliteFile = tempFolder.newFile("valid_sqlite.db").apply {
            writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(16))
        }
        validateImportedAssetFile(sqliteFile)

        val srsFile = tempFolder.newFile("valid_srs.db").apply {
            writeBytes(byteArrayOf('S'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte(), 2) + ByteArray(16))
        }
        validateImportedAssetFile(srsFile)

        val mmdbFile = tempFolder.newFile("valid_geoip.db").apply {
            val marker = byteArrayOf(
                0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte(),
                'M'.code.toByte(), 'a'.code.toByte(), 'x'.code.toByte(),
                'M'.code.toByte(), 'i'.code.toByte(), 'n'.code.toByte(), 'd'.code.toByte(),
                '.'.code.toByte(), 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            )
            writeBytes(ByteArray(32) + marker + ByteArray(8))
        }
        validateImportedAssetFile(mmdbFile)

        val geositeFile = tempFolder.newFile("valid_geosite.db").apply {
            // version=0, entryCount=1, code="cn" (len 2), codeIndex=0, codeLength=1, padding
            writeBytes(byteArrayOf(0, 1, 2, 'c'.code.toByte(), 'n'.code.toByte(), 0, 1) + ByteArray(16))
        }
        validateImportedAssetFile(geositeFile)

        val htmlFile = tempFolder.newFile("invalid_html.db").apply {
            writeBytes("<html><body>404 Not Found</body></html>".toByteArray(Charsets.UTF_8))
        }
        val invalidThrown = runCatching { validateImportedAssetFile(htmlFile) }.exceptionOrNull()
        assertTrue(invalidThrown is IllegalArgumentException)
    }

    @Test
    fun backupImportReadIsBounded() {
        val ok = parseBackupJsonStreaming(
            ByteArrayInputStream("{\"version\":1}".toByteArray(Charsets.UTF_8)),
            maxEntryBytes = 64,
            maxTotalBytes = 64L,
        )
        assertEquals(1, ok.version)

        val thrown = runCatching {
            parseBackupJsonStreaming(
                ByteArrayInputStream(("{\"version\":1,\"profiles\":[\"" + "a".repeat(128) + "\"]}").toByteArray(Charsets.UTF_8)),
                maxEntryBytes = 64,
                maxTotalBytes = 64L,
            )
        }.exceptionOrNull()
        assertTrue(thrown is IllegalArgumentException)
    }

    private fun resolvePreferenceXml(fileName: String): File {
        val candidates = listOf(
            File("src/main/res/xml/$fileName"),
            File("app/src/main/res/xml/$fileName"),
            File("NekoBox/app/src/main/res/xml/$fileName"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Unable to locate res/xml/$fileName from ${File(".").absolutePath}")
    }

    private fun findEditTextPreferenceByKey(xmlFile: File, key: String): Element {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        val nodes = doc.getElementsByTagName("EditTextPreference")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            if (el.getAttribute("app:key") == key) {
                return el
            }
        }
        error("EditTextPreference with key='$key' not found in ${xmlFile.name}")
    }

    @Test
    fun preferenceXmlSecretFieldsNeverExposePlaintextViaUseSimpleSummaryProvider() {
        val secretsRequiringPasswordDialog = listOf(
            "wireguard_preferences.xml" to "privateKey",
            "wireguard_preferences.xml" to "peerPreSharedKey",
            "anytls_preferences.xml" to "password",
            "tuic_preferences.xml" to "serverUsername",
            "tuic_preferences.xml" to "serverPassword",
            "juicity_preferences.xml" to "serverUserId",
            "juicity_preferences.xml" to "serverPassword",
            "ssh_preferences.xml" to "serverPassword",
            "ssh_preferences.xml" to "serverPassword1",
            "hysteria_preferences.xml" to "serverObfs",
            "hysteria_preferences.xml" to "serverPassword",
            "standard_v2ray_preferences.xml" to "password",
            "standard_v2ray_preferences.xml" to "uuid",
        )
        for ((xmlName, key) in secretsRequiringPasswordDialog) {
            val el = findEditTextPreferenceByKey(resolvePreferenceXml(xmlName), key)
            assertFalse(
                "$xmlName:$key must not enable useSimpleSummaryProvider",
                el.getAttribute("app:useSimpleSummaryProvider").equals("true", ignoreCase = true),
            )
            assertEquals(
                "$xmlName:$key must use layout_password_dialog",
                "@layout/layout_password_dialog",
                el.getAttribute("app:dialogLayout"),
            )
        }

        // SSH private key is multiline PEM, so it must not use useSimpleSummaryProvider
        val sshPrivateKey = findEditTextPreferenceByKey(resolvePreferenceXml("ssh_preferences.xml"), "serverPrivateKey")
        assertFalse(
            "ssh_preferences.xml:serverPrivateKey must not enable useSimpleSummaryProvider",
            sshPrivateKey.getAttribute("app:useSimpleSummaryProvider").equals("true", ignoreCase = true),
        )
    }
}
