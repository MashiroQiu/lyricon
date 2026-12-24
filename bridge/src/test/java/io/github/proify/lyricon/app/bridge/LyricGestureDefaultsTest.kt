package io.github.proify.lyricon.app.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricGestureDefaultsTest {
    @Test
    fun gestureDefaultsEnableClockTapAndTrackSwipes() {
        val prefs = AppBridge.LyricGesturePrefs
        assertTrue(prefs.DEFAULT_ENABLED)
        assertEquals(prefs.ACTION_SHOW_CLOCK, prefs.DEFAULT_TAP)
        assertEquals(prefs.ACTION_NEXT, prefs.DEFAULT_SWIPE_LEFT)
        assertEquals(prefs.ACTION_PREVIOUS, prefs.DEFAULT_SWIPE_RIGHT)
    }
}
