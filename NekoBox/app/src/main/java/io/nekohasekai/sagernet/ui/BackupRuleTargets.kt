package io.nekohasekai.sagernet.ui

internal enum class BackupRuleIssue { PARTIAL, MISSING }

/**
 * Positive rule targets are local profile IDs. An equal number on another installation
 * is not proof of identity. Include disabled rules: they can be re-enabled later.
 * Null means a section is not being restored; an empty list means explicitly clear it.
 */
internal fun checkBackupRuleTargets(
    restoredProfileIds: Set<Long>?,
    restoredTargets: List<Long>?,
    retainedTargets: () -> List<Long>,
): BackupRuleIssue? {
    if (restoredProfileIds == null && restoredTargets == null) return null
    val targets = restoredTargets ?: retainedTargets()
    for (target in targets) {
        if (target <= 0L) continue // Current selection, direct and block are not fixed profile IDs.
        if (restoredProfileIds == null || restoredTargets == null) return BackupRuleIssue.PARTIAL
        if (target !in restoredProfileIds) return BackupRuleIssue.MISSING
    }
    return null
}
