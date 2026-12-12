package io.nekohasekai.sagernet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackupRuleTargetsTest {
    @Test
    fun replacingProfilesMustNotRetargetAnExistingFixedRule() {
        assertEquals(BackupRuleIssue.PARTIAL, checkBackupRuleTargets(setOf(1L), null) { listOf(1L) })
        assertEquals(BackupRuleIssue.PARTIAL, checkBackupRuleTargets(emptySet(), null) { listOf(1L) })
    }

    @Test
    fun importingFixedRulesAloneCannotTrustLocalProfileIds() {
        assertEquals(BackupRuleIssue.PARTIAL, checkBackupRuleTargets(null, listOf(1L)) { error("unexpected") })
    }

    @Test
    fun importingBothUsesOnlyTheTargetsInTheBackup() {
        assertNull(checkBackupRuleTargets(setOf(1L), listOf(1L, 0L)) { error("unexpected") })
        assertNull(checkBackupRuleTargets(setOf(1L), emptyList()) { error("unexpected") })
        assertEquals(BackupRuleIssue.MISSING, checkBackupRuleTargets(setOf(2L), listOf(1L)) { error("unexpected") })
    }

    @Test
    fun settingsOnlyAndBuiltInTargetsRemainPortable() {
        val portable = listOf(0L, -1L, -2L)
        assertNull(checkBackupRuleTargets(null, null) { error("unexpected") })
        assertNull(checkBackupRuleTargets(null, portable) { error("unexpected") })
        assertNull(checkBackupRuleTargets(setOf(1L), null) { portable })
    }
}
