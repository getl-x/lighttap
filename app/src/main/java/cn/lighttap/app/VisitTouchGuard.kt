package cn.lighttap.app

/** The outside-touch event carries the original input timestamp, even if delivery
 * to the overlay trails the gesture callback. Neither coordinate nor input is recorded. */
internal class VisitTouchGuard(private val uptime: () -> Long) {
    @Volatile private var gesture = LongRange.EMPTY

    fun isGenerated(eventTime: Long): Boolean = eventTime in gesture

    suspend fun <T> duringGesture(action: suspend () -> T): T {
        val started = uptime()
        gesture = started..Long.MAX_VALUE
        return try { action() } finally { gesture = started..uptime() }
    }
}
