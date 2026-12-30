package io.github.herdlink.android

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream

/**
 * One private, offline xterm instance. AndroidX's message bridge is scoped to our local HTTPS
 * origin and main frame; network navigation/subresources and file access are prohibited.
 */
@SuppressLint("SetJavaScriptEnabled")
internal class TerminalView(
    context: Context,
    private val connection: RelayConnection,
    private val pane: Pane,
    private val writable: Boolean,
    private val controlEpoch: Long?,
    private val onSession: (TerminalSession) -> Unit,
    private val onDisplay: (Boolean) -> Unit,
    private val onError: (String) -> Unit,
    private val onScreen: (JSONObject) -> Boolean,
    private val openSession: ((Int, Int) -> TerminalSession)? = null,
) : WebView(context) {
    private val origin = "https://appassets.androidplatform.net"
    private val files = setOf("index.html", "xterm.js", "xterm.css", "terminal.js", "terminal.css")
    private val loader = WebViewAssetLoader.Builder()
        .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
        .build()
    private val handler = Handler(Looper.getMainLooper())
    private var session: TerminalSession? = null
    private var destroyed = false
    private var waiting = false
    private var awaitingSince = 0L
    private var displayFailed = false
    private var ready = false
    private var pageFinished = false
    private var checkingAck = false
    private var checkingScreen = false
    private var frameSequence = 0

    private fun parseJavascriptResult(result: String?, limit: Int = 1024): JSONObject? {
        if (result == null || result == "null" || result.length > limit) return null
        return try {
            when (val value = JSONTokener(result).nextValue()) {
                is JSONObject -> value
                is String -> JSONObject(value)
                else -> null
            }
        } catch (_: Exception) { null }
    }

    private val bootstrap = object : Runnable {
        override fun run() {
            if (destroyed || displayFailed || !pageFinished) return
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            val cssWidth = (width / density).toInt().takeIf { it >= 100 } ?: 640
            val cssHeight = (height / density).toInt().takeIf { it >= 60 } ?: 400
            evaluateJavascript("typeof window.herdlinkInitialize === 'function' ? window.herdlinkInitialize($cssWidth,$cssHeight,$writable) : null") { result ->
                if (destroyed || displayFailed) return@evaluateJavascript
                parseJavascriptResult(result)?.let { handle(it) }
                if (!ready && !destroyed && !displayFailed) {
                    handler.removeCallbacks(this)
                    handler.postDelayed(this, 200L)
                }
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (pageFinished && !destroyed && !displayFailed && w > 0 && h > 0) {
            handler.removeCallbacks(bootstrap)
            handler.postDelayed(bootstrap, 80L)
        }
    }

    private val pump = object : Runnable {
        override fun run() {
            // Once this stream is closed (including when the app goes to the
            // background), stop polling entirely. Reopen creates a new view.
            val active = session ?: return
            if (destroyed || active.stopped || !ready || displayFailed) return
            if (waiting) {
                val elapsed = SystemClock.elapsedRealtime() - awaitingSince
                if (elapsed > 3500L) {
                    failDisplay("Live terminal display stopped responding.")
                    return
                }
                if (elapsed > 150L && !checkingAck && !checkingScreen) {
                    checkingAck = true
                    evaluateJavascript("typeof window.herdlinkGetAck === 'function' ? window.herdlinkGetAck() : null") { result ->
                        checkingAck = false
                        if (!destroyed && !displayFailed) parseJavascriptResult(result)?.let { handle(it) }
                    }
                }
            }
            var interval = 50L
            if (!waiting) {
                active.drainFrame()?.let { frame ->
                    waiting = true
                    awaitingSince = SystemClock.elapsedRealtime()
                    interval = 16L
                    // Only base64, never terminal text as executable JavaScript.
                    frameSequence++
                    evaluateJavascript("window.receiveOutput(${JSONObject.quote(b64(frame.data))},${frame.width},${frame.height},$frameSequence)") { result ->
                        if (result != "true" && !destroyed) failDisplay("Live terminal rendering failed.")
                    }
                }
            }
            if (!destroyed && !active.stopped && !displayFailed) handler.postDelayed(this, interval)
        }
    }

    init {
        settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            domStorageEnabled = false
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
        }
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (url == "$origin/assets/terminal/index.html" && !destroyed && !displayFailed) {
                    pageFinished = true
                    handler.removeCallbacks(bootstrap)
                    handler.post(bootstrap)
                }
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val uri = request.url
                val isLocal = uri.scheme == "https" && uri.host == "appassets.androidplatform.net" &&
                    (uri.port == -1 || uri.port == 443) &&
                    uri.query == null && uri.fragment == null &&
                    uri.path?.removePrefix("/assets/terminal/") in files &&
                    uri.path?.startsWith("/assets/terminal/") == true
                if (isLocal) loader.shouldInterceptRequest(uri)?.let { return it }
                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                    emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            post { onError("Android System WebView is too old. Update it and reopen the terminal.") }
        } else {
            WebViewCompat.addWebMessageListener(this, "HerdLink", setOf(origin)) {
                _, message, sourceOrigin, isMainFrame, _ ->
                if (isMainFrame && sourceOrigin.scheme == "https" && sourceOrigin.host == "appassets.androidplatform.net" &&
                    (sourceOrigin.port == -1 || sourceOrigin.port == 443) && !destroyed) {
                    val data = message.data
                    if (data != null && data.length <= 32_768) {
                        try { handle(JSONObject(data)) } catch (_: Exception) {
                            onError("Terminal display error")
                        }
                    }
                }
            }
            loadUrl("$origin/assets/terminal/index.html")
            handler.postDelayed({ if (!ready && !destroyed) failDisplay("Terminal renderer scripts or viewport did not initialize. Use Text view.") }, 8000L)
        }
    }

    private fun handle(message: JSONObject) {
        if (displayFailed || destroyed) return
        when (message.optString("type")) {
            "ready" -> if (!ready) {
                ready = true
                val cols = message.optInt("cols", 80).coerceIn(20, 300)
                val rows = message.optInt("rows", 24).coerceIn(5, 120)
                // Observation does not resize the desktop PTY. Capture a broad
                // viewport to avoid clipping a prompt below the phone's height.
                val captureCols = if (writable) cols else cols.coerceAtLeast(120)
                val captureRows = if (writable) rows else rows.coerceAtLeast(60)
                val s = openSession?.invoke(captureCols, captureRows)
                    ?: connection.openTerminal(pane, writable, captureCols, captureRows, controlEpoch = controlEpoch)
                session = s
                onSession(s)
                evaluateJavascript("window.setWritable($writable)", null)
                handler.post(pump)
            }
            "ack" -> {
                if (waiting && !checkingScreen && message.optInt("sequence", -1) == frameSequence) {
                    // An ACK only means xterm parsed bytes. Count a frame only
                    // after retrieving the corresponding screen and passing it
                    // to the native visible surface, not after a DOM update.
                    checkingScreen = true
                    val sequence = frameSequence
                    evaluateJavascript("window.herdlinkGetScreen($sequence)") { result ->
                        checkingScreen = false
                        if (destroyed || displayFailed || session?.stopped != false) return@evaluateJavascript
                        val screen = parseJavascriptResult(result, 512 * 1024)
                        if (screen == null || screen.optInt("sequence", -1) != sequence) {
                            failDisplay("Live terminal screen could not be decoded.")
                            return@evaluateJavascript
                        }
                        try {
                            val visible = onScreen(screen)
                            waiting = false
                            onDisplay(visible)
                        } catch (_: Exception) {
                            failDisplay("Native terminal screen could not be displayed.")
                        }
                    }
                }
            }
            "display.error" -> failDisplay("Live terminal rendering failed.")
            "input" -> if (writable) session?.let {
                connection.input(it, message.optString("data").toByteArray(Charsets.UTF_8))
            }
            "resize" -> if (writable) session?.let {
                connection.resize(it, message.optInt("cols", 80), message.optInt("rows", 24))
            }
        }
    }

    private fun failDisplay(message: String) {
        if (destroyed || displayFailed) return
        displayFailed = true
        handler.removeCallbacks(pump)
        handler.removeCallbacks(bootstrap)
        session?.let { connection.stopTerminal(it, message) }
        onError(message)
    }

    fun dispose() {
        if (destroyed) return
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        session?.let { connection.stopTerminal(it) }
        session = null
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.removeWebMessageListener(this, "HerdLink")
        }
        stopLoading()
        destroy()
    }
}
