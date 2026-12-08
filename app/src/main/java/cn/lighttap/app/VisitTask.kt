package cn.lighttap.app

internal enum class VisitTask(val title: String, val id: String, private val listTitleSuffix: String?) {
    POPULATION("人口走访", "population", null),
    HOUSING("房屋走访", "housing", "房屋信息巡查走访任务"),
    ENTERPRISE("企业走访", "enterprise", "法人企业巡查走访任务");

    val usesAddressForm get() = this != POPULATION
    val listReadTimeoutMs get() = if (usesAddressForm) ADDRESS_LIST_READ_TIMEOUT_MS else VisitObservation.READ_TIMEOUT_MS

    fun ownsList(tree: UiTree): Boolean {
        val suffix = listTitleSuffix
        if (suffix == null) return entries.none { it != POPULATION && it.ownsList(tree) }
        return tree.nodes.any { it.visible && !it.editable && canonicalLabel(it.readableText).endsWith(suffix) }
    }

    fun pendingPage(tree: UiTree): Boolean = ownsList(tree) && VisitContract(tree.packageName).pendingListSelected(tree)

    fun visitButton(tree: UiTree): UiNode? {
        if (!ownsList(tree)) return null
        val contract = VisitContract(tree.packageName)
        if (!usesAddressForm) return contract.visitButton(tree)
        if (!contract.pendingListSelected(tree) || contract.loading(tree)) return null
        // Fixed search controls can cover the first few pixels of a scrolled card.
        val searchBottom = tree.nodes.filter { it.visible && it.editable }.maxOfOrNull { it.bounds.bottom }
        val tabsBottom = tree.exact("待办", true).single().bounds.bottom
        return contract.visitButton(tree, visibleBelow = maxOf(tabsBottom, searchBottom ?: tabsBottom))
    }

    fun formPublished(tree: UiTree): Boolean = when (this) {
        POPULATION -> tree.has("新增") && tree.has("走访记录") && tree.has("正常") && tree.has("异常") &&
            !VisitContract(tree.packageName).loading(tree)
        HOUSING -> housingFormPublished(tree)
        ENTERPRISE -> enterpriseFormPublished(tree)
    }

    fun formEvidence(tree: UiTree): VisitFormEvidence = when (this) {
        POPULATION -> VisitContract(tree.packageName).formEvidence(tree)
        HOUSING -> housingFormEvidence(tree)
        ENTERPRISE -> enterpriseFormEvidence(tree)
    }

    fun expectedAddress(tree: UiTree): String = when (this) {
        POPULATION -> VisitContract.ADDRESS
        HOUSING -> housingAddress(tree)
        ENTERPRISE -> enterpriseAddress(tree)
    }

    fun samePage(before: UiTree, after: UiTree): Boolean =
        if (this == POPULATION) sameVisitPage(before, after) else sameAddressVisitPage(before, after)

    private fun sameAddressVisitPage(before: UiTree, after: UiTree): Boolean {
        if (before == after) return true
        if (before.packageName != after.packageName || before.windowId != after.windowId) return false
        if (!formPublished(before) || !formPublished(after)) return false
        return try {
            val contract = VisitContract(before.packageName)
            fun controls(tree: UiTree) = tree.nodes.filter { it.editable || it.clickable || it.scrollable || it.selected || it.checked }
            formEvidence(before).matches(formEvidence(after)) &&
                contract.submit(before) == contract.submit(after) && controls(before) == controls(after)
        } catch (_: VisitMismatch) { false }
    }
}
