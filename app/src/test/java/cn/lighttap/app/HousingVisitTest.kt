package cn.lighttap.app

import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HousingVisitTest {
    private val address = "示例小区3栋2单元601号"

    @Test fun readsOnlyTheResidenceRow() {
        assertEquals("", housingResidence(form("住所地址")))
        assertEquals(address, housingResidence(form("住所地址", address)))
        assertEquals(address, housingResidence(form("住 所 地 址： $address")))
    }

    @Test fun aMissingOrAmbiguousAddressRowIsNotBlank() {
        assertThrows(VisitMismatch::class.java) { housingResidence(form()) }
        assertThrows(VisitMismatch::class.java) { housingResidence(form("住所地址", address, "另一地址")) }
    }

    @Test fun scopedAddressReadingDoesNotNeedOwnerHistoryOrDescription() {
        val tree = editableForm().copy(nodes = editableForm().nodes.filterNot {
            it.readableText in setOf("所有权人姓名", "所有权人电话", "测试姓名", "走访记录", "新增")
        } + UiNode("r/answer", text = "正常", checked = true))
        val paths = VisitFormRead.ADDRESS.controlPaths(tree, VisitTask.HOUSING)
        val addressPage = tree.copy(nodes = tree.nodes.filter { it.path in paths })
        assertEquals(address, housingResidence(addressPage))
        assertTrue(VisitTask.HOUSING.formPublished(addressPage))
        assertFalse("r/description/1" in paths)
        assertFalse("r/answer" in paths)
        assertFalse(addressPage.has("所有权人电话"))
    }

    @Test fun finishScopeRetainsOpeningEvidenceWhileARealAddressOrWindowChangeStillFails() {
        val open = editableForm()
        val expected = housingFormEvidence(open)
        val paths = VisitFormRead.FINISH.controlPaths(open, VisitTask.HOUSING)
        val finished = open.copy(nodes = open.nodes.filter { it.path in paths })

        assertTrue(expected.matches(housingFormEvidence(finished)))
        assertNull(housingFormEvidence(finished).recordKey)
        assertFalse(expected.matches(housingFormEvidence(editableForm(residence = "另一处住所"))))
        assertFalse(expected.matches(housingFormEvidence(finished.copy(windowId = 2))))
    }

    @Test fun addressWriteUsesTheCurrentInputAfterUnrelatedControlsRefresh() {
        val before = editableForm()
        val request = VisitContract(before.packageName).field(before, "检查地址")
        val moved = request.copy(path = "r/address/3", bounds = UiBox(30, 230, 330, 290))
        val after = before.copy(nodes = before.nodes.map { if (it == request) moved else it } +
            UiNode("r/add-inspector", text = "添加", clickable = true, bounds = UiBox(450, 120, 580, 150)))

        assertTrue(sameVisitFormContents(VisitTask.HOUSING, before, after))
        assertEquals(moved, visitFieldForWrite(VisitTask.HOUSING, before, request, after))
        assertTrue(VisitTask.HOUSING.samePage(before, after))
    }

    @Test fun addressWriteRejectsOtherRecordsAndChangedOrAmbiguousInputs() {
        val before = editableForm()
        val request = VisitContract(before.packageName).field(before, "检查地址")
        val changedPages = listOf(
            before.copy(windowId = 2),
            editableForm(residence = "另一地址"),
            editableForm(checkAddress = "已有内容"),
            before.copy(nodes = before.nodes + UiNode("r/second-label", text = "检查地址")),
            before.copy(nodes = before.nodes.map {
                if (it == request) it.copy(bounds = UiBox(30, 490, 330, 550)) else it
            }),
        )
        for (changed in changedPages) {
            assertThrows(VisitMismatch::class.java) { visitFieldForWrite(VisitTask.HOUSING, before, request, changed) }
        }
    }

    @Test fun submitChecksValuesButtonAndObstructionsWithoutComparingInspectionQuestions() {
        val before = editableForm(checkAddress = address, description = VisitContract.DESCRIPTION)
        val button = VisitContract(before.packageName).submit(before)
        val shifted = before.copy(nodes = before.nodes.map {
            if (it == button) it.copy(bounds = UiBox(0, 510, 200, 560)) else it
        })
        val obstructed = before.copy(nodes = before.nodes +
            UiNode("r/dialog", className = "android.app.Dialog", bounds = button.bounds))
        val answerChanged = before.copy(nodes = before.nodes + UiNode("r/answer", text = "有", checked = true))

        assertFalse(VisitTask.HOUSING.samePage(before, editableForm(checkAddress = address)))
        assertFalse(VisitTask.HOUSING.samePage(before, shifted))
        assertFalse(VisitTask.HOUSING.samePage(before, obstructed))
        assertTrue(VisitTask.HOUSING.samePage(before, answerChanged))
    }

    @Test fun ignoresVisitButtonsCoveredByTheSearchBar() {
        val title = UiNode("r/0", text = "赤峰市房屋信息巡查走访任务")
        val records = listOf(
            UiNode("r/1", text = "待办", selected = true, bounds = UiBox(0, 50, 100, 100)),
            UiNode("r/2", editable = true, bounds = UiBox(0, 100, 100, 150)),
            UiNode("r/3", text = "走访记录", bounds = UiBox(100, 110, 200, 140)),
            UiNode("r/4", text = "走访", clickable = true, bounds = UiBox(210, 110, 310, 140)),
            UiNode("r/5", text = "走访记录", bounds = UiBox(100, 220, 200, 250)),
            UiNode("r/6", text = "走访", clickable = true, bounds = UiBox(210, 220, 310, 250)),
        )
        val tree = UiTree(PrivateModel.TARGET, 1, listOf(title) + records)
        assertEquals("r/6", VisitTask.HOUSING.visitButton(tree)?.path)
        assertNull(VisitTask.HOUSING.visitButton(tree.copy(nodes = records)))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun descriptionScrollWaitsThroughATemporarilyUnreadableFormWithoutAnotherGesture() = runTest {
        val field = UiNode("r/scroll/input", editable = true, bounds = UiBox(20, 1450, 680, 1560))
        val initial = UiTree("fixture", 1, listOf(
            UiNode("r/title", text = "新增", bounds = UiBox(0, 192, 720, 275)),
            UiNode("r/history", text = "走访记录"),
            UiNode("r/address", text = "住所地址：$address"),
            UiNode("r/owner", text = "所有权人姓名"),
            UiNode("r/scroll", scrollable = true, bounds = UiBox(0, 275, 720, 1550)),
            UiNode("r/scroll/label", text = "走访描述"),
            field,
            UiNode("r/submit", text = "提交", bounds = UiBox(0, 1500, 720, 1604)),
        ))
        val after = initial.copy(nodes = initial.nodes.map {
            if (it == field) it.copy(bounds = UiBox(20, 800, 680, 910)) else it
        })
        var gestures = 0
        val bridge = object : VisitUiAccess {
            override val target = "fixture"
            override suspend fun capture() = when {
                gestures == 0 -> initial
                testScheduler.currentTime < 3_500 -> throw VisitReadPending("目标窗口暂不可读取")
                else -> after
            }
            override suspend fun perform(tree: UiTree, node: UiNode, action: Int, value: String?) {
                error("Expected the verified scroll gesture")
            }
        }
        val visit = AddressVisit(VisitTask.HOUSING, bridge, VisitSurfaceGuard(), { _, _ -> gestures++ })
        visit.scrollDescription(initial, field)
        assertEquals(1, gestures)
        assertTrue(testScheduler.currentTime in 3_500..8_000)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun descriptionMovedBetweenLocateAndWriteRecoversAfterATemporaryLoadingWindow() = runTest {
        val fieldPath = "r/description/1"
        val viewport = UiBox(0, 30, 360, 550)
        val base = editableForm(checkAddress = address).let { page ->
            page.copy(nodes = page.nodes.map { node ->
                if (node.path == "r/description") node.copy(scrollable = true, bounds = viewport) else node
            })
        }
        var form = base
        var gestures = 0
        var writes = 0
        var loadingUntil = 0L
        val ui = object : VisitUiAccess {
            override val target = base.packageName
            override suspend fun capture() = error("This flow must only use scoped form reads")
            override suspend fun captureForm(read: VisitFormRead): UiTree {
                if (testScheduler.currentTime < loadingUntil)
                    return UiTree(target, 2, listOf(UiNode("r/loading", text = "加载中")))
                val paths = read.controlPaths(form, VisitTask.HOUSING)
                return form.copy(nodes = form.nodes.filter { it.path in paths })
            }
            override suspend fun perform(tree: UiTree, node: UiNode, action: Int, value: String?) {
                assertEquals(AccessibilityNodeInfo.ACTION_SET_TEXT, action)
                assertEquals(fieldPath, node.path)
                writes++
                form = form.copy(nodes = form.nodes.map { if (it.path == fieldPath) it.copy(text = value!!) else it })
            }
        }
        val housing = AddressVisit(VisitTask.HOUSING, ui, VisitSurfaceGuard(), { _, _ ->
            gestures++
            loadingUntil = testScheduler.currentTime + 500
            form = base
        })
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> error("Population only") }, DebugVisitFence,
            { testScheduler.currentTime }, addressVisit = housing)
        driver.execute(VisitStep.WAIT_FORM)
        assertFalse(driver.execute(VisitStep.LOCATE_DESCRIPTION).repeat)
        form = base.copy(nodes = base.nodes.map {
            if (it.path == fieldPath) it.copy(bounds = UiBox(20, 490, 320, 550)) else it
        })
        assertTrue(driver.execute(VisitStep.FILL_DESCRIPTION).repeat)
        assertEquals(1, gestures)
        assertEquals(0, writes)
        assertFalse(driver.execute(VisitStep.FILL_DESCRIPTION).repeat)
        assertEquals(1, gestures)
        assertEquals(1, writes)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun formalHousingUsesConfiguredRoundsAndWaitsBetweenSubmissions() = verifyHousingRounds(debugging = false)

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun debugHousingFillsTheNextFormBeforeCountingDownToReturn() = verifyHousingRounds(debugging = true)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun verifyHousingRounds(debugging: Boolean) = runTest {
        val now = { testScheduler.currentTime }
        val submissions = mutableListOf<Pair<Long, String>>()
        val returns = mutableListOf<Long>()
        val openings = mutableListOf<Long>()
        var onForm = false
        var checkAddress = ""
        var description = ""
        var listReads = 0
        var formReads = 0
        var addressWrites = 0
        var addressRelocated = false
        val ui = object : VisitUiAccess {
            override val target = PrivateModel.TARGET
            override val lastClickDispatchMs get() = submissions.lastOrNull()?.first
            override suspend fun captureVisitList(): UiTree {
                listReads++
                val tree = capture()
                // The WebView can publish the pending tab before the task title.
                val nodes = if (listReads == 1) tree.nodes.filterNot { it.path == "r/0" } else tree.nodes
                return tree.copy(nodes = nodes, visibleList = true)
            }
            override suspend fun captureForm(read: VisitFormRead): UiTree {
                val tree = capture()
                val paths = read.controlPaths(tree, VisitTask.HOUSING)
                return tree.copy(nodes = tree.nodes.filter { it.path in paths })
            }
            override suspend fun capture(): UiTree = if (onForm) {
                val header = form("住所地址", if (openings.size == 1) address else "").nodes
                val toolbarOffset = formReads++ % 2
                UiTree(target, 1, header + listOf(
                    UiNode("r/header", bounds = UiBox(0, 192, 720, 275)),
                    UiNode("r/header/title", text = "新增", bounds = UiBox(328, 212, 391, 253)),
                    UiNode("r/header/back", clickable = true, bounds = UiBox(0, 192, 90, 275)),
                    UiNode("r/header/back/icon", text = "\ue668", bounds = UiBox(25, 217, 56, 248)),
                    UiNode("r/toolbar/back", description = "返回", clickable = true, bounds = UiBox(0, 96, 82, 178)),
                    UiNode("r/history", text = "走访记录"),
                    UiNode("r/address"), UiNode("r/address/0", text = "检查地址"),
                    UiNode(if (addressRelocated) "r/address/2" else "r/address/1", text = checkAddress, editable = true),
                    UiNode("r/description"), UiNode("r/description/0", text = "走访描述"),
                    UiNode("r/description/1", text = description, editable = true),
                    UiNode("r/submit", text = "提交", clickable = true, bounds = UiBox(0, 500, 200, 550)),
                    UiNode("r/add-inspector", text = "添加", clickable = true,
                        bounds = UiBox(450, 120, 580, 150 + toolbarOffset)),
                ))
            } else {
                UiTree(target, 1, listOf(
                    UiNode("r/0", text = "赤峰市房屋信息巡查走访任务"),
                    UiNode("r/1", text = "待办", selected = true),
                    UiNode("r/2", text = "走访记录", bounds = UiBox(0, 100, 100, 150)),
                    UiNode("r/3", text = "走访", clickable = true, bounds = UiBox(110, 100, 210, 150)),
                ))
            }
            override suspend fun openVisit(tree: UiTree, node: UiNode) {
                assertEquals("走访", node.text)
                openings += now()
                checkAddress = ""
                description = ""
                onForm = true
            }
            override suspend fun perform(tree: UiTree, node: UiNode, action: Int, value: String?) {
                when (node.path) {
                    "r/address/1", "r/address/2" -> {
                        assertEquals(AccessibilityNodeInfo.ACTION_SET_TEXT, action)
                        if (openings.size == 2 && !addressRelocated) {
                            addressRelocated = true
                            throw VisitPageChangedBeforeAction()
                        }
                        assertEquals(if (addressRelocated) "r/address/2" else "r/address/1", node.path)
                        addressWrites++
                        checkAddress = checkNotNull(value)
                    }
                    "r/description/1" -> {
                        assertEquals(AccessibilityNodeInfo.ACTION_SET_TEXT, action)
                        description = checkNotNull(value)
                    }
                    "r/submit" -> {
                        assertTrue("Debug may never click submit", !debugging)
                        assertEquals(AccessibilityNodeInfo.ACTION_CLICK, action)
                        assertEquals(VisitContract.DESCRIPTION, description)
                        assertTrue(matchesVisitFormClick(VisitTask.HOUSING, tree, node, captureForm(VisitFormRead.FINISH)))
                        submissions += now() to checkAddress
                        onForm = false
                    }
                    "r/header/back" -> {
                        assertTrue(debugging)
                        assertEquals(AccessibilityNodeInfo.ACTION_CLICK, action)
                        assertEquals(VisitContract.DESCRIPTION, description)
                        assertTrue(matchesVisitFormClick(VisitTask.HOUSING, tree, node, captureForm(VisitFormRead.FINISH)))
                        returns += now()
                        onForm = false
                    }
                    else -> error("Unexpected form action")
                }
            }
        }
        val fence = object : VisitSubmissionFence {
            override var hash: String? = if (debugging) "existing-formal-fence" else null
            override var target: String? = if (debugging) ui.target else null
            var confirmedAt: Long? = null
            override fun mark(hash: String, target: String): Boolean {
                assertTrue("Debug must not call the formal fence", !debugging)
                assertEquals("${ui.target}:housing", target)
                this.hash = hash
                this.target = target
                return true
            }
            override fun clear(): Boolean { hash = null; target = null; return true }
            override fun confirmSubmission(at: Long): Boolean { confirmedAt = at; return true }
            override fun submissionWaitMs(intervalMs: Long) = confirmedAt?.let { (intervalMs - (now() - it)).coerceAtLeast(0) } ?: 0
        }
        val surface = VisitSurfaceGuard()
        val housing = AddressVisit(VisitTask.HOUSING, ui, surface, { _, _ -> error("The fixture fits without scrolling") })
        val driver = AndroidVisitDriver(ui, VisitChoiceVerifier { _, _ -> error("Unexpected population validation") }, fence, now,
            addressVisit = housing, debugControls = ui.takeIf { debugging })
        val runner = VisitRunner(this, driver, now)
        runner.start(VisitSettings(targetPackage = ui.target, mode = VisitRunMode.COUNT, countText = "2"), VisitExecution.FORMAL)
        advanceTimeBy(10_000)
        runCurrent()
        val waiting = runner.state.value
        assertEquals(waiting.message, VisitStatus.WAITING, waiting.status)
        assertEquals(VisitStep.SUBMIT, waiting.step)
        assertEquals(1L, waiting.rounds)
        assertEquals(2, openings.size)
        assertTrue(onForm)
        assertTrue(checkAddress.isNotBlank())
        assertEquals(VisitContract.DESCRIPTION, description)
        assertTrue(addressRelocated)
        assertEquals(2, addressWrites)
        assertTrue(waiting.remainingWaitMs in 1 until MIN_SUBMISSION_INTERVAL_MS)
        assertEquals(1, if (debugging) returns.size else submissions.size)
        advanceUntilIdle()
        assertEquals(runner.state.value.message, VisitStatus.COMPLETED, runner.state.value.status)
        assertEquals(2L, runner.state.value.rounds)
        assertEquals(5, listReads)
        if (debugging) {
            assertTrue(submissions.isEmpty())
            assertEquals(2, returns.size)
            assertTrue(openings[1] - returns[0] < MIN_SUBMISSION_INTERVAL_MS)
            assertTrue(returns[1] - returns[0] >= MIN_SUBMISSION_INTERVAL_MS)
            assertEquals("existing-formal-fence", fence.hash)
        } else {
            assertEquals(listOf(address, VisitContract.ADDRESS), submissions.map { it.second })
            assertTrue(submissions[1].first - submissions[0].first >= MIN_SUBMISSION_INTERVAL_MS)
            assertNull(fence.hash)
        }
    }

    private fun form(vararg row: String): UiTree {
        val labels = listOf("所属网格", "第五网格") + row + listOf("所有权人姓名", "测试姓名", "所有权人电话")
        return UiTree(PrivateModel.TARGET, 1, labels.mapIndexed { index, label -> UiNode("r/$index", text = label) })
    }

    private fun editableForm(residence: String = address, checkAddress: String = "", description: String = ""): UiTree {
        val base = form("住所地址", residence)
        return base.copy(nodes = base.nodes + listOf(
            UiNode("r/title", text = "新增"),
            UiNode("r/history", text = "走访记录"),
            UiNode("r/address", bounds = UiBox(0, 200, 360, 300)),
            UiNode("r/address/0", text = "检查地址"),
            UiNode("r/address/1", text = checkAddress, editable = true, bounds = UiBox(20, 220, 320, 280)),
            UiNode("r/description", bounds = UiBox(0, 300, 360, 400)),
            UiNode("r/description/0", text = "走访描述"),
            UiNode("r/description/1", text = description, editable = true, bounds = UiBox(20, 320, 320, 380)),
            UiNode("r/submit", text = "提交", clickable = true, bounds = UiBox(0, 500, 200, 550)),
        ))
    }
}
