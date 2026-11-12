package com.topdawg.focusmaxxing.solo

import org.junit.Assert.*
import org.junit.Test

class PdfRenderSizingTest {
    @Test fun untrustedPageDimensionsStayWithinMemoryAndTextureLimits() {
        for ((w, h) in listOf(600 to 800, 1 to 100, 100 to 1, Int.MAX_VALUE to Int.MAX_VALUE)) {
            val (width, height) = PdfRenderSizing.size(w, h, Int.MAX_VALUE)
            assertTrue(width in 1..2400)
            assertTrue(height in 1..8192)
            assertTrue(width.toLong() * height <= PdfRenderSizing.MAX_PIXELS)
        }
    }
    @Test fun normalPagesPreserveAspectRatio() {
        assertEquals(1200 to 1600, PdfRenderSizing.size(600, 800, 1200))
    }
    @Test fun invalidAndExtremeGeometryIsRejectedBeforeAllocation() {
        for ((w, h) in listOf(0 to 800, 600 to -1, 1 to Int.MAX_VALUE)) {
            assertTrue(runCatching { PdfRenderSizing.size(w, h, 1200) }.exceptionOrNull() is IllegalArgumentException)
        }
    }
}
