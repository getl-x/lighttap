package cn.lighttap.app

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisitTouchGuardTest {
    @Test fun lateOutsideEventFromTheAutomationDoesNotPauseTheRunner() = runTest {
        var time = 100L
        val guard = VisitTouchGuard { time }
        assertFalse(guard.isGenerated(time))
        guard.duringGesture {
            time = 120
            assertTrue(guard.isGenerated(time))
        }
        time = 140
        assertTrue(guard.isGenerated(110))
        assertFalse(guard.isGenerated(time))
    }
}
