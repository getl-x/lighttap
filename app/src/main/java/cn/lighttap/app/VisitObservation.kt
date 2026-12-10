package cn.lighttap.app

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Only observations are retried. Actions (especially submit) must never be retried here. */
class VisitObservation(
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val diagnostics: VisitDiagnostics = VisitDiagnostics.NONE,
    private val equivalent: (UiTree, UiTree) -> Boolean = { a, b -> a == b },
    private val capture: suspend () -> UiTree,
) {
    suspend fun stable(initial: UiTree? = null): UiTree {
        val started = now()
        var attempts = 0
        val result = withTimeoutOrNull(STABLE_TIMEOUT_MS) {
            var previous: UiTree? = initial
            // A just-read seed counts as the first observation, never as both.
            if (initial != null) delay(80)
            while (true) {
                attempts++
                val current = try { capture() } catch (_: VisitReadPending) { null }
                val same = current != null && previous?.let { equivalent(it, current) } == true
                diagnostics.record(VisitDebugEvent(VisitDebugKind.STABILITY, attempt = attempts,
                    durationMs = now() - started, waitMs = STABLE_TIMEOUT_MS, ok = same))
                if (same) return@withTimeoutOrNull current
                previous = current
                delay(80)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
        return result ?: run {
            diagnostics.record(VisitDebugEvent(VisitDebugKind.STABILITY, attempt = attempts,
                durationMs = now() - started, waitMs = STABLE_TIMEOUT_MS, ok = false,
                reason = "页面持续变化或暂不可读取，请查看后继续"))
            throw VisitMismatch("页面持续变化或暂不可读取，请查看后继续")
        }
    }

    suspend fun read(timeoutMs: Long = READ_TIMEOUT_MS): UiTree = withTimeoutOrNull(timeoutMs) {
        while (true) {
            try { return@withTimeoutOrNull capture() } catch (_: VisitReadPending) { delay(80) }
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    } ?: throw VisitMismatch("当前界面持续不可读取，请查看后继续")
    companion object {
        const val READ_TIMEOUT_MS = 3_000L
        // Includes full Binder/WebView traversals. On the target phone a single
        // read can exceed 1.2s; one changed sample exhausted the former 3s budget
        // before a third read could finish. Still require two identical trees.
        const val STABLE_TIMEOUT_MS = 8_000L
    }
}
