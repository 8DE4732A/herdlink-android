package io.github.herdlink.android

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class RelayAdmissionTest {
    private val key = "0123456789abcdef".repeat(4)
    private val host = "11".repeat(16)
    private val clientNonce = "22".repeat(32)
    private val serverNonce = "33".repeat(32)
    private val serverProof = "db2e3927bd50873ce856d716ae1ef5188270cb68f861480d76285f0fe8fed7d0"
    private val clientProof = "bb14dd1209dc486995d0f24fca020adab982d8a128dce3fe7ed75c122e9352ab"

    private fun profile(token: String = key) = HostProfile(host, "fixture", "ws://127.0.0.1:8789",
        b64(ByteArray(32)), token, b64(NoiseInitiator.newPrivateKey()), "b".repeat(64))

    private fun challenge(proof: String = serverProof, nonce: String = serverNonce) =
        JSONObject().put("type", "relay.challenge").put("server_nonce", nonce).put("proof", proof).toString()

    @Test fun independentReferenceVector() {
        assertEquals(serverProof, RelayAdmission.proof(key, "server", "/v1/client", host, "", clientNonce, serverNonce))
        assertEquals(clientProof, RelayAdmission.proof(key, "client", "/v1/client", host, "", clientNonce, serverNonce))
        val reply = RelayAdmission.responseToChallenge(challenge(), profile(), clientNonce)
        assertEquals("relay.proof", reply.getString("type"))
        assertEquals(clientProof, reply.getString("proof"))
        assertFalse(reply.toString().contains(key))
        RelayAdmission.requireAck("""{"type":"relay.auth.ok"}""")
    }

    @Test fun roleEndpointNonceAndTokenBindingsRejectReplayOrReflection() {
        val p = profile()
        assertThrows(RelayAuthRejected::class.java) {
            RelayAdmission.responseToChallenge(challenge(), p, "44".repeat(32))
        }
        assertThrows(RelayAuthRejected::class.java) {
            RelayAdmission.responseToChallenge(challenge(clientProof), p, clientNonce)
        }
        assertThrows(RelayAuthRejected::class.java) {
            RelayAdmission.responseToChallenge(challenge(), profile("x".repeat(64)), clientNonce)
        }
        assertThrows(RelayAuthRejected::class.java) {
            RelayAdmission.responseToChallenge(challenge(), p.copy(hostId = "55".repeat(16)), clientNonce)
        }
        val otherEndpointProof = RelayAdmission.proof(key, "server", "/v1/host", host, "", clientNonce, serverNonce)
        assertThrows(RelayAuthRejected::class.java) {
            RelayAdmission.responseToChallenge(challenge(otherEndpointProof), p, clientNonce)
        }
        assertThrows(RelayAuthRejected::class.java) {
            RelayAdmission.responseToChallenge(challenge(serverProof, "55".repeat(32)), p, clientNonce)
        }
        assertNotEquals(RelayAdmission.nonce(), RelayAdmission.nonce())
        assertTrue(RelayAdmission.nonce().matches(Regex("[0-9a-f]{64}")))
    }

    @Test fun rejectsMalformedOrOversizeAdmissionFramesAndPrematureReady() {
        for (text in listOf(challenge(serverProof.uppercase()), challenge("0"), challenge(nonce = "33".repeat(31)),
            """{"type":"ready"}""", challenge() + "garbage", "x".repeat(1025),
            """{"type":"relay.challenge","server_nonce":33,"proof":"hex"}""",
            JSONObject(challenge()).put("unexpected", true).toString())) {
            assertThrows(RelayAuthRejected::class.java) {
                RelayAdmission.responseToChallenge(text, profile(), clientNonce)
            }
        }
        assertThrows(RelayAuthRejected::class.java) { RelayAdmission.requireAck("""{"type":"ready"}""") }
        assertThrows(RelayAuthRejected::class.java) { RelayAdmission.requireAck("""{"type":"relay.auth.ok","extra":true}""") }
    }

    @Test fun wrongRelayProofBlocksBeforeNoiseOrPrivateIdentity() = runBlocking<Unit> {
        val server = MockWebServer()
        val binarySeen = AtomicBoolean(false)
        val extraTextSeen = AtomicBoolean(false)
        val helloSeen = AtomicBoolean(false)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!helloSeen.compareAndSet(false, true)) extraTextSeen.set(true)
                webSocket.send(challenge("0".repeat(64)))
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { binarySeen.set(true) }
        }))
        server.start()
        val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
        val saved = AtomicBoolean(false)
        val connection = RelayConnection(profile().copy(relayUrl = "ws://localhost:${server.port}"),
            client, { saved.set(true) })
        try {
            connection.start()
            withTimeout(5_000) { while (connection.state.value.phase != LinkPhase.BLOCKED) delay(20) }
            delay(100)
            assertTrue(helloSeen.get())
            assertFalse(binarySeen.get())
            assertFalse(extraTextSeen.get())
            assertFalse(saved.get())
            assertNull(server.takeRequest().getHeader("Authorization"))
        } finally {
            connection.close()
            server.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun oldReadyOnlyRelayIsRejectedWithoutSendingNoise() = runBlocking<Unit> {
        val server = MockWebServer()
        val binarySeen = AtomicBoolean(false)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                webSocket.send("""{"type":"ready"}""")
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { binarySeen.set(true) }
        }))
        server.start()
        val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
        val connection = RelayConnection(profile().copy(relayUrl = "ws://localhost:${server.port}"), client, { })
        try {
            connection.start()
            withTimeout(5_000) { while (connection.state.value.phase != LinkPhase.BLOCKED) delay(20) }
            assertFalse(binarySeen.get())
            assertNull(server.takeRequest().getHeader("Authorization"))
        } finally {
            connection.close()
            server.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
