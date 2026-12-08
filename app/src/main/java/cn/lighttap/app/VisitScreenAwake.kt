package cn.lighttap.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.delay

internal const val VISIT_SCREEN_LOCK_TAG = "LightTap:VisitScreen"
internal const val VISIT_SCREEN_OFF = "屏幕已关闭，已暂停；解锁后请手动继续"

internal class VisitScreenAwake(context: Context) {
    // The foreground Activity belongs to another app. A window flag on our
    // accessibility overlay does not hold the display on all devices.
    @Suppress("DEPRECATION")
    private val screen = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, VISIT_SCREEN_LOCK_TAG).apply { setReferenceCounted(false) }

    suspend fun holdWhileRunning() {
        try {
            while (true) {
                screen.acquire(120_000)
                delay(60_000)
            }
        } finally {
            release()
        }
    }

    @SuppressLint("WakelockTimeout")
    fun release() {
        if (screen.isHeld) screen.release()
    }
}
