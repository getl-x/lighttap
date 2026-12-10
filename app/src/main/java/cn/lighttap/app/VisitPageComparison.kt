package cn.lighttap.app

internal fun sameVisitPage(before: UiTree, after: UiTree, task: VisitTask = VisitTask.POPULATION): Boolean {
    if (!before.matchesWindow(after)) return false
    val contract = VisitContract(before.packageName)
    if (contract.hasFieldLabel(before, "检查地址") || contract.hasFieldLabel(after, "检查地址"))
        return sameVisitSubmission(task, before, after)
    if (before == after) return true
    if (task.usesAddressForm) return false
    val oldKey = listKey(before) ?: return false
    val newKey = listKey(after) ?: return false
    return oldKey == newKey && safetyNodes(before) == safetyNodes(after)
}

internal fun sameVisitFormContents(task: VisitTask, before: UiTree, after: UiTree): Boolean = try {
    val contract = VisitContract(before.packageName)
    before.matchesWindow(after) && task.formEvidence(before).matches(task.formEvidence(after)) &&
        contract.fieldValue(before, "检查地址") == contract.fieldValue(after, "检查地址") &&
        contract.fieldValue(before, "走访描述") == contract.fieldValue(after, "走访描述")
} catch (_: VisitMismatch) { false }

internal fun sameVerifiedVisitForm(task: VisitTask, before: UiTree, after: UiTree): Boolean {
    if (!sameVisitFormContents(task, before, after)) return false
    if (task.usesAddressForm) return true
    return sameNormalChoice(before, after)
}

private fun sameNormalChoice(before: UiTree, after: UiTree): Boolean {
    val contract = VisitContract(before.packageName)
    return try {
        when (contract.normalState(after)) {
            ChoiceResult.NORMAL -> true
            ChoiceResult.ABNORMAL -> false
            // A visual result applies only to the controls verified by the driver.
            ChoiceResult.UNKNOWN -> listOf("正常", "异常").all { label ->
                val choice = contract.choiceButton(before, label)
                val current = contract.choiceButton(after, label)
                sameClickTarget(choice, current) && sameVisitClickArea(before, after, choice, current)
            }
        }
    } catch (_: VisitMismatch) { false }
}

internal fun visitFieldLabel(before: UiTree, requested: UiNode): String {
    val contract = VisitContract(before.packageName)
    for (label in listOf("检查地址", "走访描述")) {
        val field = try { contract.field(before, label) } catch (_: VisitMismatch) { null }
        if (field == requested) return label
    }
    throw VisitPageChangedBeforeAction()
}

/** Re-find the current input without comparing other inputs or form rows. */
internal fun visitFieldForWrite(
    task: VisitTask, before: UiTree, requested: UiNode, after: UiTree, expectedValue: String? = null,
): UiNode {
    if (!before.matchesWindow(after)) throw VisitPageChangedBeforeAction()
    val contract = VisitContract(before.packageName)
    val label = visitFieldLabel(before, requested)
    val field = contract.field(after, label)
    if (contract.value(field) != contract.value(requested)) throw VisitPageChangedBeforeAction()
    if (label == "检查地址" && task.usesAddressForm) {
        val original = expectedValue ?: try { task.expectedAddress(before) } catch (_: VisitMismatch) { null }
        val current = try {
            if (task == VisitTask.HOUSING) housingResidence(after).takeIf { it.isNotEmpty() }
            else task.expectedAddress(after)
        } catch (_: VisitMismatch) { null }
        if (current != null && current != original) throw VisitPageChangedBeforeAction()
    }
    if (label == "走访描述" && task == VisitTask.POPULATION &&
        !sameNormalChoice(before, after)) throw VisitPageChangedBeforeAction()
    if (!visitFieldFullyVisible(after, field, task.usesAddressForm)) throw VisitFieldNotVisible()
    return field
}

private fun sameVisitSubmission(task: VisitTask, before: UiTree, after: UiTree): Boolean {
    if (!sameVerifiedVisitForm(task, before, after)) return false
    return try {
        val contract = VisitContract(before.packageName)
        val button = contract.submit(before)
        val current = contract.submit(after)
        sameClickTarget(button, current) && sameVisitClickArea(before, after, button, current)
    } catch (_: VisitMismatch) { false }
}

internal fun matchesVisitFormClick(task: VisitTask, before: UiTree, button: UiNode, after: UiTree): Boolean {
    return currentVisitFormClick(task, before, button, after) != null
}

/** The WebView may renumber a button while keeping its semantic target and position. */
internal fun currentVisitFormClick(task: VisitTask, before: UiTree, button: UiNode, after: UiTree): UiNode? {
    if (!sameVerifiedVisitForm(task, before, after)) return null
    val contract = VisitContract(before.packageName)
    val submit = try { contract.submit(before) } catch (_: VisitMismatch) { null }
    return try {
        val current = if (button == submit) contract.submit(after)
            else if (debugVisitBackButton(before) == button) debugVisitBackButton(after) else return null
        current.takeIf { sameClickTarget(button, it) && sameVisitClickArea(before, after, button, it) }
    } catch (_: VisitMismatch) { null }
}

private fun sameClickTarget(before: UiNode, after: UiNode) =
    before.copy(path = "") == after.copy(path = "")

private fun sameVisitClickArea(before: UiTree, after: UiTree, oldButton: UiNode, newButton: UiNode): Boolean {
    fun overlappingControls(tree: UiTree, button: UiNode) = tree.nodes.filter {
        it.visible && (it.clickable || it.editable || it.className.endsWith("Dialog")) &&
            it.bounds.intersects(button.bounds) && it.path != button.path &&
            !it.path.startsWith("${button.path}/") && !button.path.startsWith("${it.path}/")
    }
    return overlappingControls(before, oldButton) == overlappingControls(after, newButton)
}

private fun listKey(tree: UiTree): List<Any>? = try {
    val contract = VisitContract(tree.packageName)
    if (contract.loading(tree)) null
    else {
        val records = contract.records(tree)
        listOf("list", records.map { listOf(it.fingerprint, it.cardPath, it.actionPath, tree.node(it.actionPath)) })
    }
} catch (_: VisitMismatch) { null }

private val countdownDecoration = Regex("倒计时[0-9]{1,5}天")
private fun safetyNodes(tree: UiTree): List<UiNode> = tree.nodes.asSequence()
    .filter { it.visible || it.editable || it.clickable || it.selected || it.checked || it.scrollable }
    .map { node ->
        if (!node.editable && !node.clickable && !node.selected && !node.checked && !node.scrollable &&
            countdownDecoration.matches(canonicalLabel(node.readableText)) &&
            (node.description.isBlank() || canonicalLabel(node.description) == canonicalLabel(node.text)) &&
            tree.under(node.path).size == 1)
            node.copy(text = "[countdown]", description = "")
        else node
    }.toList()
