package io.nekohasekai.sagernet.ui

import io.nekohasekai.sagernet.Key
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BackupRestorePreflightTest {
    @Test fun unknownOrWrongTypeModeCannotStopRunningService() = runBlocking {
        for (mode in listOf("obsolete-private-value", "", null)) {
            val calls = mutableListOf<String>()
            val failure = runCatching {
                runBackupRestore(
                    prepare = { requireBackupServiceMode(mode) },
                    stop = { calls += "stop" },
                    apply = { calls += "write" },
                )
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertFalse(failure!!.message.orEmpty().contains("obsolete-private-value"))
            assertTrue(calls.isEmpty())
        }
    }

    @Test fun validModePreservedAndAppliedOnlyAfterStop() = runBlocking {
        for (mode in listOf(Key.MODE_VPN, Key.MODE_PROXY)) {
            val calls = mutableListOf<String>()
            runBackupRestore(
                prepare = { calls += "decode"; requireBackupServiceMode(mode); mode },
                stop = { calls += "stop" },
                apply = { calls += it },
            )
            assertEquals(listOf("decode", "stop", mode), calls)
        }
    }

    @Test fun partialRestoreWithFixedTargetsFailsBeforeStop() = runBlocking {
        val calls = mutableListOf<String>()
        val failure = runCatching {
            runBackupRestore(
                prepare = { check(checkBackupRuleTargets(setOf(4L), null) { listOf(4L) } == null) },
                stop = { calls += "stop" },
                apply = { calls += "write" },
            )
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(calls.isEmpty())
    }

    @Test fun stopFailureDoesNotApply() = runBlocking {
        var wrote = false
        val failed = runCatching {
            runBackupRestore(prepare = { Unit }, stop = { error("busy") }, apply = { wrote = true })
        }
        assertTrue(failed.isFailure)
        assertFalse(wrote)
    }

    @Test fun ruleRowsRejectDuplicateExplicitIdsButKeepLegacyAutoIds() {
        assertTrue(validBackupRuleIds(emptyList()))
        assertTrue(validBackupRuleIds(listOf(9L, 2L)))
        assertFalse(validBackupRuleIds(listOf(4L, 4L)))
        assertTrue(validBackupRuleIds(listOf(0L, 0L)))
        assertFalse(validBackupRuleIds(listOf(-4L, -4L)))
    }
}
