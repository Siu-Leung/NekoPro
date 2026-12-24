package io.nekohasekai.sagernet.ui

import io.nekohasekai.sagernet.Key

/** No service side effects on invalid input; do not apply a plan if the service fails to stop. */
internal suspend fun <T> runBackupRestore(prepare: () -> T, stop: suspend () -> Unit, apply: suspend (T) -> Unit) {
    val plan = prepare()
    stop()
    apply(plan)
}

internal fun requireBackupServiceMode(mode: String?) {
    require(mode == Key.MODE_VPN || mode == Key.MODE_PROXY) { "Unsupported service mode in backup settings" }
}

// Room auto-generates IDs for zero (legacy imports); only duplicate explicit primary keys are rejected here.
internal fun validBackupRuleIds(ids: List<Long>): Boolean {
    val seen = HashSet<Long>(ids.size)
    return ids.all { it == 0L || seen.add(it) }
}
