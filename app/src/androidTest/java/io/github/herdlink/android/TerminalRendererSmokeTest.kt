package io.github.herdlink.android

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

/** Exercises the actual Android System WebView, with a synthetic terminal and no real network host. */
@RunWith(AndroidJUnit4::class)
class TerminalRendererSmokeTest {
    @Test fun nativeBootstrapAndAnsiPaintWithInitiallyZeroSizedView() {
        val client = RelayConnection.defaultHttpClient()
        val profile = HostProfile("ab".repeat(16), "renderer fixture", "ws://127.0.0.1:9",
            b64(ByteArray(32)), "a".repeat(32), b64(NoiseInitiator.newPrivateKey()))
        val connection = RelayConnection(profile, client, { })
        val ready = CountDownLatch(1)
        val failure = AtomicReference<String?>(null)
        val viewRef = AtomicReference<TerminalView>()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val holder = FrameLayout(activity)
                val view = TerminalView(activity, connection, Pane("fixture","terminal","fixture","fixture","idle",null),
                    false, null, onSession = { ready.countDown() }, onDisplay = {},
                    onError = { failure.set(it); ready.countDown() })
                viewRef.set(view)
                holder.addView(view, FrameLayout.LayoutParams(0,0))
                activity.setContentView(holder)
                // Reproduce the native WebView lifecycle having no initial CSS measure.
                Handler(Looper.getMainLooper()).postDelayed({
                    view.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT)
                }, 350L)
            }
            assertTrue("WebView did not bootstrap", ready.await(15, TimeUnit.SECONDS))
            assertNull(failure.get())

            val painted = CountDownLatch(1)
            val writeResult = AtomicReference<String?>()
            val marker = b64("\u001b[2J\u001b[1;1H\u001b[32mHERDLINK_ANDROID_RENDER\u001b[0m".toByteArray())
            scenario.onActivity {
                viewRef.get().evaluateJavascript("window.receiveOutput('$marker',120,60,77)") { result ->
                    writeResult.set(result); painted.countDown()
                }
            }
            assertTrue(painted.await(5,TimeUnit.SECONDS))
            assertEquals("true",writeResult.get())
            var visible = false
            val deadline = SystemClock.elapsedRealtime() + 8000
            while (!visible && SystemClock.elapsedRealtime() < deadline) {
                val checked = CountDownLatch(1)
                val result = AtomicReference<String?>()
                scenario.onActivity {
                    viewRef.get().evaluateJavascript(
                        "window.herdlinkGetAck()?.sequence===77 && window.herdlinkGetAck()?.visible===true && document.querySelector('.xterm-rows')?.textContent.includes('HERDLINK_ANDROID_RENDER')"
                    ) { value -> result.set(value); checked.countDown() }
                }
                checked.await(2,TimeUnit.SECONDS)
                visible = result.get() == "true"
                if (!visible) SystemClock.sleep(100)
            }
            assertTrue("ANSI marker was not painted into actual Android WebView DOM",visible)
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
