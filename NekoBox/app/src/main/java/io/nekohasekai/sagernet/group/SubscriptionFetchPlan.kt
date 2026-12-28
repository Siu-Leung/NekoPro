package io.nekohasekai.sagernet.group

/**
 * The transport minimum belongs to this operation and source, not to an individual
 * HTTP attempt. A later readiness check can require a proxy but cannot authorize
 * direct transport if the operation started with a ready proxy.
 */
internal class SubscriptionFetchPlan private constructor(
    val link: String,
    val connectedOnly: Boolean,
    val startedWithProxy: Boolean,
) {
    @Volatile
    private var requireProxy: Boolean = startedWithProxy

    fun matches(link: String, connectedOnly: Boolean) =
        this.link == link && this.connectedOnly == connectedOnly

    suspend fun forceProxyForDownload(awaitReady: suspend () -> Boolean): Boolean {
        if (link.trim().startsWith("content://", ignoreCase = true)) return false // local ContentResolver, no HTTP client
        val ready = awaitReady() // throws for an unknown state, never an offline authorization
        if (ready) {
            requireProxy = true
        }
        check(!requireProxy || ready) { "Proxy service stopped before the subscription request" }
        return ready
    }

    companion object {
        suspend fun forUpdate(
            link: String, connectedOnly: Boolean, byUser: Boolean,
            awaitReady: suspend () -> Boolean, confirmOffline: suspend () -> Boolean,
        ): SubscriptionFetchPlan? {
            // Preserve the update scheduler's connected-only gate, including for local groups.
            val connected = awaitReady()
            val trimmedLink = link.trim()
            if (!connected && !byUser && connectedOnly) return null
            if (!connected && byUser && (connectedOnly || trimmedLink.startsWith("http://", true)) &&
                !confirmOffline()
            ) return null
            return SubscriptionFetchPlan(link, connectedOnly, connected)
        }

        suspend fun forEditor(
            link: String, connectedOnly: Boolean, awaitReady: suspend () -> Boolean,
        ) = SubscriptionFetchPlan(
            link,
            connectedOnly,
            !link.trim().startsWith("content://", ignoreCase = true) && awaitReady(),
        )
    }
}
