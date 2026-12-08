package cn.lighttap.app

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

// A scrolled housing list retains hundreds of off-screen cards in the WebView tree.
internal const val HOUSING_LIST_READ_TIMEOUT_MS = 15_000L

internal class HousingVisit(
    private val bridge: VisitUiAccess,
    private val surface: VisitSurfaceGuard,
    private val gesture: suspend (UiTree, ClickPoint) -> Unit,
    private val recheck: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    private val observations = VisitObservation(capture = bridge::capture)

    fun fullyVisible(tree: UiTree, field: UiNode): Boolean =
        field.bounds.bottom <= footerTop(tree) && visitFieldFullyVisible(tree, field)

    suspend fun scrollDescription(tree: UiTree, field: UiNode) {
        val scroll = tree.ancestors(field).firstOrNull { it.scrollable && it.visible && it.enabled }
            ?: throw VisitMismatch("找不到走访描述所在的滚动区域")
        val identity = housingFormEvidence(tree)
        fun checkForm(fresh: UiTree) {
            if (!identity.matches(housingFormEvidence(fresh))) throw VisitMismatch("房屋走访表单已变化，请查看")
        }
        val before = tree.under(scroll.path).associate { it.path to it.bounds }
        scrollForm(tree, scroll, ::checkForm)
        val moved = withTimeoutOrNull(8_000) {
            while (true) {
                val fresh = observations.read()
                checkForm(fresh)
                // An off-screen field can keep the same clipped bounds after a partial scroll.
                if (fresh.under(scroll.path).any { it.visible && before[it.path]?.let { old -> old != it.bounds } == true }) {
                    return@withTimeoutOrNull true
                }
                delay(150)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }
        if (moved != true) throw VisitMismatch("滚动后未定位到走访描述")
    }

    private suspend fun scrollForm(tree: UiTree, container: UiNode, checkForm: (UiTree) -> Unit) {
        fun viewport(page: UiTree, scroll: UiNode): UiBox {
            val header = page.exact("新增", true).singleOrNull() ?: throw VisitMismatch("找不到新增表单标题")
            val box = scroll.bounds
            return box.copy(top = maxOf(box.top, header.bounds.bottom), bottom = minOf(box.bottom, footerTop(page)))
        }
        val box = viewport(tree, container)
        if (!box.nonEmpty) throw VisitMismatch("房屋表单滚动区域不可用")
        val x = (box.left + box.right) / 2f
        val height = box.bottom - box.top
        val swipe = ClickPoint(0, x, box.top + height * .82f, type = ActionType.SWIPE, durationMs = 380,
            endY = box.top + height * .22f)
        surface.clear(listOf(box)) {
            recheck {
                val fresh = bridge.capture()
                checkForm(fresh)
                val current = fresh.node(container.path)
                if (current != container || viewport(fresh, current) != box) throw VisitMismatch("表单滚动区域已变化")
                gesture(fresh, swipe)
            }
        }
    }

    private fun footerTop(tree: UiTree) = tree.exact("提交", true).singleOrNull()?.bounds?.top
        ?: throw VisitMismatch("找不到房屋表单底栏")
}

internal fun housingPendingPage(tree: UiTree): Boolean =
    tree.nodes.any { it.visible && !it.editable && canonicalLabel(it.readableText).endsWith("房屋信息巡查走访任务") } &&
        VisitContract(tree.packageName).pendingListSelected(tree)

internal fun housingFormPublished(tree: UiTree): Boolean =
    tree.has("新增") && tree.has("走访记录") && tree.has("所有权人姓名") && tree.has("走访描述") &&
        !VisitContract(tree.packageName).loading(tree)

internal fun housingFormEvidence(tree: UiTree): VisitFormEvidence {
    if (!housingFormPublished(tree)) throw VisitMismatch("不是预期的房屋走访表单")
    val residence = housingResidence(tree)
    return VisitFormEvidence(tree.windowId, hashText("房屋走访:$residence"), residence.takeIf { it.isNotEmpty() }?.let(::hashText))
}

internal fun housingAddress(tree: UiTree): String = housingResidence(tree).ifEmpty { VisitContract.ADDRESS }

internal fun sameHousingPage(before: UiTree, after: UiTree): Boolean {
    if (before == after) return true
    if (before.packageName != after.packageName || before.windowId != after.windowId) return false
    if (!housingFormPublished(before) || !housingFormPublished(after)) return false
    return try {
        val contract = VisitContract(before.packageName)
        fun controls(tree: UiTree) = tree.nodes.filter { it.editable || it.clickable || it.scrollable || it.selected || it.checked }
        housingFormEvidence(before).matches(housingFormEvidence(after)) &&
            contract.submit(before) == contract.submit(after) && controls(before) == controls(after)
    } catch (_: VisitMismatch) { false }
}

internal fun housingVisitButton(tree: UiTree): UiNode? {
    val contract = VisitContract(tree.packageName)
    if (!housingPendingPage(tree) || contract.loading(tree)) return null
    // The WebView can report a card under its fixed search bar as visible.
    val searchBottom = tree.nodes.filter { it.visible && it.editable }.maxOfOrNull { it.bounds.bottom }
    val tabsBottom = tree.exact("待办", true).single().bounds.bottom
    return contract.visitButton(tree, visibleBelow = maxOf(tabsBottom, searchBottom ?: tabsBottom))
}

private val residenceLabel = Regex("""^住\s*所\s*地\s*址\s*(?:[：:]\s*(.*))?$""", RegexOption.DOT_MATCHES_ALL)

/** The WebView publishes the static address between two labels, omitting the value node when blank. */
internal fun housingResidence(tree: UiTree): String {
    val texts = tree.nodes.filter { node ->
        !node.editable && node.readableText.isNotBlank() && tree.under(node.path).none { child ->
            child.path != node.path && child.readableText.trim() == node.readableText.trim()
        }
    }
    val marker = texts.mapIndexedNotNull { index, node ->
        residenceLabel.matchEntire(node.readableText.trim())?.let { index to it.groupValues[1].trim() }
    }.singleOrNull()
        ?: throw VisitMismatch("找不到唯一的住所地址")
    val ownerIndex = texts.indexOfFirst { canonicalLabel(it.readableText).trimEnd('：', ':') == "所有权人姓名" }
    val (markerIndex, inline) = marker
    if (ownerIndex <= markerIndex) throw VisitMismatch("无法识别住所地址所在行")
    val values = (listOf(inline) + texts.subList(markerIndex + 1, ownerIndex)
        .map { it.readableText.trim() }).filter { it.isNotEmpty() }.distinct()
    if (values.size > 1) throw VisitMismatch("住所地址不唯一，请查看")
    return values.singleOrNull().orEmpty()
}
