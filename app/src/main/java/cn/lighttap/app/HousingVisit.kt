package cn.lighttap.app

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

// A scrolled address-based task list can retain hundreds of off-screen cards in the WebView tree.
internal const val ADDRESS_LIST_READ_TIMEOUT_MS = 15_000L

internal class AddressVisit(
    val task: VisitTask,
    private val bridge: VisitUiAccess,
    private val surface: VisitSurfaceGuard,
    private val gesture: suspend (UiTree, ClickPoint) -> Unit,
    private val recheck: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    suspend fun scrollDescription(tree: UiTree, field: UiNode?) {
        val scroll = descriptionScroller(tree, field)
        val before = descriptionPositions(tree)
        scrollForm(tree, scroll)
        withTimeoutOrNull(4_000) {
            while (true) {
                val fresh = try { bridge.captureForm(VisitFormRead.LOCATE_DESCRIPTION) } catch (_: VisitReadPending) { null }
                if (fresh != null && tree.matchesWindow(fresh)) {
                    val positions = descriptionPositions(fresh)
                    if (positions.any { it != null } && positions != before) return@withTimeoutOrNull
                }
                delay(150)
            }
        }
    }

    private suspend fun scrollForm(tree: UiTree, container: UiNode) {
        fun viewport(page: UiTree, scroll: UiNode): UiBox {
            val box = scroll.bounds
            val header = page.exact("新增", true).singleOrNull()
            return box.copy(top = maxOf(box.top, header?.bounds?.bottom ?: box.top),
                bottom = minOf(box.bottom, footerTop(page) ?: box.bottom))
        }
        val box = viewport(tree, container)
        if (!box.nonEmpty) throw VisitMismatch("走访表单滚动区域不可用")
        val surfaceBounds = tree.nodes.firstOrNull { it.path == "r" }?.bounds?.takeIf { it.nonEmpty } ?: box
        surface.clear(listOf(surfaceBounds)) {
            recheck {
                val fresh = bridge.captureForm(VisitFormRead.LOCATE_DESCRIPTION)
                if (!tree.matchesWindow(fresh)) throw VisitReadPending("表单滚动区域已变化")
                val field = descriptionField(fresh)
                if (field != null && visitFieldFullyVisible(fresh, field, true)) return@recheck
                val current = descriptionScroller(fresh, field)
                val currentBox = viewport(fresh, current)
                if (!currentBox.nonEmpty) throw VisitReadPending("表单滚动区域已变化")
                val x = (currentBox.left + currentBox.right) / 2f
                val height = currentBox.bottom - currentBox.top
                val swipe = ClickPoint(0, x, currentBox.top + height * .82f, type = ActionType.SWIPE, durationMs = 380,
                    endY = currentBox.top + height * .22f)
                gesture(fresh, swipe)
            }
        }
    }
}

internal fun footerTop(tree: UiTree) = tree.exact("提交", true).singleOrNull()?.bounds?.top

internal fun descriptionField(tree: UiTree): UiNode? {
    val contract = VisitContract(tree.packageName)
    return if (contract.hasFieldLabel(tree, "走访描述")) contract.field(tree, "走访描述") else null
}

private fun addressFieldOrNull(tree: UiTree) =
    try { VisitContract(tree.packageName).field(tree, "检查地址") } catch (_: VisitMismatch) { null }

private fun descriptionPositions(tree: UiTree) =
    listOf(addressFieldOrNull(tree)?.bounds, try { descriptionField(tree)?.bounds } catch (_: VisitMismatch) { null })

internal fun descriptionScroller(tree: UiTree, field: UiNode?): UiNode {
    val anchor = field ?: addressFieldOrNull(tree)
    fun canScroll(node: UiNode) = node.scrollable && node.visible && node.enabled && node.bounds.nonEmpty
    return anchor?.let { tree.ancestors(it).firstOrNull(::canScroll) }
        ?: tree.nodes.singleOrNull(::canScroll)
        ?: throw VisitMismatch("找不到走访描述所在的滚动区域")
}

internal fun housingFormEvidence(tree: UiTree): VisitFormEvidence {
    // A scoped read can omit the source row. Keep an actually blank address
    // distinct from absent evidence so it cannot supersede the opening read.
    val residence = try { housingResidence(tree) } catch (_: VisitMismatch) {
        return VisitFormEvidence(tree.windowId, "", null)
    }
    return VisitFormEvidence(tree.windowId, hashText("房屋走访:$residence"), residence.takeIf { it.isNotEmpty() }?.let(::hashText))
}

internal fun housingAddress(tree: UiTree): String = housingResidence(tree).ifEmpty { VisitContract.ADDRESS }

private val residenceLabel = Regex("""^住\s*所\s*地\s*址\s*(?:[：:]\s*(.*))?$""", RegexOption.DOT_MATCHES_ALL)
internal val residenceRowBoundaries = setOf("所属网格", "所有权人姓名", "所有权人电话", "同行检查人", "检查地址",
    "检查类型", "走访描述", "新增", "走访记录", "提交")

/** The WebView publishes the static address between two labels, omitting the value node when blank. */
internal fun housingResidence(tree: UiTree): String {
    val markers = tree.nodes.filter { !it.editable && residenceLabel.matches(it.readableText.trim()) }
    val marker = markers.singleOrNull { node ->
        markers.none { parent -> node.path.startsWith(parent.path + "/") && parent.readableText == node.readableText }
    }
        ?: throw VisitMismatch("找不到唯一的住所地址")
    val inline = residenceLabel.matchEntire(marker.readableText.trim())!!.groupValues[1].trim()
    if (inline.isNotEmpty()) return inline
    fun following(candidate: UiNode) = tree.nodes.asSequence().filter {
        it.path.substringBeforeLast('/', "") == candidate.path.substringBeforeLast('/', "")
    }.dropWhile { it.path != candidate.path }.drop(1)
    val row = tree.ancestors(marker).getOrNull(1)
    val nearby = following(marker).take(2).toList().ifEmpty {
        if (row == null || row.path == "r") emptyList() else following(row).take(2).toList()
    }
    val values = nearby.asSequence()
        .map { node -> tree.under(node.path).filter { it.readableText.isNotBlank() || it.editable } }
        .takeWhile { row -> row.none { it.editable || canonicalLabel(it.readableText).substringBefore('：').substringBefore(':').trim('*', '＊') in residenceRowBoundaries } }
        .flatten().filterNot { it.clickable || it.scrollable }.map { it.readableText.trim() }.distinct().take(2).toList()
    if (values.size > 1) throw VisitMismatch("住所地址不唯一，请查看")
    return values.singleOrNull().orEmpty()
}
