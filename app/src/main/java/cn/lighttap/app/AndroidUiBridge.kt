package cn.lighttap.app

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Rect
import android.graphics.Region
import android.os.Bundle
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

data class VisitImageTarget(val bounds: UiBox, val capturedAt: Long)

interface VisitUiAccess {
    val target: String
    val lastClickDispatchMs: Long? get() = null
    suspend fun capture(): UiTree
    suspend fun captureForm(read: VisitFormRead): UiTree = capture()
    suspend fun captureVisitList(): UiTree? = null
    /** Read-only preparation, before the runner writes its submission fence. */
    suspend fun prepareSubmit(tree: UiTree, node: UiNode) = Unit
    fun submissionPrepared(tree: UiTree, node: UiNode): Boolean = true
    fun discardSubmit() = Unit
    suspend fun perform(tree: UiTree, node: UiNode, action: Int, value: String? = null)
    /** Navigation is distinct from submission: it may use the node's own click
     * action without changing the single gesture used to submit. */
    suspend fun openVisit(tree: UiTree, node: UiNode) = perform(tree, node, AccessibilityNodeInfo.ACTION_CLICK)
    suspend fun findVisitImage(tree: UiTree): VisitImageTarget? = null
    suspend fun openVisitImage(tree: UiTree, image: VisitImageTarget) {
        throw VisitPreActionMismatch("图像识别不可用")
    }
}

internal class AndroidUiBridge(
    private val service: AccessibilityService,
    override val target: String,
    private val visitButton: (UiTree) -> UiNode? = { VisitContract(it.packageName).visitButton(it) },
    private val navigationReadTimeoutMs: Long = VisitObservation.READ_TIMEOUT_MS,
    private val task: VisitTask = VisitTask.POPULATION,
    private val optimizeListNavigation: Boolean = false,
    val foreground: VisitForegroundGate = VisitForegroundGate(service, target),
    private val overlayBounds: () -> UiBox?,
) : VisitUiAccess {
    override var lastClickDispatchMs: Long? = null
        private set
    private val reader = Dispatchers.IO.limitedParallelism(1)
    private val prefetch = if (Build.VERSION.SDK_INT >= 33) AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_DEPTH_FIRST or AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE else 0
    private fun guard() {
        if (service.getSystemService(KeyguardManager::class.java).isKeyguardLocked || !service.getSystemService(PowerManager::class.java).isInteractive) throw VisitMismatch("屏幕锁定或关闭，任务已暂停")
    }
    @Suppress("DEPRECATION")
    override suspend fun capture(): UiTree = withContext(reader) { captureFresh() }
    override suspend fun captureVisitList(): UiTree? =
        if (optimizeListNavigation) withContext(reader) { captureFresh(visibleList = true) } else null

    @Suppress("DEPRECATION")
    override suspend fun captureForm(read: VisitFormRead): UiTree = withContext(reader) { captureFormFields(read) }

    @Suppress("DEPRECATION")
    private suspend fun captureFormFields(read: VisitFormRead): UiTree {
        val root = root(0)
        val handles = linkedMapOf<String, AccessibilityNodeInfo>()
        val outline = mutableListOf<UiNode>()
        val job = currentCoroutineContext()
        try {
            fun discover(node: AccessibilityNodeInfo, path: String, depth: Int) {
                handles[path] = node
                job.ensureActive()
                if (depth > 60) return
                val editable = node.isEditable
                val label = if (editable) "" else node.text?.toString().orEmpty()
                    .ifBlank { node.contentDescription?.toString().orEmpty() }
                outline += UiNode(path, text = label, editable = editable,
                    scrollable = read == VisitFormRead.LOCATE_DESCRIPTION && node.isScrollable)
                for (i in 0 until node.childCount) {
                    val child = if (Build.VERSION.SDK_INT >= 33) node.getChild(i, 0) else node.getChild(i)
                    // A detached unrelated branch does not invalidate controls still published in this window.
                    if (child != null) discover(child, "$path/$i", depth + 1)
                }
            }
            discover(root, "r", 0)
            val discovery = UiTree(target, root.windowId, outline)
            val paths = read.controlPaths(discovery, task)
            val nodes = outline.mapNotNull { node ->
                when {
                    node.path in paths -> handles.getValue(node.path).snapshot(node.path)
                    node.editable -> node
                    else -> null
                }
            }
            return discovery.copy(nodes = withoutRedundantTextLeaves(nodes))
        } finally { handles.values.forEach { it.recycle() } }
    }

    @Suppress("DEPRECATION")
    private suspend fun root(prefetchFlags: Int, clearCache: Boolean = true): AccessibilityNodeInfo {
        guard()
        if (clearCache && Build.VERSION.SDK_INT >= 33) service.clearCache()
        fun activeTarget(): AccessibilityNodeInfo? {
            val result = (if (Build.VERSION.SDK_INT >= 33) service.getRootInActiveWindow(prefetchFlags) else service.rootInActiveWindow)
                ?: return null
            if ((Build.VERSION.SDK_INT >= 33 || result.refresh()) && result.packageName?.toString() == target) return result
            result.recycle()
            return null
        }
        activeTarget()?.let { return it }
        if (foreground.confirm() == VisitForeground.OTHER_APP) throw VisitMismatch(VISIT_FOREGROUND_LOST)
        guard()
        return activeTarget() ?: throw VisitReadPending("目标窗口暂不可读取")
    }

    @Suppress("DEPRECATION")
    private fun child(node: AccessibilityNodeInfo, index: Int, flags: Int): AccessibilityNodeInfo =
        (if (Build.VERSION.SDK_INT >= 33) node.getChild(index, flags) else node.getChild(index))
            ?: throw VisitReadPending("界面结构正在变化")

    @Suppress("DEPRECATION")
    private suspend fun captureFresh(visibleList: Boolean = false): UiTree {
        currentCoroutineContext().ensureActive()
        val flags = if (visibleList) 0 else prefetch
        val root = root(flags)
        try {
            val pkg = root.packageName?.toString().orEmpty()
            val nodes = mutableListOf<UiNode>()
            val job = currentCoroutineContext()
            fun walk(node: AccessibilityNodeInfo, path: String, depth: Int, web: Boolean, scrollViewport: UiBox?) {
                job.ensureActive()
                if (depth > 60) return
                val snapshot = node.snapshot(path)
                nodes += snapshot
                val inWebView = visibleList && (web || snapshot.className == "android.webkit.WebView")
                val viewport = if (inWebView && snapshot.scrollable && snapshot.visible && snapshot.bounds.nonEmpty) {
                    snapshot.bounds
                } else scrollViewport
                val count = node.childCount
                val visibleChildren = if (viewport != null && count >= 32) {
                    visibleVisitChildren(count, viewport) { index ->
                        job.ensureActive()
                        val sample = child(node, index, 0)
                        try { sample.screenBox() } finally { sample.recycle() }
                    }
                } else null
                for (i in visibleChildren ?: (0 until count)) {
                    val child = child(node, i, flags)
                    try { walk(child, "$path/$i", depth + 1, inWebView, viewport) } finally { child.recycle() }
                }
            }
            walk(root, "r", 0, false, null)
            return UiTree(pkg, root.windowId, withoutRedundantTextLeaves(nodes), visibleList)
        } finally { root.recycle() }
    }

    private fun AccessibilityNodeInfo.screenBox(): UiBox {
        val rect = Rect()
        getBoundsInScreen(rect)
        return UiBox(rect.left, rect.top, rect.right, rect.bottom)
    }

    @Suppress("DEPRECATION")
    private fun AccessibilityNodeInfo.snapshot(path: String) = UiNode(path, text?.toString().orEmpty(),
        contentDescription?.toString().orEmpty(), className?.toString().orEmpty(), viewIdResourceName.orEmpty(),
        isVisibleToUser, isEnabled, isClickable, isEditable, isSelected, isChecked, isScrollable, isShowingHintText, screenBox())

    @Suppress("DEPRECATION")
    override suspend fun perform(tree: UiTree, node: UiNode, action: Int, value: String?) = performFresh(tree, node, action, value, false)
    override suspend fun openVisit(tree: UiTree, node: UiNode) = performFresh(tree, node, AccessibilityNodeInfo.ACTION_CLICK, null, true)
    @Suppress("DEPRECATION")
    private suspend fun performFresh(tree: UiTree, node: UiNode, action: Int, value: String?, navigation: Boolean) = withContext(reader) {
        var dispatched = false
        try {
            foreground.afterRecheck { performOnVerifiedNode(tree, node, action, value, navigation) { dispatched = true } }
        } catch (error: VisitMismatch) {
            if (!dispatched && error !is VisitPreActionMismatch) throw VisitPreActionMismatch(error.reason)
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun performOnVerifiedNode(
        tree: UiTree, requested: UiNode, action: Int, value: String?, navigation: Boolean, dispatched: () -> Unit,
    ): Unit? {
        guard()
        val node = if (navigation) {
            val matches = matchesVisitNavigation(tree, requested, visitButton, navigationReadTimeoutMs) {
                captureFresh(visibleList = optimizeListNavigation)
            }
            if (!matches) throw VisitPageChangedBeforeAction()
            requested
        } else {
            val label = if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) visitFieldLabel(tree, requested) else null
            val read = when {
                label == "检查地址" -> VisitFormRead.ADDRESS
                label == "走访描述" -> VisitFormRead.DESCRIPTION
                action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> VisitFormRead.LOCATE_DESCRIPTION
                else -> VisitFormRead.FINISH
            }
            val contract = VisitContract(target)
            val fresh = VisitObservation {
                val current = captureFormFields(read)
                val ready = try {
                    if (label != null) contract.field(current, label)
                    else if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                        contract.field(current, "检查地址")
                        contract.field(current, "走访描述")
                        val submit = try { contract.submit(tree) } catch (_: VisitMismatch) { null }
                        if (requested == submit) contract.submit(current) else debugVisitBackButton(current)
                    } else if (!contract.hasFieldLabel(current, "检查地址") && !contract.hasFieldLabel(current, "走访描述"))
                        throw VisitReadPending("表单仍在加载")
                    true
                } catch (_: VisitMismatch) { false }
                if (!ready) {
                    throw VisitReadPending("表单仍在加载")
                }
                current
            }.read(maxOf(navigationReadTimeoutMs, FORM_READ_TIMEOUT_MS))
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                visitFieldForWrite(task, tree, requested, fresh, value)
            } else if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                currentVisitFormClick(task, tree, requested, fresh) ?: throw VisitPageChangedBeforeAction()
            } else {
                val scroller = descriptionScroller(fresh, descriptionField(fresh))
                if (!tree.matchesWindow(fresh) || requested.copy(path = "") != scroller.copy(path = ""))
                    throw VisitPageChangedBeforeAction()
                scroller
            }
        }
        if (!node.visible || !node.enabled || !node.bounds.nonEmpty) throw VisitMismatch("目标控件不可操作")
        val panel = withContext(Dispatchers.Main.immediate) { overlayBounds() }
        val notice = withContext(Dispatchers.Main.immediate) {
            (service as? ClickAccessibilityService)?.appModel?.privateModel?.controller?.workReminderBounds()
        }
        if (action != AccessibilityNodeInfo.ACTION_SCROLL_FORWARD && (panel?.intersects(node.bounds) == true || notice?.intersects(node.bounds) == true)) throw VisitMismatch("悬浮内容遮挡目标控件，请移开或收起后继续")
        var current = root(0, clearCache = false)
        try {
            if (current.packageName?.toString() != target || current.windowId != tree.windowId) throw VisitMismatch("执行前目标窗口已变化")
            val indices = node.path.split('/').drop(1).map { it.toInt() }
            for (index in indices) {
                val child = (if (Build.VERSION.SDK_INT >= 33) current.getChild(index, 0) else current.getChild(index))
                    ?: throw VisitReadPending("目标控件已失效")
                current.recycle(); current = child
            }
            if (current.text?.toString().orEmpty() != node.text || current.contentDescription?.toString().orEmpty() != node.description || current.viewIdResourceName.orEmpty() != node.viewId || current.isEditable != node.editable) throw VisitReadPending("执行前控件内容已变化")
            val bounds = Rect().also { current.getBoundsInScreen(it) }
            if (!current.isVisibleToUser || !current.isEnabled || UiBox(bounds.left, bounds.top, bounds.right, bounds.bottom) != node.bounds) throw VisitReadPending("执行前控件位置或状态已变化")
            val args = value?.let { Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, it) } }
            return foreground.sendIfTarget {
                guardActionWindow(tree)
                currentCoroutineContext().ensureActive()
                if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                    dispatchVisitClick(navigation, { dispatched(); current.performAction(action) }) {
                        dispatchVisitGesture(service, tree.windowId, node.bounds.centerPoint()) {
                            if (it != null) dispatched()
                            lastClickDispatchMs = it
                        }
                    }
                } else {
                    dispatched()
                    if (!current.performAction(action, args)) throw VisitMismatch("系统未确认本次控件操作，已暂停")
                }
            }
        } finally { current.recycle() }
    }

    @Suppress("DEPRECATION")
    private fun guardActionWindow(tree: UiTree) {
        guard()
        val root = (if (Build.VERSION.SDK_INT >= 33) service.getRootInActiveWindow(0) else service.rootInActiveWindow)
            ?: throw VisitReadPending("执行前界面暂不可读取")
        try {
            if (root.packageName?.toString() != target) throw VisitReadPending("执行前目标窗口暂不可读取")
            if (root.windowId != tree.windowId) throw VisitMismatch("执行前目标窗口已变化")
        } finally { root.recycle() }
    }

    suspend fun gestureIfTarget(tree: UiTree, point: ClickPoint, onDispatch: (Long?) -> Unit = {}): Unit? =
        withContext(reader) {
            foreground.sendIfTarget {
                try { guardActionWindow(tree) }
                catch (pending: VisitReadPending) { throw pending }
                catch (error: VisitMismatch) { throw VisitPreActionMismatch(error.reason) }
                dispatchVisitGesture(service, tree.windowId, point, onDispatch)
            }
        }
}

internal fun UiBox.centerPoint(): ClickPoint =
    ClickPoint(0, (left + right) / 2f, (top + bottom) / 2f, durationMs = 50)

internal suspend fun matchesVisitNavigation(
    tree: UiTree,
    node: UiNode,
    visitButton: (UiTree) -> UiNode? = { VisitContract(it.packageName).visitButton(it) },
    readTimeoutMs: Long = VisitObservation.READ_TIMEOUT_MS,
    capture: suspend () -> UiTree,
): Boolean {
    // Retry an interrupted accessibility read before sending the navigation action.
    val fresh = VisitObservation(capture = capture).read(readTimeoutMs)
    return tree.packageName == fresh.packageName && tree.windowId == fresh.windowId &&
        visitButton(fresh) == node
}

/** Never fall back after an accepted click, especially not for submission. */
internal suspend fun dispatchVisitClick(navigation: Boolean, nodeClick: () -> Boolean, gesture: suspend () -> Unit) {
    if (navigation) {
        if (!nodeClick()) throw VisitNavigationRejected()
    } else gesture()
}

private enum class VisitGestureResult { COMPLETED, REJECTED, CANCELLED }

internal suspend fun awaitVisitGesture(dispatch: ((Boolean) -> Unit) -> Boolean) {
    val result = withTimeoutOrNull(2_000) {
        suspendCancellableCoroutine { continuation ->
            val accepted = dispatch { completed ->
                if (continuation.isActive)
                    continuation.resume(if (completed) VisitGestureResult.COMPLETED else VisitGestureResult.CANCELLED)
            }
            if (!accepted && continuation.isActive) continuation.resume(VisitGestureResult.REJECTED)
        }
    }
    when (result) {
        VisitGestureResult.COMPLETED -> Unit
        VisitGestureResult.REJECTED -> throw VisitPreActionMismatch("系统未接受本次手势，请查看后继续")
        VisitGestureResult.CANCELLED, null -> throw VisitMismatch("本次点击未确认完成，已暂停且不会自动重试")
    }
}

@Suppress("DEPRECATION")
private fun checkVisitGestureWindow(service: AccessibilityService, targetWindowId: Int, path: Rect) {
    if (Build.VERSION.SDK_INT < 30) return
    val windows = service.windows
    try {
        val target = windows.firstOrNull { it.id == targetWindowId }
            ?: throw VisitReadPending("执行前目标窗口暂不可读取")
        val region = Region()
        target.getRegionInScreen(region)
        if (!region.contains(path.left, path.top) || !region.contains(path.right - 1, path.bottom - 1))
            throw VisitReadPending("操作位置暂被其他窗口遮挡")
        if (windows.any { window ->
                window.layer > target.layer && window.displayId == target.displayId &&
                    window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                    region.also(window::getRegionInScreen).op(path, Region.Op.INTERSECT)
            }) throw VisitReadPending("操作位置暂被其他窗口遮挡")
    } finally { windows.forEach { it.recycle() } }
}

internal suspend fun dispatchVisitGesture(service: AccessibilityService, windowId: Int, point: ClickPoint, recordDispatch: (Long?) -> Unit) {
    val isSwipe = point.type == ActionType.SWIPE
    val endX = if (isSwipe) point.endX else point.x
    val endY = if (isSwipe) point.endY else point.y
    val path = Path().apply {
        moveTo(point.x, point.y)
        if (isSwipe) lineTo(endX, endY)
    }
    val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, point.gestureDuration)).build()
    checkVisitGestureWindow(service, windowId, Rect(minOf(point.x, endX).toInt(), minOf(point.y, endY).toInt(),
        maxOf(point.x, endX).toInt() + 1, maxOf(point.y, endY).toInt() + 1))
    currentCoroutineContext().ensureActive()
    suspend fun send() = awaitVisitGesture { complete ->
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { complete(true) }
            override fun onCancelled(gestureDescription: GestureDescription?) { complete(false) }
        }
        val at = SystemClock.elapsedRealtime()
        val accepted = service.dispatchGesture(gesture, callback, null)
        recordDispatch(if (accepted) at else null)
        accepted
    }
    val clickService = service as? ClickAccessibilityService
    if (clickService == null) send() else clickService.duringVisitGesture { send() }
}
