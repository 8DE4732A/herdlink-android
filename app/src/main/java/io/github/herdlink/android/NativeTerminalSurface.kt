package io.github.herdlink.android

import android.content.Context
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.view.ViewGroup
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.util.TypedValue
import kotlin.math.abs
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import androidx.core.view.doOnLayout

/**
 * The locally bundled xterm engine still decodes the live ANSI stream, but
 * the phone paints the resulting screen using Android's native text layout.
 * The WebView is kept laid out behind an opaque native scroll surface; its
 * DOM/canvas is not part of the displayed terminal.
 */
internal class NativeTerminalSurface(
    context: Context,
    connection: RelayConnection,
    pane: Pane,
    writable: Boolean,
    controlEpoch: Long?,
    onSession: (TerminalSession) -> Unit,
    onDisplay: (Boolean) -> Unit,
    onError: (String) -> Unit,
    openSession: ((Int, Int) -> TerminalSession)? = null,
    private val onViewportChange: (TerminalViewport) -> Unit = {},
    initialViewport: TerminalViewport = TerminalViewport(),
) : FrameLayout(context) {
    internal val screenText = TextView(context).apply {
        setBackgroundColor(BACKGROUND)
        setTextColor(FOREGROUND)
        typeface = Typeface.MONOSPACE
        textSize = 12f
        includeFontPadding = false
        setHorizontallyScrolling(true)
        setPadding(8, 8, 8, 8)
        text = "Waiting for terminal output…"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    private val horizontal = HorizontalScrollView(context).apply {
        isFillViewport = true
        setBackgroundColor(BACKGROUND)
        addView(screenText, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    private val vertical = ScrollView(context).apply {
        isFillViewport = true
        isClickable = true
        setBackgroundColor(BACKGROUND)
        addView(horizontal, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    private var firstVisible = false
    private var disposed = false
    private var viewport = initialViewport
    private var screenCols = 80
    private var cursorRow = 0
    private var cursorColumn = 0
    private var firstRow = 0
    private var firstColumn = 0
    private var hasOutput = false
    private var downX = 0f
    private var downY = 0f
    private var pinchInProgress = false
    private var anchorGeneration = 0
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val spUnitPx get() = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, resources.displayMetrics)
    internal val currentFontSp get() = screenText.textSize / spUnitPx
    private val scaleGesture = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var startFont = 12f
        private var startX = 0
        private var startY = 0
        private var focusX = 0f
        private var focusY = 0f
        private var ratio = 1f
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            startFont = currentFontSp
            startX = horizontal.scrollX
            startY = vertical.scrollY
            focusX = detector.focusX
            focusY = detector.focusY
            ratio = 1f
            return true
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (!detector.scaleFactor.isFinite() || detector.scaleFactor <= 0f) return false
            ratio = (ratio * detector.scaleFactor).coerceIn(0.1f, 10f)
            val next = viewport.zoomTo(startFont * ratio).copy(follow = false)
            viewport = next
            applyFont()
            val actual = currentFontSp / startFont
            val x = TerminalViewport.anchoredScroll(startX, focusX, actual, detector.focusX)
            val y = TerminalViewport.anchoredScroll(startY, focusY, actual, detector.focusY)
            val generation = ++anchorGeneration
            vertical.doOnLayout {
                if (!disposed && generation == anchorGeneration) {
                    horizontal.scrollTo(x, 0)
                    vertical.scrollTo(0, y)
                }
            }
            onViewportChange(next)
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    internal val parser = TerminalView(context, connection, pane, writable, controlEpoch,
        onSession, onDisplay, onError, onScreen = ::showScreen, openSession = openSession)

    init {
        setBackgroundColor(BACKGROUND)
        parser.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(parser, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(vertical, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        applyFont()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!disposed && (w != oldw || h != oldh)) {
            post {
                if (!disposed) {
                    applyFont()
                    if (viewport.follow) followCursor()
                }
            }
        }
    }

    private fun applyFont() {
        val glyph = screenText.paint.measureText("M") / currentFontSp
        val font = if (viewport.fitWidth && width > 0)
            TerminalViewport.fitFont(width - screenText.paddingLeft - screenText.paddingRight, screenCols, glyph)
        else TerminalViewport.boundFont(viewport.fontSp)
        if (abs(currentFontSp - font) > 0.05f) screenText.setTextSize(TypedValue.COMPLEX_UNIT_SP, font)
    }

    internal fun updateViewport(next: TerminalViewport) {
        if (disposed || next == viewport) return
        ++anchorGeneration
        viewport = next
        applyFont()
        if (next.fitWidth) horizontal.scrollTo(0, 0)
        if (next.follow) followCursor()
    }

    private fun pauseFollow() {
        if (viewport.follow) {
            viewport = viewport.copy(follow = false)
            ++anchorGeneration
            onViewportChange(viewport)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (disposed) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pinchInProgress = false
                downX = event.x
                downY = event.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (!pinchInProgress && event.pointerCount >= 2) {
                pinchInProgress = true
                pauseFollow()
                // Cancel a child scroll gesture before intercepting the pinch.
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
            }
            MotionEvent.ACTION_MOVE -> if (!pinchInProgress &&
                (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)) pauseFollow()
        }
        scaleGesture.onTouchEvent(event)
        if (pinchInProgress) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) pinchInProgress = false
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    private fun followCursor() {
        if (!hasOutput || !viewport.follow) return
        vertical.doOnLayout {
            if (disposed || !viewport.follow || !hasOutput) return@doOnLayout
            val row = if (cursorRow < firstRow) firstRow else cursorRow
            val col = if (row != cursorRow) firstColumn else cursorColumn
            val top = row * screenText.lineHeight + screenText.paddingTop
            val bottom = top + screenText.lineHeight
            if (bottom > vertical.scrollY + vertical.height)
                vertical.scrollTo(0, (bottom - vertical.height + screenText.lineHeight).coerceAtLeast(0))
            else if (top < vertical.scrollY) vertical.scrollTo(0, top)
            // Follow the current cell on a narrow phone, but keep the viewport's
            // left edge if the full terminal already fits.
            val cellWidth = screenText.paint.measureText("M")
            val left = (col * cellWidth + screenText.paddingLeft).toInt()
            val right = (left + cellWidth).toInt()
            if (right > horizontal.scrollX + horizontal.width)
                horizontal.scrollTo((right - horizontal.width + cellWidth).toInt(), 0)
            else if (left < horizontal.scrollX) horizontal.scrollTo(left, 0)
        }
    }

    internal fun copyScreenText(): String? =
        if (hasOutput && !disposed) screenText.text.toString().lineSequence().joinToString("\n") { it.trimEnd() }.trimEnd() else null

    private fun showScreen(screen: JSONObject): Boolean {
        if (disposed) return false
        val text = screen.optString("text")
        require(text.length <= 65_536)
        val styled = SpannableStringBuilder(text)
        val spans = screen.optJSONArray("spans")
        if (spans != null) {
            require(spans.length() <= 4096)
            for (i in 0 until spans.length()) {
                val span = spans.getJSONArray(i)
                val start = span.getInt(0)
                val end = span.getInt(1)
                if (start < 0 || end <= start || end > text.length) continue
                val fg = span.getInt(2) or 0xff000000.toInt()
                val bg = span.getInt(3) or 0xff000000.toInt()
                val flags = span.getInt(4)
                val mode = Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                if (fg != FOREGROUND) styled.setSpan(ForegroundColorSpan(fg), start, end, mode)
                if (bg != BACKGROUND) styled.setSpan(BackgroundColorSpan(bg), start, end, mode)
                if (flags and 3 != 0) styled.setSpan(StyleSpan(flags and 3), start, end, mode)
                if (flags and 4 != 0) styled.setSpan(UnderlineSpan(), start, end, mode)
            }
        }
        val visible = screen.optBoolean("visible") && text.isNotBlank()
        cursorRow = screen.optInt("cursorRow", 0).coerceIn(0, 119)
        cursorColumn = screen.optInt("cursorColumn", 0).coerceIn(0, 299)
        firstRow = screen.optInt("firstRow", 0).coerceIn(0, 119)
        firstColumn = screen.optInt("firstColumn", 0).coerceIn(0, 299)
        val cols = screen.optInt("cols", 80).coerceIn(20, 300)
        if (cols != screenCols) {
            screenCols = cols
            if (viewport.fitWidth) applyFont()
        }
        screenText.text = if (visible) styled else "Waiting for terminal output…"
        hasOutput = visible
        if (visible) {
            // A new pane should start somewhere meaningful, even if the user
            // has previously paused following.
            if (!firstVisible && !viewport.follow) {
                val initialRow = firstRow
                vertical.doOnLayout {
                    if (!disposed && !viewport.follow) vertical.scrollTo(0, initialRow * screenText.lineHeight)
                }
            } else if (viewport.follow) followCursor()
            firstVisible = true
        }
        return visible
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        parser.dispose()
        screenText.text = ""
    }

    companion object {
        private val BACKGROUND = 0xff0b1212.toInt()
        private val FOREGROUND = 0xffdce4dc.toInt()
    }
}
