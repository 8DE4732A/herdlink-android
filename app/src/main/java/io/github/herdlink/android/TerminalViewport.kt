package io.github.herdlink.android

/** Local screen presentation only. These values never resize the remote PTY. */
internal data class TerminalViewport(
    val fontSp: Float = 12f,
    val fitWidth: Boolean = false,
    val follow: Boolean = true,
) {
    fun zoomTo(sp: Float) = copy(fontSp = boundFont(sp), fitWidth = false)
    companion object {
        const val MIN_FONT = 4f
        const val MAX_FONT = 28f
        fun boundFont(sp: Float) = if (sp.isFinite()) sp.coerceIn(MIN_FONT, MAX_FONT) else 12f
        fun fitFont(availablePx: Int, cols: Int, cellPxPerSp: Float): Float {
            if (availablePx <= 0 || cols <= 0 || !cellPxPerSp.isFinite() || cellPxPerSp <= 0) return 12f
            // Keep a comfortable upper bound on large displays.
            return boundFont(availablePx / (cols * cellPxPerSp)).coerceAtMost(18f)
        }
        fun anchoredScroll(oldScroll: Int, oldFocus: Float, ratio: Float, newFocus: Float): Int =
            ((oldScroll + oldFocus) * ratio - newFocus).toInt().coerceAtLeast(0)
    }
}
