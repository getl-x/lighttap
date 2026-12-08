package cn.lighttap.app

internal fun enterpriseFormPublished(tree: UiTree): Boolean =
    tree.has("新增") && tree.has("走访记录") && enterpriseRows(tree, "组织机构名称").isNotEmpty() && tree.has("走访描述") &&
        !VisitContract(tree.packageName).loading(tree)

private fun enterpriseRows(tree: UiTree, label: String): List<UiNode> {
    val matches = tree.nodes.filter {
        !it.editable && canonicalLabel(it.readableText).substringBefore('：').substringBefore(':') == label
    }
    return matches.filter { node ->
        matches.none { other -> other.path.startsWith(node.path + "/") && other.readableText.trim() == node.readableText.trim() }
    }
}

internal fun enterpriseAddress(tree: UiTree): String {
    val contract = VisitContract(tree.packageName)
    if (enterpriseRows(tree, "地址").size != 1) throw VisitMismatch("无法唯一读取企业表单上方的地址")
    return try {
        contract.staticValue(tree, "r", "地址")
    } catch (_: VisitMismatch) {
        throw VisitMismatch("无法唯一读取企业表单上方的地址")
    }
}

internal fun enterpriseFormEvidence(tree: UiTree): VisitFormEvidence {
    if (!enterpriseFormPublished(tree)) throw VisitMismatch("不是预期的企业走访表单")
    if (enterpriseRows(tree, "组织机构名称").size != 1) throw VisitMismatch("无法唯一核对企业机构名称")
    val contract = VisitContract(tree.packageName)
    val name = contract.staticValue(tree, "r", "组织机构名称")
    return VisitFormEvidence(tree.windowId, hashText("企业走访:$name"), hashText(enterpriseAddress(tree)))
}

private val enterpriseProgress = Regex("""([0-9]{1,7})/([0-9]{1,7})""")

/** The visit and history controls share a card with the institution and address rows. */
internal fun enterpriseListRecord(tree: UiTree, action: UiBox): VisitRecord {
    val contract = VisitContract(tree.packageName)
    if (!VisitTask.ENTERPRISE.pendingPage(tree)) throw VisitMismatch("请打开企业走访待办页")
    val histories = tree.exact("走访记录")
    val history = histories.singleOrNull { node ->
        node.visible && node.enabled && node.bounds.nonEmpty && node.bounds.right <= action.left &&
            minOf(node.bounds.bottom, action.bottom) > maxOf(node.bounds.top, action.top)
    } ?: throw VisitMismatch("无法唯一核对企业待办条目")
    fun progress(section: UiTree): List<MatchResult> = section.nodes.asSequence()
        .map { canonicalLabel(it.readableText) }.distinct().mapNotNull(enterpriseProgress::matchEntire)
        .flatMap { match -> section.exact(match.value).asSequence().map { match } }.toList()
    fun record(section: UiTree, rootPath: String, cardPath: String): VisitRecord {
        val status = progress(section).singleOrNull()
        if (section.exact("走访记录").size != 1 || status == null ||
            status.groupValues[1].toInt() >= status.groupValues[2].toInt())
            throw VisitMismatch("无法唯一核对企业待办条目")
        val name = contract.staticValue(section, rootPath, "机构名称")
        val address = contract.staticValue(section, rootPath, "机构地址")
        return VisitRecord(name, address, cardPath, history.path)
    }
    for (card in tree.ancestors(history)) {
        val section = tree.copy(nodes = tree.under(card.path))
        if (section.exact("走访记录").size != 1) break
        val statuses = progress(section).size
        if (statuses > 1) break
        if (statuses == 1) return record(section, card.path, card.path)
    }
    // Some WebViews flatten the card fields into siblings. Its button row still
    // ends the card and shares a container with both controls.
    val row = tree.ancestors(history).firstOrNull {
        it.bounds.right >= action.right && it.bounds.top <= action.top && it.bounds.bottom >= action.bottom &&
            histories.count { label -> label.path.startsWith(it.path + "/") } == 1
    } ?: throw VisitMismatch("无法唯一核对企业待办条目")
    val parent = tree.node(row.path.substringBeforeLast('/'))
    val siblings = tree.nodes.filter { it.path.substringBeforeLast('/', "") == parent.path }
    val before = siblings.takeWhile { it.path != row.path }
    val previousRow = before.indexOfLast { node ->
        histories.any { it.path == node.path || it.path.startsWith(node.path + "/") }
    }
    val section = tree.copy(nodes = listOf(parent) + (before.drop(previousRow + 1) + row).flatMap { tree.under(it.path) })
    return record(section, parent.path, row.path)
}
