package com.topdawg.focusmaxxing.solo

import kotlin.math.min
import kotlin.math.sqrt

/** Bound an untrusted PDF page before allocating its ARGB bitmap. */
object PdfRenderSizing {
    const val MAX_PIXELS = 4_000_000
    fun size(pageWidth: Int, pageHeight: Int, targetWidth: Int): Pair<Int, Int> {
        require(pageWidth > 0 && pageHeight > 0) { "PDF page dimensions are invalid." }
        val ratio = pageHeight.toDouble() / pageWidth
        require(ratio in 0.01..100.0) { "PDF page aspect ratio is not supported." }
        val width = targetWidth.coerceIn(1, 2400).toDouble()
        val height = width * ratio
        val scale = min(1.0, min(sqrt(MAX_PIXELS / (width * height)), 8192 / height))
        return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
    }
}
