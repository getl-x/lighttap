package cn.lighttap.app

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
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
class DeviceEnterpriseVisitTest {
    @Test fun formalFillsTheEnterpriseAddressAndDebugReturnsWithoutSubmitting() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("verifyEnterpriseVisit") == "true")
        val app = inst.targetContext.appModel
        if (app.service.value == null) reconnectDeviceClickService(inst)
        val service = withTimeout(10_000) { app.service.first { it != null } }!!
        val model = app.privateModel
        val task = VisitTask.ENTERPRISE
        val native = AndroidUiBridge(service, PrivateModel.TARGET, visitButton = task::visitButton,
            samePage = task::samePage, navigationReadTimeoutMs = task.listReadTimeoutMs, optimizeListNavigation = true) { null }
        val observations = VisitObservation(capture = native::capture)
        val contract = VisitContract(native.target)
        val preferences = service.getSharedPreferences("operation_fence", Context.MODE_PRIVATE)
        val previousFence = preferences.all
        val dryRun = object : VisitSubmissionFence {
            override val hash: String? = null
            override val target: String? = null
            override fun mark(hash: String, target: String): Boolean = error("This device test must never submit")
            override fun clear() = false
            override fun submissionWaitMs(intervalMs: Long) = intervalMs
        }
        val list = observations.read(task.listReadTimeoutMs)
        val record = enterpriseListRecord(list, checkNotNull(task.visitButton(list)).bounds)
        try {
            withContext(Dispatchers.Main) {
                model.unlock(VisitAccess.FORMAL)
                model.connect(service, dryRun)
                checkNotNull(model.controller).apply {
                    arm(VisitExecution.FORMAL, task)
                    toggle()
                }
            }
            val waiting = withTimeout(75_000) {
                model.visitState(task).first { it.status in setOf(VisitStatus.WAITING, VisitStatus.ERROR, VisitStatus.PAUSED) }
            }
            assertEquals("${waiting.step} ${waiting.message}", VisitStatus.WAITING, waiting.status)
            assertEquals(VisitStep.SUBMIT, waiting.step)
            val form = observations.read(task.listReadTimeoutMs)
            assertTrue("The address must match the selected enterprise", record.address == enterpriseAddress(form))
            assertTrue("The inspection address must match the form address", record.address == contract.fieldValue(form, "检查地址"))
            assertEquals(VisitContract.DESCRIPTION, contract.fieldValue(form, "走访描述"))
            assertFalse(waiting.pendingSubmission)
            inst.sendStatus(2, Bundle().apply { putBoolean("formal_copied_address_before_submit", true) })

            withContext(Dispatchers.Main) { checkNotNull(model.controller).stopAndHide() }
            val openForm = observations.read()
            native.perform(openForm, debugVisitBackButton(openForm), AccessibilityNodeInfo.ACTION_CLICK)
            withTimeout(10_000) { while (!task.pendingPage(observations.read())) kotlinx.coroutines.delay(150) }

            val previousDebugSettings = withContext(Dispatchers.Main) {
                model.unlock(VisitAccess.DEBUG)
                model.settings.value.also {
                    val recognition = if (args.getString("enterpriseImage") == "true") VisitRecognition.IMAGE else VisitRecognition.CONTROLS
                    model.edit { settings ->
                        settings.copy(mode = VisitRunMode.COUNT, countText = "2", waitText = "61", recognition = recognition)
                    }
                }
            }
            try {
                withTimeout(5_000) { model.saving.first { !it } }
                withContext(Dispatchers.Main) {
                    checkNotNull(model.controller).apply {
                        assertTrue(debugging)
                        arm(VisitExecution.FORMAL, task)
                        toggle()
                    }
                }
                val nextWait = withTimeout(80_000) {
                    model.visitState(task).first {
                        it.status in setOf(VisitStatus.WAITING, VisitStatus.COMPLETED, VisitStatus.ERROR, VisitStatus.PAUSED)
                    }
                }
                val waitObservedAt = SystemClock.elapsedRealtime()
                assertEquals("${nextWait.step} ${nextWait.message}", VisitStatus.WAITING, nextWait.status)
                assertEquals(1L, nextWait.rounds)
                assertEquals(VisitStep.SUBMIT, nextWait.step)
                assertTrue(nextWait.remainingWaitMs in 1 until MIN_SUBMISSION_INTERVAL_MS)
                val nextForm = observations.read(task.listReadTimeoutMs)
                assertEquals(record.address, enterpriseAddress(nextForm))
                assertEquals(record.address, contract.fieldValue(nextForm, "检查地址"))
                assertEquals(VisitContract.DESCRIPTION, contract.fieldValue(nextForm, "走访描述"))
                inst.sendStatus(2, Bundle().apply { putLong("debug_wait_on_filled_form_ms", nextWait.remainingWaitMs) })

                val returned = withTimeout(80_000) {
                    model.visitState(task).first { it.status in setOf(VisitStatus.COMPLETED, VisitStatus.ERROR, VisitStatus.PAUSED) }
                }
                assertEquals("${returned.step} ${returned.message}", VisitStatus.COMPLETED, returned.status)
                assertEquals(2L, returned.rounds)
                assertTrue(SystemClock.elapsedRealtime() - waitObservedAt >= nextWait.remainingWaitMs - 1_000)
                assertTrue(task.pendingPage(observations.read(task.listReadTimeoutMs)))
                assertFalse(returned.pendingSubmission)
                assertEquals(previousFence, preferences.all)
                inst.sendStatus(2, Bundle().apply { putBoolean("debug_returned_to_enterprise_pending", true) })
            } finally {
                withContext(Dispatchers.Main) {
                    checkNotNull(model.controller).stopAndHide()
                    model.edit { previousDebugSettings }
                }
                withTimeout(5_000) { model.saving.first { !it } }
            }
        } finally {
            withContext(Dispatchers.Main) {
                model.clearTask()
                model.connect(service)
            }
        }
    }
}
