package io.nekohasekai.sagernet.group

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class SubscriptionCommitBoundaryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun cancellingAfterCommitCannotRollBackOnlyTheFile() = runBlocking {
        for (localEdit in listOf(false, true)) {
            val store = SubscriptionConfigFileStore(temp.newFolder())
            val coordinator = SubscriptionCommitCoordinator()
            store.save(1L, "old", "remote")
            var committed = "old"
            val task = launch {
                val caller = coroutineContext.job
                val transaction: suspend (() -> Unit) -> Unit = { commitDisk ->
                    // Model Room's separate transaction dispatcher. Cancellation happens
                    // after durable success but before dispatch back to the requesting job.
                    withContext(Dispatchers.IO) {
                        commitDisk()
                        committed = "new"
                        caller.cancel()
                    }
                }
                if (localEdit) {
                    coordinator.commitLocalEditAtomically(store, 1L, "new", commitRoomAndDisk = transaction)
                } else {
                    coordinator.commitRefreshAtomically(
                        store, 1L, store.snapshotToken(1L), "new", "remote",
                        commitRoomAndDisk = transaction,
                    )
                }
            }
            task.join()
            assertTrue(task.isCancelled)
            assertEquals("new", committed)
            assertEquals(committed, store.read(1L)?.content)
            assertEquals(2L, store.read(1L)?.revision)
            assertEquals(localEdit, store.isLocalEdit(1L))
            assertFalse(coordinator.groupCommitMutex(1L).isLocked)
        }
    }

    @Test
    fun aRejectedTransactionStillRestoresThePreviousFile() = runBlocking {
        val store = SubscriptionConfigFileStore(temp.newFolder())
        store.save(1L, "old", "remote")
        val original = store.read(1L)
        val failure = runCatching {
            SubscriptionCommitCoordinator().commitLocalEditAtomically<Unit>(store, 1L, "new") { commitDisk ->
                commitDisk()
                throw IOException("commit rejected")
            }
        }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertEquals(original, store.read(1L))
    }

    @Test
    fun outdatedEditorDoesNotPublishOverRefresh() = runBlocking {
        val store = SubscriptionConfigFileStore(temp.newFolder())
        store.save(1L, "first", "agent")
        val first = store.snapshotToken(1L)
        store.save(1L, "second", "agent")
        val coordinator = SubscriptionCommitCoordinator()
        val failed = runCatching {
            coordinator.commitLocalEditAtomically(store, 1L, "draft", first.revision to first.updatedAtMs) {
                it()
            }
        }
        assertTrue(failed.exceptionOrNull() is IllegalStateException)
        assertEquals("second", store.read(1L)?.content)
        val second = store.snapshotToken(1L)
        coordinator.commitLocalEditAtomically(store, 1L, "edited", second.revision to second.updatedAtMs) { it() }
        assertEquals("edited", store.read(1L)?.content)
    }

    @Test
    fun changingSourceKeepsLocalEditsUntilTheGroupWriteSucceeds() {
        val store = SubscriptionConfigFileStore(temp.newFolder())
        store.save(1L, "draft", SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT)
        val draft = store.read(1L)
        val failure = runCatching { store.commitSourceChange(1L) { throw IOException("write rejected") } }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertEquals(draft, store.read(1L))
        assertTrue(store.isLocalEdit(1L))
        store.commitSourceChange(1L) { assertEquals(draft, store.read(1L)) }
        assertNull(store.read(1L))
        assertFalse(store.isLocalEdit(1L))
    }
}
