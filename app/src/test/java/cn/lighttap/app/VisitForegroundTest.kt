package cn.lighttap.app

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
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

    @Test fun aSwitchDuringValidationRequiresASecondPageReadBeforeSending() = runTest {
        val samples = listOf(VisitForeground.TARGET, VisitForeground.OTHER_APP, VisitForeground.OTHER_APP,
            VisitForeground.TARGET, VisitForeground.TARGET).iterator()
        val gate = VisitForegroundGate({ testScheduler.currentTime }) { samples.next() }
        val reads = mutableListOf<Long>()
        val sends = mutableListOf<Long>()
        gate.afterRecheck {
            reads += testScheduler.currentTime
            gate.sendIfTarget { sends += testScheduler.currentTime }
        }
        assertEquals(listOf(0L, 330L), reads)
        assertEquals(listOf(330L), sends)
    }

    @Test fun cannotSendWhileTheWindowIsUnreadableOrCovered() = runTest {
        var reads = 0
        var attempts = 0
        val gate = VisitForegroundGate({ testScheduler.currentTime }) {
            if (reads++ == 0) VisitForeground.UNKNOWN else VisitForeground.TARGET
        }
        gate.afterRecheck {
            if (++attempts == 1) throw VisitReadPending("covered")
            gate.sendIfTarget { assertEquals(160L, testScheduler.currentTime) }
        }
        assertEquals(2, attempts)
    }
}
