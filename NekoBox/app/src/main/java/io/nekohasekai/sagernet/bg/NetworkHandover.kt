package io.nekohasekai.sagernet.bg

/**
 * One coordinator per service start. Callbacks run on the network actor, whereas
 * the core is attached and started on the service thread. Marking is synchronous
 * and cheap; the supplied recover function must only schedule the IO work.
 */
internal class NetworkHandover(
    private val recover: (Long) -> Unit,
) {
    private var previous: NetworkIdentity? = null
    private var ready = false
    private var pending = false
    private var published = false
    private var connected = false
    private var mark: (() -> Long)? = null
    private var epoch = 0L

    @Synchronized
    fun observe(current: NetworkIdentity?, routeReady: Boolean) {
        val old = previous
        val nowReady = current != null && current.interfaceName.isNotEmpty() &&
            current.linkAddresses.isNotEmpty() && routeReady
        // onAvailable normally precedes the link snapshot. Mark as early as
        // possible, but do not mark a second time as that snapshot fills in.
        val changed = old != null && (current == null ||
            old.networkHandle != current.networkHandle ||
            (old.interfaceName.isNotEmpty() && current.interfaceName.isNotEmpty() &&
                shouldResetConnectionsForNetworkTransition(old, current)))
        if (changed || (ready && !nowReady)) {
            pending = true
            epoch = mark?.invoke() ?: 0L
        }
        previous = current
        ready = nowReady
        published = false
    }

    // Called by the same serial actor after publishing the new underlying
    // network. A simultaneous onConnected must not overtake that update.
    @Synchronized
    fun onPublished() {
        published = true
        drain()
    }

    @Synchronized
    fun attachCore(markNetworkChange: () -> Long) {
        mark = markNetworkChange
        if (pending) epoch = markNetworkChange()
    }

    @Synchronized
    fun onConnected() {
        connected = true
        drain()
    }

    private fun drain() {
        if (!pending || !connected || !ready || !published || epoch <= 0L) return
        pending = false
        recover(epoch)
    }
}
