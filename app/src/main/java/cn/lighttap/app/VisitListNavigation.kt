package cn.lighttap.app

/** Large WebView lists expose successive rows in vertical order. Seek to the
 * scroll viewport using bounds, without walking the off-screen row subtrees. */
internal fun visibleVisitChildren(count: Int, viewport: UiBox, boundsAt: (Int) -> UiBox): IntRange? {
    if (count == 0 || !viewport.nonEmpty) return null
    val probes = mutableMapOf<Int, UiBox>()
    fun bounds(index: Int) = probes.getOrPut(index) { boundsAt(index) }
    fun firstMatching(test: (UiBox) -> Boolean): Int {
        var low = 0
        var high = count
        while (low < high) {
            val middle = low + (high - low) / 2
            if (test(bounds(middle))) high = middle else low = middle + 1
        }
        return low
    }
    bounds(0)
    bounds(count - 1)
    val first = firstMatching { it.bottom > viewport.top }
    val end = firstMatching { it.top >= viewport.bottom }
    if (first >= end || end - first > 128) return null
    // The count and buttons on one row can overlap vertically and are exposed
    // in reading order rather than pixel order. Keep neighbors at both edges.
    val overlap = (viewport.bottom - viewport.top) / 20
    val ordered = probes.toSortedMap().values.zipWithNext().all { (before, after) ->
        before.top <= after.top + overlap && before.bottom <= after.bottom + overlap
    }
    return if (ordered) ((first - 4).coerceAtLeast(0)) until (end + 4).coerceAtMost(count) else null
}
