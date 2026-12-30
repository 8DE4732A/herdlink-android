package io.github.herdlink.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.FrameLayout
import android.view.MotionEvent
import android.view.InputDevice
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
        val changed = AtomicReference<TerminalViewport>()
        val openCount = AtomicInteger()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val holder = FrameLayout(activity)
                val view = NativeTerminalSurface(activity, connection, pane,
                    false, null, onSession = { ready.countDown() },
                    onDisplay = { frames.incrementAndGet(); if (it) displayed.countDown() },
                    onError = { failure.set(it); ready.countDown() },
                    openSession = { _, _ -> openCount.incrementAndGet(); stream },
                    onViewportChange = { changed.set(it) })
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
            scenario.onActivity {
                val view = viewRef.get()
                assertTrue(view.copyScreenText()!!.contains("HERDLINK_ANDROID_RENDER"))
                view.updateViewport(TerminalViewport(20f, fitWidth = false, follow = true))
                assertTrue(view.currentFontSp > 18f)
                view.updateViewport(TerminalViewport(20f, fitWidth = true, follow = true))
                assertTrue("fit a 120-column viewport", view.currentFontSp < 18f)
                view.updateViewport(TerminalViewport(12f))
                // Actual two-pointer Android touch events, not a call to zoomTo.
                pinch(view)
                assertNotNull("pinch did not update the viewport", changed.get())
                assertFalse("manual pinch must pause follow", changed.get().follow)
                assertFalse(changed.get().fitWidth)
                assertTrue("pinch did not enlarge the terminal", changed.get().fontSp > 12f)
                assertEquals(1, openCount.get())
                assertEquals("fixture-stream", stream.streamId)
                assertFalse(stream.stopped)
            }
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
    private fun pinch(view: NativeTerminalSurface) {
        val start = SystemClock.uptimeMillis()
        val centerX = view.width / 2f
        val centerY = view.height / 2f
        fun event(action: Int, count: Int, span: Float, time: Long) {
            val props = Array(count) { i -> MotionEvent.PointerProperties().apply {
                id = i; toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            val coords = Array(count) { i -> MotionEvent.PointerCoords().apply {
                x = centerX + if (i == 0) -span / 2f else span / 2f
                y = centerY
                pressure = 1f; size = 1f
            } }
            val motion = MotionEvent.obtain(start, start + time, action, count, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            view.dispatchTouchEvent(motion)
            motion.recycle()
        }
        val unit = view.width / 10f
        event(MotionEvent.ACTION_DOWN, 1, unit, 0)
        event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, unit, 20)
        for (i in 2..7) event(MotionEvent.ACTION_MOVE, 2, unit * i, (i * 40).toLong())
        event(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, unit * 7, 320)
        event(MotionEvent.ACTION_UP, 1, unit * 7, 340)
    }

}
