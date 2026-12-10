package io.nekohasekai.sagernet.ui

/**
 * Performs standard RecyclerView drag-and-drop remove-then-insert reordering on a [MutableList].
 *
 * For example, moving index `3` (`D`) to index `1` (`B`) in `[A, B, C, D]` produces `[A, D, B, C]`,
 * and moving index `1` (`B`) to index `3` (`D`) produces `[A, C, D, B]`.
 *
 * @return `true` if the list order changed, or `false` if indices were equal or out of bounds.
 */
internal fun <E> MutableList<E>.reorderRemoveInsert(fromIndex: Int, toIndex: Int): Boolean {
    if (fromIndex == toIndex || fromIndex !in indices || toIndex !in indices) return false
    val moved = removeAt(fromIndex)
    add(toIndex, moved)
    return true
}

/**
 * Performs remove-then-insert reordering on [items] and reassigns strictly increasing `userOrder`
 * slots across the affected `[minOf(fromIndex, toIndex)..maxOf(fromIndex, toIndex)]` range,
 * recording every touched entity in [updated].
 */
internal fun <E, T> reorderWithUserOrder(
    items: MutableList<E>,
    fromIndex: Int,
    toIndex: Int,
    resolveEntity: (E) -> T,
    getOrder: (T) -> Long,
    setOrder: (T, Long) -> Unit,
    updated: MutableSet<T>,
): Boolean {
    if (fromIndex == toIndex || fromIndex !in items.indices || toIndex !in items.indices) {
        return false
    }
    val low = minOf(fromIndex, toIndex)
    val high = maxOf(fromIndex, toIndex)
    val slotOrders = LongArray(high - low + 1)
    for (i in low..high) {
        val rawOrder = getOrder(resolveEntity(items[i]))
        slotOrders[i - low] = if (i == low) {
            rawOrder
        } else {
            maxOf(rawOrder, slotOrders[i - low - 1] + 1L)
        }
    }
    items.reorderRemoveInsert(fromIndex, toIndex)
    for (i in low..high) {
        val entity = resolveEntity(items[i])
        setOrder(entity, slotOrders[i - low])
        updated.add(entity)
    }
    return true
}

/**
 * Performs remove-then-insert reordering on [items] and reassigns strictly increasing `userOrder`
 * slots across `[minOf(fromIndex, toIndex)..maxOf(fromIndex, toIndex)]`, recording immutable
 * `entityId -> newUserOrder` pairs in [updatedOrders] so mutable data-class `hashCode()` changes
 * can never corrupt a `HashSet`.
 */
internal fun <E, T> reorderWithUserOrderById(
    items: MutableList<E>,
    fromIndex: Int,
    toIndex: Int,
    resolveEntity: (E) -> T,
    getId: (T) -> Long,
    getOrder: (T) -> Long,
    setOrder: (T, Long) -> Unit,
    updatedOrders: MutableMap<Long, Long>,
): Boolean {
    if (fromIndex == toIndex || fromIndex !in items.indices || toIndex !in items.indices) {
        return false
    }
    val low = minOf(fromIndex, toIndex)
    val high = maxOf(fromIndex, toIndex)
    val slotOrders = LongArray(high - low + 1)
    for (i in low..high) {
        val rawOrder = getOrder(resolveEntity(items[i]))
        slotOrders[i - low] = if (i == low) {
            rawOrder
        } else {
            maxOf(rawOrder, slotOrders[i - low - 1] + 1L)
        }
    }
    items.reorderRemoveInsert(fromIndex, toIndex)
    for (i in low..high) {
        val entity = resolveEntity(items[i])
        val nextOrder = slotOrders[i - low]
        setOrder(entity, nextOrder)
        updatedOrders[getId(entity)] = nextOrder
    }
    return true
}

internal data class ClipboardAppList(
    val bypass: Boolean,
    val packages: List<String>,
)

private val ANDROID_PACKAGE_NAME_REGEX =
    Regex("^[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+$")

/**
 * Strictly validates and parses a clipboard payload exported by [AppManagerActivity] or [AppListActivity]
 * (`"<true|false>\n<package1>\n<package2>..."`).
 *
 * Returns `null` if the clipboard does not begin with a boolean header line (`true` / `false`)
 * or if any non-blank subsequent line is not a valid Android package identifier.
 */
internal fun parseClipboardAppList(raw: String?): ClipboardAppList? {
    if (raw.isNullOrBlank()) return null
    val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
    val lines = normalized.split('\n')
    val header = lines.firstOrNull()?.trim() ?: return null
    val bypass = when {
        header.equals("true", ignoreCase = true) -> true
        header.equals("false", ignoreCase = true) -> false
        else -> return null
    }
    val packages = ArrayList<String>()
    for (idx in 1 until lines.size) {
        val candidate = lines[idx].trim()
        if (candidate.isEmpty()) continue
        if (candidate != "android" && !ANDROID_PACKAGE_NAME_REGEX.matches(candidate)) {
            return null
        }
        packages.add(candidate)
    }
    return ClipboardAppList(
        bypass = bypass,
        packages = packages.distinct(),
    )
}
