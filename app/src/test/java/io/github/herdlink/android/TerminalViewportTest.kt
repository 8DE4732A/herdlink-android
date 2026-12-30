package io.github.herdlink.android

import org.junit.Assert.*
import org.junit.Test

class TerminalViewportTest {
    @Test fun fitAndPinchAreBounded() {
        assertEquals(5f, TerminalViewport.fitFont(360, 120, .6f), .001f)
        assertEquals(4f, TerminalViewport.fitFont(300, 300, .6f), .001f)
        assertEquals(18f, TerminalViewport.fitFont(1500, 80, .6f), .001f)
        assertEquals(12f, TerminalViewport.fitFont(0, 80, .6f), .001f)
        val options = TerminalViewport(12f, true, true).zoomTo(100f)
        assertEquals(28f, options.fontSp, .001f)
        assertFalse(options.fitWidth)
        assertTrue(options.follow)
        assertEquals(12f, TerminalViewport.boundFont(Float.NaN), .001f)
    }
    @Test fun pinchKeepsFocusAtTheSameContentCoordinate() {
        assertEquals(250, TerminalViewport.anchoredScroll(100, 50f, 2f, 50f))
        assertEquals(230, TerminalViewport.anchoredScroll(100, 50f, 2f, 70f))
        assertEquals(0, TerminalViewport.anchoredScroll(0, 10f, .5f, 100f))
    }
}
