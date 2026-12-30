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
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

private val remoteA = "01".repeat(16)
private val remoteB = "02".repeat(16)

class MachineRoutingTest {
    @Test fun directoryFiltersDisabledMalformedAndUnsharedMachines() {
        val payload = JSONObject("""{"shared":true,"machines":[
            {"id":"local","label":"Injected local","kind":"remote","enabled":false},
            {"id":"$remoteA","label":"Build machine","kind":"remote","enabled":true},
            {"id":"$remoteA","label":"Duplicate","kind":"remote","enabled":true},
            {"id":"$remoteB","label":"Disabled","kind":"remote","enabled":false},
            {"id":"bad/ssh","label":"Not allowed","kind":"remote","enabled":true},
            {"id":"$remoteB","label":"Wrong kind","kind":"local","enabled":true}
        ]}""")
        val directory = MachineDirectory.from(payload)
        assertEquals(listOf(LOCAL_MACHINE_ID, remoteA), directory.machines.map { it.id })
        assertEquals("Local", directory.machines.first().label)
        assertEquals("Build machine", directory.machines.last().label)
        assertEquals(listOf(HerdrMachine.LOCAL), MachineDirectory.from(payload.put("shared",false)).machines)
        val warned = MachineDirectory.from(payload.put("warning","secret SSH details"))
        assertEquals("Saved machines unavailable on Host", warned.warning)
        assertFalse(JSONObject().routeTo(LOCAL_MACHINE_ID).has("machine_id"))
        assertEquals(remoteA, JSONObject().routeTo(remoteA).getString("machine_id"))
    }

    @Test fun selectedMachineControlsRoutingAndRejectsLateSnapshotsAndCollidingPanes() = runBlocking<Unit> {
        Fixture().use { f ->
            val c = f.connection
            c.start()
            await { c.snapshot.value.loaded }
            val local = c.snapshot.value.panes.single()
            assertEquals("local pane", local.title)
            c.refreshMachines()
            await { c.directory.value.loaded }
            assertEquals(3, c.directory.value.machines.size)

            f.holdA.set(true)
            c.selectMachine(remoteA)
            await { f.held != null }
            c.selectMachine(remoteB)
            await { c.snapshot.value.loaded && c.snapshot.value.machineId == remoteB }
            val selected = c.snapshot.value.panes.single()
            assertEquals(local.id, selected.id)
            assertEquals(local.terminalId, selected.terminalId) // deliberately collide across Herdr instances
            assertEquals("remote B pane", selected.title)
            f.releaseHeld()
            delay(200)
            assertEquals(remoteB, c.snapshot.value.machineId)
            assertEquals("remote B pane", c.snapshot.value.panes.single().title)

            assertNull(c.grantControl(local))
            assertTrue(c.openTerminal(local, false, 60, 20).stopped)
            try {
                c.readPaneText(local)
                fail("Stale local pane read was accepted")
            } catch (_: IllegalStateException) { }
            assertEquals("remote B history", c.readPaneText(selected))
            val read = f.requests.last { it.getString("method") == "pane.read" }
            assertEquals(remoteB, read.getJSONObject("params").getString("machine_id"))

            val grant = c.grantControl(selected)
            assertNotNull(grant)
            val control = c.openTerminal(selected, true, 80, 30, grant, discardOutput = true)
            await { control.streamId != null }
            assertNull(control.drainFrame())
            c.input(control, "hello\r".toByteArray())
            await { f.requests.any { it.getString("method") == "terminal.input" } }
            val open = f.requests.last { it.getString("method") == "terminal.open" }
            assertEquals(remoteB, open.getJSONObject("params").getString("machine_id"))
            assertEquals("term_same", open.getJSONObject("params").getString("terminal_id"))
            val input = f.requests.last { it.getString("method") == "terminal.input" }
            assertFalse(input.getJSONObject("params").has("machine_id"))
            assertEquals(control.streamId, input.getJSONObject("params").getString("stream_id"))

            val localSnapshots = f.localSnapshotCount()
            f.failA.set(true)
            c.selectMachine(remoteA)
            await { c.snapshot.value.error != null && c.snapshot.value.machineId == remoteA }
            assertEquals(remoteA, c.selection.value.machine.id)
            assertTrue(c.snapshot.value.panes.isEmpty())
            assertEquals(localSnapshots, f.localSnapshotCount())
            assertTrue(control.stopped)
            await { f.requests.any { it.getString("method") == "terminal.close" } }
            c.input(control, "wrong machine".toByteArray())
            assertEquals(1, f.requests.count { it.getString("method") == "terminal.input" })

            c.selectMachine(remoteB)
            await { c.snapshot.value.loaded && c.snapshot.value.machineId == remoteB }
            val second = c.snapshot.value.panes.single()
            // A pane from a prior selection of the same machine is stale, too.
            assertNull(c.grantControl(selected))
            assertNotNull(c.grantControl(second))
            f.shared.set(false)
            c.refreshMachines()
            await { !c.directory.value.shared && c.snapshot.value.error != null }
            assertEquals(remoteB, c.selection.value.machine.id)
            assertEquals(localSnapshots, f.localSnapshotCount())
            assertNull(c.grantControl(second))

            c.selectMachine(LOCAL_MACHINE_ID)
            await { c.snapshot.value.loaded && c.snapshot.value.machineId == LOCAL_MACHINE_ID }
            assertEquals("local pane", c.snapshot.value.panes.single().title)
            assertTrue(f.localSnapshotCount() > localSnapshots)
        }
    }

    @Test fun legacyHostKeepsLocalRoutesAndControlRequiresFreshGrant() = runBlocking<Unit> {
        Fixture(legacy = true).use { f ->
            val c = f.connection
            c.start()
            await { c.snapshot.value.loaded }
            c.refreshMachines()
            await { c.directory.value.legacy }
            assertEquals(listOf(HerdrMachine.LOCAL), c.directory.value.machines)
            c.selectMachine(remoteB)
            assertEquals(LOCAL_MACHINE_ID, c.selection.value.machine.id)
            val p = c.snapshot.value.panes.single()
            assertEquals("local history", c.readPaneText(p))
            assertFalse(f.requests.last { it.getString("method") == "pane.read" }.getJSONObject("params").has("machine_id"))
            assertTrue(c.openTerminal(p, true, 80, 24).stopped)
            val oldGrant = c.grantControl(p)
            val t = c.openTerminal(p, true, 80, 24, oldGrant, discardOutput = true)
            await { t.streamId != null }
            c.pause()
            assertTrue(t.stopped)
            assertTrue(c.openTerminal(p, true, 80, 24, oldGrant).stopped)
        }
    }

    @Test fun releaseBeforeOpenResponseClosesTheLateHostStream() = runBlocking<Unit> {
        Fixture().use { f ->
            val c = f.connection
            c.start()
            await { c.snapshot.value.loaded }
            val pane = c.snapshot.value.panes.single()
            f.holdOpen.set(true)
            val t = c.openTerminal(pane, true, 80, 24, c.grantControl(pane))
            await { f.heldOpen != null }
            c.stopTerminal(t, "Released while opening")
            assertTrue(t.stopped)
            assertNull(t.streamId)
            f.releaseOpen()
            await { f.requests.any { it.optString("method") == "terminal.close" } }
            val closes = f.requests.filter { it.optString("method") == "terminal.close" }
            assertEquals(1, closes.size)
            assertEquals("stream-1", closes.single().getJSONObject("params").getString("stream_id"))
            assertEquals(LinkPhase.ONLINE, c.state.value.phase)
        }
    }

    @Test fun nativeTextControlNeverRetainsAnsiFrames() {
        val p = Pane("p", "t", "title", "ws", "idle", null, remoteA, 3)
        val s = TerminalSession(p, true, discardOutput = true)
        s.bind("s")
        repeat(300) { assertTrue(s.receive("s", ByteArray(20 * 1024))) }
        assertNull(s.drainFrame())
        assertFalse(s.stopped)
        s.close("Released")
        assertTrue(s.stopped)
    }

    private suspend fun await(condition: () -> Boolean) = withTimeout(8_000) {
        while (!condition()) delay(20)
    }

    private class Fixture(private val legacy: Boolean = false) : AutoCloseable {
        val shared = AtomicBoolean(true)
        val holdA = AtomicBoolean(false)
        val holdOpen = AtomicBoolean(false)
        @Volatile var heldOpen: Pair<JSONObject, String>? = null
        val failA = AtomicBoolean(false)
        val requests = CopyOnWriteArrayList<JSONObject>()
        @Volatile var held: JSONObject? = null
        private val server = MockWebServer()
        private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
        private val token = "a".repeat(32)
        private val hostId = "ab".repeat(16)
        private val host = HandshakeState(PROTOCOL, HandshakeState.RESPONDER)
        private var socket: WebSocket? = null
        private var crypto: CipherStatePair? = null
        private var streams = 0
        val connection: RelayConnection

        init {
            host.localKeyPair.generateKeyPair()
            val pub = ByteArray(32).also { host.localKeyPair.getPublicKey(it, 0) }
            host.start()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                var admission = 0
                var noiseStage = 0
                var nonce = ""
                val serverNonce = "c".repeat(64)
                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (admission++) {
                        0 -> {
                            nonce = RelayAdmission.parse(text,"relay.hello",setOf("type","client_nonce")).getString("client_nonce")
                            webSocket.send(JSONObject().put("type","relay.challenge").put("server_nonce",serverNonce)
                                .put("proof", RelayAdmission.proof(token,"server","/v1/client",hostId,"",nonce,serverNonce)).toString())
                        }
                        1 -> {
                            assertEquals(RelayAdmission.proof(token,"client","/v1/client",hostId,"",nonce,serverNonce),
                                JSONObject(text).getString("proof"))
                            webSocket.send("""{"type":"relay.auth.ok"}""")
                            webSocket.send("""{"type":"ready"}""")
                        }
                    }
                }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    socket = webSocket
                    assertEquals(2, admission)
                    val frame = bytes.toByteArray()
                    when (noiseStage) {
                        0 -> {
                            host.readMessage(frame,0,frame.size,ByteArray(1),0)
                            val out = ByteArray(256)
                            webSocket.send(out.copyOf(host.writeMessage(out,0,null,0,0)).toByteString())
                            noiseStage++
                        }
                        1 -> {
                            host.readMessage(frame,0,frame.size,ByteArray(1),0)
                            crypto = host.split()
                            noiseStage++
                        }
                        else -> {
                            val out = ByteArray(frame.size-16)
                            val n = crypto!!.receiver.decryptWithAd(null,frame,0,out,0,frame.size)
                            val msg = JSONObject(String(out,0,n,Charsets.UTF_8))
                            if (msg.getString("type") == "auth") send(JSONObject().put("type","auth.ok"))
                            else handle(msg)
                        }
                    }
                }
            }))
            server.start()
            connection = RelayConnection(HostProfile(hostId,"fixture","ws://localhost:${server.port}",
                b64(pub),token,b64(NoiseInitiator.newPrivateKey()),"b".repeat(32)),client,{ })
        }

        private fun handle(msg: JSONObject) {
            requests.add(msg)
            val method = msg.getString("method")
            val params = msg.getJSONObject("params")
            val machine = params.optString("machine_id",LOCAL_MACHINE_ID)
            when (method) {
                "machines.list" -> {
                    if (legacy) { error(msg,"unsupported method"); return }
                    val items = if (shared.get()) """[{"id":"local","label":"Local","kind":"local","enabled":true},{"id":"$remoteA","label":"Remote A","kind":"remote","enabled":true},{"id":"$remoteB","label":"Remote B","kind":"remote","enabled":true}]"""
                        else """[{"id":"local","label":"Local","kind":"local","enabled":true}]"""
                    result(msg, JSONObject("""{"shared":${shared.get()},"machines":$items}"""))
                }
                "snapshot" -> {
                    if (machine == remoteA && holdA.compareAndSet(true,false)) { held = msg; return }
                    if (machine == remoteA && failA.get()) { error(msg,"remote machine unavailable"); return }
                    result(msg, snapshotFor(machine))
                }
                "pane.read" -> result(msg, JSONObject().put("read", JSONObject().put("text", "${label(machine)} history")))
                "terminal.open" -> {
                    val id = "stream-${++streams}"
                    send(JSONObject().put("type","terminal.output").put("stream_id",id)
                        .put("data",b64("frame".toByteArray())))
                    if (holdOpen.compareAndSet(true,false)) { heldOpen = msg to id; return }
                    result(msg,JSONObject().put("stream_id",id))
                }
                else -> result(msg,JSONObject())
            }
        }
        fun releaseOpen() {
            val (request, id) = heldOpen ?: error("No held terminal open")
            heldOpen = null
            result(request,JSONObject().put("stream_id",id))
        }
        fun localSnapshotCount() = requests.count {
            it.getString("method") == "snapshot" && !it.getJSONObject("params").has("machine_id")
        }
        fun releaseHeld() {
            val request = held ?: error("Missing held request")
            held = null
            result(request,snapshotFor(remoteA))
        }
        private fun label(machine: String) = when(machine) {
            remoteA -> "remote A"
            remoteB -> "remote B"
            else -> "local"
        }
        private fun snapshotFor(machine: String) = JSONObject("""{"type":"session_snapshot","snapshot":{
            "workspaces":[{"workspace_id":"w","label":"Workspace"}],
            "panes":[{"pane_id":"p","terminal_id":"term_same","workspace_id":"w","title":"${label(machine)} pane"}]}}""")
        private fun result(request: JSONObject, result: JSONObject) = send(JSONObject().put("type","response").put("id",request.getString("id")).put("result",result))
        private fun error(request: JSONObject, message: String) = send(JSONObject().put("type","response").put("id",request.getString("id"))
            .put("error",JSONObject().put("code","request_failed").put("message",message)))
        @Synchronized private fun send(json: JSONObject) {
            val plain = json.toString().toByteArray()
            val out = ByteArray(plain.size+16)
            val n = crypto!!.sender.encryptWithAd(null,plain,0,out,0,plain.size)
            socket!!.send(out.copyOf(n).toByteString())
        }
        override fun close() {
            connection.close()
            server.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            host.destroy()
        }
    }
}
