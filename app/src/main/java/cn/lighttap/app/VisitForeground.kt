package cn.lighttap.app

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class VisitForeground { TARGET, OTHER_APP, UNKNOWN }

internal const val VISIT_FOREGROUND_LOST = "连续三次确认目标应用不在前台，已暂停"

/** Only a confirmed application window counts. An unreadable sample breaks the sequence. */
internal suspend fun confirmVisitForeground(read: suspend () -> VisitForeground): VisitForeground {
    var observed = read()
    repeat(2) {
        if (observed != VisitForeground.OTHER_APP) return observed
        delay(250)
        observed = read()
    }
    return observed
}

internal suspend fun confirmVisitForeground(service: AccessibilityService, target: String): VisitForeground =
    confirmVisitForeground { withContext(Dispatchers.IO) { focusedVisitApplication(service, target) } }

internal suspend fun requireVisitForeground(service: AccessibilityService, target: String) {
    if (confirmVisitForeground(service, target) == VisitForeground.OTHER_APP) throw VisitMismatch(VISIT_FOREGROUND_LOST)
}

internal class VisitForegroundGate(
    private val now: () -> Long,
    private val read: suspend () -> VisitForeground,
) {
    constructor(service: AccessibilityService, target: String, handleSystemPrompt: suspend () -> Boolean = { false }) : this(
        SystemClock::elapsedRealtime, { withContext(Dispatchers.IO) {
            if (handleSystemPrompt()) VisitForeground.UNKNOWN else focusedVisitApplication(service, target)
        } },
    )

    private val checking = Mutex()

    suspend fun confirm(): VisitForeground = checking.withLock { confirmVisitForeground(read) }

    /** When a last check fails, the caller must reacquire and validate the page again. */
    suspend fun <T : Any> sendIfTarget(send: suspend () -> T): T? = checking.withLock {
        if (read() == VisitForeground.TARGET) send() else null
    }

    suspend fun <T : Any> afterRecheck(attempt: suspend () -> T?): T {
        val started = now()
        var reason = "执行前暂时无法确认目标窗口"
        do {
            when (confirm()) {
                VisitForeground.OTHER_APP -> throw VisitPreActionMismatch(VISIT_FOREGROUND_LOST)
                VisitForeground.UNKNOWN -> Unit
                VisitForeground.TARGET -> try {
                    attempt()?.let { return it }
                } catch (pending: VisitReadPending) {
                    reason = pending.reason
                }
            }
            delay(80)
        } while (now() - started < 7_000)
        throw VisitPreActionMismatch("$reason，请查看后继续")
    }
}

@Suppress("DEPRECATION")
private fun focusedVisitApplication(service: AccessibilityService, target: String): VisitForeground {
    val windows = service.windows
    return try {
        val applications = windows.filter { window ->
            window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                (Build.VERSION.SDK_INT < 30 || window.displayId == Display.DEFAULT_DISPLAY)
        }
        val front = applications.singleOrNull { it.isFocused } ?: applications.singleOrNull { it.isActive }
            ?: return VisitForeground.UNKNOWN
        val root = (if (Build.VERSION.SDK_INT >= 33) front.getRoot(0) else front.root) ?: return VisitForeground.UNKNOWN
        try {
            val name = root.packageName?.toString().orEmpty()
            when {
                name.isBlank() -> VisitForeground.UNKNOWN
                name == target -> VisitForeground.TARGET
                else -> VisitForeground.OTHER_APP
            }
        } finally { root.recycle() }
    } finally { windows.forEach { it.recycle() } }
}
