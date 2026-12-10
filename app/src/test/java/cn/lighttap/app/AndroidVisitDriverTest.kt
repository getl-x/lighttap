package cn.lighttap.app

import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidVisitDriverTest {
    private val bounds = UiBox(0, 0, 720, 1604)
    private fun listTree() = UiTree("fixture", 1, listOf(
        UiNode("r", bounds = bounds), UiNode("r/0", text = "待办", selected = true), UiNode("r/1", text = "已完成"),
        UiNode("r/2", bounds = UiBox(0, 100, 700, 500)),
        UiNode("r/2/0", text = "样例甲", bounds = UiBox(20, 120, 120, 160)),
        UiNode("r/2/1", text = "身份证：示例", bounds = UiBox(20, 170, 300, 200)),
        UiNode("r/2/2", text = "居住地址：测试地址", bounds = UiBox(20, 220, 500, 260)),
        UiNode("r/2/3", text = "0/1"), UiNode("r/2/4", text = "走访记录", clickable = true, bounds = UiBox(300, 330, 470, 380)),
        UiNode("r/2/5", text = "走访", clickable = true, bounds = UiBox(500, 330, 680, 380)),
    ))
    private fun formTree() = UiTree("fixture", 2, listOf(
        UiNode("r", bounds = bounds), UiNode("r/0", text = "新增"), UiNode("r/1", text = "走访记录"),
        UiNode("r/2", bounds = bounds), UiNode("r/2/0", text = "姓名"), UiNode("r/2/1", text = "样例甲"),
        UiNode("r/3", bounds = bounds), UiNode("r/3/0", text = "居住地址"), UiNode("r/3/1", text = "测试地址"),
        UiNode("r/4", bounds = bounds), UiNode("r/4/0", text = "检查地址"), UiNode("r/4/1", editable = true),
        UiNode("r/5", bounds = bounds), UiNode("r/5/0", text = "走访描述"), UiNode("r/5/1", editable = true),
        UiNode("r/6", text = "正常", selected = true, clickable = true), UiNode("r/7", text = "异常", clickable = true),
        UiNode("r/8", text = "提交", clickable = true), UiNode("r/9", text = "decorative"),
    ))
    private class Fence(private val now: () -> Long = { 0 }) : VisitSubmissionFence {
        override var hash: String? = null
        override var target: String? = null
        override var pendingClickMs: Long? = null
        override var pendingAnchorMs: Long? = null
        var lastStamp: Long? = null
        var refuseClear = false
        var onClear: () -> Unit = {}
        override fun mark(hash: String, target: String): Boolean { this.hash = hash; this.target = target; return true }
        override fun clear(): Boolean { if (refuseClear) return false; hash = null; target = null; pendingClickMs = null; pendingAnchorMs = null; onClear(); return true }
        override fun recordSubmission(): Boolean { lastStamp = now(); return true }
        override fun recordClick(at: Long): Boolean { pendingClickMs = at; lastStamp = at; return true }
        override fun confirmSubmission(at: Long): Boolean { pendingAnchorMs = pendingAnchorMs ?: at; lastStamp = pendingAnchorMs; return true }
        override fun submissionWaitMs(intervalMs: Long): Long = lastStamp?.let { (intervalMs - (now() - it)).coerceAtLeast(0) } ?: 0
    }
    private inner class Ui(private val now: () -> Long) : VisitUiAccess {
        override val target = "fixture"
        override var lastClickDispatchMs: Long? = null
        var form = formTree()
        var opened = false
        var submitted = false
        var publicationDelay = 0L
        var refreshDelay = 0L
        private var readyAt = 0L
        val actions = mutableListOf<String>()
        var failAfterSubmit = false
        var listOverride: UiTree? = null
        var ignoredNavigationClicks = 0
        var navigationClicks = 0
        var rejectedNavigationClicks = 0
        var blockedNavigationClicks = 0
        var captures = 0
        var preparationFailure = false
        var rejectSubmitBeforeDispatch = false
        var prepared = 0
        override suspend fun prepareSubmit(tree: UiTree, node: UiNode) {
            prepared++
            if (preparationFailure) throw VisitPreActionMismatch("图像按钮识别不唯一或置信度不足，已暂停")
        }
        override suspend fun openVisit(tree: UiTree, node: UiNode) {
            navigationClicks++
            if (blockedNavigationClicks > 0) { blockedNavigationClicks--; throw VisitPreActionMismatch("悬浮内容遮挡目标控件，请移开或收起后继续") }
            if (rejectedNavigationClicks > 0) { rejectedNavigationClicks--; throw VisitNavigationRejected() }
            if (ignoredNavigationClicks > 0) { ignoredNavigationClicks--; actions += "走访"; return }
            perform(tree, node, AccessibilityNodeInfo.ACTION_CLICK)
        }
        override suspend fun capture(): UiTree {
            captures++
            listOverride?.let { return it }
            if (submitted) return if (now() < readyAt) form else listTree().copy(nodes = listTree().nodes.take(3) + UiNode("r/empty", text = "暂无待办"))
            if (opened) return if (now() < readyAt) form.copy(nodes = form.nodes.take(3)) else form
            return listTree()
        }
        override suspend fun perform(tree: UiTree, node: UiNode, action: Int, value: String?) {
            currentCoroutineContext().ensureActive()
            if (node.text == "提交" && rejectSubmitBeforeDispatch) awaitVisitGesture { false }
            actions += if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) node.path else node.text
            when {
                value != null -> form = form.copy(nodes = form.nodes.map { if (it.path == node.path) it.copy(text = value) else it })
                node.text == "走访" -> { listOverride = null; opened = true; readyAt = now() + publicationDelay }
                node.text == "提交" -> { lastClickDispatchMs = now(); submitted = true; readyAt = now() + refreshDelay; if (failAfterSubmit) throw VisitMismatch("accepted_but_callback_lost") }
            }
        }
    }
    private fun TestScope.runner(driver: VisitDriver) = VisitRunner(backgroundScope, driver, { testScheduler.currentTime })
    private val plan = VisitSettings(targetPackage = "fixture")

    @Test fun fillDoesNotRetryOnAnotherRecordOrAfterAnUncertainWrite() = runTest {
        for (changedRecord in listOf(true, false)) {
            val now = { testScheduler.currentTime }
            val ui = Ui(now)
            var writeAttempts = 0
            val bridge = object : VisitUiAccess by ui {
                override suspend fun perform(tree: UiTree, node: UiNode, action: Int, value: String?) {
                    assertEquals(AccessibilityNodeInfo.ACTION_SET_TEXT, action)
                    writeAttempts++
                    if (changedRecord) {
                        ui.form = ui.form.copy(nodes = ui.form.nodes.map {
                            if (it.path == "r/2/1") it.copy(text = "另一条记录") else it
                        })
                        throw VisitPageChangedBeforeAction()
                    }
                    ui.perform(tree, node, action, value)
                    throw VisitMismatch("系统未确认本次控件操作，已暂停")
                }
            }
            val driver = AndroidVisitDriver(bridge, VisitChoiceVerifier { _, _ -> }, Fence(now), now)
            driver.execute(VisitStep.OPEN_FORM)
            driver.execute(VisitStep.WAIT_FORM)
            val stopped = try {
                driver.execute(VisitStep.FILL_ADDRESS)
                error("Expected a pause")
            } catch (failure: VisitMismatch) {
                failure.reason
            }
            assertEquals(if (changedRecord) "运行期间表单记录已变化，已暂停" else "系统未确认本次控件操作，已暂停", stopped)
            assertEquals(1, writeAttempts)
            assertEquals(if (changedRecord) "" else VisitContract.ADDRESS, ui.form.node("r/4/1").text)
        }
    }

    @Test fun debugPopulationReturnsViaTheFormHeaderWithoutTouchingSubmit() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply {
            form = form.copy(nodes = form.nodes.map {
                if (it.path == "r/0") it.copy(path = "r/header/title", bounds = UiBox(328, 212, 391, 253)) else it
            } + listOf(
                UiNode("r/header", bounds = UiBox(0, 192, 720, 275)),
                UiNode("r/header/back", clickable = true, bounds = UiBox(0, 192, 90, 275)),
                UiNode("r/header/back/icon", text = "\ue668", bounds = UiBox(25, 217, 56, 248)),
            ))
        }
        var returns = 0
        val debugControls = object : VisitUiAccess by ui {
            override suspend fun perform(tree: UiTree, node: UiNode, action: Int, value: String?) {
                assertEquals("r/header/back", node.path)
                assertEquals(AccessibilityNodeInfo.ACTION_CLICK, action)
                returns++
                ui.opened = false
            }
        }
        val fence = Fence().apply { mark("existing-formal-run", "fixture") }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime },
            debugControls = debugControls)
        val task = runner(driver)
        task.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(task.state.value.message, VisitStatus.COMPLETED, task.state.value.status)
        assertEquals(1, returns)
        assertFalse(ui.submitted)
        assertEquals(0, ui.prepared)
        assertEquals("existing-formal-run", fence.hash)
    }

    @Test fun clearingRuntimeResetsPendingRoundButPreservesSubmissionCooldown() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { refreshDelay = 60_000 }
        val fence = Fence { testScheduler.currentTime }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        val task = runner(driver)
        task.start(plan, VisitExecution.FORMAL); advanceTimeBy(3_000); runCurrent()
        assertTrue(driver.pendingSubmission); assertEquals(VisitStep.WAIT_LIST, task.state.value.step)
        val stamp = fence.lastStamp
        assertTrue(task.clearRuntime())
        assertEquals(VisitStatus.IDLE, task.state.value.status)
        assertEquals(VisitStep.FIND_LIST, task.state.value.step)
        assertEquals(0L, task.state.value.rounds); assertFalse(driver.pendingSubmission)
        assertEquals(stamp, fence.lastStamp); assertTrue(driver.submissionWaitMs(61_000) > 0)
        val actions = ui.actions.size
        advanceTimeBy(70_000); runCurrent(); assertEquals(actions, ui.actions.size)
        ui.submitted = false; ui.opened = false; ui.refreshDelay = 0; ui.form = formTree()
        task.start(plan, VisitExecution.FORMAL); advanceTimeBy(3_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, task.state.value.status)
        assertEquals(2, ui.actions.count { it == "提交" })
    }
    @Test fun failedCacheClearingRetainsPendingProtectionAndReportsFailure() = runTest {
        val ui = Ui { testScheduler.currentTime }
        val fence = Fence().apply { mark("pending", "fixture"); refuseClear = true }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        val task = runner(driver)
        assertFalse(task.clearRuntime())
        assertTrue(driver.pendingSubmission); assertTrue(task.state.value.message.contains("清理失败"))
        assertTrue(ui.actions.isEmpty())
    }
    @Test fun clearingAnUnfinishedStepCancelsOldWorkerBeforeRemovingMarker() = runTest {
        var pending = false
        var cancelled = false
        var dispatches = 0
        val driver = object : VisitDriver {
            override val pendingSubmission get() = pending
            override suspend fun begin() = Unit
            override suspend fun validate(step: VisitStep) = Unit
            override suspend fun execute(step: VisitStep): VisitEffect {
                if (step == VisitStep.SUBMIT) {
                    pending = true; dispatches++
                    try { delay(10_000) } finally { cancelled = true }
                }
                return VisitEffect()
            }
            override fun release() = Unit
            override suspend fun clearRuntime(): Boolean { assertTrue(cancelled); pending = false; return true }
        }
        val task = runner(driver)
        task.start(plan, VisitExecution.FORMAL); runCurrent(); assertTrue(pending)
        assertTrue(task.clearRuntime()); assertFalse(pending)
        advanceTimeBy(20_000); runCurrent()
        assertEquals(1, dispatches); assertEquals(VisitStatus.IDLE, task.state.value.status)
    }
    private suspend fun readyForm(driver: AndroidVisitDriver) {
        driver.begin()
        for (step in listOf(VisitStep.FIND_LIST, VisitStep.OPEN_FORM, VisitStep.WAIT_FORM,
            VisitStep.FILL_ADDRESS, VisitStep.LOCATE_DESCRIPTION, VisitStep.FILL_DESCRIPTION, VisitStep.VERIFY_FORM)) driver.execute(step)
    }
    @Test fun provenUndispatchedSubmissionReturnsToSubmitAndCanBeExplicitlyRetried() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { rejectSubmitBeforeDispatch = true }
        val fence = Fence()
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL); advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(VisitStep.SUBMIT, runner.state.value.step)
        assertFalse(driver.pendingSubmission)
        assertEquals(0, ui.actions.count { it == "提交" })
        ui.rejectSubmitBeforeDispatch = false
        runner.resume(); advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1, ui.actions.count { it == "提交" })
    }

    @Test fun failedClearAfterProvenRejectionStillKeepsTheFenceAndCannotRetrySubmit() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { rejectSubmitBeforeDispatch = true }
        val fence = Fence().apply { refuseClear = true }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL); advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(VisitStep.WAIT_LIST, runner.state.value.step)
        assertTrue(driver.pendingSubmission)
        assertTrue(runner.state.value.message.contains("清除失败"))
        ui.rejectSubmitBeforeDispatch = false
        runner.resume(); advanceTimeBy(121_000); runCurrent()
        assertEquals(0, ui.actions.count { it == "提交" })
        assertTrue(driver.pendingSubmission)
    }

    @Test fun pausedReturnWaitResumesWithoutAnotherSubmit() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { refreshDelay = 5_000 }
        val fence = Fence { testScheduler.currentTime }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(1_000); runCurrent()
        assertTrue(driver.pendingSubmission)
        runner.pause(); advanceTimeBy(6_000)
        runner.resume(); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(7_000L, driver.lastConfirmation!!.anchorMs)
        assertEquals(1, ui.actions.count { it == "提交" })
    }
    @Test fun preparedSubmissionUsesOneFreshReadAtTheDeadline() = runTest {
        val ui = Ui { testScheduler.currentTime }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        readyForm(driver); driver.prepareSubmission()
        val captured = ui.captures
        advanceTimeBy(1000)
        driver.execute(VisitStep.SUBMIT)
        assertEquals(1, ui.captures - captured)
        assertEquals(1, ui.actions.count { it == "提交" })
    }
    @Test fun changedFieldAfterEarlyPreparationCannotSubmit() = runTest {
        val ui = Ui { testScheduler.currentTime }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        readyForm(driver); driver.prepareSubmission()
        ui.form = ui.form.copy(nodes = ui.form.nodes.map { if (it.path == "r/5/1") it.copy(text = "changed") else it })
        try { driver.execute(VisitStep.SUBMIT); fail("Changed value submitted") } catch (_: VisitMismatch) { }
        assertFalse(driver.pendingSubmission)
        assertFalse(ui.actions.contains("提交"))
    }
    @Test fun oldPreparationIsRecheckedBeforeSubmission() = runTest {
        val ui = Ui { testScheduler.currentTime }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        readyForm(driver); driver.prepareSubmission()
        val count = ui.prepared
        advanceTimeBy(3001)
        driver.execute(VisitStep.SUBMIT)
        assertEquals(count + 1, ui.prepared)
        assertEquals(1, ui.actions.count { it == "提交" })
    }

    @Test fun invalidatedPreparationRequiresAFullRecheckAndExplicitAbnormalStillBlocks() = runTest {
        val ui = Ui { testScheduler.currentTime }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        readyForm(driver); driver.prepareSubmission()
        val preparations = ui.prepared
        driver.invalidatePrepared()
        driver.execute(VisitStep.SUBMIT)
        assertEquals(preparations + 1, ui.prepared)
        assertEquals(1, ui.actions.count { it == "提交" })

        val abnormalUi = Ui { testScheduler.currentTime }
        val abnormalDriver = AndroidVisitDriver(abnormalUi, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        readyForm(abnormalDriver); abnormalDriver.prepareSubmission()
        abnormalUi.form = abnormalUi.form.copy(nodes = abnormalUi.form.nodes.map {
            when (it.path) { "r/6" -> it.copy(selected = false); "r/7" -> it.copy(selected = true); else -> it }
        })
        try { abnormalDriver.execute(VisitStep.SUBMIT); fail("Abnormal state submitted") } catch (_: VisitMismatch) { }
        assertFalse(abnormalDriver.pendingSubmission)
        assertFalse(abnormalUi.actions.contains("提交"))
    }

    @Test fun imagePreparationFailureDoesNotMarkOrSubmitAndCanBeRetried() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { preparationFailure = true }
        val fence = Fence { testScheduler.currentTime }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan.copy(recognition = VisitRecognition.IMAGE), VisitExecution.FORMAL)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(VisitStep.SUBMIT, runner.state.value.step)
        assertFalse(driver.pendingSubmission)
        assertEquals(0, ui.actions.count { it == "提交" })
        ui.preparationFailure = false
        runner.resume(); advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1, ui.actions.count { it == "提交" })
        assertEquals(2, ui.prepared)
    }
    @Test fun switchingToImageAfterUnconfirmedSubmissionOnlyChecksResult() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { failAfterSubmit = true }
        val fence = Fence { testScheduler.currentTime }
        var recognition = VisitRecognition.CONTROLS
        var imageClicks = 0
        val images = object : VisitUiAccess by ui {
            override suspend fun openVisit(tree: UiTree, node: UiNode) { imageClicks++; ui.openVisit(tree, node) }
            override suspend fun perform(tree: UiTree, node: UiNode, action: Int, value: String?) {
                if (action == AccessibilityNodeInfo.ACTION_CLICK) imageClicks++
                ui.perform(tree, node, action, value)
            }
        }
        val bridge = SelectedVisitUiAccess({ recognition }, ui, images)
        val driver = AndroidVisitDriver(bridge, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL); advanceTimeBy(2000); runCurrent()
        assertTrue(driver.pendingSubmission)
        assertEquals(1, ui.actions.count { it == "提交" })
        runner.stop(); recognition = VisitRecognition.IMAGE
        runner.start(plan.copy(recognition = recognition), VisitExecution.FORMAL); advanceTimeBy(2000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1, ui.actions.count { it == "提交" })
        assertEquals(0, imageClicks)
        assertFalse(driver.pendingSubmission)
    }

    @Test fun ignoredOpenClickDoesNotCountAndContinueActuallyRetriesNavigation() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { ignoredNavigationClicks = 1 }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(6_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(VisitStep.OPEN_FORM, runner.state.value.step)
        assertEquals(0L, runner.state.value.rounds)
        assertTrue(runner.state.value.message.contains("未打开表单"))
        assertEquals(listOf("走访"), ui.actions)
        assertEquals(1, ui.navigationClicks)
        runner.resume(); advanceTimeBy(3_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1L, runner.state.value.rounds)
        assertEquals(2, ui.navigationClicks)
        assertEquals(1, ui.actions.count { it == "提交" })
    }

    @Test fun manualFormAfterNavigationTimeoutDoesNotTriggerAnotherAction() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { ignoredNavigationClicks = 1 }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(6_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        ui.opened = true
        runner.resume(); advanceTimeBy(3_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(1, ui.navigationClicks)
        assertEquals(listOf("走访"), ui.actions)
    }
    @Test fun rejectedNodeActionCanRetryWithoutWaitingForAFormThatWasNeverOpened() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { rejectedNavigationClicks = 1 }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(VisitStep.OPEN_FORM, runner.state.value.step)
        assertEquals(0L, runner.state.value.rounds)
        assertTrue(ui.actions.isEmpty())
        runner.resume(); advanceTimeBy(3_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1, ui.actions.count { it == "走访" })
        assertEquals(1, ui.actions.count { it == "提交" })
    }

    @Test fun rejectedVisitControlUsesOneFreshScreenshotFallback() = runTest {
        val now = { testScheduler.currentTime }
        val ui = Ui(now).apply { rejectedNavigationClicks = 1 }
        var screenshots = 0
        var taps = 0
        val bridge = object : VisitUiAccess by ui {
            override suspend fun findVisitImage(tree: UiTree): VisitImageTarget {
                screenshots++
                return VisitImageTarget(UiBox(530, 340, 560, 360), now())
            }
            override suspend fun openVisitImage(tree: UiTree, image: VisitImageTarget) {
                taps++
                ui.opened = true
            }
        }
        val runner = runner(AndroidVisitDriver(bridge, VisitChoiceVerifier { _, _ -> }, Fence(now), now))
        runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(3_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1, ui.navigationClicks)
        assertEquals(1, screenshots)
        assertEquals(1, taps)
        assertEquals(1, ui.actions.count { it == "提交" })
    }

    @Test fun blockedBeforeDispatchKeepsOpenStepAndDoesNotWaitForUnopenedForm() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { blockedNavigationClicks = 1 }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(VisitStep.OPEN_FORM, runner.state.value.step)
        assertFalse(ui.opened); assertTrue(ui.actions.isEmpty()); assertEquals(0L, runner.state.value.rounds)
        runner.resume(); advanceTimeBy(3_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1, ui.actions.count { it == "走访" }); assertEquals(1, ui.actions.count { it == "提交" })
    }

    @Test fun manuallyOpenedDifferentRecordIsRejectedWithoutAnotherClickOrSubmit() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { ignoredNavigationClicks = 1 }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(6_000); runCurrent()
        ui.opened = true
        ui.form = ui.form.copy(nodes = ui.form.nodes.map { if (it.path == "r/2/1") it.copy(text = "样例乙") else it })
        runner.resume(); advanceTimeBy(1_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(0L, runner.state.value.rounds)
        assertEquals(1, ui.navigationClicks)
        assertEquals(listOf("走访"), ui.actions)
    }

    @Test fun sourceListWithLoadingDoesNotTriggerAnotherNavigationClick() = runTest {
        val page = listTree().copy(nodes = listTree().nodes + UiNode("r/loading", className = "android.widget.ProgressBar"))
        val ui = Ui { testScheduler.currentTime }.apply { ignoredNavigationClicks = 1 }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        driver.execute(VisitStep.FIND_LIST); driver.execute(VisitStep.OPEN_FORM)
        ui.listOverride = page
        val waiting = backgroundScope.launch { driver.execute(VisitStep.WAIT_FORM) }
        advanceTimeBy(8_000); runCurrent()
        assertTrue(waiting.isActive)
        assertEquals(1, ui.navigationClicks)
        assertEquals(listOf("走访"), ui.actions)
        waiting.cancelAndJoin()
    }

    private fun expandedList(): UiTree {
        val first = listTree()
        val extra = first.nodes.filter { it.path == "r/2" || it.path.startsWith("r/2/") }.map {
            it.copy(path = it.path.replaceFirst("r/2", "r/3"), text = if (it.text == "样例甲") "样例乙" else it.text,
                bounds = it.bounds.copy(top = it.bounds.top + 500, bottom = it.bounds.bottom + 500))
        }
        return first.copy(nodes = first.nodes + extra)
    }

    @Test fun initialPopulationListReadAllowsTwoSlowTransientFailures() = runTest {
        val now = { testScheduler.currentTime }
        val ui = Ui(now)
        var reads = 0
        val bridge = object : VisitUiAccess by ui {
            override suspend fun captureVisitList(): UiTree {
                delay(1_800)
                if (++reads < 3) throw VisitReadPending("界面结构正在变化")
                return listTree().copy(visibleList = true)
            }
        }
        val driver = AndroidVisitDriver(bridge, VisitChoiceVerifier { _, _ -> }, Fence(now), now)

        assertFalse(driver.execute(VisitStep.FIND_LIST).emptyList)
        assertEquals(3, reads)
        assertEquals(5_560L, now())
        assertTrue(ui.actions.isEmpty())
    }

    @Test fun initialPopulationListReadStillPausesAfterSixSeconds() = runTest {
        val now = { testScheduler.currentTime }
        val ui = Ui(now)
        var reads = 0
        val bridge = object : VisitUiAccess by ui {
            override suspend fun captureVisitList(): UiTree {
                reads++
                delay(1_800)
                throw VisitReadPending("界面结构正在变化")
            }
        }
        val driver = AndroidVisitDriver(bridge, VisitChoiceVerifier { _, _ -> }, Fence(now), now)
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL)

        advanceTimeBy(6_000)
        assertEquals(VisitStatus.RUNNING, runner.state.value.status)
        runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(VisitStep.FIND_LIST, runner.state.value.step)
        assertEquals("当前界面持续不可读取，请查看后继续", runner.state.value.message)
        assertEquals(4, reads)
        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(4, reads)
        assertTrue(ui.actions.isEmpty())
    }

    @Test fun buttonPairAllowsReturnAndNextVisitWithUnreadableAddresses() = runTest {
        val page = expandedList().let { tree ->
            tree.copy(nodes = tree.nodes.filter { it.text in setOf("", "走访记录", "走访") })
        }
        val ui = Ui { testScheduler.currentTime }.apply { listOverride = page }
        val fence = Fence().apply { mark("previous-record", "fixture") }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        driver.execute(VisitStep.WAIT_LIST)
        assertEquals(1, driver.returnChecks)
        driver.validate(VisitStep.GAP)
        driver.execute(VisitStep.FIND_LIST)
        driver.execute(VisitStep.OPEN_FORM)
        assertEquals(listOf("走访"), ui.actions)
        assertFalse(driver.pendingSubmission)
    }
    @Test fun addressAndNameChangesDoNotBlockClickingTheButtonPair() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { listOverride = listTree() }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        driver.execute(VisitStep.FIND_LIST)
        ui.listOverride = listTree().let { tree ->
            tree.copy(nodes = tree.nodes.filterNot { it.path in setOf("r/2/0", "r/2/2") })
        }
        driver.execute(VisitStep.OPEN_FORM)
        assertEquals(listOf("走访"), ui.actions)
    }

    @Test fun refreshBeforeNavigationCanReselectOnlyOnTheSamePendingList() = runTest {
        for (housing in listOf(false, true)) {
            for (sameWindow in listOf(false, true)) {
                val ui = Ui { testScheduler.currentTime }
                val base = listTree().let { page ->
                    page.copy(visibleList = true, nodes = page.nodes + if (housing) {
                        listOf(UiNode("r/title", text = "房屋信息巡查走访任务"))
                    } else emptyList())
                }
                ui.listOverride = base
                val refreshed = base.copy(windowId = if (sameWindow) base.windowId else 9,
                    nodes = base.nodes.map { if (it.text in setOf("走访记录", "走访")) it.copy(path = it.path + "-refreshed") else it })
                val attempts = mutableListOf<String>()
                val bridge = object : VisitUiAccess by ui {
                    override suspend fun captureVisitList() = ui.capture()
                    override suspend fun openVisit(tree: UiTree, node: UiNode) {
                        attempts += node.path
                        if (attempts.size == 1) {
                            ui.listOverride = refreshed
                            throw VisitPreActionMismatch("执行前页面发生变化，已暂停")
                        }
                        ui.openVisit(tree, node)
                    }
                }
                val adapter = if (housing) AddressVisit(VisitTask.HOUSING, bridge, VisitSurfaceGuard(), { _, _ -> error("Unexpected swipe") }) else null
                val driver = AndroidVisitDriver(bridge, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime }, addressVisit = adapter)
                driver.execute(VisitStep.FIND_LIST)
                if (sameWindow) {
                    driver.execute(VisitStep.OPEN_FORM)
                    assertEquals(listOf("r/2/5", "r/2/5-refreshed"), attempts)
                    assertEquals(listOf("走访"), ui.actions)
                } else {
                    try { driver.execute(VisitStep.OPEN_FORM); fail("A changed window must not be tapped") }
                    catch (_: VisitPreActionMismatch) { }
                    assertEquals(listOf("r/2/5"), attempts)
                    assertTrue(ui.actions.isEmpty())
                }
            }
        }
    }

    @Test fun screenshotFallbackLetsTheRunnerEnterAndReturnWithNoReadableListNodes() = runTest {
        val clock = { testScheduler.currentTime }
        val ui = Ui(clock)
        val screen = listTree().copy(nodes = listOf(listTree().node("r")))
        val image = VisitImageTarget(UiBox(530, 340, 560, 360), 0)
        var imageClicks = 0
        val bridge = object : VisitUiAccess by ui {
            override suspend fun capture() = if (!ui.opened || ui.submitted) screen else ui.capture()
            override suspend fun findVisitImage(tree: UiTree) = if (tree == screen) image else null
            override suspend fun openVisitImage(tree: UiTree, image: VisitImageTarget) {
                assertEquals(screen, tree)
                assertEquals(UiBox(530, 340, 560, 360), image.bounds)
                imageClicks++
                ui.opened = true
            }
        }
        val driver = AndroidVisitDriver(bridge, VisitChoiceVerifier { _, _ -> }, Fence(clock), clock)
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(3_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1L, runner.state.value.rounds)
        assertEquals(1, imageClicks)
        assertEquals(0, ui.navigationClicks)
        assertEquals(1, ui.actions.count { it == "提交" })
    }
    @Test fun runnerContinuesPastChangedBottomRowsAndCountsReturns() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { listOverride = listTree() }
        val fence = Fence { testScheduler.currentTime }.apply {
            mark("previous-record", "fixture")
            onClear = { if (!ui.submitted) ui.listOverride = expandedList() }
        }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan.copy(mode = VisitRunMode.COUNT, countText = "2"), VisitExecution.FORMAL)
        advanceTimeBy(65_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(2L, runner.state.value.rounds)
        assertEquals(1, ui.actions.count { it == "提交" })
        assertEquals(1, ui.actions.count { it == "走访" })
        assertFalse(driver.pendingSubmission)
    }

    @Test fun gapWithoutConfirmationOrWithPendingSubmitStillRejects() = runTest {
        val ui = Ui { testScheduler.currentTime }
        val fence = Fence()
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        try { driver.validate(VisitStep.GAP); fail("No previous confirmation") }
        catch (e: VisitMismatch) { assertEquals("缺少上一轮结果确认，不能开始下一轮", e.reason) }
        fence.mark("pending", "fixture")
        try { driver.validate(VisitStep.GAP); fail("Pending result must be observed first") }
        catch (e: VisitMismatch) { assertEquals("仍有未确认提交，禁止开始下一轮", e.reason) }
        assertTrue(ui.actions.isEmpty()); assertTrue(driver.pendingSubmission)
    }

    @Test fun missingButtonPartnerKeepsWaitingWithoutRepeatingSubmit() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply {
            listOverride = listTree().let { tree -> tree.copy(nodes = tree.nodes.filterNot { it.text == "走访记录" }) }
        }
        val fence = Fence().apply { mark("previous-record", "fixture") }
        val events = mutableListOf<VisitDebugEvent>()
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence,
            { testScheduler.currentTime }, diagnostics = VisitDiagnostics { events += it })
        val job = backgroundScope.launch { driver.execute(VisitStep.WAIT_LIST) }
        runCurrent(); advanceTimeBy(2_000); runCurrent()
        assertTrue(events.any { it.kind == VisitDebugKind.RETURN_CHECK && it.reason == VISIT_BUTTONS_MISSING })
        assertTrue(job.isActive); assertTrue(driver.pendingSubmission); assertTrue(ui.actions.isEmpty())
        job.cancelAndJoin()
    }
    @Test fun locatingDescriptionDoesNotCheckThePopulationChoiceThatBlocksWritingIt() = runTest {
        val ui = Ui { testScheduler.currentTime }
        var visual = false
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ ->
            visual = true
            throw VisitMismatch("视觉核验发现异常被选中，禁止继续")
        }, Fence(), { testScheduler.currentTime })
        driver.execute(VisitStep.FIND_LIST); driver.execute(VisitStep.OPEN_FORM)
        driver.execute(VisitStep.WAIT_FORM)
        ui.form = ui.form.copy(nodes = ui.form.nodes.map { if (it.path == "r/6") it.copy(selected = false) else it })
        assertFalse(driver.execute(VisitStep.LOCATE_DESCRIPTION).repeat)
        for (step in listOf(VisitStep.VERIFY_FORM, VisitStep.FILL_DESCRIPTION)) {
            try { driver.execute(step); fail("Abnormal must stop") } catch (e: VisitMismatch) { assertTrue(e.reason.contains("异常被选中")) }
        }
        try { driver.probe(); fail("Probe must report abnormal") } catch (e: VisitMismatch) { assertTrue(e.reason.contains("异常被选中")) }
        assertTrue(visual); assertEquals(listOf("走访"), ui.actions)
    }

    @Test fun uncertainVisualRetriesFreshReadsWithoutRepeatingActions() = runTest {
        val ui = Ui { testScheduler.currentTime }
        ui.form = ui.form.copy(nodes = ui.form.nodes.map { if (it.path == "r/6") it.copy(selected = false) else it })
        var attempts = 0
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> if (++attempts < 3) throw VisitChoiceUncertain() }, Fence(), { testScheduler.currentTime })
        driver.execute(VisitStep.FIND_LIST); driver.execute(VisitStep.OPEN_FORM); driver.execute(VisitStep.WAIT_FORM)
        assertEquals(3, attempts); assertEquals(listOf("走访"), ui.actions)
    }

    @Test fun persistentVisualUncertaintyStopsAfterThreeObservations() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { opened = true }
        ui.form = ui.form.copy(nodes = ui.form.nodes.map { if (it.path == "r/6") it.copy(selected = false) else it })
        var attempts = 0
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> attempts++; throw VisitChoiceUncertain() }, Fence(), { testScheduler.currentTime })
        try { driver.probe(); fail("Must remain uncertain") } catch (_: VisitChoiceUncertain) { }
        assertEquals(3, attempts); assertTrue(ui.actions.isEmpty())
    }

    @Test fun recordChangeDuringVisualRetryIsRejectedBeforeAnotherScreenshot() = runTest {
        val ui = Ui { testScheduler.currentTime }
        ui.form = ui.form.copy(nodes = ui.form.nodes.map { if (it.path == "r/6") it.copy(selected = false) else it })
        var attempts = 0
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ ->
            attempts++
            ui.form = ui.form.copy(nodes = ui.form.nodes.map { if (it.path == "r/2/1") it.copy(text = "另一记录") else it })
            throw VisitChoiceUncertain()
        }, Fence(), { testScheduler.currentTime })
        driver.execute(VisitStep.FIND_LIST); driver.execute(VisitStep.OPEN_FORM)
        try { driver.execute(VisitStep.WAIT_FORM); fail("Record changed") } catch (e: VisitMismatch) { assertTrue(e.reason.contains("记录")) }
        assertEquals(1, attempts); assertEquals(listOf("走访"), ui.actions)
    }

    @Test fun confirmedEmptyListCompletesWithoutAnyActionOrTestCertification() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { submitted = true }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        var certified = false
        val runner = VisitRunner(backgroundScope, driver, { testScheduler.currentTime }, onTestConfirmed = { certified = true })
        runner.start(plan, VisitExecution.STEP_TEST)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.RUNNING, runner.state.value.status)
        advanceTimeBy(4_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals("待办已处理完", runner.state.value.message)
        assertEquals(0L, runner.state.value.rounds)
        assertTrue(ui.actions.isEmpty()); assertFalse(certified)
    }

    @Test fun emptyListBeforeCountLimitPausesAndKeepsProgressWhenResumed() = runTest {
        val now = { testScheduler.currentTime }
        val ui = Ui(now)
        val events = mutableListOf<VisitDebugEvent>()
        val diagnostics = VisitDiagnostics { events += it }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(now), now, diagnostics)
        var completions = 0
        val runner = VisitRunner(backgroundScope, driver, now, onCompleted = { completions++ }, diagnostics = diagnostics)
        runner.start(plan.copy(mode = VisitRunMode.COUNT, countText = "2"), VisitExecution.FORMAL)
        advanceTimeBy(7_000); runCurrent()

        assertEquals(VisitStatus.PAUSED, runner.state.value.status)
        assertEquals(VisitStep.FIND_LIST, runner.state.value.step)
        assertEquals(1L, runner.state.value.rounds)
        assertTrue(runner.state.value.message.contains("1/2 轮"))
        assertFalse(driver.pendingSubmission)
        assertEquals(0, completions)
        assertTrue(events.any { it.kind == VisitDebugKind.LIST && it.reason == "检测到待办空状态，等待复核" })
        assertFalse(events.any { it.kind == VisitDebugKind.COMPLETE })

        ui.submitted = false
        ui.opened = false
        ui.listOverride = listTree().let { tree ->
            tree.copy(nodes = tree.nodes.map { if (it.path == "r/2/0") it.copy(text = "样例乙") else it })
        }
        ui.form = formTree().let { tree ->
            tree.copy(nodes = tree.nodes.map { if (it.path == "r/2/1") it.copy(text = "样例乙") else it })
        }
        runner.resume()
        advanceTimeBy(65_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(2L, runner.state.value.rounds)
        assertEquals(2, ui.actions.count { it == "提交" })
        assertEquals(1, completions)
    }

    @Test fun emptyHintOnFormDoesNotFinishAsAnEmptyList() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply {
            listOverride = formTree().let { tree -> tree.copy(nodes = tree.nodes + UiNode("r/empty", text = "暂无待办")) }
        }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertTrue(ui.actions.isEmpty()); assertEquals(0L, runner.state.value.rounds)
    }
    @Test fun formalRunWaitsForPublishedFormAndDelayedReturnWithoutRepeatingActions() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { publicationDelay = 400; refreshDelay = 800 }
        val fence = Fence()
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> fail("Explicit accessibility state needs no screenshot") }, fence, { testScheduler.currentTime })
        val runner = runner(driver)
        runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1L, runner.state.value.rounds)
        assertEquals(listOf("走访", "r/4/1", "r/5/1", "提交"), ui.actions)
        assertFalse(driver.pendingSubmission)
    }

    @Test fun missingFormAddressAndChangingNoninteractiveTextDoNotBlockFormActions() = runTest {
        val now = { testScheduler.currentTime }
        val ui = Ui(now)
        var reads = 0
        val bridge = object : VisitUiAccess by ui {
            override suspend fun capture(): UiTree {
                val tree = ui.capture()
                if (!tree.has("新增")) return tree
                val nodes = tree.nodes.filterNot { it.path.startsWith("r/3/") }.map {
                    if (it.path == "r/9") it.copy(text = "提示 ${++reads}") else it
                }
                return tree.copy(nodes = nodes)
            }
        }
        val runner = runner(AndroidVisitDriver(bridge, VisitChoiceVerifier { _, _ -> }, Fence(now), now))
        runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(3_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(listOf("走访", "r/4/1", "r/5/1", "提交"), ui.actions)
    }

    @Test fun staleTopCardEntersTheNextFormButCannotSubmitItAgain() = runTest {
        val now = { testScheduler.currentTime }
        val ui = Ui(now)
        val bridge = object : VisitUiAccess by ui {
            override suspend fun capture(): UiTree = if (ui.opened && !ui.submitted) ui.form else listTree()
            override suspend fun openVisit(tree: UiTree, node: UiNode) {
                ui.submitted = false
                ui.openVisit(tree, node)
            }
        }
        val runner = runner(AndroidVisitDriver(bridge, VisitChoiceVerifier { _, _ -> }, Fence(now), now))
        runner.start(plan.copy(mode = VisitRunMode.COUNT, countText = "2"), VisitExecution.FORMAL)
        advanceTimeBy(65_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(VisitStep.WAIT_FORM, runner.state.value.step)
        assertEquals(1L, runner.state.value.rounds)
        assertEquals(2, ui.navigationClicks)
        assertEquals(1, ui.actions.count { it == "提交" })
        assertFalse(runner.state.value.pendingSubmission)
    }
    @Test fun visualReadCanPublishUnrelatedTextWithoutRejectingValidForm() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { form = form.copy(nodes = form.nodes.map { if (it.path == "r/6") it.copy(selected = false) else it }) }
        var screenshots = 0
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ ->
            screenshots++
            ui.form = ui.form.copy(nodes = ui.form.nodes.map { if (it.path == "r/9") it.copy(text = "frame $screenshots") else it })
        }, Fence(), { testScheduler.currentTime })
        val runner = runner(driver); runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1, ui.actions.count { it == "提交" })
        assertTrue(screenshots > 0)
    }
    @Test fun pauseBeforeButtonsReturnKeepsFence() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { refreshDelay = 60_000 }
        val fence = Fence()
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        val runner = runner(driver); runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(3_000); runCurrent()
        assertEquals(VisitStep.WAIT_LIST, runner.state.value.step)
        assertEquals(VisitStatus.RUNNING, runner.state.value.status)
        assertEquals(0L, runner.state.value.rounds); assertTrue(driver.pendingSubmission)
        runner.pause(); advanceTimeBy(60_000); runCurrent()
        assertEquals(1, ui.actions.count { it == "提交" })
        runner.resume(); advanceTimeBy(1_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1, ui.actions.count { it == "提交" })
    }
    @Test fun acceptedSubmissionWithLostCallbackIsOnlyObservedOnResume() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { failAfterSubmit = true }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        val runner = runner(driver); runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(VisitStep.WAIT_LIST, runner.state.value.step)
        runner.resume(); advanceTimeBy(1_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1, ui.actions.count { it == "提交" })
    }
    @Test fun conflictingFieldIsNeverOverwrittenOrSubmitted() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { form = form.copy(nodes = form.nodes.map { if (it.path == "r/4/1") it.copy(text = "existing") else it }) }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, Fence(), { testScheduler.currentTime })
        val runner = runner(driver); runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertEquals(listOf("走访"), ui.actions)
        assertFalse(driver.pendingSubmission)
    }
    @Test fun intervalStartsAtFirstButtonPairAfterDelayedReturn() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { refreshDelay = 8_000 }
        val fence = Fence { testScheduler.currentTime }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        val runner = runner(driver); runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(7_000); runCurrent()
        assertEquals(0L, runner.state.value.rounds)
        assertTrue(driver.pendingSubmission)
        ui.listOverride = listTree().let { tree ->
            tree.copy(nodes = tree.nodes.filter { it.text in setOf("", "走访记录", "走访") })
        }
        advanceTimeBy(1_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        val returnedAt = driver.lastConfirmation!!.anchorMs
        assertTrue(returnedAt in 7_000..8_000)
        assertEquals(61_000 - (testScheduler.currentTime - returnedAt), driver.submissionWaitMs(61_000))
        assertEquals(1, ui.actions.count { it == "提交" })
    }
    @Test fun resultCanWaitBeyondThirtySecondsAndTimeoutResumeNeverResubmits() = runTest {
        val ui = Ui { testScheduler.currentTime }.apply { refreshDelay = 130_000 }
        val fence = Fence { testScheduler.currentTime }
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> }, fence, { testScheduler.currentTime })
        val runner = runner(driver); runner.start(plan, VisitExecution.FORMAL)
        advanceTimeBy(35_000); runCurrent()
        assertEquals(VisitStatus.RUNNING, runner.state.value.status)
        assertTrue(driver.pendingSubmission)
        advanceTimeBy(90_000); runCurrent()
        assertEquals(VisitStatus.ERROR, runner.state.value.status)
        assertTrue(driver.pendingSubmission)
        advanceTimeBy(10_000); runCurrent()
        runner.resume(); advanceTimeBy(2_000); runCurrent()
        assertEquals(VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(1, ui.actions.count { it == "提交" })
        assertEquals(135_000L, driver.lastConfirmation!!.anchorMs)
        assertEquals(59_000L, driver.submissionWaitMs(61_000))
    }
}
