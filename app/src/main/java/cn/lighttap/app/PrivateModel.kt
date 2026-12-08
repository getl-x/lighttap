package cn.lighttap.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.time.LocalDateTime
import java.io.File
import org.json.JSONObject

class PrivateModel(private val context: Context) {
    val session = PrivateSession()
    private val preferences = context.getSharedPreferences("local_options", Context.MODE_PRIVATE)
    internal val weekdayReminder = WeekdayRunReminder(
        { preferences.getString("last_weekday_reminder_${it.name}", null) },
        { slot, date -> preferences.edit().putString("last_weekday_reminder_${slot.name}", date).commit() },
    )
    private var waitMigrationFailed = false
    private fun restoredWait(): String {
        val saved = preferences.getString("wait", null)
        val updated = restoredSubmissionInterval(saved)
        // Existing values below the rule are raised; longer user values survive.
        if (saved != updated) waitMigrationFailed = !preferences.edit().putString("wait", updated).commit()
        return updated
    }
    val settings = MutableStateFlow(VisitSettings(
        targetPackage = TARGET,
        mode = runCatching { VisitRunMode.valueOf(preferences.getString("mode", "ONCE")!!) }.getOrDefault(VisitRunMode.ONCE),
        countText = preferences.getString("count", "1") ?: "1",
        waitText = restoredWait(),
        recognition = runCatching { VisitRecognition.valueOf(preferences.getString("recognition", "CONTROLS")!!) }.getOrDefault(VisitRecognition.CONTROLS),
    ))
    val state = MutableStateFlow(VisitState())
    internal val housingState = MutableStateFlow(VisitState())
    internal val housingSelected = MutableStateFlow(false)
    internal val visitActive get() = state.value.active || housingState.value.active
    val probeResult = MutableStateFlow("尚未进行只读检查")
    internal val housingProbeResult = MutableStateFlow("尚未进行只读检查")
    val verified = MutableStateFlow(preferences.getBoolean(settings.value.recognition.confirmationKey, false))
    val storageError = MutableStateFlow<String?>(if (waitMigrationFailed) "等待设置保存失败，请重新保存后开始" else null)
    val saving = MutableStateFlow(false)
    val history = MutableStateFlow<List<VisitHistoryEntry>>(emptyList())
    internal val housingHistory = MutableStateFlow<List<VisitHistoryEntry>>(emptyList())
    private val settingsScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val debugLog = VisitDebugLog(File(context.noBackupFilesDir, "visit_debug"), settingsScope,
        elapsedTime = { SystemClock.elapsedRealtime() })
    internal val debugExports = VisitDebugExportStore(File(context.noBackupFilesDir, "visit_debug_exports"))
    val debugExportBusy = MutableStateFlow(false)
    val runtimeCacheBusy = MutableStateFlow(false)
    val debugExportMessage = MutableStateFlow<String?>(null)
    private val settingsQueue = Channel<VisitSettings>(Channel.CONFLATED)
    init {
        settingsScope.launch {
            for (updated in settingsQueue) {
                val saved = withContext(Dispatchers.IO) {
                    preferences.edit().putString("mode", updated.mode.name).putString("count", updated.countText).putString("wait", updated.waitText)
                        .putString("recognition", updated.recognition.name).commit()
                }
                if (updated == settings.value) {
                    storageError.value = if (saved) null else "设置保存失败，请检查存储空间；禁止开始"
                    saving.value = false
                }
            }
        }
    }
    internal fun record(previous: VisitState, current: VisitState, housing: Boolean = false) {
        // No tree, field values, record identity or screenshots enter this bounded in-memory log.
        if (previous.status == current.status && previous.lastStep == current.lastStep && previous.rounds == current.rounds) return
        val events = if (housing) housingHistory else history
        events.value = (events.value + VisitHistoryEntry(System.currentTimeMillis(), current.rounds, current.step.title, current.message)).takeLast(30)
    }
    @Suppress("DEPRECATION")
    internal suspend fun prepareDebugExport(): String {
        val housing = housingSelected.value
        val current = if (housing) housingState.value else state.value
        val screen = context.appModel.screen.value
        val targetInfo = runCatching { context.packageManager.getPackageInfo(TARGET, 0) }.getOrNull()
        val environment = JSONObject().put("appVersion", BuildConfig.VERSION_NAME).put("appVersionCode", BuildConfig.VERSION_CODE)
            .put("androidApi", Build.VERSION.SDK_INT).put("androidVersion", Build.VERSION.RELEASE)
            .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
            .put("fontScale", context.resources.configuration.fontScale.toDouble())
            .put("displayDensityDpi", context.resources.displayMetrics.densityDpi)
            .put("targetVersion", targetInfo?.versionName ?: JSONObject.NULL)
            .put("recognitionMode", settings.value.recognition.name)
            .put("visitTask", if (housing) "housing" else "population")
            .put("serviceConnected", controller != null).put("status", current.status.name).put("step", current.step.name)
            .put("execution", current.execution.name).put("rounds", current.rounds).put("pendingSubmission", current.pendingSubmission)
            .put("reason", safeVisitDebugReason(current.message)).put("intervalMs", settings.value.waitText.toLongOrNull()?.times(1_000) ?: JSONObject.NULL)
        screen?.let { environment.put("screen", JSONObject().put("width", it.width).put("height", it.height)
            .put("densityDpi", it.densityDpi).put("rotation", it.rotation)) }
        val data = debugLog.snapshot(environment)
        return withContext(Dispatchers.IO) { debugExports.prepare(data) }
    }
    internal fun finishDebugExport(id: String, uri: Uri?) {
        if (debugExportBusy.value) return
        debugExportBusy.value = true
        settingsScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (uri != null) {
                        val bytes = debugExports.read(id)
                        val output = context.contentResolver.openOutputStream(uri, "wt") ?: error("No output stream")
                        output.use { it.write(bytes); it.flush() }
                    }
                }
                debugExportMessage.value = if (uri == null) "已取消调试日志导出" else "调试日志已导出，可将此文件发来排查"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { debugExportMessage.value = "调试日志导出失败，请重新导出并检查保存位置" }
            finally {
                withContext(NonCancellable + Dispatchers.IO) { runCatching { debugExports.discard(id) } }
                debugExportBusy.value = false
            }
        }
    }
    var controller: PrivateController? = null
        private set
    fun edit(change: (VisitSettings) -> VisitSettings) {
        if (visitActive || controller?.probing == true) return
        val updated = change(settings.value)
        settings.value = updated
        verified.value = preferences.getBoolean(updated.recognition.confirmationKey, false)
        saving.value = true
        settingsQueue.trySend(updated)
        if (updated.recognition == VisitRecognition.IMAGE) controller?.warmImageRecognition()
    }
    internal fun connect(service: ClickAccessibilityService, fence: VisitSubmissionFence = AndroidSubmissionFence(service)) {
        controller?.disconnect()
        controller = PrivateController(service, this, fence)
    }
    fun disconnect() { controller?.disconnect(); controller = null }
    fun clearTask() { controller?.stopAndHide(); session.lock() }
    fun confirmTest() {
        val saved = preferences.edit().putBoolean(settings.value.recognition.confirmationKey, true).commit()
        verified.value = saved
        if (!saved) storageError.value = "测试确认未能保存"
    }
    companion object { const val TARGET = "cn.dreamdt.axchat.mztimsc" }
}
data class VisitHistoryEntry(val timeMs: Long, val rounds: Long, val step: String, val message: String)
class PrivateController internal constructor(
    private val service: ClickAccessibilityService, private val model: PrivateModel, fence: VisitSubmissionFence,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val overlay = PrivateOverlay(service, this)
    private val workReminder = WorkReminderDisplay(service)
    private val vibration = service.appModel.vibration
    private val screenAwake = VisitScreenAwake(service)
    private val surface = VisitSurfaceGuard(conceal = { areas ->
        withContext(Dispatchers.Main.immediate) {
            val covered = areas.any { area -> overlay.bounds()?.intersects(area) == true || workReminder.bounds()?.intersects(area) == true }
            if (covered) {
                overlay.suppress(true); workReminder.suppress(true)
                model.debugLog.record(VisitDebugEvent(VisitDebugKind.OVERLAY_AVOID, ok = true))
            }
            covered
        }
    }, restore = { withContext(Dispatchers.Main.immediate) { overlay.suppress(false); workReminder.suppress(false) } })
    private val foreground = VisitForegroundGate(service, PrivateModel.TARGET)
    private val nativeBridge = AndroidUiBridge(service, PrivateModel.TARGET, optimizeListNavigation = true,
        foreground = foreground) { overlay.bounds() }
    private val ocr = AndroidImageRecognition(service)
    private val imageBridge = AndroidImageVisitUiAccess(service, nativeBridge, surface, model.debugLog, ocr = ocr)
    private val housingBridge = AndroidUiBridge(
        service, PrivateModel.TARGET, visitButton = ::housingVisitButton, navigationReadTimeoutMs = HOUSING_LIST_READ_TIMEOUT_MS,
        samePage = ::sameHousingPage, optimizeListNavigation = true, foreground = foreground,
    ) { overlay.bounds() }
    private val housingImageBridge = AndroidImageVisitUiAccess(service, housingBridge, surface, model.debugLog, housing = true, ocr = ocr)
    private fun visitBridge(native: VisitUiAccess, images: VisitUiAccess) =
        DiagnosedVisitUiAccess(SelectedVisitUiAccess({ model.settings.value.recognition },
            SurfaceVisitUiAccess(native, surface), images), model.debugLog) { SystemClock.elapsedRealtime() }
    private val vision = AndroidChoiceVision(service, surface)
    private val driver = AndroidVisitDriver(visitBridge(nativeBridge, imageBridge), vision, fence, { SystemClock.elapsedRealtime() }, model.debugLog) {
        if (shown && !housingArmed) overlay.prepare(runner.state.value, mode)
    }
    private val housingDriver = AndroidVisitDriver(visitBridge(housingBridge, housingImageBridge), vision, fence, { SystemClock.elapsedRealtime() },
        model.debugLog, housing = HousingVisit(housingBridge, surface, gesture = { tree, point ->
            housingBridge.gestureIfTarget(tree, point) ?: throw VisitReadPending("执行前目标窗口暂不可读取")
        }, recheck = { attempt -> foreground.afterRecheck { attempt() } })) {
        if (shown && housingArmed) overlay.prepare(housingRunner.state.value, mode)
    }
    private val runner: VisitRunner = createRunner(driver)
    private val housingRunner: VisitRunner = createRunner(housingDriver)
    private fun createRunner(driver: VisitDriver) = VisitRunner(scope, driver, { SystemClock.elapsedRealtime() }, { notifyPause() }, { model.confirmTest() },
        onCompleted = { vibration.complete(service.appModel.completionVibration.mode.value) }, diagnostics = model.debugLog)
    private var mode = VisitExecution.FORMAL
    internal var housingArmed = false
        private set
    private val currentRunner get() = if (housingArmed) housingRunner else runner
    private val currentDriver get() = if (housingArmed) housingDriver else driver
    private val visitActive get() = runner.state.value.active || housingRunner.state.value.active
    private val activeState = combine(runner.state, housingRunner.state) { population, housing ->
        if (housing.active) housing else population
    }.stateIn(scope, SharingStarted.Eagerly, VisitState())
    private var shown = false
    private var warming: Job? = null
    fun warmImageRecognition() {
        if (model.settings.value.recognition != VisitRecognition.IMAGE || warming?.isActive == true) return
        warming = scope.launch {
            val started = SystemClock.elapsedRealtime()
            try {
                imageBridge.warmUp()
                model.debugLog.record(VisitDebugEvent(VisitDebugKind.MODEL_WARMUP,
                    durationMs = SystemClock.elapsedRealtime() - started, ok = true))
            } catch (error: CancellationException) { throw error }
            catch (error: VisitMismatch) {
                model.debugLog.record(VisitDebugEvent(VisitDebugKind.MODEL_WARMUP,
                    durationMs = SystemClock.elapsedRealtime() - started, ok = false, reason = error.reason))
            }
        }
    }
    private val probeCheck = ReadOnlyProbe(scope, { message ->
        overlay.setProbing(message == "正在只读检查，未执行操作")
        (if (housingArmed) model.housingProbeResult else model.probeResult).value = message
        model.debugLog.record(VisitDebugEvent(VisitDebugKind.PROBE, reason = message))
        if (shown) overlay.render(currentRunner.state.value.copy(message = message), mode)
    }, { service.notice(it) }, timeoutMs = { if (housingArmed) 35_000L else 20_000L }, read = {
        val result = currentDriver.probe()
        if (model.settings.value.recognition == VisitRecognition.IMAGE) {
            (if (housingArmed) housingImageBridge else imageBridge).probe()
            "按钮定位可用；未填写、未点击、未提交"
        } else result
    })
    val probing get() = probeCheck.active
    val recognitionTitle get() = if (model.settings.value.recognition == VisitRecognition.IMAGE) "图像备用" else "控件识别"
    init {
        scope.launchVisitRunReminder(activeState, remind = { vibration.remind() }, cancelReminder = { vibration.cancelRunReminder() })
        observeRunner(runner, model.state, housing = false)
        observeRunner(housingRunner, model.housingState, housing = true)
        scope.launch {
            activeState.map { it.busy }.distinctUntilChanged().collectLatest { busy ->
                if (busy) screenAwake.holdWhileRunning()
            }
        }
        scope.launch {
            activeState.map { it.busy }.distinctUntilChanged().collectLatest { busy ->
                if (!busy) return@collectLatest
                while (isActive) {
                    if (foreground.confirm() == VisitForeground.OTHER_APP) {
                        pause(VISIT_FOREGROUND_LOST, error = true)
                        break
                    }
                    delay(750)
                }
            }
        }
        scope.launch {
            while (isActive) {
                model.weekdayReminder.claim(LocalDateTime.now(), activeState.value)?.let { event ->
                    showWorkReminder(event)
                }
                val taskId = model.session.taskId
                if (model.session.unlocked.value && taskId != null) {
                    val tasks = service.getSystemService(android.app.ActivityManager::class.java).appTasks
                    if (tasks.none { if (Build.VERSION.SDK_INT >= 29) it.taskInfo.taskId == taskId else @Suppress("DEPRECATION") (it.taskInfo.id == taskId) }) model.clearTask()
                }
                delay(500)
            }
        }
    }
    private fun observeRunner(runner: VisitRunner, destination: MutableStateFlow<VisitState>, housing: Boolean) {
        scope.launch { runner.state.collect { state ->
            model.record(destination.value, state, housing)
            destination.value = state
            if (shown && housing == housingArmed) overlay.render(state, mode)
        } }
    }
    private fun authorized(): Boolean {
        if (!model.session.unlocked.value) { service.notice("请先打开对应页面"); return false }
        return true
    }
    fun arm(execution: VisitExecution, housing: Boolean = false) {
        if (model.runtimeCacheBusy.value) return
        if (!authorized()) return
        warmImageRecognition()
        if (probeCheck.active) { service.notice("只读检查进行中，请稍后开始"); return }
        if (visitActive) { service.notice("请先停止当前任务"); return }
        if (service.appModel.runtime.value.status in setOf(RunStatus.RUNNING, RunStatus.PAUSED)) { service.notice("请先停止普通连点任务"); return }
        if (Build.VERSION.SDK_INT < 30) { service.notice("专用功能需要 Android 11 及以上的画面核验能力"); return }
        if (model.saving.value) { service.notice("设置正在保存，请稍后开始"); return }
        val error = model.settings.value.error() ?: model.storageError.value
        if (error != null) { service.notice(error); return }
        if (!runCatching { service.packageManager.getApplicationInfo(PrivateModel.TARGET, 0) }.isSuccess) { service.notice("未发现已绑定的目标应用"); return }
        if ((if (housing) housingDriver else driver).otherTaskPending) {
            service.notice("请回到原走访任务确认上次提交结果")
            return
        }
        if (housingArmed != housing) overlay.clear()
        housingArmed = housing
        mode = execution
        service.hideOverlay()
        shown = true
        model.debugLog.record(VisitDebugEvent(VisitDebugKind.ARM, execution = mode, pending = currentDriver.pendingSubmission, recognition = model.settings.value.recognition))
        overlay.render(currentRunner.state.value, mode)
        service.notice("请切换到目标待办页，再通过控制条开始或只读检查")
    }

    fun toggle() {
        if (!shown || model.runtimeCacheBusy.value || !authorized() || probeCheck.active) return
        if (!service.getSystemService(android.os.PowerManager::class.java).isInteractive ||
            service.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) return
        val runner = currentRunner
        val state = runner.state.value
        when {
            state.busy -> runner.pause()
            state.status == VisitStatus.FINISH_CONFIRM -> runner.finishTest()
            state.active -> runner.resume()
            else -> {
                if (service.appModel.runtime.value.status in setOf(RunStatus.RUNNING, RunStatus.PAUSED)) { service.notice("请先停止普通连点"); return }
                if (model.storageError.value != null) { service.notice("设置保存失败，禁止开始"); return }
                if (model.saving.value) { service.notice("设置正在保存，请稍后开始"); return }
                runner.start(model.settings.value, mode)
            }
        }
    }

    fun probe() {
        if (!shown || model.runtimeCacheBusy.value || !authorized() || visitActive) return
        probeCheck.start()
    }

    fun pause(reason: String, error: Boolean = false) {
        if (currentRunner.state.value.busy) currentRunner.pause(reason, error)
    }

    internal fun pauseForScreenOff() {
        pause(VISIT_SCREEN_OFF)
        screenAwake.release()
    }

    fun stop() { currentRunner.stop(); probeCheck.stop() }

    fun clearRuntimeCache(housing: Boolean = housingArmed) {
        if (model.runtimeCacheBusy.value) return
        val other = if (housing) runner else housingRunner
        val selectedDriver = if (housing) housingDriver else driver
        if (other.state.value.active || selectedDriver.otherTaskPending) {
            service.notice("请先处理另一项走访任务")
            return
        }
        val selected = if (housing) housingRunner else runner
        model.runtimeCacheBusy.value = true
        probeCheck.stop()
        scope.launch {
            try {
                selected.clearRuntime()
                warming?.cancelAndJoin(); warming = null
                housingImageBridge.discardSubmit()
                imageBridge.clearRuntime()
                if (Build.VERSION.SDK_INT >= 33) service.clearCache()
            } finally { model.runtimeCacheBusy.value = false }
        }
    }

    fun stopAndHide() { stop(); shown = false; overlay.clear() }
    fun dismissWorkReminder() = workReminder.dismiss()
    fun workReminderBounds() = workReminder.bounds()
    internal fun showWorkReminder(event: WorkReminderEvent) {
        workReminder.show(event)
        vibration.remindBeforeBreak()
    }
    fun openPanel() {
        model.housingSelected.value = housingArmed
        pause("已返回设置页，请查看后手动继续")
        service.openSettings(privatePanel = true)
    }
    fun disconnect() {
        stopAndHide(); workReminder.detach()
        screenAwake.release()
        scope.launch(NonCancellable + Dispatchers.IO) { imageBridge.close() }
        scope.cancel()
    }
    private fun notifyPause() {
        val manager = service.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("operation_status", "任务状态", NotificationManager.IMPORTANCE_DEFAULT))
        if (Build.VERSION.SDK_INT >= 33 && service.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val intent = Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(service, 21, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            manager.notify(21, NotificationCompat.Builder(service, "operation_status").setSmallIcon(R.drawable.ic_launcher).setContentTitle("轻点任务已暂停").setContentText("请打开应用查看并处理").setContentIntent(pending).setAutoCancel(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build())
        } catch (_: SecurityException) { /* The persistent overlay remains the primary alert. */ }
    }
}
