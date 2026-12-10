package cn.lighttap.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VisitReliabilityAuditTest {
    private val screen = UiBox(0, 0, 720, 1604)
    private val residence = UiNode("r/2", text = "住所地址")
    private val residenceValue = UiNode("r/3", text = "测试地址")
    private val normal = UiNode("r/normal", text = "正常", selected = true, clickable = true)
    private val submit = UiNode("r/submit", text = "提交", clickable = true, bounds = UiBox(20, 1470, 700, 1540))
    private val fields = listOf(
        UiNode("r/check"), UiNode("r/check/label", text = "检查地址"),
        UiNode("r/check/input", editable = true, bounds = UiBox(30, 400, 650, 470)),
        UiNode("r/description"), UiNode("r/description/label", text = "走访描述"),
        UiNode("r/description/input", editable = true, bounds = UiBox(30, 810, 650, 1060)),
    ).map { if (it.path in setOf("r/check", "r/description")) it.copy(bounds = screen) else it }
    private fun form(extra: List<UiNode>) = UiTree("fixture", 2,
        listOf(UiNode("r", bounds = screen), UiNode("r/title", text = "新增")) + extra + fields + submit)

    private class Ui(var tree: UiTree, val task: VisitTask) : VisitUiAccess {
        override val target = "fixture"
        val actions = mutableListOf<String>()
        val reads = mutableListOf<VisitFormRead>()
        var beforeRead = {}
        var afterAction: (UiNode) -> Unit = {}
        override suspend fun capture(): UiTree { beforeRead(); return tree }
        override suspend fun captureForm(read: VisitFormRead): UiTree {
            reads += read
            beforeRead()
            val paths = read.controlPaths(tree, task)
            return tree.copy(nodes = tree.nodes.filter { it.path in paths || it.editable }.map {
                if (it.path in paths) it else UiNode(it.path, editable = true)
            })
        }
        override suspend fun perform(tree: UiTree, node: UiNode, action: Int, value: String?) {
            actions += node.path
            if (value != null) this.tree = this.tree.copy(nodes = this.tree.nodes.map {
                if (it.path == node.path) it.copy(text = value) else it
            })
            afterAction(node)
        }
    }

    private fun driver(ui: Ui, now: () -> Long): AndroidVisitDriver {
        val address = if (ui.task.usesAddressForm) AddressVisit(ui.task, ui, VisitSurfaceGuard(),
            { _, _ -> error("Fixture fits without scrolling") }) else null
        return AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> error("Explicit choice fixture") }, DebugVisitFence,
            now, addressVisit = address)
    }

    @Test fun housingUsesTheResidenceValueWhenItAppearsAfterTheLabelAndInput() = runTest {
        val ui = Ui(form(listOf(residence)), VisitTask.HOUSING)
        val driver = driver(ui) { testScheduler.currentTime }
        driver.execute(VisitStep.WAIT_FORM)
        ui.tree = form(listOf(residence, residenceValue))
        driver.execute(VisitStep.FILL_ADDRESS)
        assertEquals("测试地址", ui.tree.node("r/check/input").text)
        assertEquals(listOf("r/check/input"), ui.actions)
    }

    @Test fun housingWaitsWhenPendingSelectionIsLateEvenWithVisibleButtons() = runTest {
        val pending = UiNode("r/1", text = "待办")
        val ui = Ui(UiTree("fixture", 1, listOf(UiNode("r", bounds = screen),
            UiNode("r/0", text = "示例市房屋信息巡查走访任务"), pending,
            UiNode("r/records", text = "走访记录", bounds = UiBox(320, 230, 480, 270)),
            UiNode("r/visit", text = "走访", clickable = true, bounds = UiBox(500, 230, 660, 270)))),
            VisitTask.HOUSING)
        val driver = driver(ui) { testScheduler.currentTime }
        var reads = 0
        ui.beforeRead = {
            if (++reads == 2) ui.tree = ui.tree.copy(nodes = ui.tree.nodes.map { if (it == pending) it.copy(selected = true) else it })
        }
        assertFalse(driver.execute(VisitStep.FIND_LIST).emptyList)
        assertEquals(2, reads)
        assertTrue(ui.actions.isEmpty())
    }

    @Test fun populationRechecksAnIncompleteChoiceRead() = runTest {
        val abnormal = UiNode("r/abnormal", text = "异常", clickable = true)
        val ui = Ui(form(listOf(normal)), VisitTask.POPULATION)
        val driver = driver(ui) { testScheduler.currentTime }
        var reads = 0
        ui.beforeRead = { if (++reads == 2) ui.tree = form(listOf(normal, abnormal)) }
        driver.execute(VisitStep.WAIT_FORM)
        assertEquals(listOf(VisitFormRead.OPEN, VisitFormRead.OPEN), ui.reads)
        assertTrue(ui.actions.isEmpty())
    }

    @Test fun aSubmitButtonWithTheSameLabelAndBoundsCanBeReacquiredAtANewPath() {
        for (task in listOf(VisitTask.HOUSING, VisitTask.POPULATION)) {
            val abnormal = UiNode("r/abnormal", text = "异常", clickable = true)
            val ui = Ui(form(listOf(normal, abnormal)), task)
            val tree = ui.tree
            val oldPaths = VisitFormRead.FINISH.controlPaths(tree, task)
            val previous = tree.copy(nodes = tree.nodes.filter { it.path in oldPaths })
            val reflowed = tree.copy(nodes = tree.nodes.map { if (it == submit) it.copy(path = "r/new-submit") else it })
            val paths = VisitFormRead.FINISH.controlPaths(reflowed, task)
            val current = reflowed.copy(nodes = reflowed.nodes.filter { it.path in paths })
            assertTrue(sameVisitFormContents(task, previous, current))
            assertEquals(submit.bounds, VisitContract("fixture").submit(current).bounds)
            assertEquals("r/new-submit", currentVisitFormClick(task, previous, submit, current)?.path)
        }
    }

    @Test fun housingStillStopsOnAChangedPreviouslyKnownAddress() = runTest {
        val ui = Ui(form(listOf(residence, residenceValue)), VisitTask.HOUSING)
        val driver = driver(ui) { testScheduler.currentTime }
        driver.execute(VisitStep.WAIT_FORM)
        ui.tree = form(listOf(residence, residenceValue.copy(text = "其他地址")))
        val failure = runCatching { driver.execute(VisitStep.FILL_ADDRESS) }.exceptionOrNull()
        assertEquals("运行期间表单记录已变化，已暂停", (failure as? VisitMismatch)?.reason)
        assertTrue(ui.actions.isEmpty())
    }

    @Test fun populationStillStopsOnAnExplicitAbnormalChoice() = runTest {
        val ui = Ui(form(listOf(normal.copy(selected = false),
            UiNode("r/abnormal", text = "异常", clickable = true, selected = true))), VisitTask.POPULATION)
        val driver = driver(ui) { testScheduler.currentTime }
        val failure = runCatching { driver.execute(VisitStep.WAIT_FORM) }.exceptionOrNull()
        assertEquals("户籍状态异常，禁止继续", (failure as? VisitMismatch)?.reason)
        assertTrue(ui.actions.isEmpty())
    }

    @Test fun submitVerificationWaitsForTemporarilyMissingSubmitControl() = runTest {
        val ui = Ui(form(listOf(residence, residenceValue)), VisitTask.HOUSING)
        val driver = driver(ui) { testScheduler.currentTime }
        driver.execute(VisitStep.WAIT_FORM)
        driver.execute(VisitStep.FILL_ADDRESS)
        driver.execute(VisitStep.FILL_DESCRIPTION)
        val complete = ui.tree
        ui.tree = complete.copy(nodes = complete.nodes.filterNot { it == submit })
        var reads = 0
        ui.beforeRead = { if (++reads == 2) ui.tree = complete }
        driver.execute(VisitStep.VERIFY_FORM)
        assertEquals(2, reads)
        assertEquals(listOf("r/check/input", "r/description/input"), ui.actions)
    }

    @Test fun descriptionScrollRecomputesTheViewportAfterARefresh() = runTest {
        val initial = UiTree("fixture", 2, listOf(
            UiNode("r", bounds = screen),
            UiNode("r/title", text = "新增", bounds = UiBox(0, 180, 720, 250)),
            UiNode("r/scroll", bounds = screen, scrollable = true),
            UiNode("r/scroll/description", text = "走访描述"),
            UiNode("r/scroll/input", editable = true, bounds = UiBox(30, 1450, 690, 1580)),
            submit,
        ))
        val refreshed = initial.copy(nodes = initial.nodes.map {
            if (it.path == "r/title") it.copy(bounds = UiBox(0, 230, 720, 300)) else it
        })
        val ui = Ui(refreshed, VisitTask.HOUSING)
        var swipes = 0
        val adapter = AddressVisit(VisitTask.HOUSING, ui, VisitSurfaceGuard(), { tree, point ->
            assertEquals(300, tree.node("r/title").bounds.bottom)
            assertEquals(300 + (1470 - 300) * .82f, point.y, 0.01f)
            swipes++
            ui.tree = refreshed.copy(nodes = refreshed.nodes.map {
                if (it.path == "r/scroll/input") it.copy(bounds = UiBox(30, 700, 690, 830)) else it
            })
        })
        adapter.scrollDescription(initial, checkNotNull(descriptionField(initial)))
        assertEquals(1, swipes)
    }

    @Test fun thirtyConsecutiveRoundsUseTheActualReadScopesForPopulationAndHousing() = runTest {
        for (task in listOf(VisitTask.POPULATION, VisitTask.HOUSING)) {
            val title = if (task == VisitTask.HOUSING)
                listOf(UiNode("r/title", text = "示例市房屋信息巡查走访任务")) else emptyList()
            val list = UiTree("fixture", 1, listOf(
                UiNode("r", bounds = screen), UiNode("r/tab", text = "待办", selected = true),
                UiNode("r/history", text = "走访记录", bounds = UiBox(320, 450, 490, 495)),
                UiNode("r/visit", text = "走访", clickable = true, bounds = UiBox(510, 450, 680, 495)),
            ) + title)
            val ui = Ui(list, task)
            val clock = { testScheduler.currentTime }
            val submitTimes = mutableListOf<Long>()
            var opened = 0
            ui.afterAction = { node ->
                when (node.text) {
                    "走访" -> {
                        opened++
                        val info = if (task == VisitTask.HOUSING)
                            listOf(residence, residenceValue.copy(text = "测试房屋$opened"))
                        else listOf(UiNode("r/name", text = "姓名：测试人员$opened"),
                            UiNode("r/residence", text = "居住地址：测试地址$opened"), normal,
                            UiNode("r/abnormal", text = "异常", clickable = true))
                        ui.tree = form(info)
                    }
                    "提交" -> {
                        val expected = if (task == VisitTask.HOUSING) "测试房屋$opened" else VisitContract.ADDRESS
                        val contract = VisitContract(ui.target)
                        assertEquals(expected, contract.fieldValue(ui.tree, "检查地址"))
                        assertEquals(VisitContract.DESCRIPTION, contract.fieldValue(ui.tree, "走访描述"))
                        submitTimes += clock()
                        ui.tree = list
                    }
                }
            }
            val fence = object : VisitSubmissionFence {
                override var hash: String? = null
                override var target: String? = null
                var stamp: Long? = null
                override fun mark(hash: String, target: String): Boolean {
                    assertNull(this.hash)
                    this.hash = hash
                    this.target = target
                    return true
                }
                override fun clear(): Boolean { hash = null; target = null; return true }
                override fun confirmSubmission(at: Long): Boolean { stamp = at; return true }
                override fun submissionWaitMs(intervalMs: Long) = stamp?.let {
                    (intervalMs - (clock() - it)).coerceAtLeast(0)
                } ?: 0
            }
            val address = if (task == VisitTask.HOUSING) AddressVisit(task, ui, VisitSurfaceGuard(),
                { _, _ -> error("Fixture fits on screen") }) else null
            val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> error("Explicit choice") },
                fence, clock, addressVisit = address)
            val runner = VisitRunner(this, driver, clock)
            runner.start(VisitSettings(targetPackage = ui.target, mode = VisitRunMode.COUNT, countText = "30"),
                VisitExecution.FORMAL)
            advanceUntilIdle()
            assertEquals(runner.state.value.message, VisitStatus.COMPLETED, runner.state.value.status)
            assertEquals(30L, runner.state.value.rounds)
            assertEquals(30, opened)
            assertEquals(30, submitTimes.size)
            assertTrue(submitTimes.zipWithNext().all { (a, b) -> b - a >= MIN_SUBMISSION_INTERVAL_MS })
            assertNull(fence.hash)
        }
    }
}
