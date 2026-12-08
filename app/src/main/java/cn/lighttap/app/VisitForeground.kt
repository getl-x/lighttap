package cn.lighttap.app

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
