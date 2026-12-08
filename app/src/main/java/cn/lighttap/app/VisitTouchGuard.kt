package cn.lighttap.app

// AOSP tags accessibility-injected MotionEvents from Android 12 onward.
// The flag is not exposed by the public Android SDK.
internal const val ACCESSIBILITY_MOTION_FLAG = 0x800
internal const val VIRTUAL_INPUT_DEVICE = -1

internal class VisitTouchGuard(private val uptime: () -> Long) {
    @Volatile private var gesture = LongRange.EMPTY

    // A WebView's accessibility action can also emit a touch with the default
    // device ID and no tool type. Physical input retains its input-device ID.
    fun isGenerated(eventTime: Long, deviceId: Int, flags: Int, unknownTool: Boolean): Boolean =
        flags and ACCESSIBILITY_MOTION_FLAG != 0 ||
            (unknownTool && (deviceId == 0 || deviceId == VIRTUAL_INPUT_DEVICE && eventTime in gesture))

    suspend fun <T> duringGesture(action: suspend () -> T): T {
        val started = uptime()
        gesture = started..Long.MAX_VALUE
        return try { action() } finally { gesture = started..uptime() }
    }
}
