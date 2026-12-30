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
        setBackgroundColor(BACKGROUND)
        addView(horizontal, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    private var firstVisible = false
    private var previousCursor = -1
    private var disposed = false
    internal val parser = TerminalView(context, connection, pane, writable, controlEpoch,
        onSession, onDisplay, onError, onScreen = ::showScreen, openSession = openSession)

    init {
        setBackgroundColor(BACKGROUND)
        parser.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(parser, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(vertical, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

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
        val cursor = screen.optInt("cursorRow", 0).coerceIn(0, 119)
        val first = screen.optInt("firstRow", 0).coerceIn(0, 119)
        val wasFollowing = previousCursor < 0 ||
            (previousCursor * screenText.lineHeight in vertical.scrollY..(vertical.scrollY + vertical.height))
        screenText.text = if (visible) styled else "Waiting for terminal output…"
        if (visible) {
            if (!firstVisible || (wasFollowing && cursor != previousCursor)) {
                val initial = !firstVisible
                vertical.doOnLayout {
                    if (disposed) return@doOnLayout
                    val row = if (initial && cursor < first) first else cursor
                    val bottom = (row + 1) * screenText.lineHeight + screenText.paddingTop
                    if (initial || bottom > vertical.scrollY + vertical.height) {
                        vertical.scrollTo(0, (bottom - vertical.height + screenText.lineHeight).coerceAtLeast(0))
                    } else if (row * screenText.lineHeight < vertical.scrollY) {
                        vertical.scrollTo(0, row * screenText.lineHeight)
                    }
                }
            }
            firstVisible = true
            previousCursor = cursor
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
