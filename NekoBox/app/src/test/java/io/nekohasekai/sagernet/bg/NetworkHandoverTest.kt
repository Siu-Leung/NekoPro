package io.nekohasekai.sagernet.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkHandoverTest {
    private val wifi = NetworkIdentity(1, "wlan0", setOf("192.0.2.1"))
    private val cellular = NetworkIdentity(2, "rmnet0", setOf("192.0.2.2"))
    private val available = NetworkIdentity(2, "", emptySet())
    private val recovered = mutableListOf<Long>()
    private var marks = 0L
    private val handover = NetworkHandover { recovered += it }

    private fun emit(network: NetworkIdentity?, ready: Boolean = true) {
        handover.observe(network, ready)
        handover.onPublished()
    }

    private fun start() {
        handover.attachCore { ++marks }
        handover.onConnected()
        emit(wifi)
    }

    @Test fun firstNetworkDoesNotReset() {
        handover.attachCore { ++marks }
        handover.onConnected()
        emit(available, false)
        emit(cellular, false)
        emit(cellular)
        assertEquals(0L, marks)
        assertTrue(recovered.isEmpty())
    }

    @Test fun routeCanArriveAfterIdentityAndAddress() {
        start()
        emit(available, false)
        assertEquals(1L, marks)
        emit(cellular, false)
        assertTrue(recovered.isEmpty())
        emit(cellular)
        emit(cellular)
        assertEquals(listOf(1L), recovered)
    }

    @Test fun lossThenCellularPreservesOriginalBoundary() {
        start()
        emit(null)
        emit(null)
        emit(available, false)
        emit(cellular)
        assertEquals(1L, marks)
        assertEquals(listOf(1L), recovered)
    }

    @Test fun connectingAndEstablishMustBothComplete() {
        emit(wifi)
        emit(available, false)
        handover.attachCore { ++marks }
        handover.observe(cellular, true)
        handover.onConnected()
        assertTrue(recovered.isEmpty())
        handover.onPublished()
        assertEquals(listOf(1L), recovered)
    }

    @Test fun connectedDrainsPendingRecoveryOnce() {
        handover.attachCore { ++marks }
        emit(wifi)
        emit(cellular)
        assertTrue(recovered.isEmpty())
        handover.onConnected()
        handover.onConnected()
        assertEquals(listOf(1L), recovered)
    }

    @Test fun multipleFlipsWhileConnectingOnlyRecoverLatest() {
        handover.attachCore { ++marks }
        emit(wifi)
        emit(cellular)
        emit(wifi)
        emit(cellular)
        handover.onConnected()
        assertEquals(listOf(3L), recovered)
    }

    @Test fun routeLossAndReturnWithoutIdentityChange() {
        start()
        emit(wifi, false)
        emit(wifi, false)
        assertTrue(recovered.isEmpty())
        emit(wifi)
        assertEquals(listOf(1L), recovered)
    }

    @Test fun sameInterfaceNewAddressOrHandle() {
        start()
        val renewed = wifi.copy(linkAddresses = setOf("192.0.2.10"))
        emit(renewed)
        emit(renewed.copy(networkHandle = 3))
        assertEquals(listOf(1L, 2L), recovered)
    }

    @Test fun blankLinkCannotDrainPendingRecovery() {
        start()
        emit(available)
        emit(cellular.copy(linkAddresses = emptySet()))
        assertTrue(recovered.isEmpty())
        emit(cellular)
        assertEquals(listOf(1L), recovered)
    }
}
