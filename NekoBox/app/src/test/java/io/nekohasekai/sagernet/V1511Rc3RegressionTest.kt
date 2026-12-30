package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.bg.PortInUseDiagnostic
import io.nekohasekai.sagernet.bg.findMissingChainProxyCause
import io.nekohasekai.sagernet.bg.parsePortInUseDiagnostic
import io.nekohasekai.sagernet.database.ChainProxySnapshotStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.MissingChainProxyException
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.resolveChainHops
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.group.extractCanonicalRegionSlotKey
import io.nekohasekai.sagernet.group.isSubscriptionBannerTitle
import io.nekohasekai.sagernet.group.normalizeSubscriptionStemKey
import io.nekohasekai.sagernet.group.reconcileSubscriptionProxies
import io.nekohasekai.sagernet.ui.BackupFragment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V1511Rc3RegressionTest {

    private fun socksEntity(
        id: Long,
        name: String,
        host: String,
        port: Int = 443,
        customOutboundJson: String = "",
    ): ProxyEntity = ProxyEntity(id = id, groupId = 7L, type = ProxyEntity.TYPE_SOCKS).apply {
        putBean(
            SOCKSBean().apply {
                this.name = name
                serverAddress = host
                serverPort = port
                this.customOutboundJson = customOutboundJson
                initializeDefaultValues()
            }
        )
    }

    private fun socksBean(name: String, host: String, port: Int = 443): SOCKSBean =
        SOCKSBean().apply {
            this.name = name
            serverAddress = host
            serverPort = port
            initializeDefaultValues()
        }

    private fun hy2Bean(name: String, host: String, port: String = "443"): HysteriaBean =
        HysteriaBean().apply {
            this.name = name
            protocolVersion = 2
            serverAddress = host
            serverPorts = port
            initializeDefaultValues()
        }

    @Test
    fun slotHelpersMatchCanonicalRegionAndExcludeSpecialOrBannerNodes() {
        assertEquals("hk#1", extractCanonicalRegionSlotKey("🇭🇰 HK01-S1 0.20x"))
        assertEquals("hk#3", extractCanonicalRegionSlotKey("🇭🇰 HK03-GTM"))
        assertEquals("hk#3", extractCanonicalRegionSlotKey("香港 03 | IEPL"))
        assertEquals("sg#2", extractCanonicalRegionSlotKey("🇸🇬 SG-02 BGP"))
        assertEquals("hk#3:v6", extractCanonicalRegionSlotKey("🇭🇰 HK03-GTM IPv6"))

        // Non-slot titles must NOT produce slot keys.
        assertNull(extractCanonicalRegionSlotKey("🇭🇰 HK-TEST1"))
        assertNull(extractCanonicalRegionSlotKey("ZT-SG"))
        assertNull(extractCanonicalRegionSlotKey("ZT-SG-v6"))
        assertNull(extractCanonicalRegionSlotKey("🇦🇺 AU-TEST"))
        assertNull(extractCanonicalRegionSlotKey("剩余流量：88.5 GB"))
        assertTrue(isSubscriptionBannerTitle("套餐到期：2027-01-01"))
        assertNull(normalizeSubscriptionStemKey("剩余流量：88.5 GB"))

        // Normalized stem strips flag & rate multiplier cleanly.
        assertEquals(
            normalizeSubscriptionStemKey("🇭🇰 HK01-S1 0.20x"),
            normalizeSubscriptionStemKey("🇭🇰 HK01-S1 1.0x"),
        )
    }

    @Test
    fun reconcileSubscriptionPreservesFrontProxyIdAcrossRenameAndEntryRotation() {
        val exists = listOf(
            socksEntity(id = 1154L, name = "🇭🇰 HK03-S1 1.0x", host = "hk3-old.example.com").apply {
                status = 1
                ping = 28
                exitIp = "198.51.100.3"
            },
            socksEntity(id = 1155L, name = "🇭🇰 HK-TEST1", host = "hk-test-old.example.com"),
            socksEntity(id = 1156L, name = "ZT-SG-v6", host = "sg6-old.example.com"),
            socksEntity(id = 1157L, name = "剩余流量：88.5 GB", host = "banner-old.example.com"),
            socksEntity(id = 1158L, name = "🇭🇰 HK01-S1 0.20x", host = "hk1-old.example.com"),
        )
        val incoming = listOf(
            socksBean(name = "🇭🇰 HK03-GTM", host = "hk3-new.example.com"),
            socksBean(name = "🇭🇰 HK01-S1 1.0x", host = "hk1-new.example.com"),
            socksBean(name = "剩余流量：12.0 GB", host = "banner-new.example.com"),
            socksBean(name = "🇦🇺 AU-TEST", host = "au-test.example.com"),
        )

        val diff = reconcileSubscriptionProxies(groupId = 7L, exists = exists, proxies = incoming)
        val updatedById = diff.toUpdate.associateBy { it.id }

        // Pass 3B matched HK03-S1 -> HK03-GTM and preserved #1154 while clearing stale ping/IP.
        val hk03 = updatedById[1154L]
        assertNotNull(hk03)
        assertEquals("🇭🇰 HK03-GTM", hk03!!.requireBean().name)
        assertEquals("hk3-new.example.com", hk03.requireBean().serverAddress)
        assertEquals(0, hk03.status)
        assertEquals(0, hk03.ping)
        assertEquals("", hk03.exitIp)

        // Pass 3A matched HK01-S1 0.20x -> HK01-S1 1.0x and preserved #1158.
        val hk01 = updatedById[1158L]
        assertNotNull(hk01)
        assertEquals("🇭🇰 HK01-S1 1.0x", hk01!!.requireBean().name)

        // Banner and unmatched special nodes are not falsely slot-matched.
        val deletedIds = diff.toDelete.map { it.id }.toSet()
        assertEquals(setOf(1155L, 1156L, 1157L), deletedIds)
    }

    @Test
    fun reconcileSubscriptionRefusesAmbiguousSlotsAndStripsCustomJsonOnProtocolSwap() {
        val ambiguousExists = listOf(
            socksEntity(id = 201L, name = "🇭🇰 HK03-A", host = "a.example.com"),
            socksEntity(id = 202L, name = "🇭🇰 HK03-B", host = "b.example.com"),
        )
        val ambiguousIncoming = listOf(
            socksBean(name = "🇭🇰 HK03-X", host = "x.example.com"),
            socksBean(name = "🇭🇰 HK03-Y", host = "y.example.com"),
        )
        val ambiguousDiff = reconcileSubscriptionProxies(groupId = 7L, exists = ambiguousExists, proxies = ambiguousIncoming)
        assertTrue(ambiguousDiff.toUpdate.isEmpty())
        assertEquals(2, ambiguousDiff.toDelete.size)
        assertEquals(2, ambiguousDiff.toAdd.size)

        // Protocol swap on Pass 3 match drops incompatible customOutboundJson.
        val customJson = """{"tcp_fast_open":true}"""
        val swapExists = listOf(
            socksEntity(id = 301L, name = "🇭🇰 HK04-S1", host = "old4.example.com", customOutboundJson = customJson),
            socksEntity(id = 302L, name = "🇭🇰 HK05-S1", host = "old5.example.com", customOutboundJson = customJson),
        )
        val swapIncoming = listOf(
            hy2Bean(name = "🇭🇰 HK04-GTM", host = "new4.example.com"),
            socksBean(name = "🇭🇰 HK05-GTM", host = "new5.example.com"),
        )
        val swapDiff = reconcileSubscriptionProxies(groupId = 7L, exists = swapExists, proxies = swapIncoming)
        val updatedById = swapDiff.toUpdate.associateBy { it.id }
        assertEquals("", updatedById[301L]!!.requireBean().customOutboundJson)
        assertEquals(customJson, updatedById[302L]!!.requireBean().customOutboundJson)
    }

    @Test
    fun parsePortInUseDiagnosticClassifiesMixedClashAndGenericErrors() {
        val mixed0 = parsePortInUseDiagnostic(
            "start inbound: start inbound/mixed[mixed-in]: listen tcp4 0.0.0.0:7890: bind: address already in use",
            defaultMixedPort = 7890,
        )
        assertEquals(PortInUseDiagnostic(PortInUseDiagnostic.Kind.MIXED, "7890"), mixed0)

        val mixedLoopback = parsePortInUseDiagnostic(
            "start inbound: start inbound/mixed[mixed-in]: listen tcp 127.0.0.1:7890: bind: address already in use",
            defaultMixedPort = 7890,
        )
        assertEquals(PortInUseDiagnostic(PortInUseDiagnostic.Kind.MIXED, "7890"), mixedLoopback)

        val clash = parsePortInUseDiagnostic(
            "start clash api server: listen tcp 127.0.0.1:9090: bind: address already in use",
            defaultMixedPort = 7890,
        )
        assertEquals(PortInUseDiagnostic(PortInUseDiagnostic.Kind.CLASH_API, "9090"), clash)

        val generic = parsePortInUseDiagnostic(
            "listen udp :1053: bind: EADDRINUSE",
            defaultMixedPort = 7890,
        )
        assertEquals(PortInUseDiagnostic(PortInUseDiagnostic.Kind.GENERIC, "1053"), generic)

        assertNull(parsePortInUseDiagnostic("connection reset by peer", defaultMixedPort = 7890))
    }

    @Test
    fun missingChainProxyExceptionPreservesMetadataAndBackupExcludesSnapshotKeys() {
        val root = socksEntity(id = 2536L, name = "🇺🇸 US EasyLink", host = "us.example.com")
        val err = runCatching {
            resolveChainHops(
                root = root,
                lookupEntities = { emptyMap() },
                frontProxyId = 1154L,
                ownerGroupName = "Landing Group",
                onWarning = {},
            )
        }.exceptionOrNull()

        assertTrue(err is MissingChainProxyException)
        val wrapped = RuntimeException("outer", err)
        val cause = findMissingChainProxyCause(wrapped)
        assertNotNull(cause)
        assertEquals(MissingChainProxyException.Kind.GROUP_FRONT, cause!!.kind)
        assertEquals(1154L, cause.missingProxyId)
        assertEquals(7L, cause.ownerGroupId)
        assertEquals("Landing Group", cause.ownerDisplayName)
        assertTrue(cause.message!!.contains("frontProxy #1154"))

        assertTrue(BackupFragment.isExcludedBackupSettingKey("${ChainProxySnapshotStore.KEY_PREFIX}1154", allowCustomJson = false))
        assertTrue(BackupFragment.isExcludedBackupSettingKey("${ChainProxySnapshotStore.KEY_PREFIX}1154", allowCustomJson = true))
        assertFalse(BackupFragment.isExcludedBackupSettingKey(Key.MIXED_PORT))
    }
}
