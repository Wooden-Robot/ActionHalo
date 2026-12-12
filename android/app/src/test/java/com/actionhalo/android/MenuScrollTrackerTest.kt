package com.actionhalo.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuScrollTrackerTest {
    private val scroll = MenuScrollTracker(touchSlop = 8)

    private fun move(time: Long, y: Int, host: Int = 1, menu: Int = 2, source: Int? = 3) =
        scroll.moved(host, menu, source, time, y)

    @Test fun smallSuccessiveDeltasDismissOnlyBeyondTouchSlop() {
        assertFalse(move(100, 4))
        assertFalse(move(180, 4))
        assertTrue(move(260, 1))
        assertFalse(move(290, -5))
        assertTrue(move(320, -4))
    }

    @Test fun backAndForthJitterDoesNotAccumulateButRealReversalCounts() {
        repeat(10) {
            assertFalse(move(100L + it * 40, 6))
            assertFalse(move(120L + it * 40, -6))
        }
        assertTrue(move(530, -3))
    }

    @Test fun differentListsMenusHostsAndSelectionsCannotInheritMotion() {
        assertFalse(move(100, 6))
        assertFalse(move(110, 6, source = 4))
        assertFalse(move(120, 6, source = 4, menu = 5))
        assertFalse(move(130, 6, source = 4, menu = 5, host = 6))
        scroll.clear()
        assertFalse(move(140, 6, source = 4, menu = 5, host = 6))
    }

    @Test fun separatedOrOutOfOrderEventsDoNotCombine() {
        assertFalse(move(100, 6))
        assertFalse(move(600, 6))
        assertFalse(move(590, 6))
        assertTrue(move(610, 3))
    }

    @Test fun aSingleFlickStillDismissesImmediatelyWithoutANode() {
        assertTrue(move(100, -20, source = null))
        assertTrue(move(200, 20, source = null))
    }
}
