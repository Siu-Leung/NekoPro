package io.nekohasekai.sagernet.bg

import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class GuardedProcessOwnershipTest {
    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.add(block) }
        fun drain() { while (true) (queue.poll() ?: return).run() }
    }

    @Test fun closeBeforeFirstDispatchStillReapsOnce() {
        val queue = QueuedDispatcher()
        val parent = Job()
        var spawned = 0
        var reaped = 0
        CoroutineScope(queue + parent).startOwnedProcess({ ++spawned }) {
            try { yield(); awaitCancellation() } finally { reaped++ }
        }
        assertEquals(1, spawned)
        parent.cancel()
        queue.drain()
        assertTrue(parent.isCompleted)
        assertEquals(1, reaped)
    }

    @Test fun closingDuringSpawnKeepsThePoolOpenForCleanup() {
        val queue = QueuedDispatcher()
        val parent = Job()
        val scope = CoroutineScope(queue + parent)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reaped = AtomicBoolean()
        val starter = thread {
            scope.startOwnedProcess({
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }) {
                try { yield(); awaitCancellation() } finally { reaped.set(true) }
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            parent.cancel()
            assertFalse("join must still wait for the in-flight spawn", parent.isCompleted)
        } finally {
            release.countDown()
            starter.join(5000)
        }
        queue.drain()
        assertFalse(starter.isAlive)
        assertTrue(parent.isCompleted)
        assertTrue(reaped.get())
    }

    @Test fun alreadyClosedPoolDoesNotSpawn() {
        val parent = Job().apply { cancel() }
        var spawned = false
        CoroutineScope(QueuedDispatcher() + parent).startOwnedProcess({ spawned = true }) {
            error("closed pool must not supervise")
        }
        assertFalse(spawned)
    }

    @Test fun spawnFailureIsSynchronousAndDoesNotCancelOtherSupervisors() {
        val parent = Job()
        val scope = CoroutineScope(QueuedDispatcher() + parent)
        try {
            val failure = IOException("no such helper")
            val thrown = runCatching {
                scope.startOwnedProcess<Unit>({ throw failure }) { error("no process to supervise") }
            }.exceptionOrNull()
            assertSame(failure, thrown)
            assertTrue(parent.isActive)
            assertFalse(parent.children.any())
        } finally { parent.cancel() }
    }
}
