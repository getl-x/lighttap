package cn.lighttap.app

import android.accessibilityservice.GestureDescription
import android.accessibilityservice.AccessibilityService
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val COLOR_OS_SECURITY = "com.oplus.safecenter"
private const val KEEP_ENABLED = "保持开启"
private const val CLOSE_ACCESSIBILITY = "关闭无障碍"

/** A recognized prompt keeps the visit's foreground unconfirmed until it closes. */
@Suppress("DEPRECATION")
internal class ColorOsVisitPrompt(
    private val service: ClickAccessibilityService,
    private val target: String,
    private val onKeepEnabled: () -> Unit,
) {
    private data class Attempt(val windowId: Int, val sentAt: Long, val count: Int, val completed: Boolean)
    private var attempt: Attempt? = null
    private val trustedSystemPackage by lazy {
        service.packageManager.checkSignatures("android", COLOR_OS_SECURITY) == PackageManager.SIGNATURE_MATCH
    }
    private val title by lazy {
        "检测到“${service.applicationInfo.loadLabel(service.packageManager)}”启动无障碍服务"
    }

    suspend fun handle(isRunning: () -> Boolean): Boolean {
        if (!isRunning() || !trustedSystemPackage) return false
        val root = activeRoot() ?: return false
        try {
            if (root.packageName?.toString() != COLOR_OS_SECURITY) {
                val last = attempt
                attempt = null
                if (last?.completed == true && root.packageName?.toString() == target &&
                    SystemClock.elapsedRealtime() - last.sentAt < 3_000) onKeepEnabled()
                return false
            }
            val titles = root.exactVisible(title)
            val keep = root.exactVisible(KEEP_ENABLED)
            val close = root.exactVisible(CLOSE_ACCESSIBILITY)
            try {
                if (titles.size != 1 || keep.size != 1 || close.size != 1) return false
                val last = attempt?.takeIf { it.windowId == root.windowId }
                val now = SystemClock.elapsedRealtime()
                if (last == null || last.count < 2 && now - last.sentAt >= 1_000) {
                    val bounds = keepBounds(keep.single(), close.single())
                    val current = activeRoot()
                    val stillActive = try {
                        current?.windowId == root.windowId && current.packageName?.toString() == COLOR_OS_SECURITY
                    } finally { current?.recycle() }
                    if (bounds != null && stillActive && isRunning()) {
                        currentCoroutineContext().ensureActive()
                        val completed = tap(bounds)
                        attempt = Attempt(root.windowId, now, (last?.count ?: 0) + 1, completed)
                    }
                }
                return true
            } finally { (titles + keep + close).forEach { it.recycle() } }
        } finally { root.recycle() }
    }

    private fun activeRoot() = if (Build.VERSION.SDK_INT >= 33) service.getRootInActiveWindow(0) else service.rootInActiveWindow

    private fun AccessibilityNodeInfo.exactVisible(label: String): List<AccessibilityNodeInfo> =
        findAccessibilityNodeInfosByText(label).filter { node ->
            (node.windowId == windowId && node.packageName?.toString() == COLOR_OS_SECURITY &&
                node.isVisibleToUser && (node.text?.toString() == label || node.contentDescription?.toString() == label))
                .also { matches -> if (!matches) node.recycle() }
        }

    private fun keepBounds(keep: AccessibilityNodeInfo, close: AccessibilityNodeInfo): Rect? {
        val closeBounds = Rect().also(close::getBoundsInScreen)
        var candidate: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(keep)
        try {
            repeat(3) {
                val node = candidate ?: return null
                if (node.windowId != keep.windowId || !node.refresh() || !node.isVisibleToUser || !node.isEnabled) return null
                val bounds = Rect().also(node::getBoundsInScreen)
                if (bounds.isEmpty || closeBounds.isEmpty || Rect.intersects(bounds, closeBounds)) return null
                if (node.isClickable) return bounds
                candidate = node.parent
                node.recycle()
            }
            return null
        } finally { candidate?.recycle() }
    }

    private suspend fun tap(bounds: Rect): Boolean {
        val path = Path().apply { moveTo(bounds.exactCenterX(), bounds.exactCenterY()) }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 50)).build()
        return try {
            service.duringVisitGesture {
                awaitVisitGesture { complete ->
                    service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) { complete(true) }
                        override fun onCancelled(gestureDescription: GestureDescription?) { complete(false) }
                    }, null)
                }
            }
            true
        } catch (_: VisitMismatch) {
            // The foreground gate re-observes the prompt after a rejected or uncertain tap.
            false
        }
    }
}
