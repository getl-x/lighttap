package cn.lighttap.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisitListNavigationTest {
    @Test fun seeksToTheViewportWithoutReadingOffscreenRows() {
        val viewport = UiBox(0, 400, 720, 1600)
        var probes = 0
        val visible = visibleVisitChildren(2_000, viewport) { index ->
            probes++
            val top = 400 + (index - 1_200) * 50
            UiBox(10, top.coerceIn(190, 1600), 620, (top + 50).coerceIn(190, 1600))
        }
        assertEquals(1_196 until 1_228, visible)
        assertTrue(probes < 30)
    }

    @Test fun unexpectedBoundsFallBackToOrdinaryTraversal() {
        val viewport = UiBox(0, 400, 720, 1600)
        assertNull(visibleVisitChildren(1_000, viewport) { index ->
            if (index == 0) UiBox(0, 500, 300, 550)
            else UiBox(0, 190, 300, 190)
        })
    }
}
