package io.nekohasekai.sagernet.bg

import android.os.IBinder
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.aidl.ISagerNetServiceCallback
import io.nekohasekai.sagernet.bg.proto.SelectorTrafficTracker
import io.nekohasekai.sagernet.bg.proto.persistSettledTraffic
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.group.SubscriptionCommitCoordinator
import io.nekohasekai.sagernet.group.SubscriptionConfigFileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.matsuri.nb4a.utils.Util
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class V154CoreRuntimeRegressionTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private fun socksEntity(id: Long, groupId: Long = 1L, tx: Long = 0L, rx: Long = 0L): ProxyEntity =
        ProxyEntity(id = id, groupId = groupId, type = ProxyEntity.TYPE_SOCKS, tx = tx, rx = rx).apply {
            putBean(SOCKSBean().apply {
                name = "Node-$id"
                serverAddress = "10.0.0.$id"
                serverPort = 1080
                initializeDefaultValues()
            })
        }

    private fun fakeCallbackProxy(): ISagerNetServiceCallback =
        Proxy.newProxyInstance(
            ISagerNetServiceCallback::class.java.classLoader,
            arrayOf(ISagerNetServiceCallback::class.java),
        ) { _, method, _ ->
            when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                else -> null
            }
        } as ISagerNetServiceCallback

    private class FakeBinderState {
        val linkedRecipients = mutableListOf<IBinder.DeathRecipient>()
        val unlinkedRecipients = mutableListOf<IBinder.DeathRecipient>()

        val binder: IBinder = Proxy.newProxyInstance(
            IBinder::class.java.classLoader,
            arrayOf(IBinder::class.java),
        ) { _, method, args ->
            when (method.name) {
                "linkToDeath" -> {
                    linkedRecipients.add(args[0] as IBinder.DeathRecipient)
                    null
                }
                "unlinkToDeath" -> {
                    val recipient = args[0] as IBinder.DeathRecipient
                    unlinkedRecipients.add(recipient)
                    linkedRecipients.remove(recipient)
                }
                "isBinderAlive", "pingBinder" -> true
                "hashCode" -> System.identityHashCode(this)
                "equals" -> args[0] === this.binder
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as IBinder
    }

    private fun fakeService(
        onRegister: (ISagerNetServiceCallback?, Int) -> Unit = { _, _ -> },
    ): ISagerNetService =
        Proxy.newProxyInstance(
            ISagerNetService::class.java.classLoader,
            arrayOf(ISagerNetService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "registerCallback" -> {
                    onRegister(args[0] as? ISagerNetServiceCallback, args[1] as Int)
                    null
                }
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as ISagerNetService

    @Test
    fun twoHopProxyChainAccountsGlobalBytesOnceNotThreeTimes() {
        var nowMs = 1000L
        val counters = mutableMapOf<Pair<String, String>, Long>()
        fun addTraffic(tag: String, tx: Long, rx: Long) {
            counters[tag to "uplink"] = (counters[tag to "uplink"] ?: 0L) + tx
            counters[tag to "downlink"] = (counters[tag to "downlink"] ?: 0L) + rx
        }
        val queryStats: (String, String) -> Long = { tag, dir ->
            counters.remove(tag to dir) ?: 0L
        }

        val chain = socksEntity(10L, groupId = 1L)
        val hop1 = socksEntity(11L, groupId = 1L)
        val hop2 = socksEntity(12L, groupId = 1L)
        val trafficMap = linkedMapOf(
            "proxy" to listOf(chain, hop1, hop2),
        )

        val tracker = SelectorTrafficTracker(clockMs = { nowMs })
        tracker.ensureInitialized(
            trafficMap = trafficMap,
            selectorGroupId = -1L,
            activeProfileId = chain.id,
            queryStats = queryStats,
        )

        addTraffic("proxy", 100L, 100L)
        nowMs += 1000L
        val tick1 = tracker.sampleTick(includeProfileSnapshots = true)
        assertEquals(100L, tick1.mainTx)
        assertEquals(100L, tick1.mainRx)
        assertEquals(100L, tick1.mainTxRate)
        assertEquals(100L, tick1.mainRxRate)

        val byId = tick1.perProfileSnapshots.associateBy { it.id }
        assertEquals(100L, byId[10L]?.tx)
        assertEquals(100L, byId[10L]?.rx)
        assertEquals(100L, byId[11L]?.tx)
        assertEquals(100L, byId[11L]?.rx)
        assertEquals(100L, byId[12L]?.tx)
        assertEquals(100L, byId[12L]?.rx)

        addTraffic("proxy", 50L, 75L)
        nowMs += 1000L
        val tick2 = tracker.sampleTick(includeProfileSnapshots = true)
        assertEquals(150L, tick2.mainTx)
        assertEquals(175L, tick2.mainRx)
        assertEquals(50L, tick2.mainTxRate)
        assertEquals(75L, tick2.mainRxRate)
    }

    @Test
    fun selectorModeMetersAndPersistsRoutingRuleExtraProxies() = runBlocking {
        var nowMs = 1000L
        val counters = mutableMapOf<Pair<String, String>, Long>()
        fun addTraffic(tag: String, tx: Long, rx: Long) {
            counters[tag to "uplink"] = (counters[tag to "uplink"] ?: 0L) + tx
            counters[tag to "downlink"] = (counters[tag to "downlink"] ?: 0L) + rx
        }
        val queryStats: (String, String) -> Long = { tag, dir ->
            counters.remove(tag to dir) ?: 0L
        }

        val nodeA = socksEntity(10L, groupId = 1L)
        val nodeB = socksEntity(20L, groupId = 1L)
        val nodeC = socksEntity(25L, groupId = 1L) // in selector AND targeted by routing rule
        val extraRuleNode = socksEntity(30L, groupId = 2L) // routing-rule extraProxy outside selector
        val trafficMap = linkedMapOf(
            "Node-10" to listOf(nodeA),
            "Node-20" to listOf(nodeB),
            "Node-25" to listOf(nodeC),
            "route-30" to listOf(extraRuleNode),
        )
        // Only Node-10 and Node-20 are selector-only candidates; Node-25 and route-30 are rule targets.
        val selectorOnlyCandidates = setOf("Node-10", "Node-20")

        val tracker = SelectorTrafficTracker(clockMs = { nowMs })
        tracker.ensureInitialized(
            trafficMap = trafficMap,
            selectorGroupId = 1L,
            activeProfileId = 10L,
            queryStats = queryStats,
            selectorCandidateTags = selectorOnlyCandidates,
        )

        assertFalse(tracker.idMap[10L]!!.ignore)
        assertTrue(tracker.idMap[20L]!!.ignore)
        assertFalse(tracker.idMap[25L]!!.ignore)
        assertFalse(tracker.idMap[30L]!!.ignore)

        addTraffic("proxy", 200L, 300L)
        addTraffic("Node-25", 60L, 70L)
        addTraffic("route-30", 400L, 500L)
        nowMs += 1000L

        val tick1 = tracker.sampleTick(includeProfileSnapshots = true)
        assertEquals(660L, tick1.mainTx)
        assertEquals(870L, tick1.mainRx)
        val snap1 = tick1.perProfileSnapshots.associateBy { it.id }
        assertEquals(200L, snap1[10L]?.tx)
        assertEquals(300L, snap1[10L]?.rx)
        assertEquals(60L, snap1[25L]?.tx)
        assertEquals(70L, snap1[25L]?.rx)
        assertEquals(400L, snap1[30L]?.tx)
        assertEquals(500L, snap1[30L]?.rx)

        // Switching selector onto Node-25 then away to Node-20 must NOT ignore Node-25 (still a rule target)
        tracker.selectMain(25L, trafficMap, collectPersistence = true)
        tracker.selectMain(20L, trafficMap, collectPersistence = true)
        assertFalse(tracker.idMap[25L]!!.ignore)
        assertTrue(tracker.idMap[10L]!!.ignore)

        addTraffic("Node-25", 15L, 25L)
        addTraffic("route-30", 10L, 20L)
        nowMs += 1000L

        val persisted = mutableMapOf<Long, Pair<Long, Long>>()
        val result = persistSettledTraffic(
            tracker = tracker,
            stateLock = Any(),
            persistMutex = Mutex(),
            trafficMap = trafficMap,
            ensureInitialized = { true },
            updateTraffic = { id, tx, rx -> persisted[id] = tx to rx },
        )

        assertEquals(200L to 300L, persisted[10L])
        assertEquals(75L to 95L, persisted[25L])
        assertEquals(410L to 520L, persisted[30L])
        assertEquals(410L, result[30L]?.tx)
        assertEquals(520L, result[30L]?.rx)
    }

    @Test
    fun persistSettledTrafficDrainsTrailingBytesAndRespectsConcurrentClear() = runBlocking {
        var nowMs = 500L
        val counters = mutableMapOf<Pair<String, String>, Long>()
        val queryStats: (String, String) -> Long = { tag, dir ->
            counters.remove(tag to dir) ?: 0L
        }

        val nodeA = socksEntity(101L, groupId = 5L)
        val trafficMap = linkedMapOf("proxy" to listOf(nodeA))
        val tracker = SelectorTrafficTracker(clockMs = { nowMs })
        tracker.ensureInitialized(
            trafficMap = trafficMap,
            selectorGroupId = -1L,
            activeProfileId = 101L,
            queryStats = queryStats,
        )

        counters["proxy" to "uplink"] = 1234L
        counters["proxy" to "downlink"] = 5678L
        nowMs += 200L

        val persisted = mutableListOf<Triple<Long, Long, Long>>()
        val stateLock = Any()
        val persistMutex = Mutex()
        val settled = persistSettledTraffic(
            tracker = tracker,
            stateLock = stateLock,
            persistMutex = persistMutex,
            trafficMap = trafficMap,
            ensureInitialized = { true },
            updateTraffic = { id, tx, rx -> persisted.add(Triple(id, tx, rx)) },
        )
        assertEquals(listOf(Triple(101L, 1234L, 5678L)), persisted)
        assertEquals(1234L, settled[101L]?.tx)
        assertEquals(5678L, settled[101L]?.rx)
        assertEquals(1234L, nodeA.tx)
        assertEquals(5678L, nodeA.rx)

        // Clearing the group resets counters and increments clear generation
        counters["proxy" to "uplink"] = 999L
        tracker.clearGroupTraffic(5L, trafficMap)
        assertEquals(0L, nodeA.tx)
        assertEquals(0L, nodeA.rx)

        persisted.clear()
        persistSettledTraffic(
            tracker = tracker,
            stateLock = stateLock,
            persistMutex = persistMutex,
            trafficMap = trafficMap,
            ensureInitialized = { true },
            updateTraffic = { id, tx, rx -> persisted.add(Triple(id, tx, rx)) },
        )
        assertEquals(listOf(Triple(101L, 0L, 0L)), persisted)
    }

    @Test
    fun observerRetriesFailedBindingsWithoutLoopingAfterRecovery() = runBlocking {
        var calls = 0
        retryServiceBinding({ calls == 2 }, { calls++ }, { })
        assertEquals(2, calls)
        retryServiceBinding({ true }, { calls++ }, { })
        assertEquals(2, calls)
        retryServiceBinding({ false }, { calls++ }, { })
        assertEquals(5, calls)
    }

    @Test
    fun queuedDeathCannotClearReplacementService() {
        val queue = mutableListOf<() -> Unit>()
        val connection = SagerConnection(
            SagerConnection.CONNECTION_ID_OBSERVER, true, { null },
            { fakeCallbackProxy() }, { queue.add(it) },
        )
        val first = FakeBinderState()
        connection.onServiceConnectedInternal(first.binder, fakeService())
        first.linkedRecipients.single().binderDied()
        val replacement = fakeService()
        connection.onServiceConnectedInternal(FakeBinderState().binder, replacement)
        queue.single().invoke()
        assertSame(replacement, connection.service)
    }

    @Test
    fun sagerConnectionRestartBgInvokesCallbackOnRemoteErrorAndHandlesStaleBinderDeath() {
        val prevRestarting = SagerConnection.restartingApp
        try {
            SagerConnection.restartingApp = false

            // 1. CONNECTION_ID_RESTART_BG still notifies callback when registerCallback throws DeadObject-like error
            val restartConnected = AtomicReference<ISagerNetService?>()
            val restartConn = SagerConnection(
                connectionId = SagerConnection.CONNECTION_ID_RESTART_BG,
                listenForDeath = false,
                serviceResolver = { null },
                callbackFactory = { fakeCallbackProxy() },
                mainDispatcher = { block -> block() },
            )
            restartConn.attachCallbackForTest(object : SagerConnection.Callback {
                override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {}
                override fun onServiceConnected(service: ISagerNetService) {
                    restartConnected.set(service)
                }
            })
            val restartService = fakeService { _, _ -> throw IllegalStateException("DeadObjectException") }
            restartConn.onServiceConnectedInternal(
                binder = FakeBinderState().binder,
                service = restartService,
                isRemoteError = { it is IllegalStateException },
            )
            assertSame(restartService, restartConnected.get())
            assertNull(restartConn.service)

            // 2. Normal connection unlinks death recipient and skips callback on remote error
            val normalConnectedCount = AtomicInteger(0)
            val normalBinderDiedCount = AtomicInteger(0)
            val normalConn = SagerConnection(
                connectionId = SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND,
                listenForDeath = true,
                serviceResolver = { null },
                callbackFactory = { fakeCallbackProxy() },
                mainDispatcher = { block -> block() },
            )
            normalConn.attachCallbackForTest(object : SagerConnection.Callback {
                override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {}
                override fun onServiceConnected(service: ISagerNetService) {
                    normalConnectedCount.incrementAndGet()
                }
                override fun onBinderDied() {
                    normalBinderDiedCount.incrementAndGet()
                }
            })
            val failingBinder = FakeBinderState()
            normalConn.onServiceConnectedInternal(
                binder = failingBinder.binder,
                service = fakeService { _, _ -> throw IllegalStateException("RemoteException") },
                isRemoteError = { it is IllegalStateException },
            )
            assertEquals(0, normalConnectedCount.get())
            assertEquals(1, failingBinder.unlinkedRecipients.size)
            assertNull(normalConn.service)

            // 3. Rebinding unlinks prior binder's death recipient and ignores stale binderDied
            val binder1 = FakeBinderState()
            val service1 = fakeService()
            normalConn.onServiceConnectedInternal(binder1.binder, service1)
            assertEquals(1, normalConnectedCount.get())
            assertEquals(1, binder1.linkedRecipients.size)
            val recipient1 = binder1.linkedRecipients.single()

            // Simulate normal disconnect before rebind
            normalConn.onServiceDisconnected(null)
            assertEquals(1, binder1.unlinkedRecipients.size)

            val binder2 = FakeBinderState()
            val service2 = fakeService()
            normalConn.onServiceConnectedInternal(binder2.binder, service2)
            assertSame(service2, normalConn.service)
            assertEquals(1, binder2.linkedRecipients.size)
            val recipient2 = binder2.linkedRecipients.single()

            // Stale death notification from binder1 must be ignored
            recipient1.binderDied()
            assertSame(service2, normalConn.service)
            assertEquals(0, normalBinderDiedCount.get())

            // Live death notification from binder2 clears service and notifies callback
            recipient2.binderDied()
            assertNull(normalConn.service)
            assertEquals(1, normalBinderDiedCount.get())
        } finally {
            SagerConnection.restartingApp = prevRestarting
        }
    }

    @Test
    fun subscriptionCommitLockSerializesSameProcessWritersAcrossCoroutineSuspension() = runBlocking {
        val dir = tempFolder.newFolder("sub_lock_reentry")
        val store = SubscriptionConfigFileStore(dir)
        val coordinator = SubscriptionCommitCoordinator()
        val groupId = 77L

        store.save(groupId, "proxies:\n  - { name: v0, type: socks5, server: 1.1.1.1, port: 1080 }", "ua-0")
        val preToken = store.snapshotToken(groupId)

        val insideCommitLatch = CountDownLatch(1)
        val rivalWriterCompleted = AtomicBoolean(false)
        val rivalWriterError = AtomicReference<Throwable?>()
        val rivalThread = Thread {
            try {
                assertTrue(insideCommitLatch.await(5, TimeUnit.SECONDS))
                store.save(
                    groupId = groupId,
                    content = "proxies:\n  - { name: rival, type: socks5, server: 9.9.9.9, port: 1080 }",
                    userAgent = "rival-ua",
                )
                rivalWriterCompleted.set(true)
            } catch (t: Throwable) {
                rivalWriterError.set(t)
            }
        }
        rivalThread.start()

        val outcome = coordinator.commitRefreshAtomically(
            store = store,
            groupId = groupId,
            preDownloadToken = preToken,
            rawContent = "proxies:\n  - { name: v1, type: socks5, server: 2.2.2.2, port: 1080 }",
            userAgent = "ua-1",
            allowOverwriteLocalEdit = true,
        ) { commitDisk ->
            insideCommitLatch.countDown()
            // Suspend across threads while cross-process lock is held (must NOT hold ReentrantLock across suspension)
            withContext(Dispatchers.Default) {
                delay(80L)
            }
            assertFalse("Same-process rival writer must wait until commit releases group lock", rivalWriterCompleted.get())
            // Simulate Room executor running commitDisk on a separate thread without coroutine ThreadContextElement
            val roomError = AtomicReference<Throwable?>()
            val roomThread = Thread {
                try {
                    commitDisk()
                } catch (t: Throwable) {
                    roomError.set(t)
                }
            }
            roomThread.start()
            roomThread.join(5000L)
            assertNull("commitDisk must re-enter group lock via active owner token", roomError.get())
            "committed"
        }

        assertEquals("committed", outcome)
        rivalThread.join(5000L)
        assertNull(rivalWriterError.get())
        assertTrue(rivalWriterCompleted.get())
        val finalSnap = store.read(groupId)
        assertNotNull(finalSnap)
        assertEquals("rival-ua", finalSnap!!.userAgent)
        assertEquals(3L, finalSnap.revision)
    }

    @Test
    fun subscriptionCommitCancellationReleasesPerGroupLockWithoutDeadlock() = runBlocking {
        val dir = tempFolder.newFolder("sub_lock_cancel")
        val store = SubscriptionConfigFileStore(dir)
        val coordinator = SubscriptionCommitCoordinator()
        val groupId = 88L

        store.save(groupId, "proxies:\n  - { name: v0, type: socks5, server: 1.1.1.1, port: 1080 }", "ua-0")
        val preToken = store.snapshotToken(groupId)

        // 1. Cancel commitRefreshAtomically while blocked inside acquireCrossProcessLock
        val refreshBlocker = store.acquireCrossProcessLock(groupId, Any())
        val cancelledRefresh = try {
            val job = launch(Dispatchers.Default) {
                coordinator.commitRefreshAtomically(
                    store = store,
                    groupId = groupId,
                    preDownloadToken = preToken,
                    rawContent = "proxies:\n  - { name: cancelled, type: socks5, server: 2.2.2.2, port: 1080 }",
                    userAgent = "ua-cancelled",
                    allowOverwriteLocalEdit = true,
                ) { commitDisk ->
                    commitDisk()
                    "should-not-run"
                }
            }
            // Wait until commitRefreshAtomically holds the group coroutine mutex and blocks on acquireCrossProcessLock
            withTimeout(5000L) {
                while (!coordinator.groupCommitMutex(groupId).isLocked) {
                    delay(5L)
                }
                delay(30L)
            }
            job.cancel()
            job
        } finally {
            refreshBlocker.close()
        }
        withTimeout(5000L) {
            cancelledRefresh.join()
        }
        assertTrue(cancelledRefresh.isCancelled)

        // Subsequent commit on the same groupId must acquire the lock immediately (no deadlock)
        val afterRefreshCancel = withTimeout(5000L) {
            coordinator.commitRefreshAtomically(
                store = store,
                groupId = groupId,
                preDownloadToken = preToken,
                rawContent = "proxies:\n  - { name: v1, type: socks5, server: 3.3.3.3, port: 1080 }",
                userAgent = "ua-1",
                allowOverwriteLocalEdit = true,
            ) { commitDisk ->
                commitDisk()
                "ok-refresh"
            }
        }
        assertEquals("ok-refresh", afterRefreshCancel)

        // 2. Cancel commitLocalEditAtomically while blocked inside acquireCrossProcessLock
        val editBlocker = store.acquireCrossProcessLock(groupId, Any())
        val cancelledEdit = try {
            val job = launch(Dispatchers.Default) {
                coordinator.commitLocalEditAtomically(
                    store = store,
                    groupId = groupId,
                    editedText = "proxies:\n  - { name: cancelled-edit, type: socks5, server: 4.4.4.4, port: 1080 }",
                ) { commitDisk ->
                    commitDisk()
                    "should-not-run"
                }
            }
            withTimeout(5000L) {
                while (!coordinator.groupCommitMutex(groupId).isLocked) {
                    delay(5L)
                }
                delay(30L)
            }
            job.cancel()
            job
        } finally {
            editBlocker.close()
        }
        withTimeout(5000L) {
            cancelledEdit.join()
        }
        assertTrue(cancelledEdit.isCancelled)

        // Subsequent local edit on the same groupId must acquire the lock immediately (no deadlock)
        val afterEditCancel = withTimeout(5000L) {
            coordinator.commitLocalEditAtomically(
                store = store,
                groupId = groupId,
                editedText = "proxies:\n  - { name: v2, type: socks5, server: 5.5.5.5, port: 1080 }",
            ) { commitDisk ->
                commitDisk()
                "ok-edit"
            }
        }
        assertEquals("ok-edit", afterEditCancel)
        val stored = store.read(groupId)
        assertNotNull(stored)
        assertEquals(SubscriptionConfigFileStore.LOCAL_EDIT_USER_AGENT, stored!!.userAgent)
        assertEquals(3L, stored.revision)
        val leftoverTmp = dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("Expected no orphaned .tmp files, found $leftoverTmp", leftoverTmp.isEmpty())
    }

    @Test
    fun clearGroupTrafficResetsPendingBypassDeltasToPreventRateSpike() {
        var nowMs = 1000L
        val counters = mutableMapOf<Pair<String, String>, Long>()
        val queryStats: (String, String) -> Long = { tag, dir ->
            counters.remove(tag to dir) ?: 0L
        }

        val nodeA = socksEntity(201L, groupId = 9L)
        val trafficMap = linkedMapOf("proxy" to listOf(nodeA))
        val tracker = SelectorTrafficTracker(clockMs = { nowMs })
        tracker.ensureInitialized(
            trafficMap = trafficMap,
            selectorGroupId = -1L,
            activeProfileId = 201L,
            queryStats = queryStats,
        )

        // Accumulate 900ms of bypass/direct + proxy traffic before clearing group traffic
        nowMs += 900L
        counters["proxy" to "uplink"] = 9000L
        counters["proxy" to "downlink"] = 9000L
        counters["bypass" to "uplink"] = 9000L
        counters["direct" to "downlink"] = 18000L
        tracker.clearGroupTraffic(9L, trafficMap)

        // Next tick arrives only 100ms later with zero new bypass bytes: bypass rates MUST be 0 (no 9x spike)
        nowMs += 100L
        val sample = tracker.sampleTick(includeProfileSnapshots = false)
        assertEquals(0L, sample.mainTxRate)
        assertEquals(0L, sample.mainRxRate)
        assertEquals(0L, sample.bypassTxRate)
        assertEquals(0L, sample.bypassRxRate)
    }

    @Test
    fun utilZlibCompressHandlesSingleByteEmptyAndThreadSafeTimestampFormat() {
        for (input in listOf(
            ByteArray(0),
            byteArrayOf(0x42),
            byteArrayOf(1, 2, 3),
            ByteArray(256) { (it * 31 + 7).toByte() },
        )) {
            val compressed = Util.zlibCompress(input, 9)
            assertTrue(compressed.isNotEmpty())
            val decompressed = Util.zlibDecompress(compressed)
            assertArrayEquals(input, decompressed)
        }

        val formatted = Util.timeStamp2Text(1_700_000_000_000L)
        assertTrue(
            "Expected yyyy-MM-dd HH:mm:ss format, got $formatted",
            Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$""").matches(formatted),
        )
    }
}
