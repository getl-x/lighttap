package cn.lighttap.app

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@SuppressLint("SetTextI18n", "RtlHardcoded")
class PrivateOverlay(private val service: ClickAccessibilityService, private val controller: PrivateController) {
    private class Controls(
        val rounds: TextView,
        val phase: TextView,
        val headline: TextView,
        val message: TextView,
        val stepDetails: TextView?,
        val action: Button,
        val probe: Button?,
    )

    private val wm = service.getSystemService(WindowManager::class.java)
    private var view: View? = null
    private var lp: WindowManager.LayoutParams? = null
    private var controls: Controls? = null
    private var renderedMode: VisitExecution? = null
    private var renderedCompact: Boolean? = null
    private var suppressed = false
    private var probing = false
    private var layoutChangedAt = 0L
    private fun dp(n: Int) = (n * service.resources.displayMetrics.density).roundToInt()
    fun render(state: VisitState, mode: VisitExecution) {
        val compact = mode == VisitExecution.FORMAL || state.busy || probing
        if (renderedMode != mode || renderedCompact != compact) clear()
        if (view == null) build(mode, compact)
        val ui = controls ?: return
        val waiting = state.status == VisitStatus.WAITING && state.remainingWaitMs > 0
        val showRounds = mode == VisitExecution.FORMAL || state.rounds > 0
        val recognition = controller.recognitionTitle
        val debugging = controller.debugging
        val roundsLabel = if (debugging) "调试轮" else "轮成功"
        ui.rounds.text = if (showRounds) "${state.rounds} $roundsLabel" else recognition
        val phase = if (probing) "只读检查" else when (state.status) {
            VisitStatus.IDLE -> "待开始"
            VisitStatus.RUNNING -> "运行中"
            VisitStatus.WAITING -> if (debugging) "等待下一轮" else "等待提交"
            VisitStatus.CHECKPOINT -> "待核验"
            VisitStatus.PAUSED -> "已暂停"
            VisitStatus.ERROR -> "需要处理"
            VisitStatus.FINISH_CONFIRM -> "待确认"
            VisitStatus.COMPLETED -> "已完成"
        }
        ui.phase.text = if (showRounds) "$phase · $recognition" else phase
        ui.phase.setTextColor(when (state.status) {
            VisitStatus.ERROR -> LightTapColors.OVERLAY_ERROR
            VisitStatus.WAITING, VisitStatus.PAUSED, VisitStatus.CHECKPOINT -> LightTapColors.OVERLAY_WARNING
            VisitStatus.RUNNING, VisitStatus.COMPLETED -> LightTapColors.OVERLAY_SUCCESS
            else -> LightTapColors.OVERLAY_ACCENT
        })
        ui.headline.text = when {
            probing -> "正在检查待办"
            waiting -> "${if (debugging) "距下一轮" else "距可提交"} ${countdown(state.remainingWaitMs)}"
            state.status == VisitStatus.FINISH_CONFIRM -> "确认测试结果"
            state.status == VisitStatus.COMPLETED -> "本次任务已完成"
            !compact && !state.active -> "首步 · ${state.step.label(debugging)}"
            !compact -> "下一步 · ${state.step.label(debugging)}"
            else -> state.step.label(debugging)
        }
        ui.message.text = state.message
        ui.stepDetails?.apply {
            visibility = if (state.active) View.VISIBLE else View.GONE
            text = if (state.status == VisitStatus.FINISH_CONFIRM) {
                "结果 · ${state.result.ifBlank { state.lastStep }}"
            } else buildString {
                append("上一步 · ").append(state.lastStep)
                if (state.result.isNotBlank()) append("\n结果 · ").append(state.result)
                val expected = when {
                    debugging && state.step == VisitStep.SUBMIT -> "点击蓝色标题栏左上角返回"
                    debugging && state.step == VisitStep.VERIFY_FORM -> "核验表单和左上角返回按钮"
                    controller.armedTask.usesAddressForm && state.step == VisitStep.VERIFY_FORM -> "检查地址和走访描述已核验"
                    else -> state.step.expected
                }
                append("\n预期 · ").append(expected)
            }
        }
        ui.action.text = when {
            state.busy -> "暂停"
            state.status == VisitStatus.FINISH_CONFIRM -> "确认并结束测试"
            state.active && mode == VisitExecution.STEP_TEST -> state.nextLabel
            state.active -> "继续"
            else -> "开始"
        }
        ui.probe?.isEnabled = !state.active
    }
    suspend fun prepare(state: VisitState, mode: VisitExecution) {
        render(state, mode)
        val remaining = 150 - (SystemClock.uptimeMillis() - layoutChangedAt)
        if (remaining > 0) delay(remaining)
    }
    fun setProbing(active: Boolean) { probing = active }
    fun suppress(active: Boolean) {
        suppressed = active
        val window = view ?: return
        val params = lp ?: return
        params.flags = if (active) params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        // Keep the input window registered for outside touches while its contents are hidden.
        window.alpha = if (active) 0f else 1f
        wm.updateViewLayout(window, params)
    }
    private fun build(mode: VisitExecution, compact: Boolean) {
        renderedMode = mode
        renderedCompact = compact
        val layout = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rounded(LightTapColors.OVERLAY, 18).apply { setStroke(dp(1), 0xFF43516B.toInt()) }
            elevation = dp(10).toFloat()
        }
        val muted = 0xFFCED7E8.toInt()
        val handle = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(5), dp(4), dp(8))
        }
        val modeTitle = when {
            controller.debugging && mode == VisitExecution.FORMAL -> "自动调试"
            controller.debugging -> "逐步调试"
            mode == VisitExecution.FORMAL -> "正式运行"
            else -> "逐步运行"
        }
        val task = controller.armedTask
        val title = if (task == VisitTask.POPULATION) modeTitle else "${task.title} · $modeTitle"
        handle.addView(text(title, 14, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f))
        val rounds = text("", 11, LightTapColors.OVERLAY_ACCENT, bold = true).apply {
            background = rounded(0xFF303F5A.toInt(), 7)
            setPadding(dp(6), dp(3), dp(6), dp(3))
        }
        handle.addView(rounds)
        layout.addView(handle)

        val phase = text("", 11, LightTapColors.OVERLAY_ACCENT, bold = true)
        val headline = text("", if (compact) 16 else 17, bold = true)
        val message = text("", 12, muted).apply {
            if (compact) {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }
        }
        layout.addView(LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(8))
            background = rounded(if (compact) 0xFF2B364A.toInt() else 0xFF2A3A57.toInt(), 11)
            addView(phase)
            addView(headline, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            addView(message, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        })

        val action = button("开始", primary = true) { controller.toggle() }
        val stop = button("停止", destructive = true) { controller.stop() }
        val tools = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val toggleTools = button("工具") {
            tools.visibility = if (tools.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            layoutChangedAt = SystemClock.uptimeMillis()
        }
        layout.addView(buttonRow(action to 2.2f, stop to 1f, toggleTools to 1f))

        val details = if (compact) null else text("", 12, muted).apply {
            setPadding(dp(5), dp(2), dp(5), dp(4))
            layout.addView(this)
        }
        val probe = if (!compact || mode == VisitExecution.FORMAL) button("只读检查") { controller.probe() } else null
        if (probe != null) {
            val viewPanel = button("查看") { controller.openPanel() }
            val hide = button("隐藏") { controller.stopAndHide() }
            tools.addView(buttonRow(probe to 1.4f, viewPanel to 1f, hide to 1f))
        }
        tools.addView(buttonRow(button("清理运行缓存") { controller.clearRuntimeCache() } to 1f))
        layout.addView(tools)
        val screen = service.appModel.screen.value
        val width = minOf(dp(254), (screen?.width ?: service.resources.displayMetrics.widthPixels) - dp(16)).coerceAtLeast(1)
        val height = (screen?.height ?: service.resources.displayMetrics.heightPixels) - dp(80)
        val window = object : ScrollView(service) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    service.onVisitTouch(event)
                    return false
                }
                return super.dispatchTouchEvent(event)
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height.coerceAtLeast(1), MeasureSpec.AT_MOST))
            }
        }.apply { isFillViewport = false; addView(layout); alpha = if (suppressed) 0f else 1f }
        val params = WindowManager.LayoutParams(width, -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                (if (suppressed) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0), PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.TOP or Gravity.LEFT; x = dp(8); y = dp(28) }
        view = window
        lp = params
        controls = Controls(rounds, phase, headline, message, details, action, probe)
        draggable(handle, window, params)
        wm.addView(window, params)
        layoutChangedAt = SystemClock.uptimeMillis()
    }
    private fun rounded(fill: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
    }
    private fun text(label: String, size: Int, color: Int = Color.WHITE, bold: Boolean = false) = TextView(service).apply {
        text = label
        textSize = size.toFloat()
        setTextColor(color)
        if (bold) setTypeface(null, Typeface.BOLD)
    }
    private fun buttonRow(vararg buttons: Pair<Button, Float>) = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        buttons.forEach { (button, weight) ->
            addView(button, LinearLayout.LayoutParams(0, -2, weight).apply { setMargins(dp(2), dp(3), dp(2), dp(3)) })
        }
    }
    private fun button(label: String, primary: Boolean = false, destructive: Boolean = false, run: () -> Unit) = Button(service).apply {
        text = label; textSize = 12f; isAllCaps = false
        applyLightTapStyle(primary, destructive)
        setOnClickListener { run() }
    }
    @SuppressLint("ClickableViewAccessibility")
    private fun draggable(handle: View, window: View, params: WindowManager.LayoutParams) {
        var x = 0f; var y = 0f; var initialX = 0; var initialY = 0
        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x = event.rawX; y = event.rawY; initialX = params.x; initialY = params.y; true }
                MotionEvent.ACTION_MOVE -> {
                    val screen = service.appModel.screen.value
                    params.x = (initialX + event.rawX - x).roundToInt().coerceIn(0, ((screen?.width ?: 720) - window.width).coerceAtLeast(0))
                    params.y = (initialY + event.rawY - y).roundToInt().coerceIn(dp(28), ((screen?.height ?: 1604) - window.height).coerceAtLeast(dp(28)))
                    wm.updateViewLayout(window, params); true
                }
                MotionEvent.ACTION_UP -> { handle.performClick(); true }
                else -> true
            }
        }
    }
    fun bounds(): UiBox? {
        val window = view ?: return null
        if (suppressed || window.visibility != View.VISIBLE) return null
        val position = IntArray(2); window.getLocationOnScreen(position)
        return UiBox(position[0], position[1], position[0] + window.width, position[1] + window.height)
    }
    fun clear() {
        view?.let { runCatching { wm.removeViewImmediate(it) } }
        view = null
        lp = null
        controls = null
        renderedMode = null
        renderedCompact = null
    }
}
