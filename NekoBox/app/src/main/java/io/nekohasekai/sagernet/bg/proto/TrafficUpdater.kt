package io.nekohasekai.sagernet.bg.proto

import android.os.SystemClock

internal fun monotonicRealtimeMs(): Long = try {
    SystemClock.elapsedRealtime()
} catch (e: RuntimeException) {
    if (e.message?.contains("not mocked") == true) {
        System.nanoTime() / 1_000_000L
    } else {
        throw e
    }
}

internal data class TrafficUpdateBatch(
    val tagDeltas: Map<String, Pair<Long, Long>>,
    val elapsedMs: Long,
)

/**
 * Periodically samples atomic byte deltas from `libcore.BoxInstance.queryStats` using a
 * monotonic clock (`SystemClock.elapsedRealtime`) so NTP wall-clock jumps never skew rates.
 */
class TrafficUpdater internal constructor(
    private val queryStats: (tag: String, direction: String) -> Long,
    val items: List<TrafficLooperData>,
    private val clockMs: () -> Long = ::monotonicRealtimeMs,
) {

    private var lastBatchUpdateMs: Long = clockMs()

    constructor(
        box: libcore.BoxInstance,
        items: List<TrafficLooperData>,
    ) : this(
        queryStats = box::queryStats,
        items = items,
        clockMs = ::monotonicRealtimeMs,
    )

    /**
     * Mutable traffic accumulator for one logical outbound bucket.
     *
     * @property tag Primary sing-box outbound tag queried on each tick.
     * @property secondaryTags Additional tags belonging to the same logical bucket (for example,
     * the selected child tag under a `selector` group for L3 `RoutedFlow` counters, or `direct`
     * paired with `bypass`).
     */
    class TrafficLooperData(
        var tag: String,
        var secondaryTags: List<String> = emptyList(),
        var tx: Long = 0L,
        var rx: Long = 0L,
        var txBase: Long = 0L,
        var rxBase: Long = 0L,
        var txRate: Long = 0L,
        var rxRate: Long = 0L,
        var lastUpdate: Long = monotonicRealtimeMs(),
        var ignore: Boolean = false,
    )

    private fun queryTagPair(tag: String): Pair<Long, Long> {
        val uplinkBytes = queryStats(tag, "uplink")
        val downlinkBytes = queryStats(tag, "downlink")
        return uplinkBytes to downlinkBytes
    }

    private fun updateOne(
        item: TrafficLooperData,
        tagDeltaCache: MutableMap<String, Pair<Long, Long>>,
        now: Long,
    ) {
        val intervalMs = now - item.lastUpdate
        item.lastUpdate = now

        // Always drain core StatsService counters (even when intervalMs <= 0 during sub-millisecond
        // selector switches or immediate stop() settlement) so bytes are never lost or misattributed.
        // Cache read-and-reset deltas per individual tag so a shared tag (e.g. a chain outbound also
        // aggregated with secondary tags on another item) is never drained to zero on the second read.
        fun readTagDelta(tag: String): Pair<Long, Long> =
            tagDeltaCache.getOrPut(tag) { queryTagPair(tag) }

        var (deltaTx, deltaRx) = readTagDelta(item.tag)
        val seenTags = HashSet<String>(item.secondaryTags.size + 1)
        seenTags.add(item.tag)
        for (extraTag in item.secondaryTags) {
            if (extraTag.isNotEmpty() && seenTags.add(extraTag)) {
                val (extraTx, extraRx) = readTagDelta(extraTag)
                deltaTx += extraTx
                deltaRx += extraRx
            }
        }

        item.rx += deltaRx
        item.tx += deltaTx
        if (intervalMs > 0L) {
            item.rxRate = deltaRx * 1000L / intervalMs
            item.txRate = deltaTx * 1000L / intervalMs
        } else {
            item.rxRate = 0L
            item.txRate = 0L
        }
    }

    internal fun updateAll(): TrafficUpdateBatch {
        val now = clockMs()
        val elapsedMs = now - lastBatchUpdateMs
        lastBatchUpdateMs = now
        val tagDeltaCache = HashMap<String, Pair<Long, Long>>()
        items.forEach { item ->
            if (item.ignore) return@forEach
            updateOne(item, tagDeltaCache, now)
        }
        return TrafficUpdateBatch(tagDeltas = tagDeltaCache, elapsedMs = elapsedMs)
    }
}
