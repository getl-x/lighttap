package cn.lighttap.app

/** The WebView's blue form header has its own back arrow, below the app toolbar. */
internal fun debugVisitBackButton(tree: UiTree): UiNode {
    val title = tree.exact("新增", visibleOnly = true).singleOrNull()
        ?: throw VisitMismatch("无法确认走访表单标题")
    val titleParents = tree.ancestors(title)
    val arrows = tree.nodes.filter {
        it.visible && it.enabled && it.bounds.nonEmpty && !it.editable &&
            canonicalLabel(it.readableText) in setOf("\ue668", "返回")
    }
    return arrows.mapNotNull { arrow ->
        val parents = tree.ancestors(arrow)
        val button = parents.firstOrNull { it.clickable && it.enabled && it.visible && it.bounds.nonEmpty }
            ?: return@mapNotNull null
        val header = titleParents.firstOrNull { it in parents } ?: return@mapNotNull null
        val box = button.bounds
        if (header.path == "r" || box.right > title.bounds.left || box.left != header.bounds.left ||
            box.top > title.bounds.top || box.bottom < title.bounds.bottom ||
            box.top < header.bounds.top || box.bottom > header.bounds.bottom ||
            header.bounds.bottom - header.bounds.top > (header.bounds.right - header.bounds.left) / 3) {
            return@mapNotNull null
        }
        button
    }.distinctBy { it.path }.singleOrNull() ?: throw VisitMismatch("无法确认蓝色标题栏左上角的返回按钮")
}

/** A separate driver in debug mode cannot write or clear formal submission records. */
internal object DebugVisitFence : VisitSubmissionFence {
    override val hash: String? get() = null
    override val target: String? get() = null
    override fun mark(hash: String, target: String) = false
    override fun clear() = true
}
