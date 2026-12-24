package io.nekohasekai.sagernet.bg

import kotlin.coroutines.cancellation.CancellationException

/** This checks only local structure. A valid shape does not guarantee native startup or connectivity. */
internal enum class SelectorTargetCheck { READY, MISSING, INVALID, UNREADABLE }

internal fun <T : Any> checkSelectorTarget(load: () -> T?, validate: (T) -> Unit): SelectorTargetCheck =
    try {
        val target = load()
        if (target == null) SelectorTargetCheck.MISSING else {
            validate(target)
            SelectorTargetCheck.READY
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: IllegalStateException) {
        SelectorTargetCheck.INVALID
    } catch (_: Exception) {
        SelectorTargetCheck.UNREADABLE
    }

/** Only the still-current owner may tear down A or repair the UI's eagerly saved B. */
internal suspend fun permitSelectorRestart(
    isCurrent: () -> Boolean,
    inspect: suspend () -> SelectorTargetCheck,
    keepActive: suspend (SelectorTargetCheck) -> Unit,
): Boolean {
    if (!isCurrent()) return false
    val result = try {
        inspect()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        // Opening/committing the read transaction can fail outside the target validator.
        SelectorTargetCheck.UNREADABLE
    }
    if (!isCurrent()) return false
    if (result == SelectorTargetCheck.READY) return true
    keepActive(result)
    return false
}

internal fun ownsStartOutcome(start: Long, generation: Long, activeState: Boolean): Boolean =
    start == generation && activeState

// Call inside a single PublicDatabase transaction: a later UI tap may already have saved C
// in the other process without its broadcast having arrived here yet.
internal fun repairRejectedSelection(requested: Long, active: Long, saved: Long, save: (Long) -> Unit): Boolean {
    if (saved != requested && saved != active) return false
    if (saved != active) save(active)
    return true
}
