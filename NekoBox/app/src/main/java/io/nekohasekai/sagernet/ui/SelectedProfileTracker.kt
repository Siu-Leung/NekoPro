package io.nekohasekai.sagernet.ui

/**
 * Thread-safe UI-process tracker for the last known selected profile ID.
 *
 * WHY: `:bg` writes `DataStore.selectedProxy = id` to the cross-process `PublicDatabase`
 * before broadcasting `ISagerNetServiceCallback.cbSelectorUpdate(id)`. Reading
 * `DataStore.selectedProxy` inside `MainActivity.cbSelectorUpdate(id)` therefore sees
 * the *new* `id` rather than the previous card's ID, leaving the old card highlighted.
 * Tracking the UI process's last rendered selection guarantees both the old and new
 * profile cards refresh cleanly on every selector update.
 */
internal class SelectedProfileTracker(initialId: Long = 0L) {

    private val lock = Any()
    private var lastSelectedId: Long = initialId

    val currentId: Long
        get() = synchronized(lock) { lastSelectedId }

    fun reset(profileId: Long) {
        synchronized(lock) {
            lastSelectedId = profileId
        }
    }

    fun seedIfUnset(profileId: Long) {
        if (profileId <= 0L) return
        synchronized(lock) {
            if (lastSelectedId <= 0L) {
                lastSelectedId = profileId
            }
        }
    }

    /**
     * Records [newId] as the active UI selection and returns the ordered list of distinct
     * positive profile IDs (`oldId` when different, followed by `newId`) whose cards must refresh.
     */
    fun onProfileSelected(newId: Long, fallbackOldId: Long = 0L): List<Long> {
        val oldId = synchronized(lock) {
            val prev = if (lastSelectedId > 0L) lastSelectedId else fallbackOldId
            lastSelectedId = newId
            prev
        }
        val toRefresh = ArrayList<Long>(2)
        if (oldId > 0L && oldId != newId) {
            toRefresh.add(oldId)
        }
        if (newId > 0L) {
            toRefresh.add(newId)
        }
        return toRefresh
    }
}

internal object UiSelectedProfileTracker {
    private val delegate = SelectedProfileTracker()

    val currentId: Long
        get() = delegate.currentId

    fun reset(profileId: Long) = delegate.reset(profileId)

    fun seedIfUnset(profileId: Long) = delegate.seedIfUnset(profileId)

    fun onProfileSelected(newId: Long, fallbackOldId: Long = 0L): List<Long> =
        delegate.onProfileSelected(newId, fallbackOldId)
}
