package io.github.herdlink.android

import com.southernstorm.noise.protocol.CipherStatePair
import com.southernstorm.noise.protocol.HandshakeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class RelayConnectionTest {
    @Test fun authenticatedTlsRelaySnapshotObserveAndExplicitControl() = runBlocking<Unit> { exercise(true) }

    @Test fun authenticatedDirectWsRelaySnapshotObserveAndExplicitControl() = runBlocking<Unit> { exercise(false) }

    private suspend fun exercise(tls: Boolean) {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientCertificates = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val host = HandshakeState(PROTOCOL, HandshakeState.RESPONDER)
        host.localKeyPair.generateKeyPair()
        val hostPublic = ByteArray(32).also { host.localKeyPair.getPublicKey(it, 0) }
        host.start()
        val observed = LinkedBlockingQueue<JSONObject>()
        val hostErrors = LinkedBlockingQueue<Throwable>()
        val saved = LinkedBlockingQueue<HostProfile>()
        val server = MockWebServer()
        if (tls) server.useHttps(serverCertificates.sslSocketFactory(), false)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            var step = 0
            var crypto: CipherStatePair? = null
            var admissionStep = 0
            var nonce = ""
            val serverNonce = "c".repeat(64)
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    when (admissionStep) {
                        0 -> {
                            val hello = RelayAdmission.parse(text, "relay.hello", setOf("type", "client_nonce"))
                            nonce = hello.getString("client_nonce")
                            val proof = RelayAdmission.proof("a".repeat(32), "server", "/v1/client", "ab".repeat(16), "", nonce, serverNonce)
                            webSocket.send(JSONObject().put("type", "relay.challenge").put("server_nonce", serverNonce).put("proof", proof).toString())
                            admissionStep++
                        }
                        1 -> {
                            val proof = RelayAdmission.parse(text, "relay.proof", setOf("type", "proof"))
                            assertEquals(RelayAdmission.proof("a".repeat(32), "client", "/v1/client", "ab".repeat(16), "", nonce, serverNonce), proof.getString("proof"))
                            admissionStep++
                            webSocket.send("""{"type":"relay.auth.ok"}""")
                            webSocket.send("""{"type":"ready"}""")
                        }
                        else -> throw AssertionError("Unexpected admission text")
                    }
                } catch (e: Throwable) {
                    hostErrors.add(e)
                    webSocket.cancel()
                }
            }
            fun send(ws: WebSocket, j: JSONObject) {
                val input = j.toString().toByteArray()
                val out = ByteArray(input.size + 16)
                val n = crypto!!.sender.encryptWithAd(null, input, 0, out, 0, input.size)
                ws.send(out.copyOf(n).toByteString())
            }
            override fun onMessage(webSocket: WebSocket, message: ByteString) {
                try {
                    assertEquals(2, admissionStep)
                    val frame = message.toByteArray()
                    when (step) {
                        0 -> {
                            host.readMessage(frame, 0, frame.size, ByteArray(1), 0)
                            val out = ByteArray(256)
                            val size = host.writeMessage(out, 0, null, 0, 0)
                            webSocket.send(out.copyOf(size).toByteString())
                            step++
                        }
                        1 -> {
                            host.readMessage(frame, 0, frame.size, ByteArray(1), 0)
                            crypto = host.split()
                            step++
                        }
                        else -> {
                            val out = ByteArray(frame.size - 16)
                            val size = crypto!!.receiver.decryptWithAd(null, frame, 0, out, 0, frame.size)
                            val j = JSONObject(String(out, 0, size, Charsets.UTF_8))
                            observed.add(j)
                            if (j.optString("type") == "auth") {
                                assertEquals("b".repeat(32), j.getString("pair_token"))
                                send(webSocket, JSONObject().put("type", "auth.ok"))
                            } else {
                                val response = JSONObject().put("type", "response").put("id", j.getString("id"))
                                var result = JSONObject()
                                when (j.getString("method")) {
                                    "snapshot" -> result = JSONObject("""{"type":"session_snapshot","snapshot":{
                                        "workspaces":[{"workspace_id":"w","label":"Project"}],
                                        "panes":[{"pane_id":"p","terminal_id":"t","workspace_id":"w","agent_status":"blocked"}]}}""")
                                    "pane.read" -> {
                                        val params = j.getJSONObject("params")
                                        assertEquals("p", params.getString("pane_id"))
                                        assertEquals("t", params.getString("terminal_id"))
                                        assertEquals("recent", params.getString("source"))
                                        assertEquals(60, params.getInt("lines"))
                                        result = JSONObject().put("type", "pane_read").put("read", JSONObject().put("text", "HERDLINK_TEST"))
                                    }
                                    "terminal.open" -> {
                                        val mode = j.getJSONObject("params").getString("mode")
                                        val stream = "stream-$mode"
                                        result.put("stream_id", stream)
                                        // Deliberately arrive before open response, to exercise buffering.
                                        send(webSocket, JSONObject().put("type", "terminal.output")
                                            .put("stream_id", stream).put("data", b64("\u001b[31mhello".toByteArray()))
                                            .put("width", 120).put("height", 60).put("full", true))
                                    }
                                }
                                send(webSocket, response.put("result", result))
                            }
                        }
                    }
                } catch (e: Throwable) {
                    hostErrors.add(e)
                    webSocket.cancel()
                }
            }
        }))
        server.start()
        val client = OkHttpClient.Builder()
            .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
            .followRedirects(false).followSslRedirects(false)
            .build()
        val profile = HostProfile("ab".repeat(16), "test", "${if (tls) "wss" else "ws"}://localhost:${server.port}",
            b64(hostPublic), "a".repeat(32), b64(NoiseInitiator.newPrivateKey()), "b".repeat(32))
        val connection = RelayConnection(profile, client, { saved.add(it) }, "Test")
        try {
            connection.start()
            withTimeout(8_000) { while (!connection.snapshot.value.loaded) delay(20) }
            assertNull(saved.poll(1, TimeUnit.SECONDS)!!.pairingToken)
            assertEquals(LinkPhase.ONLINE, connection.state.value.phase)
            val upgrade = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("/v1/client?host_id=" + profile.hostId, upgrade.path)
            assertNull(upgrade.getHeader("Authorization"))
            assertFalse(upgrade.path!!.contains(profile.relayToken))
            val p = connection.snapshot.value.panes.single()
            val read = connection.openTerminal(p, false, 60, 20)
            withTimeout(5_000) { while (read.streamId == null) delay(20) }
            connection.input(read, "blocked".toByteArray()) // must not send
            val output = read.drainFrame()!!
            assertArrayEquals("\u001b[31mhello".toByteArray(), output.data)
            assertEquals(120, output.width); assertEquals(60, output.height); assertTrue(output.full)
            assertEquals("HERDLINK_TEST", connection.readPaneText(p))
            val control = connection.openTerminal(p, true, 60, 20, controlEpoch = connection.grantControl(p))
            withTimeout(5_000) { while (control.streamId == null) delay(20) }
            connection.input(control, ByteArray(4097)) // must not send or split
            connection.input(control, "ok\r".toByteArray())
            withTimeout(5_000) { while (observed.none { it.optString("method") == "terminal.input" }) delay(20) }
            val input = observed.filter { it.optString("method") == "terminal.input" }.single()
            assertArrayEquals("ok\r".toByteArray(), unb64(input.getJSONObject("params").getString("data")))
            val opens = observed.filter { it.optString("method") == "terminal.open" }
            assertEquals(listOf("observe", "control"), opens.map { it.getJSONObject("params").getString("mode") })
            assertTrue(opens.all { it.getJSONObject("params").getString("terminal_id") == "t" })
            assertTrue(hostErrors.isEmpty())
            connection.pause()
            assertTrue(control.stopped)
        } finally {
            connection.close()
            server.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            host.destroy()
        }
    }
}
