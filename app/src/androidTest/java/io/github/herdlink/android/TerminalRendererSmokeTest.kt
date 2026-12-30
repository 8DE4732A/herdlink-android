package io.github.herdlink.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger

/** Run the same stream pump and visible native surface used by TerminalScreen. */
@RunWith(AndroidJUnit4::class)
class TerminalRendererSmokeTest {
    @Test fun nativeScreenPaintsRealAnsiStreamBelowFoldWithInitiallyZeroSizedView() {
        val client = RelayConnection.defaultHttpClient()
        val profile = HostProfile("ab".repeat(16), "renderer fixture", "ws://127.0.0.1:9",
            b64(ByteArray(32)), "a".repeat(32), b64(NoiseInitiator.newPrivateKey()))
        val connection = RelayConnection(profile, client, { })
        val pane = Pane("fixture","terminal","fixture","fixture","idle",null)
        val stream = TerminalSession(pane, false).apply { bind("fixture-stream") }
        val ready = CountDownLatch(1)
        val displayed = CountDownLatch(1)
        val failure = AtomicReference<String?>(null)
        val viewRef = AtomicReference<NativeTerminalSurface>()
        val frames = AtomicInteger()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val holder = FrameLayout(activity)
                val view = NativeTerminalSurface(activity, connection, pane,
                    false, null, onSession = { ready.countDown() },
                    onDisplay = { frames.incrementAndGet(); if (it) displayed.countDown() },
                    onError = { failure.set(it); ready.countDown() },
                    openSession = { _, _ -> stream })
                viewRef.set(view)
                holder.addView(view, FrameLayout.LayoutParams(0,0))
                activity.setContentView(holder)
                Handler(Looper.getMainLooper()).postDelayed({
                    view.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT)
                }, 350L)
            }
            assertTrue("WebView did not bootstrap", ready.await(15, TimeUnit.SECONDS))
            assertNull(failure.get())
            // Actual pipeline must display a split ANSI frame with output far
            // below the phone's initial viewport, not only a row-one DOM marker.
            val first = "\u001b[?2026h\u001b[2J\u001b[38;1H\u001b[3".toByteArray()
            val last = "2mHERDLINK_ANDROID_RENDER\u001b[0m\u001b[?2026l".toByteArray()
            assertTrue(stream.receive("fixture-stream",first,120,60,true))
            assertTrue(stream.receive("fixture-stream",last,120,60))
            assertTrue("native output did not reach screen", displayed.await(12, TimeUnit.SECONDS))
            assertTrue(frames.get() >= 2)
            assertNull(failure.get())
            // Check the actual visible Android pixels (not merely DOM ACK or text
            // in a hidden buffer). The green marker must be inside the viewport.
            var painted = false
            val deadline = SystemClock.elapsedRealtime() + 6000
            while (!painted && SystemClock.elapsedRealtime() < deadline) {
                scenario.onActivity {
                    val view = viewRef.get()
                    assertTrue(view.screenText.text.contains("HERDLINK_ANDROID_RENDER"))
                    if (view.width > 0 && view.height > 0) {
                        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                        view.draw(Canvas(bitmap))
                        val pixels = IntArray(bitmap.width * bitmap.height)
                        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                        painted = pixels.count { color ->
                            val r = color shr 16 and 255
                            val g = color shr 8 and 255
                            val b = color and 255
                            g > 105 && g > r + 50 && g > b + 50
                        } > 20
                        bitmap.recycle()
                    }
                }
                if (!painted) SystemClock.sleep(100)
            }
            assertTrue("native terminal marker was not painted on the visible screen", painted)
            assertNull(failure.get())
        } finally {
            scenario.onActivity {
                viewRef.get()?.let { view ->
                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                    view.dispose()
                }
            }
            scenario.close()
            connection.close()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
