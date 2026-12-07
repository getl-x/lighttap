package cn.lighttap.app

import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceHousingVisitTest {
    @Test fun measuresVisibleListAgainstFullCapture() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("listStructure") == "true")
        val app = inst.targetContext.appModel
        if (app.service.value == null) reconnectDeviceClickService(inst)
        val service = withTimeout(10_000) { app.service.first { it != null } }!!
        val native = AndroidUiBridge(service, PrivateModel.TARGET, visitButton = ::housingVisitButton,
            optimizeListNavigation = true) { null }
        val start = SystemClock.elapsedRealtime()
        val full = native.capture()
        val fullMs = SystemClock.elapsedRealtime() - start
        val visibleStart = SystemClock.elapsedRealtime()
        val visible = checkNotNull(native.captureVisitList())
        val visibleMs = SystemClock.elapsedRealtime() - visibleStart
        val button = housingVisitButton(full) ?: error("Expected first visible housing visit")
        assertEquals(button, housingVisitButton(visible))
        inst.sendStatus(2, Bundle().apply {
            putInt("full_nodes", full.nodes.size)
            putLong("full_ms", fullMs)
            putInt("visible_nodes", visible.nodes.size)
            putLong("visible_ms", visibleMs)
        })
        assertTrue(visible.nodes.size < full.nodes.size)
    }

    @Test fun fillsHousingFormAndLeavesItOpen() = runBlocking {
        val expected = InstrumentationRegistry.getArguments().getString("housingResidence")
        assumeTrue(expected in setOf("blank", "populated"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val app = inst.targetContext.appModel
        if (app.service.value == null) reconnectDeviceClickService(inst)
        val service = withTimeout(10_000) { app.service.first { it != null } }!!
        val model = app.privateModel
        val controller = withContext(Dispatchers.Main) { model.controller ?: error("Click service did not initialize") }
        val verified = model.verified.value
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val surface = VisitSurfaceGuard()
        val native = AndroidUiBridge(service, PrivateModel.TARGET, visitButton = ::housingVisitButton,
            navigationReadTimeoutMs = HOUSING_LIST_READ_TIMEOUT_MS, samePage = ::sameHousingPage,
            optimizeListNavigation = true) { null }
        val image = AndroidImageVisitUiAccess(service, native, surface, VisitDiagnostics.NONE, housing = true)
        val useImage = arguments.getString("housingImage") == "true"
        val bridge = SelectedVisitUiAccess({ if (useImage) VisitRecognition.IMAGE else VisitRecognition.CONTROLS },
            SurfaceVisitUiAccess(native, surface), image)
        val now = SystemClock::elapsedRealtime
        val testCooldown = arguments.getString("verifyHousingCooldown") == "true"
        val stepTest = arguments.getString("housingStepTest") == "true"
        check(!testCooldown || !stepTest)
        val previousSubmit = now().takeIf { testCooldown }
        val fence = object : VisitSubmissionFence {
            override val hash: String? = null
            override val target: String? = null
            override fun submissionWaitMs(intervalMs: Long) = previousSubmit?.let { (intervalMs - (now() - it)).coerceAtLeast(0) } ?: 0
            override fun mark(hash: String, target: String): Boolean = error("Live test must never mark or dispatch a submission")
            override fun clear() = false
        }
        val actual = AndroidVisitDriver(bridge, VisitChoiceVerifier { _, _ -> error("Not a population form") }, fence, now,
            housing = HousingVisit(native, surface, AndroidTapDispatcher(service)))
        val stepTimes = mutableMapOf<VisitStep, Long>()
        val dryRun = object : VisitDriver by actual {
            override suspend fun execute(step: VisitStep): VisitEffect {
                if (step == VisitStep.SUBMIT) throw VisitMismatch("dry_run_before_submit")
                val started = now()
                return actual.execute(step).also { stepTimes[step] = now() - started }
            }
        }
        val runner = VisitRunner(scope, dryRun, now)
        try {
            withContext(Dispatchers.Main) {
                model.session.unlock()
                model.verified.value = false
                controller.arm(VisitExecution.FORMAL, housing = true)
                assertTrue(controller.housingArmed)
                controller.arm(VisitExecution.FORMAL)
                assertFalse(controller.housingArmed)
                controller.stopAndHide()
                runner.start(VisitSettings(targetPackage = PrivateModel.TARGET),
                    if (stepTest) VisitExecution.STEP_TEST else VisitExecution.FORMAL)
            }
            if (testCooldown) {
                val waiting = withTimeout(55_000) { runner.state.first { it.status == VisitStatus.WAITING || it.status == VisitStatus.ERROR } }
                assertEquals(waiting.message, VisitStatus.WAITING, waiting.status)
                assertTrue(waiting.remainingWaitMs > 0)
            }
            val result = withTimeout(90_000) {
                if (stepTest) {
                    var checkpoint = runner.state.first { it.status == VisitStatus.CHECKPOINT || it.status == VisitStatus.ERROR }
                    while (checkpoint.status == VisitStatus.CHECKPOINT && checkpoint.step != VisitStep.SUBMIT) {
                        withContext(Dispatchers.Main) { runner.resume() }
                        checkpoint = runner.state.first { it.status == VisitStatus.CHECKPOINT || it.status == VisitStatus.ERROR }
                    }
                    assertEquals(checkpoint.message, VisitStatus.CHECKPOINT, checkpoint.status)
                    checkpoint
                } else runner.state.first { it.status == VisitStatus.ERROR }.also {
                    assertEquals("dry_run_before_submit", it.message)
                }
            }
            assertEquals(VisitStep.SUBMIT, result.step)
            if (previousSubmit != null) assertTrue(now() - previousSubmit >= MIN_SUBMISSION_INTERVAL_MS)
            val tree = native.capture()
            val residence = housingResidence(tree)
            assertEquals(expected == "blank", residence.isEmpty())
            val contract = VisitContract(PrivateModel.TARGET)
            assertTrue(contract.fieldValue(tree, "检查地址") == residence.ifEmpty { VisitContract.ADDRESS })
            assertEquals(VisitContract.DESCRIPTION, contract.fieldValue(tree, "走访描述"))
            inst.sendStatus(2, Bundle().apply {
                putString("residence_case", expected)
                putBoolean("filled_and_form_open", true)
                putBoolean("formal_available_without_step_test", true)
                putBoolean("cooldown_verified", testCooldown)
                putLong("find_list_ms", stepTimes.getValue(VisitStep.FIND_LIST))
                putLong("open_form_ms", stepTimes.getValue(VisitStep.OPEN_FORM))
            })
        } finally {
            withContext(Dispatchers.Main) {
                runner.stop()
                controller.stopAndHide()
                model.verified.value = verified
                model.session.lock()
            }
            scope.cancel()
            image.close()
        }
    }
}
