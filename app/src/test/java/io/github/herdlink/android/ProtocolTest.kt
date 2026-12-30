package io.github.herdlink.android

import com.southernstorm.noise.protocol.HandshakeState
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class ProtocolTest {
    private fun pairJson() = JSONObject()
        .put("v", 1).put("host_id", "ab".repeat(16)).put("host_name", "Mac mini")
        .put("relay_url", "wss://relay.example.com")
        .put("host_key", b64(ByteArray(32) { 7 })).put("relay_token", "a".repeat(32))
        .put("pair_token", "b".repeat(32))
    private fun link(j: JSONObject) = "herdlink://pair?data=" +
        Base64.getUrlEncoder().withoutPadding().encodeToString(j.toString().toByteArray())

    @Test fun validatesPairAndNeverPersistsOneTimeToken() {
        val p = HostProfile.parse(link(pairJson()))
        assertEquals("Mac mini", p.hostName)
        assertEquals("wss://relay.example.com/v1/client?host_id=" + "ab".repeat(16), p.socketUrl())
        assertNotNull(p.pairingToken)
        assertFalse(p.encode().has("pair_token"))
        val decoded = HostProfile.decode(p.encode())
        assertEquals(p.privateKey, decoded.privateKey)
        assertNull(decoded.pairingToken)
        assertFalse(p.toString().contains(p.relayToken))
    }

    @Test fun acceptsOnlyExplicitWebSocketOriginsWithoutDowngrade() {
        val ws = HostProfile.parse(link(pairJson().put("relay_url", "ws://203.0.113.5:8789/")))
        assertTrue(ws.cleartextRelay)
        assertEquals("ws://203.0.113.5:8789/v1/client?host_id=" + "ab".repeat(16), ws.socketUrl())
        val wss = HostProfile.parse(link(pairJson()))
        assertFalse(wss.cleartextRelay)
        assertTrue(wss.socketUrl().startsWith("wss://"))
        val ipv6 = HostProfile.parse(link(pairJson().put("relay_url", "ws://[2001:db8::1]:8789")))
        assertTrue(ipv6.socketUrl().startsWith("ws://[2001:db8::1]:8789/"))
        for (url in listOf("http://relay.example.com", "https://relay.example.com", "wss://u@relay.example.com",
            "wss://relay.example.com/path", "wss://relay.example.com?x=1", "wss://relay.example.com#frag",
            "ws://u@relay.example.com", "ws://relay.example.com/extra", "ws://relay.example.com?token=x",
            "ws://relay.example.com#frag")) {
            assertThrows(PairingException::class.java) { HostProfile.parse(link(pairJson().put("relay_url", url))) }
        }
        assertThrows(PairingException::class.java) { HostProfile.parse(link(pairJson().put("host_key", "bad"))) }
        assertThrows(PairingException::class.java) { HostProfile.parse(link(pairJson().put("host_id", "../bad"))) }
        assertThrows(PairingException::class.java) { HostProfile.parse(link(pairJson().put("relay_token", "x\ny"))) }
    }

    @Test fun noiseAuthenticatesPinnedResponderAndTransportBothDirections() {
        val r = HandshakeState(PROTOCOL, HandshakeState.RESPONDER)
        r.localKeyPair.generateKeyPair()
        val pub = ByteArray(32).also { r.localKeyPair.getPublicKey(it, 0) }
        r.start()
        NoiseInitiator(NoiseInitiator.newPrivateKey(), pub).use { i ->
            val first = i.first()
            assertEquals(32, first.size)
            assertEquals(0, r.readMessage(first, 0, first.size, ByteArray(1), 0))
            val out = ByteArray(256)
            val second = out.copyOf(r.writeMessage(out, 0, null, 0, 0))
            val third = i.complete(second)
            assertEquals(64, third.size)
            assertEquals(0, r.readMessage(third, 0, third.size, ByteArray(1), 0))
            val transport = r.split()
            try {
                val frame = i.encrypt("auth".toByteArray())
                val p = ByteArray(4)
                assertEquals(4, transport.receiver.decryptWithAd(null, frame, 0, p, 0, frame.size))
                assertArrayEquals("auth".toByteArray(), p)
                val response = ByteArray(18)
                assertEquals(18, transport.sender.encryptWithAd(null, "ok".toByteArray(), 0, response, 0, 2))
                assertArrayEquals("ok".toByteArray(), i.decrypt(response))
                assertThrows(Exception::class.java) { i.decrypt(response) }
            } finally { transport.destroy() }
        }
        r.destroy()
    }

    @Test fun mismatchedPinCannotProduceThirdHandshakeMessage() {
        val r = HandshakeState(PROTOCOL, HandshakeState.RESPONDER)
        r.localKeyPair.generateKeyPair()
        val pub = ByteArray(32).also { r.localKeyPair.getPublicKey(it, 0) }
        r.start()
        val wrong = pub.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        NoiseInitiator(NoiseInitiator.newPrivateKey(), wrong).use { i ->
            val first = i.first()
            r.readMessage(first, 0, first.size, ByteArray(1), 0)
            val out = ByteArray(256)
            val second = out.copyOf(r.writeMessage(out, 0, null, 0, 0))
            assertThrows(PinMismatch::class.java) { i.complete(second) }
            assertThrows(IllegalStateException::class.java) { i.encrypt("secret".toByteArray()) }
        }
        r.destroy()
    }

    @Test fun snapshotPreservesTerminalIdAndOrdersWaitingAgentFirst() {
        val result = JSONObject("""{"type":"session_snapshot","snapshot":{
            "workspaces":[{"workspace_id":"w1","label":"Compiler"}],
            "panes":[{"pane_id":"w1:p1","terminal_id":"term1","workspace_id":"w1","agent_status":"working"},
                     {"pane_id":"w1:p2","terminal_id":"term2","workspace_id":"w1","agent_status":"idle"}],
            "agents":[{"pane_id":"w1:p2","agent_status":"blocked","agent":"codex","title":"Review"}]}}""")
        val snap = SessionSnapshot.from(result)
        assertTrue(snap.loaded)
        assertEquals("w1:p2", snap.panes.first().id)
        assertEquals("term2", snap.panes.first().terminalId)
        assertEquals("Compiler", snap.panes.first().workspace)
        assertEquals("Review", snap.panes.first().title)
    }

    @Test fun terminalEarlyFramesAreBoundedAndNeverLeakBetweenStreams() {
        val pane = Pane("p", "term", "title", "workspace", "idle", null)
        val s = TerminalSession(pane, false)
        assertTrue(s.receive("other", byteArrayOf(0)))
        assertTrue(s.receive("real", byteArrayOf(1, 2)))
        assertNull(s.drain())
        s.bind("real")
        assertArrayEquals(byteArrayOf(1, 2), s.drain())
        assertNull(s.drain())
        assertFalse(s.receive("real", ByteArray(512 * 1024 + 1)))
        assertEquals("real", s.claimClose())
        assertNull(s.claimClose())
        s.close("Detached")
        assertTrue(s.stopped)
    }
    @Test fun terminalBindReportsWhenCancellationWonAndNeverClaimsTwice() {
        val pane = Pane("p", "term", "title", "workspace", "idle", null)
        val canceled = TerminalSession(pane, true)
        canceled.close("Released")
        assertNull(canceled.claimClose())
        assertFalse(canceled.bind("late"))
        assertNull(canceled.streamId)
        assertTrue(canceled.stopped)

        val bound = TerminalSession(pane, true)
        assertTrue(bound.bind("opened"))
        bound.close("Released")
        assertEquals("opened", bound.claimClose())
        assertNull(bound.claimClose())

        val alreadyClosed = TerminalSession(pane, true)
        alreadyClosed.serverClosed("early")
        assertTrue(alreadyClosed.bind("early"))
        assertTrue(alreadyClosed.stopped)
        assertNull(alreadyClosed.claimClose())
    }

}
