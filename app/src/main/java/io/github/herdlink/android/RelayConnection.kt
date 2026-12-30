package io.github.herdlink.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import kotlin.random.Random

internal enum class LinkPhase { OFFLINE, CONNECTING, ONLINE, BLOCKED }
internal data class LinkState(val phase: LinkPhase, val message: String = "", val snapshotRttMs: Long? = null)

internal data class TerminalOutput(val data: ByteArray, val width: Int, val height: Int, val full: Boolean)

internal class TerminalSession(val pane: Pane, val writable: Boolean, private val discardOutput: Boolean = false) {
    private data class Output(val streamId: String, val frame: TerminalOutput)
    private val chunks = ArrayDeque<Output>()
    private var bytes = 0
    private var closeClaimed = false
    private val earlyClosed = mutableSetOf<String>()
    @Volatile var streamId: String? = null
        private set
    @Volatile var stopped = false
        private set
    private val _status = MutableStateFlow("Opening terminal…")
    val status = _status.asStateFlow()

    @Synchronized
    fun bind(id: String): Boolean {
        // Atomic with close(): if cancellation won before the response arrived,
        // the caller must close the returned orphan stream on the host.
        if (stopped) return false
        streamId = id
        if (id in earlyClosed) {
            closeClaimed = true
            close("Terminal detached")
            return true // host already closed this stream
        }
        earlyClosed.clear()
        val iterator = chunks.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.streamId != id) { bytes -= entry.frame.data.size; iterator.remove() }
        }
        _status.value = if (writable) "Control" else "Read only"
        return true
    }
    @Synchronized
    fun receive(id: String, data: ByteArray, width: Int = 0, height: Int = 0, full: Boolean = false): Boolean {
        if (stopped || (streamId != null && streamId != id)) return true
        // Native Text control needs a real stream for input ownership, but
        // never renders or stores its ANSI frames. Discard immediately.
        if (discardOutput) return true
        if (bytes + data.size > 512 * 1024 || chunks.size >= 256) return false
        chunks.addLast(Output(id, TerminalOutput(data, width, height, full)))
        bytes += data.size
        return true
    }
    /** Only return bytes when the stream id has been confirmed by its open response. */
    @Synchronized
    fun drainFrame(): TerminalOutput? {
        if (stopped || streamId == null || chunks.isEmpty()) return null
        val entry = chunks.removeFirst()
        bytes -= entry.frame.data.size
        return entry.frame
    }
    fun drain(): ByteArray? = drainFrame()?.data
    @Synchronized
    fun close(message: String) {
        stopped = true
        chunks.clear()
        bytes = 0
        _status.value = message
    }
    @Synchronized
    fun claimClose(): String? {
        if (closeClaimed) return null
        val id = streamId ?: return null
        closeClaimed = true
        return id
    }

    @Synchronized
    fun serverClosed(id: String) {
        if (streamId == id) {
            closeClaimed = true
            close("Terminal detached")
        } else if (streamId == null && earlyClosed.size < 8) {
            earlyClosed.add(id)
        }
    }
    fun report(message: String) { if (!stopped) _status.value = message }
}

/**
 * Each host has one WebSocket. A monitor serializes handshake, Noise transport and request
 * submissions; OkHttp never gets a plaintext transport frame. All queues are bounded.
 */
internal class RelayConnection(
    initial: HostProfile,
    private val client: OkHttpClient,
    private val onAuthenticated: (HostProfile) -> Unit,
    private val deviceName: String = "Android",
) : AutoCloseable {
    @Volatile var profile = initial
        private set
    private enum class Step { ADMISSION_CHALLENGE, ADMISSION_ACK, READY, SECOND, AUTH, ACTIVE }
    private var step = Step.ADMISSION_CHALLENGE
    private var clientNonce: String? = null
    private var socket: WebSocket? = null
    private var noise: NoiseInitiator? = null
    private var running = false
    private var permanentBlock = false
    private var backoff = 1L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var retry: Job? = null
    private var authTimeout: Job? = null
    private val _state = MutableStateFlow(LinkState(LinkPhase.OFFLINE))
    val state = _state.asStateFlow()
    private val _snapshot = MutableStateFlow(SessionSnapshot())
    val snapshot = _snapshot.asStateFlow()
    private val _directory = MutableStateFlow(MachineDirectory())
    val directory = _directory.asStateFlow()
    private val _selection = MutableStateFlow(MachineSelection())
    val selection = _selection.asStateFlow()
    private var directoryJob: Job? = null
    private var sequence = 0L
    private var epoch = 0L
    private val pending = mutableMapOf<String, CompletableDeferred<JSONObject>>()
    private var refreshJob: Job? = null
    private var dirty = false
    private val terminalMutex = Mutex()
    private var terminal: TerminalSession? = null

    @Synchronized
    fun start() {
        running = true
        if (!permanentBlock && socket == null && retry?.isActive != true) connect()
    }
    @Synchronized
    fun reconnect() {
        if (running && permanentBlock) return // Identity/auth failures require new pairing, not an override.
        retry?.cancel()
        retry = null
        running = true
        if (socket == null) connect()
    }
    @Synchronized
    fun pause() {
        running = false
        retry?.cancel()
        retry = null
        teardown("Connection paused")
        if (!permanentBlock) _state.value = LinkState(LinkPhase.OFFLINE, "Paused")
    }
    @Synchronized
    private fun connect() {
        if (!running || permanentBlock || socket != null) return
        _state.value = LinkState(LinkPhase.CONNECTING, "Connecting to relay")
        step = Step.ADMISSION_CHALLENGE
        try {
            // New nonce for each WebSocket, irrespective of the selected WS/WSS transport.
            clientNonce = RelayAdmission.nonce()
            val req = Request.Builder().url(profile.socketUrl()).build()
            socket = client.newWebSocket(req, listener)
            val ws = socket
            authTimeout?.cancel()
            authTimeout = scope.launch {
                delay(25_000)
                synchronized(this@RelayConnection) {
                    if (ws === socket && step != Step.ACTIVE) fail("Connection timed out")
                }
            }
        } catch (_: Exception) {
            fail("Unable to connect")
        }
    }
    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(this@RelayConnection) {
            if (webSocket !== socket) return@synchronized
            try {
                check(step == Step.ADMISSION_CHALLENGE)
                sendText(RelayAdmission.hello(checkNotNull(clientNonce)))
            } catch (_: Exception) {
                fail("Unable to begin relay authentication")
            }
        }
        override fun onMessage(webSocket: WebSocket, text: String) = synchronized(this@RelayConnection) {
            if (webSocket !== socket) return@synchronized
            try {
                when (step) {
                    Step.ADMISSION_CHALLENGE -> {
                        val reply = RelayAdmission.responseToChallenge(text, profile, checkNotNull(clientNonce))
                        step = Step.ADMISSION_ACK
                        sendText(reply)
                    }
                    Step.ADMISSION_ACK -> {
                        RelayAdmission.requireAck(text)
                        clientNonce = null
                        step = Step.READY
                    }
                    Step.READY -> {
                        RelayAdmission.parse(text, "ready", setOf("type"))
                        val priv = unb64(profile.privateKey)
                        val initiator = try { NoiseInitiator(priv, unb64(profile.hostKey)) } finally { priv.fill(0) }
                        noise = initiator
                        step = Step.SECOND
                        sendBytes(initiator.first())
                    }
                    else -> throw RelayAuthRejected()
                }
            } catch (_: RelayAuthRejected) {
                fail("Relay authentication or protocol rejected. Verify the current Relay and pairing code.", true)
            } catch (_: Exception) {
                fail("Unable to establish secure connection")
            }
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = synchronized(this@RelayConnection) {
            if (webSocket !== socket) return@synchronized
            try {
                if (bytes.size > MAX_FRAME) throw IllegalArgumentException()
                when (step) {
                    Step.SECOND -> {
                        val n = checkNotNull(noise)
                        val third = n.complete(bytes.toByteArray())
                        sendBytes(third)
                        step = Step.AUTH
                        val auth = JSONObject().put("type", "auth").put("device_name", deviceName.take(80))
                        profile.pairingToken?.let { auth.put("pair_token", it) }
                        sendEncrypted(auth)
                    }
                    Step.AUTH -> {
                        val message = decrypt(bytes)
                        if (message.optString("type") != "auth.ok") throw AuthRejected()
                        // Never persist the pairing token, including in error logging.
                        profile = profile.copy(pairingToken = null)
                        try { onAuthenticated(profile) } catch (_: Exception) {
                            fail("Device paired, but secure credential storage failed. Remove and pair again.", true)
                            return@synchronized
                        }
                        authTimeout?.cancel()
                        authTimeout = null
                        step = Step.ACTIVE
                        backoff = 1L
                        _state.value = LinkState(LinkPhase.ONLINE)
                        // Restore directory before any previously selected remote route is used.
                        _directory.value = MachineDirectory()
                        if (_selection.value.machine.remote) refreshMachines()
                        else invalidateSnapshot()
                    }
                    Step.ACTIVE -> dispatch(decrypt(bytes))
                    Step.ADMISSION_CHALLENGE, Step.ADMISSION_ACK, Step.READY -> throw RelayAuthRejected()
                }
            } catch (_: RelayAuthRejected) {
                fail("Unexpected data before relay authentication. Pair using a current Relay.", true)
            } catch (_: PinMismatch) {
                fail("Host identity changed. Remove and pair again on the host.", true)
            } catch (_: AuthRejected) {
                fail("Device authentication rejected. Pair again on the host.", true)
            } catch (_: Exception) {
                fail("Secure protocol error")
            }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(this@RelayConnection) { if (webSocket === socket) handleClosed(code) }
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(this@RelayConnection) { if (webSocket === socket) handleClosed(code) }
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            // Never propagate exception details, request headers, URL or relay body into the UI/logs.
            synchronized(this@RelayConnection) {
                if (webSocket === socket) {
                    val rejected = response?.code == 401 || response?.code == 403
                    fail(if (rejected) "Relay authentication rejected. Check the pairing on the host." else "Relay unavailable", rejected)
                }
            }
        }
    }

    private fun handleClosed(code: Int) {
        val rejected = code == 1008 && step in setOf(Step.ADMISSION_CHALLENGE, Step.ADMISSION_ACK)
        fail(if (rejected) "Relay authentication rejected. Verify the current Relay and pairing code."
            else "Relay disconnected", rejected)
    }

    private fun sendText(message: JSONObject) {
        val s = message.toString()
        require(s.toByteArray(Charsets.UTF_8).size <= MAX_ADMISSION_TEXT)
        val ws = checkNotNull(socket)
        check(ws.queueSize() + s.length <= 1024 * 1024 && ws.send(s))
    }

    private fun decrypt(bytes: ByteString): JSONObject =
        JSONObject(String(checkNotNull(noise).decrypt(bytes.toByteArray()), Charsets.UTF_8))

    private fun sendBytes(bytes: ByteArray) {
        require(bytes.size <= MAX_FRAME)
        val ws = checkNotNull(socket)
        check(ws.queueSize() + bytes.size <= 1024 * 1024 && ws.send(bytes.toByteString()))
    }

    private fun sendEncrypted(json: JSONObject) {
        val plain = json.toString().toByteArray(Charsets.UTF_8)
        require(plain.size <= MAX_PAYLOAD)
        try { sendBytes(checkNotNull(noise).encrypt(plain)) } finally { plain.fill(0) }
    }

    private fun dispatch(m: JSONObject) {
        when (m.getString("type")) {
            "response" -> {
                val id = m.getString("id")
                val request = pending.remove(id) ?: return
                val error = m.optJSONObject("error")
                if (error != null) {
                    // Only classify known fixed messages; never display upstream SSH paths or secrets.
                    val code = error.optString("code", "remote")
                    val safeCode = if (code == "request_failed" && error.optString("message") == "unsupported method")
                        "unsupported_method" else code
                    request.completeExceptionally(RpcException(safeCode, "Remote operation rejected"))
                } else request.complete(m.optJSONObject("result") ?: JSONObject())
            }
            "event" -> if (m.optString("event") == "snapshot.invalidated" && !_selection.value.machine.remote) invalidateSnapshot()
            "terminal.output" -> {
                val streamId = m.getString("stream_id")
                val s = terminal ?: return
                val data = unb64(m.getString("data"))
                if (!s.receive(streamId, data, m.optInt("width"), m.optInt("height"), m.optBoolean("full"))) {
                    stopTerminal(s, "Output buffer exceeded. Reopen terminal.")
                }
            }
            "terminal.closed" -> terminal?.let { s ->
                s.serverClosed(m.optString("stream_id"))
                if (s.stopped) terminal = null
            }
            "error" -> throw AuthRejected()
            else -> { /* Optional future event; ignore unknown type. */ }
        }
    }

    private fun begin(method: String, params: JSONObject): Pair<String, CompletableDeferred<JSONObject>> {
        check(step == Step.ACTIVE && socket != null && pending.size < 32) { "Not connected or request queue full" }
        val id = (++sequence).toString()
        val deferred = CompletableDeferred<JSONObject>()
        pending[id] = deferred
        try {
            sendEncrypted(JSONObject().put("type", "request").put("id", id).put("method", method).put("params", params))
        } catch (_: Exception) {
            pending.remove(id)
            // Encryption may already have advanced its nonce. Never keep using that transport.
            fail("Unable to send request")
            throw IllegalStateException("Connection closed")
        }
        return id to deferred
    }
    private suspend fun awaitRequest(request: Pair<String, CompletableDeferred<JSONObject>>, timeoutMs: Long = 12_000): JSONObject =
        try { withTimeout(timeoutMs) { request.second.await() } }
        finally { synchronized(this) { pending.remove(request.first) } }

    private class StaleSelection : IllegalStateException("Machine selection changed")

    private fun machineAvailable(machine: HerdrMachine): Boolean =
        !machine.remote || (_directory.value.loaded && _directory.value.shared &&
            _directory.value.machines.any { it.id == machine.id })

    private fun currentPane(pane: Pane): Boolean =
        _selection.value.permits(pane) && machineAvailable(_selection.value.machine)

    private suspend fun rpc(
        method: String,
        params: JSONObject = JSONObject(),
        expectedEpoch: Long? = null,
        expectedSelection: MachineSelection? = null,
        timeoutMs: Long = if (expectedSelection?.machine?.remote == true) 30_000 else 12_000,
    ): JSONObject = awaitRequest(synchronized(this) {
        check(expectedEpoch == null || expectedEpoch == epoch) { "Connection changed" }
        if (expectedSelection != null &&
            (expectedSelection.generation != _selection.value.generation ||
                expectedSelection.machine.id != _selection.value.machine.id ||
                !machineAvailable(expectedSelection.machine))
        ) throw StaleSelection()
        begin(method, params)
    }, timeoutMs)

    /** An explicit UI confirmation is valid only for this authenticated socket and selected machine. */
    @Synchronized
    fun grantControl(pane: Pane): Long? =
        if (step == Step.ACTIVE && currentPane(pane) && !pane.terminalId.isNullOrBlank()) epoch else null

    /** Read-only, bounded fallback using only the selected server's Herdr API. */
    suspend fun readPaneText(pane: Pane): String {
        val (expected, machine) = synchronized(this) {
            if (!currentPane(pane)) throw StaleSelection()
            epoch to _selection.value
        }
        suspend fun read(lines: Int): String {
            val params = JSONObject().put("pane_id", pane.id).put("source", "recent").put("lines", lines)
                .routeTo(pane.machineId)
            pane.terminalId?.let { params.put("terminal_id", it) }
            val result = rpc("pane.read", params, expected, machine)
            synchronized(this) {
                if (expected != epoch || !currentPane(pane)) throw StaleSelection()
            }
            return (result.optJSONObject("read") ?: result).getString("text")
        }
        return try { read(60) } catch (e: RpcException) {
            if (e.code != "too_large") throw e
            read(20)
        }
    }

    @Synchronized
    fun refreshMachines() {
        if (step != Step.ACTIVE || directoryJob?.isActive == true || _directory.value.legacy) return
        val expected = epoch
        directoryJob = scope.launch {
            val discovered = try {
                MachineDirectory.from(rpc("machines.list", expectedEpoch = expected))
            } catch (e: RpcException) {
                if (e.code == "unsupported_method") MachineDirectory(loaded = true, legacy = true)
                else MachineDirectory(loaded = true, warning = "Saved machines unavailable on Host")
            } catch (_: TimeoutCancellationException) {
                MachineDirectory(loaded = true, warning = "Saved machines request timed out")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { MachineDirectory(loaded = true, warning = "Saved machines unavailable on Host") }
            synchronized(this@RelayConnection) {
                if (expected == epoch && step == Step.ACTIVE) {
                    directoryJob = null
                    val wasAvailable = machineAvailable(_selection.value.machine)
                    _directory.value = discovered
                    val selected = _selection.value
                    val listed = discovered.machines.firstOrNull { it.id == selected.machine.id }
                    if (selected.machine.remote && listed == null) {
                        if (wasAvailable) changeSelection(selected.machine)
                        _snapshot.value = emptySnapshot(error = "Machine is no longer shared or available. Select another machine.")
                    } else if (listed != null && selected.machine.remote) {
                        if (listed.label != selected.machine.label) _selection.value = selected.copy(machine = listed)
                        if (!wasAvailable) invalidateSnapshot()
                    }
                }
            }
        }
    }

    private fun emptySnapshot(loading: Boolean = false, error: String? = null): SessionSnapshot {
        val selected = _selection.value
        return SessionSnapshot(machineId = selected.machine.id, generation = selected.generation,
            loading = loading, error = error)
    }

    private fun changeSelection(machine: HerdrMachine) {
        terminal?.let { stopTerminal(it, "Machine switched") }
        _selection.value = MachineSelection(machine, _selection.value.generation + 1)
        dirty = false
        refreshJob?.cancel()
        refreshJob = null
        _snapshot.value = emptySnapshot()
        _state.value = _state.value.copy(snapshotRttMs = null)
    }

    @Synchronized
    fun selectMachine(machineId: String) {
        val selected = _directory.value.machines.firstOrNull { it.id == machineId } ?: return
        if (!machineAvailable(selected)) return
        if (selected.id != _selection.value.machine.id) changeSelection(selected)
        invalidateSnapshot()
    }

    @Synchronized
    fun refresh() = invalidateSnapshot()

    private fun invalidateSnapshot() {
        if (step != Step.ACTIVE) return
        val machine = _selection.value
        if (!machineAvailable(machine.machine)) {
            _snapshot.value = emptySnapshot(loading = !_directory.value.loaded,
                error = if (_directory.value.loaded) "Machine is not shared or unavailable. Select another machine." else null)
            return
        }
        dirty = true
        if (refreshJob?.isActive == true) return
        val expected = epoch
        _snapshot.value = _snapshot.value.copy(loading = true, error = null)
        refreshJob = scope.launch {
            try {
                while (true) {
                    val should = synchronized(this@RelayConnection) {
                        val same = expected == epoch && machine.generation == _selection.value.generation
                        val yes = same && dirty && step == Step.ACTIVE
                        if (same) dirty = false
                        yes
                    }
                    if (!should) break
                    delay(100)
                    val started = System.nanoTime()
                    val result = rpc("snapshot", JSONObject().routeTo(machine.machine.id), expected, machine)
                    val elapsed = (System.nanoTime() - started) / 1_000_000
                    synchronized(this@RelayConnection) {
                        if (expected == epoch && step == Step.ACTIVE &&
                            machine.generation == _selection.value.generation && machineAvailable(machine.machine)) {
                            _snapshot.value = SessionSnapshot.from(result, _selection.value)
                            _state.value = _state.value.copy(snapshotRttMs = elapsed)
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                synchronized(this@RelayConnection) {
                    if (expected == epoch && machine.generation == _selection.value.generation && step == Step.ACTIVE) {
                        _snapshot.value = emptySnapshot(error = if (machine.machine.remote)
                            "Remote machine unavailable. Check its SSH connection and authentication on the Host."
                            else "Local sessions unavailable. Refresh and try again.")
                        _state.value = _state.value.copy(snapshotRttMs = null)
                    }
                }
            } finally {
                synchronized(this@RelayConnection) {
                    if (expected == epoch && machine.generation == _selection.value.generation) {
                        refreshJob = null
                        if (dirty && step == Step.ACTIVE) invalidateSnapshot()
                    }
                }
            }
        }
    }

    @Synchronized
    fun openTerminal(
        pane: Pane, writable: Boolean, cols: Int, rows: Int,
        controlEpoch: Long? = null, discardOutput: Boolean = false,
    ): TerminalSession {
        if (step != Step.ACTIVE || !currentPane(pane)) {
            return TerminalSession(pane, false).apply { close("Machine or connection changed. Return to sessions.") }
        }
        if (writable && (pane.terminalId.isNullOrBlank() || controlEpoch != epoch)) {
            return TerminalSession(pane, false).apply { close("Control requires a new confirmation.") }
        }
        val previous = terminal
        previous?.close("Detached")
        val next = TerminalSession(pane, writable, discardOutput)
        terminal = next
        val expected = epoch
        val machine = _selection.value
        val timeout = if (pane.machineId == LOCAL_MACHINE_ID) 12_000L else 30_000L
        scope.launch {
            terminalMutex.withLock {
                try {
                    previous?.claimClose()?.let {
                        if (!closeOrDisconnect(it, expected, if (previous.pane.machineId == LOCAL_MACHINE_ID) 12_000 else 30_000)) {
                            next.close("Previous terminal release unconfirmed. Reconnect and try again.")
                            return@withLock
                        }
                    }
                    if (next.stopped) return@withLock
                    val params = JSONObject().put("pane_id", pane.id)
                        .put("mode", if (writable) "control" else "observe")
                        .put("cols", cols.coerceIn(20, 300)).put("rows", rows.coerceIn(5, 120))
                        .routeTo(pane.machineId)
                    pane.terminalId?.let { params.put("terminal_id", it) }
                    val result = rpc("terminal.open", params, expected, machine)
                    val id = result.getString("stream_id")
                    require(id.length in 1..128)
                    if (!next.bind(id)) closeOrDisconnect(id, expected, timeout)
                } catch (_: StaleSelection) {
                    next.close("Machine changed. Return to sessions.")
                } catch (_: RpcException) {
                    next.close(if (pane.machineId == LOCAL_MACHINE_ID) "Terminal could not be opened. Refresh and try again."
                        else "Remote terminal unavailable. Check SSH authentication on the Host.")
                } catch (_: Exception) {
                    next.close("Terminal operation was not confirmed. Reconnect and try again.")
                    synchronized(this@RelayConnection) { if (expected == epoch && step == Step.ACTIVE) fail("Terminal operation unconfirmed") }
                }
            }
        }
        return next
    }

    // Must run under terminalMutex. If the close cannot be confirmed, end
    // the authenticated connection so the host releases all of its streams.
    private suspend fun closeOrDisconnect(id: String, expected: Long, timeoutMs: Long): Boolean {
        return try {
            rpc("terminal.close", JSONObject().put("stream_id", id), expected, timeoutMs = timeoutMs)
            true
        } catch (_: Exception) {
            synchronized(this) { if (expected == epoch && step == Step.ACTIVE) fail("Terminal release unconfirmed") }
            false
        }
    }

    @Synchronized
    fun stopTerminal(s: TerminalSession, message: String = "Detached") {
        s.close(message)
        if (terminal === s) terminal = null
        val id = s.claimClose() ?: return
        val expected = epoch
        scope.launch {
            terminalMutex.withLock {
                closeOrDisconnect(id, expected, if (s.pane.machineId == LOCAL_MACHINE_ID) 12_000 else 30_000)
            }
        }
    }

    @Synchronized
    fun input(s: TerminalSession, data: ByteArray) {
        val id = s.streamId ?: return
        if (s !== terminal || s.stopped || !s.writable || data.isEmpty() || !currentPane(s.pane)) return
        if (data.size > 4096) { s.report("Input not sent: maximum is 4096 bytes."); return }
        terminalRequest(s, "terminal.input", JSONObject().put("stream_id", id).put("data", b64(data)))
    }

    @Synchronized
    fun resize(s: TerminalSession, cols: Int, rows: Int) {
        val id = s.streamId ?: return
        if (s !== terminal || s.stopped || !s.writable || !currentPane(s.pane)) return
        terminalRequest(s, "terminal.resize", JSONObject().put("stream_id", id)
            .put("cols", cols.coerceIn(20, 300)).put("rows", rows.coerceIn(5, 120)))
    }

    private fun terminalRequest(s: TerminalSession, method: String, params: JSONObject) {
        val request = try { begin(method, params) } catch (_: Exception) { s.report("Input not sent"); return }
        scope.launch {
            try { awaitRequest(request, if (s.pane.machineId == LOCAL_MACHINE_ID) 12_000 else 30_000) }
            catch (_: Exception) { s.report("Operation not confirmed. Check the terminal before retrying.") }
            // Never replay requests automatically.
        }
    }

    private fun teardown(message: String) {
        epoch++
        authTimeout?.cancel()
        authTimeout = null
        val ws = socket
        socket = null
        ws?.cancel()
        noise?.close()
        noise = null
        clientNonce = null
        step = Step.ADMISSION_CHALLENGE
        pending.values.forEach { it.completeExceptionally(IllegalStateException("Disconnected")) }
        pending.clear()
        terminal?.close(message)
        terminal = null
        dirty = false
        refreshJob?.cancel()
        refreshJob = null
        directoryJob?.cancel()
        directoryJob = null
        _snapshot.value = _snapshot.value.copy(loading = false)
    }

    private fun fail(message: String, block: Boolean = false) {
        teardown(message)
        permanentBlock = block
        _state.value = LinkState(if (block) LinkPhase.BLOCKED else LinkPhase.OFFLINE, message)
        retry?.cancel()
        retry = null
        if (!running || block) return
        val interval = backoff * 1000 + Random.nextLong(250)
        backoff = (backoff * 2).coerceAtMost(30)
        retry = scope.launch {
            delay(interval)
            synchronized(this@RelayConnection) {
                retry = null
                connect()
            }
        }
    }

    @Synchronized
    override fun close() {
        pause()
        scope.cancel()
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .pingInterval(15, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }
}
