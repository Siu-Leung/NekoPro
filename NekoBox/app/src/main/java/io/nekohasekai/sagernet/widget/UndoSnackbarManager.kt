package io.nekohasekai.sagernet.widget

import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ui.ThemedActivity

/**
 * @param activity ThemedActivity.
 * //@param view The view to find a parent from.
 * @param undo Callback for undoing removals.
 * @param commit Callback for committing removals.
 * @tparam T Item type.
 */
class UndoSnackbarManager<in T> internal constructor(
    private val callback: Interface<T>,
    private val presentSnackbar: (
        count: Int,
        onUndo: () -> Unit,
        onDismissedWithoutUndo: () -> Unit,
    ) -> (() -> Unit),
) {

    constructor(
        activity: ThemedActivity,
        callback: Interface<T>,
    ) : this(
        callback = callback,
        presentSnackbar = { count, onUndo, onDismissedWithoutUndo ->
            val snackbar = activity.snackbar(
                activity.resources.getQuantityString(R.plurals.removed, count, count)
            )
            val dismissCb = object : Snackbar.Callback() {
                override fun onDismissed(transientBottomBar: Snackbar?, event: Int) {
                    if (event != DISMISS_EVENT_ACTION) {
                        onDismissedWithoutUndo()
                    }
                }
            }
            snackbar.addCallback(dismissCb)
            snackbar.setAction(R.string.undo) { onUndo() }
            snackbar.show()
            val dismiss: () -> Unit = {
                snackbar.removeCallback(dismissCb)
                snackbar.dismiss()
            }
            dismiss
        },
    )

    interface Interface<in T> {
        fun undo(actions: List<Pair<Int, T>>)
        fun commit(actions: List<Pair<Int, T>>)
    }

    private val recycleBin = ArrayList<Pair<Int, T>>()
    private var activeToken = 0L
    private var dismissCurrent: (() -> Unit)? = null

    fun remove(items: Collection<Pair<Int, T>>) {
        if (items.isEmpty()) return
        recycleBin.addAll(items)
        val count = recycleBin.size
        val token = ++activeToken
        dismissCurrent = presentSnackbar(
            count,
            {
                if (activeToken != token) return@presentSnackbar
                activeToken++
                dismissCurrent = null
                if (recycleBin.isNotEmpty()) {
                    val toUndo = recycleBin.reversed()
                    recycleBin.clear()
                    callback.undo(toUndo)
                }
            },
            {
                if (activeToken != token) return@presentSnackbar
                activeToken++
                dismissCurrent = null
                if (recycleBin.isNotEmpty()) {
                    val pending = ArrayList(recycleBin)
                    recycleBin.clear()
                    callback.commit(pending)
                }
            },
        )
    }

    fun remove(vararg items: Pair<Int, T>) = remove(items.toList())

    /**
     * Synchronously commits and clears any pending removals before dismissing the Snackbar,
     * preventing async drops during teardown or races with subsequent mutations/imports.
     */
    fun flush() {
        activeToken++
        val dismiss = dismissCurrent
        dismissCurrent = null
        if (recycleBin.isNotEmpty()) {
            val pending = ArrayList(recycleBin)
            recycleBin.clear()
            callback.commit(pending)
        }
        dismiss?.invoke()
    }
}
