package cn.lighttap.app

enum class VisitFormRead { OPEN, ADDRESS, LOCATE_DESCRIPTION, DESCRIPTION, FINISH }

private val editLabels = setOf("检查地址", "走访描述", "姓名", "居住地址", "身份证")
private val choiceLabels = setOf("正常", "异常")
private val rowBoundaries = editLabels + residenceRowBoundaries +
    setOf("地址", "组织机构名称", "所属网格", "检查类型")

/** Select the control data to fetch after discovering labels and paths. */
internal fun VisitFormRead.controlPaths(tree: UiTree, task: VisitTask): Set<String> {
    val contract = VisitContract(tree.packageName)
    val fields = when (this) {
        VisitFormRead.OPEN, VisitFormRead.ADDRESS -> setOf("检查地址")
        VisitFormRead.LOCATE_DESCRIPTION, VisitFormRead.DESCRIPTION, VisitFormRead.FINISH -> setOf("检查地址", "走访描述")
    }
    val source = when (task) {
        VisitTask.HOUSING -> "住所地址"
        VisitTask.ENTERPRISE -> "地址"
        VisitTask.POPULATION -> null
    }
    val recordLabels = when (task) {
        VisitTask.HOUSING -> emptySet()
        VisitTask.ENTERPRISE -> setOf("组织机构名称")
        VisitTask.POPULATION -> setOf("姓名", "居住地址")
    }
    val staticLabels = when (this) {
        VisitFormRead.OPEN -> recordLabels + listOfNotNull(source)
        VisitFormRead.ADDRESS -> listOfNotNull(source).toSet()
        VisitFormRead.LOCATE_DESCRIPTION, VisitFormRead.DESCRIPTION, VisitFormRead.FINISH -> emptySet()
    }
    val labels = editLabels + when (this) {
        VisitFormRead.OPEN -> setOf("新增")
        VisitFormRead.ADDRESS -> setOf("提交")
        VisitFormRead.LOCATE_DESCRIPTION, VisitFormRead.DESCRIPTION -> setOf("新增", "提交")
        VisitFormRead.FINISH -> setOf("新增", "提交", "返回", "\ue668")
    } + if (task == VisitTask.POPULATION &&
        this in setOf(VisitFormRead.OPEN, VisitFormRead.DESCRIPTION, VisitFormRead.FINISH)) choiceLabels else emptySet()
    fun label(node: UiNode) = canonicalLabel(node.readableText).substringBefore('：').substringBefore(':')
        .trim('*', '＊')
    val paths = linkedSetOf<String>()
    fun retain(node: UiNode) { tree.ancestors(node).forEach { paths += it.path } }
    fun retainAdjacent(siblings: Sequence<UiNode>, housing: Boolean) {
        for ((index, sibling) in siblings.take(2).withIndex()) {
            val row = tree.under(sibling.path)
            val boundaries = row.filter { it.editable || label(it) in rowBoundaries }
            if (boundaries.isNotEmpty()) {
                boundaries.filterNot { it.editable }.forEach(::retain)
                break
            }
            if (index == 0 || housing) row.forEach(::retain)
        }
    }
    for (node in tree.nodes) {
        if (node.editable) continue
        val text = canonicalLabel(node.readableText).trim('*', '＊').trimEnd(':', '：').trim('*', '＊')
        val name = label(node)
        if (text in labels || this == VisitFormRead.LOCATE_DESCRIPTION && node.scrollable) retain(node)
        if (name in staticLabels) {
            retain(node)
            if (text != name) continue
            val parent = node.path.substringBeforeLast('/', "")
            val siblings = tree.nodes.filter { it.path.substringBeforeLast('/', "") == parent }
            val adjacent = siblings.dropWhile { it.path != node.path }.drop(1)
            // A flattened label can be followed by a value and a row boundary.
            // An inline label inside a wrapper can publish the value as a sibling of the wrapper.
            retainAdjacent(adjacent.asSequence(), name == "住所地址")
            if (adjacent.isEmpty()) {
                val outer = tree.ancestors(node).getOrNull(1)
                val outerParent = outer?.path?.substringBeforeLast('/', "")
                if (outer != null && outerParent != null) {
                    val outerSiblings = tree.nodes.asSequence().filter { it.path.substringBeforeLast('/', "") == outerParent }
                    retainAdjacent(outerSiblings.dropWhile { it.path != outer.path }.drop(1), name == "住所地址")
                }
            }
        }
    }
    for (field in fields) {
        try { retain(contract.field(tree, field)) } catch (_: VisitMismatch) { /* The reader can wait for this field. */ }
    }
    return paths
}
