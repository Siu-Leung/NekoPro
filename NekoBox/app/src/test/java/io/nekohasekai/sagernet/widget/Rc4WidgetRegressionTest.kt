package io.nekohasekai.sagernet.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Rc4WidgetRegressionTest {

    @Test
    fun undoSnackbarManagerFlushCommitsSynchronouslyAndIsIdempotent() {
        val committed = mutableListOf<List<Pair<Int, String>>>()
        val undone = mutableListOf<List<Pair<Int, String>>>()
        var dismissCount = 0
        var lastOnDismissed: (() -> Unit)? = null

        val manager = UndoSnackbarManager(
            callback = object : UndoSnackbarManager.Interface<String> {
                override fun undo(actions: List<Pair<Int, String>>) {
                    undone.add(actions)
                }

                override fun commit(actions: List<Pair<Int, String>>) {
                    committed.add(actions)
                }
            },
            presentSnackbar = { _, _, onDismissed ->
                lastOnDismissed = onDismissed
                val dismiss: () -> Unit = {
                    dismissCount++
                    // Simulate Snackbar callback firing during/after dismiss
                    onDismissed()
                }
                dismiss
            },
        )

        manager.remove(2 to "item-a")
        assertTrue(committed.isEmpty())

        // flush() must commit synchronously BEFORE returning and ignore subsequent dismiss callback
        manager.flush()
        assertEquals(1, committed.size)
        assertEquals(listOf(2 to "item-a"), committed[0])
        assertEquals(1, dismissCount)

        // Calling flush() or stale dismiss again must NOT double-commit
        manager.flush()
        lastOnDismissed?.invoke()
        assertEquals(1, committed.size)
        assertTrue(undone.isEmpty())
    }

    @Test
    fun undoSnackbarManagerIgnoresSupersededSnackbarDismissAndReversesOnUndo() {
        val committed = mutableListOf<List<Pair<Int, String>>>()
        val undone = mutableListOf<List<Pair<Int, String>>>()
        val dismissCallbacks = mutableListOf<() -> Unit>()
        var latestUndo: (() -> Unit)? = null

        val manager = UndoSnackbarManager(
            callback = object : UndoSnackbarManager.Interface<String> {
                override fun undo(actions: List<Pair<Int, String>>) {
                    undone.add(actions)
                }

                override fun commit(actions: List<Pair<Int, String>>) {
                    committed.add(actions)
                }
            },
            presentSnackbar = { _, onUndo, onDismissed ->
                latestUndo = onUndo
                dismissCallbacks.add(onDismissed)
                val noopDismiss: () -> Unit = {}
                noopDismiss
            },
        )

        manager.remove(0 to "first")
        manager.remove(1 to "second")

        // First snackbar gets replaced (DISMISS_EVENT_CONSECUTIVE) -> must NOT commit
        dismissCallbacks[0].invoke()
        assertTrue(committed.isEmpty())

        // User taps Undo on second snackbar -> both items restored in reverse order
        latestUndo!!.invoke()
        assertEquals(1, undone.size)
        assertEquals(listOf(1 to "second", 0 to "first"), undone[0])
        assertTrue(committed.isEmpty())

        // Late dismiss on second snackbar or flush after undo -> no commit
        dismissCallbacks[1].invoke()
        manager.flush()
        assertTrue(committed.isEmpty())
    }

    @Test
    fun statsBarConnectionTestResultGatingRejectsStaleGenSpeedTestDisconnectOrProfileSwitch() {
        assertTrue(
            shouldApplyConnectionTestResult(
                expectedGen = 5L,
                currentGen = 5L,
                isSpeedTestActive = false,
                isConnected = true,
                testedProfileId = 42L,
                currentSelectedProfileId = 42L,
            )
        )
        // Stale generation
        assertFalse(
            shouldApplyConnectionTestResult(
                expectedGen = 5L,
                currentGen = 6L,
                isSpeedTestActive = false,
                isConnected = true,
                testedProfileId = 42L,
                currentSelectedProfileId = 42L,
            )
        )
        // SpeedTest active
        assertFalse(
            shouldApplyConnectionTestResult(
                expectedGen = 5L,
                currentGen = 5L,
                isSpeedTestActive = true,
                isConnected = true,
                testedProfileId = 42L,
                currentSelectedProfileId = 42L,
            )
        )
        // Disconnected before test completed
        assertFalse(
            shouldApplyConnectionTestResult(
                expectedGen = 5L,
                currentGen = 5L,
                isSpeedTestActive = false,
                isConnected = false,
                testedProfileId = 42L,
                currentSelectedProfileId = 42L,
            )
        )
        // Selected profile changed before test completed
        assertFalse(
            shouldApplyConnectionTestResult(
                expectedGen = 5L,
                currentGen = 5L,
                isSpeedTestActive = false,
                isConnected = true,
                testedProfileId = 42L,
                currentSelectedProfileId = 99L,
            )
        )
    }
}
