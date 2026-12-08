package cn.lighttap.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.UiAutomation
import android.app.KeyguardManager
import android.media.RingtoneManager
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.accessibilityservice.AccessibilityServiceInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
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

    @Test fun debugHousingRepeatsAfterCountdown() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("verifyDebugHousing") == "true")
        verifyDebugRounds(VisitTask.HOUSING, (args.getString("debugHousingRounds") ?: "2").toInt())
    }

    @Test fun debugVisitTaskRepeatsAfterCountdown() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("verifyVisitDebugRounds") == "true")
        val task = VisitTask.entries.single { it.id == args.getString("visitDebugTask") }
        verifyDebugRounds(task, requireNotNull(args.getString("visitDebugRounds")).toInt())
    }

    private suspend fun verifyDebugRounds(task: VisitTask, rounds: Int) {
        require(rounds in 2..20)
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.appModel
        if (app.service.value == null) reconnectDeviceClickService(inst)
        val service = withTimeout(10_000) { app.service.first { it != null } }!!
        val model = app.privateModel
        val native = AndroidUiBridge(service, PrivateModel.TARGET, visitButton = task::visitButton) { null }
        val observations = VisitObservation(capture = native::capture)
        val contract = VisitContract(native.target)
        val initial = observations.read(task.listReadTimeoutMs)
        assertTrue("Open the selected task's populated pending list first", task.pendingPage(initial) && task.visitButton(initial) != null)
        val prefs = service.getSharedPreferences("operation_fence", android.content.Context.MODE_PRIVATE)
        val formalState = prefs.all
        val original = withContext(Dispatchers.Main) {
            model.unlock(VisitAccess.DEBUG)
            model.settings.value
        }
        try {
            withContext(Dispatchers.Main) {
                model.edit { it.copy(mode = VisitRunMode.COUNT, countText = rounds.toString(), waitText = "61", recognition = VisitRecognition.CONTROLS) }
            }
            withTimeout(5_000) { model.saving.first { !it } }
            withContext(Dispatchers.Main) {
                checkNotNull(model.controller).apply {
                    assertTrue(debugging)
                    arm(VisitExecution.FORMAL, task)
                    toggle()
                }
            }
            val started = SystemClock.elapsedRealtime()
            val controller = checkNotNull(model.controller)
            val state = model.visitState(task)
            val stopped = setOf(VisitStatus.COMPLETED, VisitStatus.PAUSED, VisitStatus.ERROR)
            for (expected in 1..rounds) {
                val expectedStatus = if (expected == rounds) VisitStatus.COMPLETED else VisitStatus.WAITING
                val observed = withTimeout(if (expected == 1) 75_000 else 115_000L) {
                    state.first {
                        it.status in stopped || it.status == VisitStatus.WAITING && (expected == 1 || it.rounds >= expected)
                    }
                }
                val observedAt = SystemClock.elapsedRealtime()
                assertEquals("After ${observed.rounds} rounds, ${observed.step}: ${observed.message}", expectedStatus, observed.status)
                assertEquals(expected.toLong(), observed.rounds)
                assertFalse(observed.pendingSubmission)
                assertEquals(formalState, prefs.all)
                if (expectedStatus == VisitStatus.WAITING) {
                    assertEquals(VisitStep.SUBMIT, observed.step)
                    assertTrue(observed.remainingWaitMs in 1 until MIN_SUBMISSION_INTERVAL_MS)
                    val form = observations.read(task.listReadTimeoutMs)
                    assertTrue(task.formPublished(form))
                    contract.verifyValues(form, task.expectedAddress(form))
                }
                inst.sendStatus(2, Bundle().apply {
                    putString("debug_task", task.id)
                    putInt("confirmed_debug_round", expected)
                    putLong("elapsed_ms", observedAt - started)
                    putLong("debug_countdown_ms", observed.remainingWaitMs)
                    if (expectedStatus == VisitStatus.WAITING) putInt("filled_form_round", expected + 1)
                    putInt("coloros_prompts_kept_enabled", controller.colorOsPromptsKeptEnabled)
                })
                if (expectedStatus == VisitStatus.WAITING) {
                    val returned = withTimeout(MIN_SUBMISSION_INTERVAL_MS + 35_000) {
                        state.first { it.status in stopped || it.rounds > expected }
                    }
                    assertEquals("While awaiting return, ${returned.step}: ${returned.message}", (expected + 1).toLong(), returned.rounds)
                    assertTrue("Returned before the countdown finished",
                        SystemClock.elapsedRealtime() - observedAt >= observed.remainingWaitMs - 1_000)
                }
            }
            assertTrue(SystemClock.elapsedRealtime() - started >= (rounds - 1) * MIN_SUBMISSION_INTERVAL_MS)
            assertTrue(task.pendingPage(observations.read(task.listReadTimeoutMs)))
            inst.sendStatus(2, Bundle().apply {
                putString("debug_task", task.id)
                putInt("completed_debug_rounds", rounds)
                putLong("total_elapsed_ms", SystemClock.elapsedRealtime() - started)
                putInt("coloros_prompts_kept_enabled", controller.colorOsPromptsKeptEnabled)
            })
        } finally {
            withContext(Dispatchers.Main) {
                model.clearTask()
                model.edit { original }
                model.connect(service)
            }
            withTimeout(5_000) { model.saving.first { !it } }
        }
    }

    @Test fun handlesTheColorOsPromptDuringTheFormalCountdown() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("verifyFormalColorOsPrompt") == "true")
        val app = inst.targetContext.appModel
        if (app.service.value == null) reconnectDeviceClickService(inst)
        val service = withTimeout(10_000) { app.service.first { it != null } }!!
        val model = app.privateModel
        val task = VisitTask.HOUSING
        val native = AndroidUiBridge(service, PrivateModel.TARGET, visitButton = task::visitButton) { null }
        val observations = VisitObservation(capture = native::capture)
        val initial = observations.read(task.listReadTimeoutMs)
        assertTrue(task.pendingPage(initial) && task.visitButton(initial) != null)
        val prefs = service.getSharedPreferences("operation_fence", android.content.Context.MODE_PRIVATE)
        val priorFence = prefs.all
        var countdownStart: Long? = null
        val fence = object : VisitSubmissionFence {
            override val hash: String? = null
            override val target: String? = null
            override fun mark(hash: String, target: String): Boolean = error("This device test must never submit")
            override fun clear() = false
            override fun submissionWaitMs(intervalMs: Long): Long {
                val now = SystemClock.elapsedRealtime()
                val start = countdownStart ?: now.also { countdownStart = it }
                return (intervalMs - (now - start)).coerceAtLeast(0)
            }
        }
        val original = withContext(Dispatchers.Main) {
            model.unlock(VisitAccess.FORMAL)
            model.settings.value.also {
                val wait = args.getString("formalColorOsWait") ?: "61"
                model.edit { settings ->
                    settings.copy(mode = VisitRunMode.ONCE, waitText = wait, recognition = VisitRecognition.CONTROLS)
                }
            }
        }
        try {
            withTimeout(5_000) { model.saving.first { !it } }
            val controller = withContext(Dispatchers.Main) {
                model.connect(service, fence)
                checkNotNull(model.controller).apply {
                    assertFalse(debugging)
                    arm(VisitExecution.FORMAL, task)
                    toggle()
                }
            }
            val state = model.visitState(task)
            val waiting = withTimeout(45_000) {
                state.first { it.status in setOf(VisitStatus.WAITING, VisitStatus.ERROR, VisitStatus.PAUSED) }
            }
            val before = SystemClock.elapsedRealtime()
            val alreadyHandled = controller.colorOsPromptsKeptEnabled
            assertEquals(waiting.message, VisitStatus.WAITING, waiting.status)
            assertEquals(VisitStep.SUBMIT, waiting.step)
            inst.sendStatus(2, Bundle().apply {
                putLong("formal_countdown_started_ms", waiting.remainingWaitMs)
                putInt("coloros_prompts_before_countdown", alreadyHandled)
            })
            val handled = withTimeoutOrNull(waiting.remainingWaitMs - 7_000) {
                while (controller.colorOsPromptsKeptEnabled <= alreadyHandled && state.value.status == VisitStatus.WAITING) delay(100)
                controller.colorOsPromptsKeptEnabled > alreadyHandled
            }
            assertTrue("The real ColorOS prompt must be handled during the formal countdown. ${state.value.message}", handled == true)
            val observed = withTimeout(5_000) {
                state.first { it.status != VisitStatus.WAITING || it.remainingWaitMs <= waiting.remainingWaitMs - 2_000 }
            }
            assertEquals(observed.message, VisitStatus.WAITING, observed.status)
            assertEquals(VisitStep.SUBMIT, observed.step)
            assertTrue(kotlin.math.abs((waiting.remainingWaitMs - observed.remainingWaitMs) -
                (SystemClock.elapsedRealtime() - before)) < 2_000)
            val form = observations.read(task.listReadTimeoutMs)
            assertTrue(task.formPublished(form))
            VisitContract(native.target).verifyValues(form, task.expectedAddress(form))
            assertFalse(observed.pendingSubmission)
            assertEquals(priorFence, prefs.all)
            inst.sendStatus(2, Bundle().apply {
                putInt("coloros_prompts_during_formal_wait", controller.colorOsPromptsKeptEnabled - alreadyHandled)
                putLong("formal_countdown_after_prompt_ms", observed.remainingWaitMs)
            })
        } finally {
            withContext(Dispatchers.Main) {
                model.clearTask()
                model.edit { original }
                model.connect(service)
            }
            withTimeout(5_000) { model.saving.first { !it } }
        }
    }

    @Test fun handlesBannerManualTouchAndLockWhileWaiting() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyVisitInterruptions") == "true")
        val app = inst.targetContext.appModel
        if (app.service.value == null) reconnectDeviceClickService(inst)
        val service = withTimeout(10_000) { app.service.first { it != null } }!!
        val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val power = service.getSystemService(PowerManager::class.java)
        val keyguard = service.getSystemService(KeyguardManager::class.java)
        val notices = service.getSystemService(NotificationManager::class.java)
        val model = app.privateModel
        val fence = object : VisitSubmissionFence {
            override val hash: String? = null
            override val target: String? = null
            override fun mark(hash: String, target: String): Boolean = error("The device test cannot dispatch a submission")
            override fun clear(): Boolean = false
            override fun submissionWaitMs(intervalMs: Long) = intervalMs
        }
        val channel = "device_visit_banner_test"
        val noticeId = 1350
        try {
            withContext(Dispatchers.Main) {
                model.connect(service, fence)
                model.session.unlock()
                checkNotNull(model.controller).apply {
                    arm(VisitExecution.FORMAL, VisitTask.HOUSING)
                    toggle()
                }
            }
            suspend fun waitForCountdown() = withTimeout(45_000) {
                model.visitState(VisitTask.HOUSING).first { it.status in setOf(VisitStatus.WAITING, VisitStatus.PAUSED, VisitStatus.ERROR) }.also {
                    assertEquals("${it.step} ${it.message}", VisitStatus.WAITING, it.status)
                    assertEquals(VisitStep.SUBMIT, it.step)
                    assertTrue(it.remainingWaitMs > 0)
                    while (!automation.holdsVisitDisplay()) delay(50)
                }
            }
            waitForCountdown()
            val native = AndroidUiBridge(service, PrivateModel.TARGET) { null }
            val title = "走访设备横幅验证"
            val before = checkNotNull(automation.takeScreenshot())
            try {
                notices.createNotificationChannel(NotificationChannel(channel, "设备横幅检查", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), Notification.AUDIO_ATTRIBUTES_DEFAULT)
                })
                notices.notify(noticeId, Notification.Builder(service, channel).setSmallIcon(R.drawable.ic_launcher)
                    .setCategory(Notification.CATEGORY_MESSAGE)
                    .setContentTitle(title).setContentText("验证横幅显示期间仍可正常等待").build())
                val visible = withTimeoutOrNull(5_000) {
                    while (!automation.bannerVisible(title, before)) delay(100)
                    true
                }
                assertTrue("The high-priority notification must be visible as a banner", visible == true)
                assertEquals(VisitForeground.TARGET, confirmVisitForeground(service, PrivateModel.TARGET))
                assertTrue(housingFormPublished(VisitObservation(capture = native::capture).read()))
                assertEquals(VisitStatus.WAITING, model.visitState(VisitTask.HOUSING).value.status)
                inst.sendStatus(2, Bundle().apply { putBoolean("heads_up_visible_and_waiting", true) })
            } finally {
                notices.cancel(noticeId)
                before.recycle()
            }

            automation.shell("input keyevent KEYCODE_SLEEP")
            withTimeout(6_000) {
                while (power.isInteractive || automation.holdsVisitDisplay()) delay(100)
            }
            val locked = withTimeout(4_000) { model.visitState(VisitTask.HOUSING).first { it.status == VisitStatus.PAUSED } }
            assertEquals(VISIT_SCREEN_OFF, locked.message)
            assertFalse(locked.pendingSubmission)
            automation.shell("input keyevent KEYCODE_WAKEUP")
            automation.shell("wm dismiss-keyguard")
            withTimeout(12_000) { while (!power.isInteractive || keyguard.isKeyguardLocked) delay(100) }
            delay(1_200)
            assertEquals(locked, model.visitState(VisitTask.HOUSING).value)
            assertFalse(automation.holdsVisitDisplay())
            withContext(Dispatchers.Main) { checkNotNull(model.controller).toggle() }
            waitForCountdown()
            inst.sendStatus(2, Bundle().apply { putBoolean("locked_and_manually_resumed_wait", true) })

            val fresh = VisitObservation(capture = native::capture).read()
            val screen = checkNotNull(app.screen.value)
            val point = ClickPoint(0, screen.width * .97f, screen.height * .36f, type = ActionType.LONG_PRESS, durationMs = 1_500)
            val dispatched = CompletableDeferred<Unit>()
            var finished = false
            val automatic = launch {
                try {
                    native.foreground.afterRecheck {
                        native.gestureIfTarget(fresh, point) { at -> if (at != null) dispatched.complete(Unit) }
                    }
                } catch (_: VisitMismatch) {
                    // A new input stream can cancel the long press.
                } finally {
                    finished = true
                }
            }
            try {
                withTimeout(4_000) { dispatched.await() }
                delay(220)
                assertFalse("Automatic gesture completed too early", finished)
                assertEquals("The automatic gesture must not pause itself", VisitStatus.WAITING, model.visitState(VisitTask.HOUSING).value.status)
                automation.tapViaInputDevice(screen.width, screen.height, (screen.width * .97f).toInt(), (screen.height * .40f).toInt())
                val paused = withTimeout(5_000) { model.visitState(VisitTask.HOUSING).first { it.status == VisitStatus.PAUSED } }
                assertEquals("检测到手动触屏，已暂停", paused.message)
                withTimeout(4_000) { while (automation.holdsVisitDisplay()) delay(50) }
                inst.sendStatus(2, Bundle().apply { putBoolean("manual_input_during_automatic_gesture_paused", true) })
            } finally { automatic.cancelAndJoin() }
        } finally {
            notices.cancel(noticeId)
            notices.deleteNotificationChannel(channel)
            if (!power.isInteractive) automation.shell("input keyevent KEYCODE_WAKEUP")
            withContext(Dispatchers.Main) {
                model.session.lock()
                model.connect(service)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun UiAutomation.bannerVisible(title: String, before: android.graphics.Bitmap): Boolean {
        val allWindows = windows
        try {
            if (allWindows.any { window ->
                val root = window.root ?: return@any false
                try {
                    if (root.packageName?.toString()?.endsWith(".systemui") != true) return@any false
                    val nodes = root.findAccessibilityNodeInfosByText(title)
                    try { nodes.any { it.isVisibleToUser } } finally { nodes.forEach { it.recycle() } }
                } finally { root.recycle() }
            }) return true
        } finally { allWindows.forEach { it.recycle() } }
        // Some systems exclude the heads-up surface from accessibility windows.
        val after = takeScreenshot() ?: return false
        try {
            if (after.width != before.width || after.height != before.height) return false
            var changed = 0
            for (y in (after.height * .045).toInt() until (after.height * .17).toInt() step 5) {
                for (x in (after.width * .75).toInt() until (after.width * .95).toInt() step 5) {
                    if (before.getPixel(x, y) != after.getPixel(x, y)) changed++
                }
            }
            return changed > 500
        } finally { after.recycle() }
    }

    private fun UiAutomation.tapViaInputDevice(width: Int, height: Int, x: Int, y: Int) {
        // Shell InputManager injection reassigns the device to the virtual keyboard.
        // Use the kernel input path to give this touch an actual touchscreen device ID.
        val commands = """
            {"id":127,"command":"register","name":"LightTap test touchscreen","vid":6353,"pid":516,"bus":"virtual",
             "configuration":[{"type":"UI_SET_EVBIT","data":["EV_KEY","EV_ABS"]},
              {"type":"UI_SET_KEYBIT","data":["BTN_TOUCH"]},{"type":"UI_SET_ABSBIT","data":["ABS_X","ABS_Y"]},
              {"type":"UI_SET_PROPBIT","data":["INPUT_PROP_DIRECT"]}],
             "abs_info":[{"code":"ABS_X","info":{"maximum":${width - 1}}},{"code":"ABS_Y","info":{"maximum":${height - 1}}}]}
            {"id":127,"command":"delay","duration":450}
            {"id":127,"command":"inject","events":[3,0,$x,3,1,$y,1,330,1,0,0,0]}
            {"id":127,"command":"delay","duration":50}
            {"id":127,"command":"inject","events":[1,330,0,0,0,0]}
        """.trimIndent()
        val pipes = executeShellCommandRw("uinput -")
        ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).bufferedWriter().use { it.write(commands) }
        ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader().use { it.readText() }
    }

    @Test fun measuresVisibleListAgainstFullCapture() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("listStructure") == "true")
        val app = inst.targetContext.appModel
        if (app.service.value == null) reconnectDeviceClickService(inst)
        val service = withTimeoutOrNull(10_000) { app.service.first { it != null } } ?: error("Click service did not reconnect")
        val native = AndroidUiBridge(service, PrivateModel.TARGET, visitButton = VisitTask.HOUSING::visitButton,
            optimizeListNavigation = true) { null }
        val start = SystemClock.elapsedRealtime()
        val full = native.capture()
        val fullMs = SystemClock.elapsedRealtime() - start
        val visibleStart = SystemClock.elapsedRealtime()
        val visible = checkNotNull(native.captureVisitList())
        val visibleMs = SystemClock.elapsedRealtime() - visibleStart
        val button = VisitTask.HOUSING.visitButton(full) ?: error("Expected first visible housing visit")
        assertEquals(button, VisitTask.HOUSING.visitButton(visible))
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
        val native = AndroidUiBridge(service, PrivateModel.TARGET, visitButton = VisitTask.HOUSING::visitButton,
            navigationReadTimeoutMs = ADDRESS_LIST_READ_TIMEOUT_MS, samePage = VisitTask.HOUSING::samePage,
            optimizeListNavigation = true) { null }
        val image = AndroidImageVisitUiAccess(service, native, surface, VisitDiagnostics.NONE, task = VisitTask.HOUSING)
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
            addressVisit = AddressVisit(VisitTask.HOUSING, native, surface, gesture = { tree, point ->
                native.gestureIfTarget(tree, point) ?: throw VisitReadPending("执行前目标窗口暂不可读取")
            }, recheck = { attempt -> native.foreground.afterRecheck { attempt() } }))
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
                controller.arm(VisitExecution.FORMAL, VisitTask.HOUSING)
                assertTrue(controller.armedTask == VisitTask.HOUSING)
                controller.arm(VisitExecution.FORMAL)
                assertFalse(controller.armedTask == VisitTask.HOUSING)
                controller.stopAndHide()
            }
            if (testNotification) {
                val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                withContext(Dispatchers.Main) {
                    controller.arm(VisitExecution.STEP_TEST, VisitTask.HOUSING)
                    controller.toggle()
                }
                withTimeout(3_000) { while (!automation.holdsVisitDisplay()) delay(40) }
                delay(60) // Give the compact running overlay time to receive window input.
                val screen = checkNotNull(app.screen.value)
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
                    val coords = MotionEvent.PointerCoords().apply {
                        x = screen.width * .99f; y = screen.height * .37f; pressure = 1f; size = 1f
                    }
                    val touch = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer),
                        arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try {
                        assertTrue(automation.injectInputEvent(touch, true))
                    } finally { touch.recycle() }
                }
                val paused = withTimeoutOrNull(5_000) { model.visitState(VisitTask.HOUSING).first { it.status == VisitStatus.PAUSED } }
                    ?: error("Touch did not pause visit: ${model.visitState(VisitTask.HOUSING).value.status} ${model.visitState(VisitTask.HOUSING).value.step}")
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
                    model.visitState(VisitTask.HOUSING).first { it.status == VisitStatus.CHECKPOINT || it.status == VisitStatus.ERROR }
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
