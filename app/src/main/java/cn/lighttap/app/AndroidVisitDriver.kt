package cn.lighttap.app

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal const val VISIT_BUTTONS_MISSING = "未识别到同一行的走访记录和走访按钮"
private const val PENDING_LIST_INITIAL_READ_TIMEOUT_MS = 6_000L
private const val PENDING_LIST_POLL_MS = 1_000L
private const val PENDING_EMPTY_CONFIRM_MS = 5_000L
private const val PENDING_LIST_RECHECK_MS = 12_000L
internal const val FORM_READ_TIMEOUT_MS = 8_000L

interface VisitSubmissionFence {
    val hash: String?
    val target: String?
    fun mark(hash: String, target: String): Boolean
    fun clear(): Boolean
    fun submissionWaitMs(intervalMs: Long): Long = 0
    fun recordSubmission(): Boolean = true
    val pendingClickMs: Long? get() = null
    val pendingAnchorMs: Long? get() = null
    fun recordClick(at: Long): Boolean = recordSubmission()
    fun confirmSubmission(at: Long): Boolean = recordSubmission()
}
// KTX edit returns Unit; these writes must return commit's durability result before any submission.
@android.annotation.SuppressLint("UseKtx")
internal class AndroidSubmissionFence(context: Context,
    private val store: SharedPreferences = context.getSharedPreferences("operation_fence", Context.MODE_PRIVATE),
) : VisitSubmissionFence {
    private val resolver = context.contentResolver
    private fun bootCount() = Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT, 0)
    // Older builds did not persist timing. Start one conservative cooldown on
    // upgrade, rather than trusting an unknown recent submission history.
    init { if (!store.contains("last_submit_elapsed")) recordSubmission() }
    override fun submissionWaitMs(intervalMs: Long): Long {
        if (!store.contains("last_submit_elapsed")) throw VisitMismatch("提交间隔记录无法保存，禁止提交")
        return submissionWaitMs(SubmissionStamp(store.getLong("last_submit_elapsed", 0), store.getInt("last_submit_boot", -1)), SystemClock.elapsedRealtime(), bootCount(), intervalMs)
    }
    override fun recordSubmission() = store.edit().putLong("last_submit_elapsed", SystemClock.elapsedRealtime()).putInt("last_submit_boot", bootCount()).commit()
    override val pendingClickMs get() = if (store.getInt("pending_click_boot", -1) == bootCount() && store.contains("pending_click_ms")) store.getLong("pending_click_ms", 0) else null
    override val pendingAnchorMs get() = if (store.getInt("pending_anchor_boot", -1) == bootCount() && store.contains("pending_anchor_ms")) store.getLong("pending_anchor_ms", 0) else null
    override fun recordClick(at: Long) = store.edit().putLong("pending_click_ms", at).putInt("pending_click_boot", bootCount())
        .putLong("last_submit_elapsed", at).putInt("last_submit_boot", bootCount()).commit()
    override fun confirmSubmission(at: Long): Boolean {
        val anchor = pendingAnchorMs ?: at
        return store.edit().putLong("pending_anchor_ms", anchor).putInt("pending_anchor_boot", bootCount())
            .putLong("last_submit_elapsed", anchor).putInt("last_submit_boot", bootCount()).commit()
    }
    override val hash get() = store.getString("pending_hash", null)
    override val target get() = store.getString("pending_package", null)
    override fun mark(hash: String, target: String) = store.edit().putString("pending_hash", hash).putString("pending_package", target)
        .remove("pending_click_ms").remove("pending_click_boot").remove("pending_anchor_ms").remove("pending_anchor_boot")
        // Pending identity itself blocks resubmission after process death. Only
        // a dispatched/uncertain click changes timing; a proven rejection must
        // not invent another 61-second cooldown.
        .commit()
    override fun clear(): Boolean {
        val keys = setOf("pending_hash", "pending_package", "pending_click_ms", "pending_click_boot", "pending_anchor_ms", "pending_anchor_boot")
        val previous = store.all.filterKeys { it in keys }
        val editor = store.edit()
        keys.forEach { editor.remove(it) }
        val saved = editor.commit()
        if (!saved) {
            // SharedPreferences changes its in-memory map even if disk commit
            // returns false. Restore the marker there too, so the live runner
            // cannot mistake failed persistence for a successfully cleared fence.
            val restore = store.edit()
            previous.forEach { (key, value) -> when (value) {
                is String -> restore.putString(key, value)
                is Long -> restore.putLong(key, value)
                is Int -> restore.putInt(key, value)
            } }
            restore.commit()
        }
        return saved
    }
}

class AndroidVisitDriver internal constructor(
    private val bridge: VisitUiAccess, private val vision: VisitChoiceVerifier, fence: VisitSubmissionFence,
    private val now: () -> Long,
    private val diagnostics: VisitDiagnostics = VisitDiagnostics.NONE,
    private val addressVisit: AddressVisit? = null,
    private val debugControls: VisitUiAccess? = null,
    private val prepareUi: suspend () -> Unit = {},
) : VisitDriver {
    constructor(service: ClickAccessibilityService, bridge: VisitUiAccess, vision: VisitChoiceVerifier, diagnostics: VisitDiagnostics = VisitDiagnostics.NONE,
                prepareUi: suspend () -> Unit = {}) : this(
        bridge, vision, AndroidSubmissionFence(service), { SystemClock.elapsedRealtime() }, diagnostics, prepareUi = prepareUi)
    private val contract = VisitContract(bridge.target)
    private val task = addressVisit?.task ?: VisitTask.POPULATION
    private val fence = if (debugControls == null) fence else DebugVisitFence
    private var formIdentity: VisitFormEvidence? = null
    private var formAddress: String? = null
    private var lastReturnedRecord: String? = null
    private var returnedToList = false
    override val debugging get() = debugControls != null
    private var debugReturning = false
    private var scrolls = 0
    private var opening = false
    private var openingAt: Long? = null
    private var retryOpening = false
    private var preparedVisit: Pair<UiTree, UiNode>? = null
    private var preparedSubmission: Pair<UiTree, Long>? = null
    private var preparationMs = 1_250L
    var lastConfirmation: ReturnConfirmation? = null
        private set
    var returnChecks = 0
        private set
    private val listObservations = VisitObservation(capture = ::captureList)
    private val fenceOwner = if (task == VisitTask.POPULATION) bridge.target else "${bridge.target}:${task.id}"
    internal val otherTaskPending get() = pendingSubmission && fence.target != fenceOwner
    private fun visitButton(tree: UiTree) = task.visitButton(tree)
    private fun pendingListSelected(tree: UiTree) = task.pendingPage(tree)
    private fun emptyPendingList(tree: UiTree) = task.ownsList(tree) && contract.emptyPendingList(tree)
    private val listReadTimeoutMs get() = task.listReadTimeoutMs
    private suspend fun captureList() = bridge.captureVisitList() ?: bridge.capture()
    private suspend fun readList(timeoutMs: Long = listReadTimeoutMs) = listObservations.read(timeoutMs)
    private suspend fun readInitialList(): UiTree {
        val timeoutMs = maxOf(listReadTimeoutMs, PENDING_LIST_INITIAL_READ_TIMEOUT_MS)
        if (!task.usesAddressForm) return readList(timeoutMs)
        return VisitObservation {
            val tree = captureList()
            if (!task.ownsList(tree)) {
                if (tree.has("新增") || VisitTask.entries.any { it != task && it.usesAddressForm && it.ownsList(tree) })
                    throw VisitMismatch("请打开当前走访任务的待办页")
                throw VisitReadPending("待办列表标题暂不可读取")
            }
            tree
        }.read(timeoutMs)
    }
    private fun evidence(tree: UiTree) = task.formEvidence(tree)
    private fun expectedAddress(tree: UiTree) = task.expectedAddress(tree)
    private fun addressForWrite(tree: UiTree): String {
        val cached = formAddress
        val published = try { expectedAddress(tree) } catch (error: VisitMismatch) { return cached ?: throw error }
        if (cached == null) return published
        if (task == VisitTask.HOUSING) {
            val current = housingFormEvidence(tree)
            if (current.addressHash == null) return cached
            // A value can publish after its label. Adopt the first real address
            // before any write, while still rejecting a different known address.
            if (formIdentity?.addressHash == null) {
                formIdentity = current
                formAddress = published
                requireNewForm()
                return published
            }
        }
        if (published != cached) throw VisitMismatch("运行期间表单记录已变化，已暂停")
        return cached
    }
    private fun verifyValues(tree: UiTree) = contract.verifyValues(tree, formAddress ?: expectedAddress(tree))
    override val recoveryStep: VisitStep? get() = when { pendingSubmission || debugReturning -> VisitStep.WAIT_LIST; retryOpening -> VisitStep.OPEN_FORM; opening -> VisitStep.WAIT_FORM; else -> null }
    override val pendingSubmission: Boolean get() = fence.hash != null
    override val managesSubmissionTiming = true
    override fun submissionWaitMs(intervalMs: Long) = if (debugging)
        lastConfirmation?.let { (intervalMs - (now() - it.anchorMs).coerceAtLeast(0)).coerceAtLeast(0) } ?: 0L
        else fence.submissionWaitMs(intervalMs)
    override suspend fun begin() {
        if (otherTaskPending) throw VisitMismatch("请回到原走访任务确认上次提交结果")
        release(); lastConfirmation = null; returnChecks = 0
    }
    private suspend fun readForm(
        read: VisitFormRead,
        label: String = "检查地址",
        allowScroll: Boolean = false,
    ): UiTree = VisitObservation {
        val tree = bridge.captureForm(read)
        val fieldReady = try {
            contract.field(tree, label)
            if (read == VisitFormRead.FINISH) {
                contract.field(tree, "走访描述")
                if (debugging) debugVisitBackButton(tree) else contract.submit(tree)
            }
            true
        } catch (_: VisitMismatch) { false }
        val canFindByScrolling = allowScroll && !contract.hasFieldLabel(tree, label) &&
            contract.hasFieldLabel(tree, "检查地址")
        if (!fieldReady && !canFindByScrolling) {
            throw VisitReadPending("表单仍在加载")
        }
        contract.target(tree)
        if (formIdentity?.windowId?.let { it != tree.windowId } == true)
            throw VisitMismatch("运行期间表单记录已变化，已暂停")
        tree
    }.read(maxOf(listReadTimeoutMs, FORM_READ_TIMEOUT_MS))
    override val submissionPreparationLeadMs get() = (preparationMs + 250).coerceIn(500, 8_000)
    override fun invalidatePrepared() {
        preparedVisit = null
        preparedSubmission = null; bridge.discardSubmit()
    }
    override suspend fun prepareSubmission() {
        if (debugging) return
        invalidatePrepared()
        if (pendingSubmission) throw VisitMismatch("已有未确认提交，禁止再次提交")
        val started = now()
        prepareUi()
        val tree = checkedForm()
        requireNewForm()
        verifyValues(tree)
        val checkedAt = now()
        bridge.prepareSubmit(tree, contract.submit(tree))
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        preparedSubmission = tree to checkedAt
        preparationMs = (now() - started).coerceAtLeast(0)
    }
    private suspend fun submissionTree(): UiTree {
        val prepared = preparedSubmission
        if (prepared != null) {
            val fresh = readForm(VisitFormRead.FINISH)
            val age = now() - prepared.second
            if (age in 0..3_000 && task.samePage(prepared.first, fresh)) {
                checkFormIdentity(fresh)
                verifyValues(fresh)
                if (bridge.submissionPrepared(fresh, contract.submit(fresh))) return fresh
            }
        }
        // Changed/expired evidence is never used to save time at the deadline.
        prepareSubmission()
        return preparedSubmission!!.first
    }
    override suspend fun validate(step: VisitStep) {
        // execute() obtains and validates a fresh snapshot before every action.
        // Reading here as well doubled traversals and inspected half-published
        // navigation pages before their dedicated transition wait could run.
        when (step) {
            VisitStep.WAIT_LIST -> {
                if (!pendingSubmission && !debugReturning) throw VisitMismatch(
                    if (debugging) "缺少返回核验标记，不能计数" else "缺少提交结果核验标记，不能计数")
            }
            VisitStep.GAP -> {
                if (pendingSubmission) throw VisitMismatch("仍有未确认提交，禁止开始下一轮")
                if (!returnedToList) throw VisitMismatch("缺少上一轮结果确认，不能开始下一轮")
            }
            else -> Unit
        }
    }
    override suspend fun execute(step: VisitStep): VisitEffect {
        prepareUi()
        return when (step) {
        VisitStep.FIND_LIST -> {
            retryOpening = false
            preparedVisit = null
            if (pendingSubmission) throw VisitMismatch("仍有未确认提交，禁止开始下一轮")
            val initial = readInitialList()
            if (!task.ownsList(initial)) throw VisitMismatch("请打开当前走访任务的待办页")
            val empty = pendingListEmpty(initial, ::captureList)
            if (!empty && initial.visibleList && !contract.loading(initial) && pendingListSelected(initial)) {
                visitButton(initial)?.let { preparedVisit = initial to it }
            }
            diagnostics.record(VisitDebugEvent(VisitDebugKind.LIST, step = step, records = if (empty) 0 else null, ok = true))
            formIdentity = null
            formAddress = null
            scrolls = 0
            VisitEffect(message = if (empty) "已复核，待办暂未显示记录" else "已识别走访记录和走访按钮", emptyList = empty)
        }
        VisitStep.OPEN_FORM -> {
            val prepared = preparedVisit.also { preparedVisit = null }
            val tree = prepared?.first ?: readList()
            if (!task.ownsList(tree)) throw VisitMismatch("请打开当前走访任务的待办页")
            val button = prepared?.second ?: visitButton(tree)
            val image = if (button == null) bridge.findVisitImage(tree) else null
            if (button == null && image == null) throw VisitMismatch(VISIT_BUTTONS_MISSING)
            formIdentity = null
            formAddress = null
            scrolls = 0
            retryOpening = false; opening = true; openingAt = now()
            try {
                if (button != null) {
                    try {
                        openVisitControl(tree, button)
                    } catch (changed: VisitPreActionMismatch) {
                        if (prepared == null || !pendingListSelected(tree)) throw changed
                        // The cached visible row can shift as WebView refreshes. Only a
                        // proven undelivered action may reselect on the same pending list.
                        val fresh = readList()
                        if (fresh.windowId != tree.windowId || !pendingListSelected(fresh) || contract.loading(fresh)) throw changed
                        val refreshedButton = visitButton(fresh) ?: throw changed
                        openVisitControl(fresh, refreshedButton)
                    }
                }
                else openVisitImage(tree, checkNotNull(image))
            } catch (e: VisitMismatch) {
                if (e is VisitNavigationRejected || e is VisitPreActionMismatch) { opening = false; retryOpening = true }
                throw e
            }
            VisitEffect(message = "走访已触发一次；下一步核验表单")
        }
        VisitStep.WAIT_FORM -> {
            val form = waitForForm()
            if (formIdentity == null) formIdentity = evidence(form)
            if (formAddress == null) formAddress = expectedAddress(form)
            checkFormIdentity(form)
            if (task == VisitTask.POPULATION) verifyNormal(form, VisitFormRead.OPEN)
            requireNewForm()
            opening = false
            openingAt = null
            retryOpening = false
            VisitEffect(message = if (task == VisitTask.POPULATION) "已核验当前表单、字段和正常状态" else "已核验${task.title}表单")
        }
        VisitStep.FILL_ADDRESS -> fill("检查地址", VisitFormRead.ADDRESS, ::addressForWrite)
        VisitStep.LOCATE_DESCRIPTION -> {
            val tree = readForm(VisitFormRead.LOCATE_DESCRIPTION, "走访描述", allowScroll = true)
            val field = descriptionField(tree)
            if (field != null && fullyVisible(tree, field)) VisitEffect(message = "描述输入框已可见，尚未填写")
            else revealDescription(tree, field)
        }
        VisitStep.FILL_DESCRIPTION -> fill("走访描述", VisitFormRead.DESCRIPTION) { VisitContract.DESCRIPTION }
        VisitStep.VERIFY_FORM -> {
            val tree = checkedForm(); verifyValues(tree)
            if (debugging) {
                debugVisitBackButton(tree)
                VisitEffect(message = "表单及左上角返回按钮已核验")
            } else {
                contract.submit(tree)
                VisitEffect(message = if (task == VisitTask.POPULATION) "记录、两字段及正常状态均一致；尚未提交" else "两字段已核验；尚未提交")
            }
        }
        VisitStep.SUBMIT -> {
            if (debugControls != null) return leaveDebugForm(debugControls)
            if (submissionWaitMs(MIN_SUBMISSION_INTERVAL_MS) > 0) throw VisitMismatch("距上次提交不足 61 秒，请等待后继续")
            val tree = submissionTree(); verifyValues(tree)
            if (pendingSubmission) throw VisitMismatch("已有未确认提交，禁止再次提交")
            val button = contract.submit(tree)
            requireNewForm()
            val identity = formIdentity?.pendingKey ?: throw VisitMismatch("缺少记录核验信息")
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            // Recheck the fence immediately before marking: no preparation or
            // waiting path is allowed to move the submission deadline earlier.
            if (submissionWaitMs(MIN_SUBMISSION_INTERVAL_MS) > 0) throw VisitMismatch("距上次提交不足 61 秒，请等待后继续")
            preparedSubmission = null
            // Persist a non-reversible record digest before dispatch. Survives stop/process death.
            if (!fence.mark(identity, fenceOwner)) throw VisitMismatch("无法保存提交保护标记，禁止提交")
            lastConfirmation = null; returnChecks = 0; returnedToList = false
            val attemptStart = now()
            var provenUndispatched = false
            try { bridge.perform(tree, button, AccessibilityNodeInfo.ACTION_CLICK) }
            catch (error: VisitPreActionMismatch) {
                // Only this explicit bridge guarantee permits rollback. A lost
                // callback, rejected/uncertain gesture or cancellation retains
                // its fence and is observed without another submit.
                if (bridge.lastClickDispatchMs?.let { it >= attemptStart } == true) throw error
                provenUndispatched = true
                if (fence.hash != identity || fence.target != fenceOwner || fence.pendingClickMs != null || !fence.clear())
                    throw VisitMismatch("本次提交未派发，但保护标记清除失败；保持暂停")
                throw error
            }
            finally {
                if (!provenUndispatched) {
                    val clicked = bridge.lastClickDispatchMs?.takeIf { it >= attemptStart }
                    if (clicked != null) {
                        if (!fence.recordClick(clicked)) throw VisitMismatch("提交点击时间保存失败；保留保护标记并暂停")
                    } else if (!fence.recordSubmission()) throw VisitMismatch("提交间隔记录保存失败；保留保护标记并暂停")
                }
            }
            VisitEffect(message = "提交已触发一次，结果待确认；不会重复提交")
        }
        VisitStep.WAIT_LIST -> {
            val at = waitForList()
            if (debugging) {
                debugReturning = false
            } else {
                val returnedRecord = fence.hash?.takeIf { it.startsWith("record:") }
                if (!fence.confirmSubmission(at)) throw VisitMismatch("提交确认计时保存失败，保留保护标记")
                if (!fence.clear()) throw VisitMismatch("提交已核对，但保护标记未能清除；保持暂停")
                lastReturnedRecord = returnedRecord
            }
            lastConfirmation = ReturnConfirmation(at, "已返回待办页")
            returnedToList = true
            formIdentity = null
            formAddress = null
            diagnostics.record(VisitDebugEvent(VisitDebugKind.RETURN_CONFIRMED, step = step, pending = false, ok = true))
            VisitEffect(message = "已返回待办页")
        }
        VisitStep.GAP -> VisitEffect()
        }
    }

    private suspend fun leaveDebugForm(controls: VisitUiAccess): VisitEffect {
        val tree = checkedForm()
        verifyValues(tree)
        val back = debugVisitBackButton(tree)
        returnedToList = false
        returnChecks = 0
        debugReturning = true
        try {
            controls.perform(tree, back, AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: VisitPreActionMismatch) {
            debugReturning = false
            throw e
        }
        return VisitEffect(message = "已点击左上角返回，等待核对待办页")
    }
    private suspend fun verifyNormal(tree: UiTree, read: VisitFormRead): UiTree {
        var current = tree
        repeat(3) { attempt ->
            if (read != VisitFormRead.DESCRIPTION) checkFormIdentity(current)
            if (current.exact("正常").size != 1 || current.exact("异常").size != 1) {
                if (attempt == 2) contract.normalState(current)
                delay(350)
                current = readForm(read, if (read == VisitFormRead.DESCRIPTION) "走访描述" else "检查地址")
                return@repeat
            }
            val state = contract.normalState(current)
            diagnostics.record(VisitDebugEvent(VisitDebugKind.CHOICE_CHECK, choice = state, attempt = attempt + 1))
            when (state) {
                ChoiceResult.ABNORMAL -> throw VisitMismatch("户籍状态异常，禁止继续")
                ChoiceResult.NORMAL -> return current
                ChoiceResult.UNKNOWN -> Unit
            }
            val normal = contract.choiceButton(current, "正常")
            val abnormal = contract.choiceButton(current, "异常")
            try {
                vision.requireNormal(normal, abnormal)
            } catch (e: VisitChoiceUncertain) {
                diagnostics.record(VisitDebugEvent(VisitDebugKind.CHOICE_CHECK, choice = ChoiceResult.UNKNOWN, attempt = attempt + 1, reason = e.reason))
                if (attempt == 2) throw e
                delay(350)
                current = readForm(read, if (read == VisitFormRead.DESCRIPTION) "走访描述" else "检查地址")
                return@repeat
            }
            diagnostics.record(VisitDebugEvent(VisitDebugKind.CHOICE_CHECK, choice = ChoiceResult.NORMAL, attempt = attempt + 1, ok = true))
            val observed = readForm(read, if (read == VisitFormRead.DESCRIPTION) "走访描述" else "检查地址")
            if (read != VisitFormRead.DESCRIPTION) checkFormIdentity(observed)
            // Ignore unrelated WebView changes, but never reuse a visual result
            // if the window or either choice control has moved/changed.
            if (observed.windowId == current.windowId &&
                observed.exact("正常").size == 1 && observed.exact("异常").size == 1) {
                when (contract.normalState(observed)) {
                    ChoiceResult.ABNORMAL -> throw VisitMismatch("户籍状态异常，禁止继续")
                    ChoiceResult.NORMAL -> return observed
                    ChoiceResult.UNKNOWN -> if (
                        contract.choiceButton(observed, "正常").bounds == normal.bounds &&
                        contract.choiceButton(observed, "异常").bounds == abnormal.bounds
                    ) return observed
                }
            }
            current = observed
        }
        throw VisitMismatch("状态控件持续变化，请查看后继续")
    }
    private suspend fun checkedForm(): UiTree {
        val tree = readForm(VisitFormRead.FINISH)
        if (task == VisitTask.POPULATION) return verifyNormal(tree, VisitFormRead.FINISH)
        checkFormIdentity(tree)
        return tree
    }
    private fun checkFormIdentity(tree: UiTree) {
        val expected = formIdentity
        if (expected == null) return
        val current = evidence(tree)
        if (!expected.matches(current)) throw VisitMismatch("运行期间表单记录已变化，已暂停")
        if ((expected.addressHash == null && current.addressHash != null) ||
            (expected.nameHash.isEmpty() && current.nameHash.isNotEmpty())) {
            formIdentity = current.copy(nameHash = current.nameHash.ifEmpty { expected.nameHash },
                addressHash = current.addressHash ?: expected.addressHash)
        }
    }
    private fun requireNewForm() {
        val current = formIdentity?.recordKey ?: return
        if (current == lastReturnedRecord) throw VisitMismatch("仍是上一条走访记录，请返回待办刷新后继续")
    }
    private fun fullyVisible(tree: UiTree, field: UiNode): Boolean =
        visitFieldFullyVisible(tree, field, task.usesAddressForm)

    private suspend fun revealDescription(tree: UiTree, field: UiNode?): VisitEffect {
        if (scrolls >= 8) {
            scrolls = 0
            throw VisitMismatch("多次滚动后仍未定位描述框，停止适配")
        }
        if (addressVisit != null) addressVisit.scrollDescription(tree, field)
        else bridge.perform(tree, descriptionScroller(tree, field), AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        scrolls++
        return VisitEffect(repeat = true, message = "仅滚动一次；请核验，下次继续重新定位")
    }

    private suspend fun fill(label: String, read: VisitFormRead, expectedValue: (UiTree) -> String): VisitEffect {
        val description = label == "走访描述"
        var tree = readForm(read, label, allowScroll = description)
        if (description) {
            val field = descriptionField(tree)
            if (field == null || !fullyVisible(tree, field)) return locateDescriptionAgain(label)
            if (task == VisitTask.POPULATION) tree = verifyNormal(tree, read)
        }
        var value = expectedValue(tree)
        try {
            try {
                writeFieldIfNeeded(tree, label, value)
            } catch (changed: VisitPageChangedBeforeAction) {
                if (task == VisitTask.POPULATION && !description) {
                    checkFormIdentity(readForm(VisitFormRead.OPEN))
                }
                var refreshed = readForm(read, label)
                if (!tree.matchesWindow(refreshed)) throw changed
                value = expectedValue(refreshed)
                if (description && task == VisitTask.POPULATION) refreshed = verifyNormal(refreshed, read)
                writeFieldIfNeeded(refreshed, label, value)
            }
        } catch (hidden: VisitFieldNotVisible) {
            if (!description) throw hidden
            return locateDescriptionAgain(label)
        }
        // ACTION_SET_TEXT can acknowledge before the WebView publishes its updated node.
        // Observe only; never dispatch the write again or accept a different nonempty value.
        var remainingChecks = 12
        while (true) {
            val observed = readForm(read, label)
            val actual = contract.fieldValue(observed, label)
            if (actual == value) break
            if (actual.isNotEmpty() || --remainingChecks <= 0) throw VisitMismatch("填写后回读不一致，禁止继续")
            delay(100)
        }
        return VisitEffect(message = "本字段填写并回读通过；未执行其他字段操作")
    }

    private suspend fun locateDescriptionAgain(label: String): VisitEffect {
        val current = readForm(VisitFormRead.LOCATE_DESCRIPTION, label, allowScroll = true)
        val field = descriptionField(current)
        return if (field != null && fullyVisible(current, field))
            VisitEffect(repeat = true, message = "输入框已重新定位，下次继续填写")
        else revealDescription(current, field)
    }

    private suspend fun writeFieldIfNeeded(tree: UiTree, label: String, value: String) {
        val field = contract.field(tree, label)
        val before = contract.value(field)
        if (before.isNotEmpty() && before != value) throw VisitMismatch("已有字段内容冲突，已暂停且未覆盖")
        if (before == value) return
        if (!fullyVisible(tree, field)) throw VisitFieldNotVisible()
        bridge.perform(tree, field, AccessibilityNodeInfo.ACTION_SET_TEXT, value)
    }
    private suspend fun hasVisitButtons(tree: UiTree): Boolean =
        task.ownsList(tree) && (visitButton(tree) != null || bridge.findVisitImage(tree) != null)

    private suspend fun pendingListEmpty(initial: UiTree, capture: suspend () -> UiTree = bridge::capture): Boolean {
        if (initial.has("新增")) throw VisitMismatch(VISIT_BUTTONS_MISSING)
        val started = now()
        var tree: UiTree? = initial
        var emptySince: Pair<Int, Long>? = null
        var attempts = 0
        // A WebView can publish its empty placeholder before the pending rows.
        while (now() - started < PENDING_LIST_RECHECK_MS) {
            attempts++
            val page = tree
            if (page != null && emptyPendingList(page)) {
                val at = now()
                val since = emptySince?.takeIf { it.first == page.windowId }?.second ?: at
                emptySince = page.windowId to since
                if (at - since >= PENDING_EMPTY_CONFIRM_MS) return bridge.findVisitImage(page) == null
                diagnostics.record(VisitDebugEvent(VisitDebugKind.LIST, step = VisitStep.FIND_LIST,
                    attempt = attempts, durationMs = at - since, waitMs = PENDING_EMPTY_CONFIRM_MS, ok = false,
                    reason = "检测到待办空状态，等待复核"))
            } else {
                emptySince = null
                if (page != null && !contract.loading(page) && hasVisitButtons(page)) return false
            }
            delay(PENDING_LIST_POLL_MS)
            tree = try { capture() } catch (_: VisitReadPending) { null }
        }
        throw VisitMismatch("待办列表仍在刷新或无法确认，请刷新后继续")
    }

    private suspend fun openVisitControl(tree: UiTree, button: UiNode) {
        try { bridge.openVisit(tree, button) }
        catch (rejected: VisitNavigationRejected) {
            // The system explicitly rejected the first click.
            opening = false
            retryOpening = true
            val fresh = readList()
            if (fresh.packageName != tree.packageName || fresh.windowId != tree.windowId || fresh.has("新增")) throw rejected
            if (!task.ownsList(fresh)) throw rejected
            val image = bridge.findVisitImage(fresh) ?: throw rejected
            opening = true
            retryOpening = false
            openingAt = now()
            openVisitImage(fresh, image)
        }
    }

    private suspend fun openVisitImage(tree: UiTree, image: VisitImageTarget) {
        bridge.openVisitImage(tree, image)
    }

    private suspend fun waitForList(): Long {
        if (fence.hash == null && !debugReturning) throw VisitMismatch("缺少提交保护标记")
        if (otherTaskPending) throw VisitMismatch("请回到原走访任务确认上次提交结果")
        while (true) {
            val started = now()
            returnChecks++
            val tree = try { captureList() } catch (_: VisitReadPending) { null }
            // The empty placeholder can establish that navigation returned to pending.
            // FIND_LIST independently checks whether the rows have finished publishing.
            val ready = tree != null && !contract.loading(tree) && (emptyPendingList(tree) || hasVisitButtons(tree))
            diagnostics.record(VisitDebugEvent(VisitDebugKind.RETURN_CHECK, step = VisitStep.WAIT_LIST, attempt = returnChecks,
                pending = !debugging, durationMs = now() - started, normal = ready, ok = ready,
                reason = if (ready) null else VISIT_BUTTONS_MISSING))
            if (ready) return fence.pendingAnchorMs ?: now()
            delay((1_000 - (now() - started)).coerceAtLeast(80))
        }
    }

    private suspend fun waitForForm(): UiTree {
        val waitStarted = openingAt ?: now().also { openingAt = it }
        val observedAt = now()
        do {
            val tree = VisitObservation { bridge.captureForm(VisitFormRead.OPEN) }.read(listReadTimeoutMs)
            val form = task.formPublished(tree)
            diagnostics.record(VisitDebugEvent(VisitDebugKind.NAVIGATION_CHECK, step = VisitStep.WAIT_FORM,
                durationMs = now() - waitStarted, form = form))
            if (form) return tree
            if (now() - waitStarted >= 5_000 && !tree.has("新增") && !contract.hasFieldLabel(tree, "检查地址")) {
                val list = readList()
                if (contract.loading(list) || !hasVisitButtons(list)) { delay(100); continue }
                opening = false
                retryOpening = true
                throw VisitMismatch("走访点击后仍在待办页，未打开表单；继续将重新识别并点击走访")
            }
            delay(100)
        } while (now() - observedAt < 12_000)
        throw VisitMismatch("表单控件暂不可读取，请查看后继续")
    }

    suspend fun probe(): String {
        prepareUi()
        val form = VisitObservation { bridge.captureForm(VisitFormRead.FINISH) }.read(listReadTimeoutMs)
        if (contract.hasFieldLabel(form, "检查地址")) { checkedForm(); return "表单控件可读；未填写、未提交" }
        val tree = readList()
        if (pendingListEmpty(tree)) return "待办为空；未点击"
        return "走访记录和走访按钮可读；未点击"
    }
    override fun release() {
        invalidatePrepared(); formIdentity = null; formAddress = null; lastReturnedRecord = null; returnedToList = false
        debugReturning = false
        if (debugging) lastConfirmation = null
        scrolls = 0; opening = false; openingAt = null; retryOpening = false
    }
    override suspend fun clearRuntime(): Boolean {
        if (otherTaskPending) return false
        release(); lastConfirmation = null; returnChecks = 0
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { fence.clear() }
    }
}

internal fun visitFieldFullyVisible(tree: UiTree, field: UiNode, fixedFooter: Boolean = false): Boolean {
    if (!field.visible || !field.bounds.nonEmpty) return false
    val box = field.bounds
    if (fixedFooter && footerTop(tree)?.let { box.bottom > it } == true) return false
    return tree.ancestors(field).drop(1).filter { it.visible && it.bounds.nonEmpty }.all { parent ->
        box.left >= parent.bounds.left && box.top >= parent.bounds.top && box.right <= parent.bounds.right && box.bottom <= parent.bounds.bottom
    }
}
