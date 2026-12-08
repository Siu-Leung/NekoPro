package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.widget.formatBinaryByteRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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
}
