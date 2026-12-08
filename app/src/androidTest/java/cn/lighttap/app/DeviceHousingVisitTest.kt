package cn.lighttap.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceHousingVisitTest {
    @Test fun verifiesForegroundAndRenewsTheScreenWakeLock() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyVisitForegroundAndScreen") == "true")
        val app = inst.targetContext.appModel
        if (app.service.value == null) reconnectDeviceClickService(inst)
        val service = withTimeout(10_000) { app.service.first { it != null } }!!
        val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        suspend fun waitForTarget() = withTimeout(8_000) {
            while (confirmVisitForeground(service, PrivateModel.TARGET) != VisitForeground.TARGET) delay(100)
        }
        val targetActivity = "cn.dreamdt.axchat.mztimsc/cn.dreamdt.axchat.activity.MainActivityKt"
        waitForTarget()
        val originalTimeout = automation.shell("settings get system screen_off_timeout")
        require(originalTimeout == "null" || originalTimeout.matches(Regex("[0-9]+")))
        val restoreTimeout = if (originalTimeout == "null") "settings delete system screen_off_timeout"
            else "settings put system screen_off_timeout $originalTimeout"
        val power = service.getSystemService(PowerManager::class.java)
        val screenAwake = VisitScreenAwake(service)
        var holding: Job? = null
        try {
            automation.shell("input keyevent KEYCODE_HOME")
            delay(500)
            val start = SystemClock.elapsedRealtime()
            try {
                requireVisitForeground(service, PrivateModel.TARGET)
                fail("Stayed on another app for three checks")
            } catch (error: VisitMismatch) {
                assertEquals(VISIT_FOREGROUND_LOST, error.reason)
                assertTrue(SystemClock.elapsedRealtime() - start >= 500)
            }
            automation.shell("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $targetActivity")
            waitForTarget()
            holding = launch(Dispatchers.Main.immediate) { screenAwake.holdWhileRunning() }
            withTimeout(4_000) { while (!automation.holdsVisitDisplay()) delay(100) }
            assertFalse(automation.shell("dumpsys power").contains("mStayOn=true"))
            automation.shell("settings put system screen_off_timeout 5000")
            delay(125_000) // Cross both the device inactivity timeout and the first wake-lock expiry.
            assertTrue("Device remains lit beyond its screen timeout", power.isInteractive)
            assertTrue("The renewed wake lock is holding the display on", automation.holdsVisitDisplay())
            automation.shell(restoreTimeout)
            holding.cancelAndJoin()
            assertFalse("Cancelling the running scope releases the display", automation.holdsVisitDisplay())
            inst.sendStatus(2, Bundle().apply {
                putBoolean("three_foreground_checks", true)
                putBoolean("display_held_after_first_wake_lock_expiry", true)
            })
        } finally {
            automation.shell(restoreTimeout)
            holding?.cancel()
        }
    }

    private fun UiAutomation.shell(command: String) = executeShellCommand(command).use {
        ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText().trim()
    }

    private fun UiAutomation.holdsVisitDisplay() = shell("dumpsys power").lineSequence().any {
        "SCREEN_BRIGHT_WAKE_LOCK" in it && VISIT_SCREEN_LOCK_TAG in it
    }

    @Test fun measuresVisibleListAgainstFullCapture() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("listStructure") == "true")
        val app = inst.targetContext.appModel
        if (app.service.value == null) reconnectDeviceClickService(inst)
        val service = withTimeoutOrNull(10_000) { app.service.first { it != null } } ?: error("Click service did not reconnect")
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
        val testNotification = arguments.getString("verifyVisitNotification") == "true"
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
        val notices = service.getSystemService(NotificationManager::class.java)
        val channel = "device_visit_interruption_test"
        val noticeId = 1347
        try {
            withContext(Dispatchers.Main) {
                model.session.unlock()
                model.verified.value = false
                controller.arm(VisitExecution.FORMAL, housing = true)
                assertTrue(controller.housingArmed)
                controller.arm(VisitExecution.FORMAL)
                assertFalse(controller.housingArmed)
                controller.stopAndHide()
            }
            if (testNotification) {
                val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                withContext(Dispatchers.Main) {
                    controller.arm(VisitExecution.STEP_TEST, housing = true)
                    controller.toggle()
                }
                withTimeout(3_000) { while (!automation.holdsVisitDisplay()) delay(40) }
                delay(60) // Give the compact running overlay time to receive window input.
                val screen = checkNotNull(app.screen.value)
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val touch = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, screen.width * .99f, screen.height * .37f, 0)
                    try {
                        touch.source = InputDevice.SOURCE_TOUCHSCREEN
                        assertTrue(automation.injectInputEvent(touch, true))
                    } finally { touch.recycle() }
                }
                val paused = withTimeoutOrNull(5_000) { model.housingState.first { it.status == VisitStatus.PAUSED } }
                    ?: error("Touch did not pause visit: ${model.housingState.value.status} ${model.housingState.value.step}")
                assertEquals("检测到手动触屏，已暂停", paused.message)
                assertEquals(VisitStep.FIND_LIST, paused.step)
                withTimeout(3_000) { while (automation.holdsVisitDisplay()) delay(40) }
                withContext(Dispatchers.Main) {
                    controller.toggle()
                    notices.createNotificationChannel(NotificationChannel(channel, "设备检查", NotificationManager.IMPORTANCE_LOW))
                    notices.notify(noticeId, Notification.Builder(service, channel).setSmallIcon(R.drawable.ic_launcher)
                        .setContentTitle("设备检查").setContentText("通知测试").build())
                    @Suppress("DEPRECATION")
                    val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
                    event.packageName = "com.android.systemui"
                    try { service.onAccessibilityEvent(event) } finally {
                        @Suppress("DEPRECATION")
                        event.recycle()
                    }
                    service.onInterrupt()
                }
                val checkpoint = withTimeout(25_000) {
                    model.housingState.first { it.status == VisitStatus.CHECKPOINT || it.status == VisitStatus.ERROR }
                }
                assertEquals(checkpoint.message, VisitStatus.CHECKPOINT, checkpoint.status)
                assertEquals(VisitStep.OPEN_FORM, checkpoint.step)
                assertTrue(notices.activeNotifications.any { it.id == noticeId })
                withContext(Dispatchers.Main) { controller.stopAndHide() }
            }
            withContext(Dispatchers.Main) {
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
                putBoolean("notification_and_touch_verified", testNotification)
                putLong("find_list_ms", stepTimes.getValue(VisitStep.FIND_LIST))
                putLong("open_form_ms", stepTimes.getValue(VisitStep.OPEN_FORM))
            })
        } finally {
            if (testNotification) {
                notices.cancel(noticeId)
                notices.deleteNotificationChannel(channel)
            }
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
