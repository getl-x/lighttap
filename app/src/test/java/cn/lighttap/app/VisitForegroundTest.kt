package cn.lighttap.app

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class VisitForegroundTest {
    @Test fun aDifferentApplicationMustBeObservedThreeTimes() = runTest {
        val times = mutableListOf<Long>()
        val result = confirmVisitForeground {
            times += testScheduler.currentTime
            VisitForeground.OTHER_APP
        }
        assertEquals(VisitForeground.OTHER_APP, result)
        assertEquals(listOf(0L, 250L, 500L), times)
    }

    @Test fun aReturnToTargetOrAnUnreadableSamplePreventsAFalseSwitch() = runTest {
        for (next in listOf(VisitForeground.TARGET, VisitForeground.UNKNOWN)) {
            val samples = listOf(VisitForeground.OTHER_APP, next).iterator()
            assertEquals(next, confirmVisitForeground { samples.next() })
        }
        val recoveredOnLastRead = listOf(VisitForeground.OTHER_APP, VisitForeground.OTHER_APP, VisitForeground.TARGET).iterator()
        assertEquals(VisitForeground.TARGET, confirmVisitForeground { recoveredOnLastRead.next() })
    }
}
