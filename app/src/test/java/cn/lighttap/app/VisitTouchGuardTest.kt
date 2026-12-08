package cn.lighttap.app

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisitTouchGuardTest {
    @Test fun lateOutsideEventFromTheAutomationDoesNotPauseTheRunner() = runTest {
        var time = 100L
        val guard = VisitTouchGuard { time }
        guard.duringGesture {
            time = 120
            assertTrue(guard.isGenerated(time, VIRTUAL_INPUT_DEVICE, ACCESSIBILITY_MOTION_FLAG, unknownTool = true))
            assertFalse(guard.isGenerated(time, 3, 0, unknownTool = false))
        }
        assertTrue(guard.isGenerated(110, VIRTUAL_INPUT_DEVICE, ACCESSIBILITY_MOTION_FLAG, unknownTool = true))
    }

    @Test fun timingFallbackAppliesOnlyToVirtualInput() = runTest {
        var time = 100L
        val guard = VisitTouchGuard { time }
        assertFalse(guard.isGenerated(time, VIRTUAL_INPUT_DEVICE, 0, unknownTool = true))
        guard.duringGesture {
            time = 120
            assertTrue(guard.isGenerated(time, VIRTUAL_INPUT_DEVICE, 0, unknownTool = true))
            assertFalse(guard.isGenerated(time, 3, 0, unknownTool = true))
        }
        assertTrue(guard.isGenerated(110, VIRTUAL_INPUT_DEVICE, 0, unknownTool = true))
        assertFalse(guard.isGenerated(140, VIRTUAL_INPUT_DEVICE, 0, unknownTool = true))
    }

    @Test fun anonymousSyntheticWebViewTouchMayArriveOutsideAGesture() {
        val guard = VisitTouchGuard { 100 }
        assertTrue(guard.isGenerated(100, 0, 0, unknownTool = true))
        assertFalse(guard.isGenerated(100, 0, 0, unknownTool = false))
    }
}
