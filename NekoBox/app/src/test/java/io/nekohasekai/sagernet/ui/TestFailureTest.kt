package io.nekohasekai.sagernet.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class TestFailureTest {
    @Test
    fun separatesProxyFailuresFromSpeedTestServiceFailures() {
        assertEquals(TestFailure.DNS, TestFailure.fromError("select speed-test server: lookup node: NXDOMAIN", true))
        assertEquals(TestFailure.TIMEOUT, TestFailure.fromError("net/http: TLS handshake timeout", true))
        assertEquals(TestFailure.TLS, TestFailure.fromError("tls: failed to verify certificate"))
        assertEquals(TestFailure.SPEED_SERVICE, TestFailure.fromError("unexpected HTTP status 503", true))
        assertEquals(TestFailure.UNKNOWN, TestFailure.fromError("unexpected HTTP status 503"))
    }
}
