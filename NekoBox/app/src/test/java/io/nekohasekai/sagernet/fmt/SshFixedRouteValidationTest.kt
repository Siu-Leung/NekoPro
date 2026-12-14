package io.nekohasekai.sagernet.fmt

import io.nekohasekai.sagernet.fmt.ssh.MissingSshHostKeyException
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.ssh.buildSingBoxOutboundSSHBean
import org.junit.Assert.*
import org.junit.Test

class SshFixedRouteValidationTest {
    private fun passwordProfile(key: String) = SSHBean().apply {
        initializeDefaultValues()
        authType = SSHBean.AUTH_TYPE_PASSWORD
        password = "synthetic"
        publicKey = key
    }

    @Test
    fun fixedRuleStopsWhenHostKeyIsMissing() {
        val missing = passwordProfile("")
        var skipped = false
        val error = runCatching {
            buildRuleTargetOrNull({
                buildSingBoxOutboundSSHBean(missing)
                "fixed"
            }) { skipped = true }
        }.exceptionOrNull()
        assertTrue(error is MissingSshHostKeyException)
        assertFalse(skipped)
    }

    @Test
    fun unselectedOptionalProfileDoesNotStopOtherProfiles() {
        val built = mutableListOf<Long>()
        val omitted = mutableListOf<Long>()
        buildSelectorMembersSafely(
            orderedMembers = listOf(1L, 2L),
            selectedProxyId = 1L,
            idOf = { it },
            isFullConfig = { false },
            buildMember = { id ->
                if (id == 2L) buildSingBoxOutboundSSHBean(passwordProfile(""))
                id.toString()
            },
            onMemberBuilt = { id, _ -> built.add(id) },
            onNonSelectedFailure = { id, error ->
                assertTrue(error is MissingSshHostKeyException)
                omitted.add(id)
            },
        )
        assertEquals(listOf(1L), built)
        assertEquals(listOf(2L), omitted)
    }

    @Test
    fun populatedHostKeyStillBuildsFixedProfile() {
        val tag = buildRuleTargetOrNull({
            assertEquals(listOf("synthetic-public-key"),
                buildSingBoxOutboundSSHBean(passwordProfile("synthetic-public-key")).host_key)
            "fixed"
        }) { fail("valid configuration must not be skipped") }
        assertEquals("fixed", tag)
    }
}
