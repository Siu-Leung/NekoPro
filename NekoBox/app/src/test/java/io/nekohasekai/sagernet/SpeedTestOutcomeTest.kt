package io.nekohasekai.sagernet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeedTestOutcomeTest {

    @Test
    fun eachModeExposesOnlyItsExpectedDirections() {
        val downloadUpload = outcome(SpeedTestSettings.MODE_DOWNLOAD_UPLOAD)
        assertEquals(
            listOf(SpeedTestDirection.DOWNLOAD, SpeedTestDirection.UPLOAD),
            downloadUpload.rates().map { it.direction },
        )
        assertEquals(
            listOf(SpeedTestDirection.DOWNLOAD),
            outcome(SpeedTestSettings.MODE_DOWNLOAD).rates().map { it.direction },
        )
        assertEquals(
            listOf(SpeedTestDirection.UPLOAD),
            outcome(SpeedTestSettings.MODE_UPLOAD).rates().map { it.direction },
        )
        assertEquals(
            listOf(SpeedTestDirection.DOWNLOAD),
            outcome(SpeedTestSettings.MODE_SIMPLE_DOWNLOAD).rates().map { it.direction },
        )
    }

    @Test
    fun onlySuccessfulCompletedSnapshotsCanReplacePersistedResults() {
        assertEquals(outcome(SpeedTestSettings.MODE_DOWNLOAD_UPLOAD), completed())
        assertNull(completed(done = false))
        assertNull(completed(cancelled = true))
        assertNull(completed(error = "network failed"))
        assertNull(completed(stage = "upload"))
        assertNull(completed(mode = "invalid"))
    }

    @Test
    fun aLaterSuccessReplacesTheWholePreviousOutcome() {
        var persisted = completed()!!
        persisted = completed(
            mode = SpeedTestSettings.MODE_UPLOAD,
            download = 0,
            upload = 99,
        )!!

        assertEquals(SpeedTestSettings.MODE_UPLOAD, persisted.mode)
        assertEquals(0L, persisted.downloadBitsPerSecond)
        assertEquals(99L, persisted.uploadBitsPerSecond)
        assertEquals(listOf(SpeedTestDirection.UPLOAD), persisted.rates().map { it.direction })
    }

    @Test
    fun completedRatesAreNeverPersistedAsNegativeValues() {
        val completed = completed(download = -1, upload = -2)!!
        assertEquals(0L, completed.downloadBitsPerSecond)
        assertEquals(0L, completed.uploadBitsPerSecond)
    }

    @Test
    fun failedSpeedTestMarkerSeparatesFailedFromUntestedAndUrlPingedNodes() {
        // Untested node that passed URL ping (status == 1) MUST NOT be treated as failed speedtest
        val urlPingSucceededUntested = io.nekohasekai.sagernet.database.ProxyEntity(
            id = 1L,
            status = 1,
            ping = 42,
            speedTestMode = "",
        )
        org.junit.Assert.assertFalse(urlPingSucceededUntested.hasFailedSpeedTest())

        // Node that failed URL ping (status == 2) without ever running speedtest MUST NOT be retried as speedtest failure
        val urlPingFailedUntested = io.nekohasekai.sagernet.database.ProxyEntity(
            id = 2L,
            status = 2,
            error = "timeout",
            speedTestMode = "",
        )
        org.junit.Assert.assertFalse(urlPingFailedUntested.hasFailedSpeedTest())

        // Node that passed URL ping (status == 1) and then failed speedtest MUST be selected for speedtest retry
        val failedSpeedWithGoodPing = io.nekohasekai.sagernet.database.ProxyEntity(
            id = 3L,
            status = 1,
            ping = 35,
            speedTestMode = SpeedTestOutcome.MODE_FAILED,
        )
        org.junit.Assert.assertTrue(failedSpeedWithGoodPing.hasFailedSpeedTest())
        assertEquals(emptyList<SpeedTestRate>(), SpeedTestOutcome(SpeedTestOutcome.MODE_FAILED, 0L, 0L).rates())
        assertNull(completed(mode = SpeedTestOutcome.MODE_FAILED))

        // Node whose speedtest succeeded clears the failure marker
        val succeededSpeed = io.nekohasekai.sagernet.database.ProxyEntity(
            id = 4L,
            status = 1,
            speedTestMode = SpeedTestSettings.MODE_DOWNLOAD_UPLOAD,
            speedTestDownloadBitsPerSecond = 50_000_000L,
        )
        org.junit.Assert.assertFalse(succeededSpeed.hasFailedSpeedTest())
    }

    private fun outcome(mode: String) = SpeedTestOutcome(mode, 10, 20)

    private fun completed(
        mode: String = SpeedTestSettings.MODE_DOWNLOAD_UPLOAD,
        stage: String = "complete",
        done: Boolean = true,
        cancelled: Boolean = false,
        error: String = "",
        download: Long = 10,
        upload: Long = 20,
    ) = SpeedTestOutcome.completedOrNull(
        mode = mode,
        stage = stage,
        done = done,
        cancelled = cancelled,
        error = error,
        downloadBitsPerSecond = download,
        uploadBitsPerSecond = upload,
    )
}
