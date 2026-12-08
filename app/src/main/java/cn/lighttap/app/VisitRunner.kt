package cn.lighttap.app

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The same action graph is used for both modes; only the checkpoint gate differs. */
class VisitRunner(
    private val scope: CoroutineScope,
    private val driver: VisitDriver,
    private val now: () -> Long,
    private val onError: (String) -> Unit = {},
    private val onTestConfirmed: () -> Unit = {},
    private val onCompleted: () -> Unit = {},
    private val diagnostics: VisitDiagnostics = VisitDiagnostics.NONE,
) {
    private val mutable = MutableStateFlow(VisitState(debugging = driver.debugging))
    val state: StateFlow<VisitState> = mutable
    private var settings = VisitSettings()
    private var worker: Job? = null
    private var generation = 0L
    private var lastSubmissionAt: Long? = null
    private var stepBudget = 30_000L
    private var stepSince: Long? = null
    private var initialized = false

    fun start(plan: VisitSettings, execution: VisitExecution) {
        if (state.value.active || worker?.isActive == true) return
        val problem = plan.error(driver.debugging)
        if (problem != null) { mutable.value = VisitState(message = problem, debugging = driver.debugging); onError(problem); return }
        settings = plan
        initialized = false; stepBudget = 30_000; stepSince = null
        mutable.value = VisitState(status = VisitStatus.RUNNING, execution = execution, message = "正在检查", debugging = driver.debugging)
        debug(VisitDebugKind.START, waitMs = plan.waitMs)
        launchWorker()
    }
    fun resume() {
        if (state.value.status !in setOf(VisitStatus.CHECKPOINT, VisitStatus.PAUSED, VisitStatus.ERROR) || worker?.isActive == true) return
        if (stepBudget <= 0) stepBudget = 30_000 // Explicit user retry, never an automatic retry.
        mutable.value = state.value.copy(status = VisitStatus.RUNNING, message = "重新核验当前页面")
        debug(VisitDebugKind.RESUME)
        launchWorker()
    }
    private fun launchWorker() {
        val token = ++generation
        worker = scope.launch {
            try {
                if (!initialized) {
                    driver.begin()
                    initialized = true
                    if (driver.pendingSubmission) mutable.value = state.value.copy(step = VisitStep.WAIT_LIST, pendingSubmission = true, message = "等待返回待办页，不会再次提交")
                }
                while (isActive && token == generation) {
                    val step = state.value.step
                    if (step == VisitStep.GAP) {
                        if (driver.debugging) {
                            awaitSubmissionSlot(token)
                            if (token != generation) return@launch
                        }
                        debug(VisitDebugKind.STEP_START)
                        withTimeout(stepBudget.coerceAtLeast(1)) { driver.validate(VisitStep.GAP) }
                        if (token != generation) return@launch
                        debug(VisitDebugKind.STEP_DONE)
                        mutable.value = state.value.copy(step = VisitStep.FIND_LIST, status = VisitStatus.RUNNING, remainingWaitMs = 0)
                        stepBudget = 30_000
                        continue
                    }
                    if (step == VisitStep.SUBMIT && !driver.debugging) {
                        val lead = if (state.value.execution == VisitExecution.FORMAL) driver.submissionPreparationLeadMs else 0
                        if (lead > 0) {
                            awaitSubmissionSlot(token, lead)
                            ensureActive()
                            if (token != generation) return@launch
                            mutable.value = state.value.copy(message = "正在提前核验提交页面", pendingSubmission = driver.pendingSubmission)
                            stepSince = now()
                            withTimeout(stepBudget.coerceAtLeast(1)) { driver.prepareSubmission() }
                            debug(VisitDebugKind.SUBMIT_PREPARED, durationMs = stepSince?.let { now() - it })
                            chargeStep()
                        }
                        awaitSubmissionSlot(token)
                    }
                    ensureActive()
                    if (token != generation) return@launch
                    val label = step.label(driver.debugging)
                    mutable.value = state.value.copy(message = "正在$label", pendingSubmission = driver.pendingSubmission)
                    debug(VisitDebugKind.STEP_START)
                    if (step == VisitStep.WAIT_LIST && stepBudget == 30_000L) stepBudget = 120_000
                    stepSince = now()
                    val effect = withTimeout(stepBudget.coerceAtLeast(1)) {
                        driver.validate(step)
                        ensureActive()
                        try { driver.execute(step) }
                        finally { if (step == VisitStep.SUBMIT && !driver.debugging && !driver.managesSubmissionTiming) lastSubmissionAt = now() }
                    }
                    debug(VisitDebugKind.STEP_DONE, durationMs = stepSince?.let { now() - it })
                    chargeStep()
                    ensureActive()
                    if (token != generation) return@launch
                    val limit = settings.limit(state.value.execution)
                    if (effect.emptyList) {
                        if (step != VisitStep.FIND_LIST || driver.pendingSubmission) throw VisitMismatch("空列表结束条件不匹配")
                        if (state.value.execution == VisitExecution.FORMAL && settings.mode == VisitRunMode.COUNT &&
                            limit != null && state.value.rounds < limit) {
                            mutable.value = state.value.copy(status = VisitStatus.PAUSED, lastStep = step.title, result = effect.message,
                                message = "待办暂未显示记录（${state.value.rounds}/$limit 轮），刷新后继续", remainingWaitMs = 0)
                            stepBudget = 30_000
                            debug(VisitDebugKind.PAUSE, reason = "待办暂未显示记录，未达到指定轮数")
                            return@launch
                        }
                        mutable.value = state.value.copy(status = VisitStatus.COMPLETED, lastStep = step.title, result = effect.message,
                            message = "待办已处理完", pendingSubmission = false, remainingWaitMs = 0)
                        driver.release()
                        notifyCompleted()
                        return@launch
                    }
                    val next = nextStep(step, effect.repeat)
                    var rounds = state.value.rounds
                    if (step == VisitStep.WAIT_LIST && !effect.repeat) rounds++
                    val finished = step == VisitStep.WAIT_LIST && !effect.repeat && limit != null && rounds >= limit
                    mutable.value = state.value.copy(
                        rounds = rounds, lastStep = label, result = effect.message,
                        pendingSubmission = driver.pendingSubmission,
                        step = next, message = "本步完成：$label",
                    )
                    if (finished) {
                        mutable.value = state.value.copy(
                            status = if (state.value.execution == VisitExecution.STEP_TEST) VisitStatus.FINISH_CONFIRM else VisitStatus.COMPLETED,
                            message = if (state.value.execution == VisitExecution.STEP_TEST) "本轮测试完成，请核验并结束测试" else "已完成 $rounds 轮",
                        )
                        if (state.value.status == VisitStatus.COMPLETED) notifyCompleted()
                        return@launch
                    }
                    stepBudget = 30_000
                    if (state.value.execution == VisitExecution.STEP_TEST) {
                        mutable.value = state.value.copy(status = VisitStatus.CHECKPOINT, message = "已自动暂停，请核验本步结果")
                        return@launch
                    }
                    // Yield between steps, so pause/stop and foreground changes can be processed.
                    yield()
                }
            } catch (cancelled: CancellationException) {
                if (cancelled is TimeoutCancellationException && token == generation) fail(when {
                    state.value.step != VisitStep.WAIT_LIST -> "页面转换或核验超过 30 秒，请查看"
                    driver.debugging -> "返回待办页超时，请检查当前页面"
                    else -> "返回待办页超时，请查看；保留保护标记，不会重复提交"
                })
                else if (token == generation && scope.isActive) fail("当前步骤被取消，已暂停；请查看后继续")
                else throw cancelled
            } catch (mismatch: VisitMismatch) {
                if (token == generation) fail(mismatch.reason)
            } catch (_: Exception) {
                if (token == generation) fail("当前步骤发生异常，已暂停；请查看页面")
            } finally {
                if (token == generation) chargeStep()
            }
        }
    }
    private fun nextStep(step: VisitStep, repeat: Boolean): VisitStep = if (repeat) step else when (step) {
        VisitStep.FIND_LIST -> VisitStep.OPEN_FORM
        VisitStep.OPEN_FORM -> VisitStep.WAIT_FORM
        VisitStep.WAIT_FORM -> VisitStep.FILL_ADDRESS
        VisitStep.FILL_ADDRESS -> VisitStep.LOCATE_DESCRIPTION
        VisitStep.LOCATE_DESCRIPTION -> VisitStep.FILL_DESCRIPTION
        VisitStep.FILL_DESCRIPTION -> VisitStep.VERIFY_FORM
        VisitStep.VERIFY_FORM -> VisitStep.SUBMIT
        VisitStep.SUBMIT -> VisitStep.WAIT_LIST
        VisitStep.WAIT_LIST -> VisitStep.GAP
        VisitStep.GAP -> VisitStep.FIND_LIST
    }
    private fun remainingSubmissionWait(): Long {
        val local = lastSubmissionAt?.let { (settings.waitMs - (now() - it).coerceAtLeast(0)).coerceAtLeast(0) } ?: 0
        return maxOf(local, driver.submissionWaitMs(settings.waitMs))
    }
    private suspend fun awaitSubmissionSlot(token: Long, stopAtMs: Long = 0) {
        var waiting = false
        while (token == generation && currentCoroutineContext().isActive) {
            val left = remainingSubmissionWait()
            if (left <= stopAtMs) break
            val message = if (driver.debugging) "已回到待办，等待下一轮" else "填写完成，等待提交间隔"
            mutable.value = state.value.copy(status = VisitStatus.WAITING, remainingWaitMs = left, message = message)
            if (!waiting) { debug(VisitDebugKind.WAIT, waitMs = left); waiting = true }
            delay(minOf(1_000, left - stopAtMs))
        }
        currentCoroutineContext().ensureActive()
        if (token == generation) {
            mutable.value = state.value.copy(status = VisitStatus.RUNNING, remainingWaitMs = 0)
            if (waiting) debug(VisitDebugKind.WAIT, waitMs = 0)
        }
    }
    private fun chargeStep() { stepSince?.let { stepBudget = (stepBudget - (now() - it).coerceAtLeast(0)).coerceAtLeast(0) }; stepSince = null }
    fun pause(reason: String = "用户暂停", error: Boolean = false) {
        if (!state.value.active || state.value.status == VisitStatus.FINISH_CONFIRM) return
        chargeStep(); generation++; worker?.cancel(); worker = null
        driver.invalidatePrepared()
        mutable.value = state.value.copy(status = if (error) VisitStatus.ERROR else VisitStatus.PAUSED, message = reason, pendingSubmission = driver.pendingSubmission,
            step = driver.recoveryStep ?: state.value.step)
        debug(if (error) VisitDebugKind.ERROR else VisitDebugKind.PAUSE, reason = reason)
        if (error) onError(reason)
    }
    private fun fail(reason: String) {
        chargeStep()
        driver.invalidatePrepared()
        mutable.value = state.value.copy(status = VisitStatus.ERROR, message = reason, pendingSubmission = driver.pendingSubmission,
            step = driver.recoveryStep ?: state.value.step)
        debug(VisitDebugKind.ERROR, reason = reason)
        onError(reason)
    }
    fun finishTest() {
        if (state.value.status != VisitStatus.FINISH_CONFIRM) return
        onTestConfirmed()
        mutable.value = state.value.copy(status = VisitStatus.COMPLETED, message = "本轮测试已确认结束")
        driver.release()
        notifyCompleted()
    }
    private fun notifyCompleted() { debug(VisitDebugKind.COMPLETE); runCatching { onCompleted() } }
    private fun debug(kind: VisitDebugKind, reason: String? = null, durationMs: Long? = null, waitMs: Long? = null) {
        val state = state.value
        diagnostics.record(VisitDebugEvent(kind, step = state.step, status = state.status, execution = state.execution,
            runMode = settings.mode, limit = settings.limit(state.execution), rounds = state.rounds,
            pending = driver.pendingSubmission, durationMs = durationMs, waitMs = waitMs, reason = reason))
    }
    fun stop() {
        if (state.value.active) debug(VisitDebugKind.STOP)
        generation++; worker?.cancel(); worker = null; stepSince = null; initialized = false
        driver.release()
        mutable.value = VisitState(message = if (driver.pendingSubmission) "已停止；提交后尚未返回待办页，下次从等待返回继续" else "已停止",
            pendingSubmission = driver.pendingSubmission, debugging = driver.debugging)
    }
    suspend fun clearRuntime(): Boolean {
        val previousWorker = worker
        stop()
        previousWorker?.join()
        val cleared = driver.clearRuntime()
        initialized = false; stepBudget = 30_000; stepSince = null
        mutable.value = VisitState(message = if (cleared) "运行缓存已清理，回到待办列表后可重新开始" else "运行状态清理失败，请重试",
            pendingSubmission = driver.pendingSubmission, debugging = driver.debugging)
        return cleared
    }
}
