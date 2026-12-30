package io.github.herdlink.android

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

internal class TerminalSession(val pane: Pane, val writable: Boolean) {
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
    fun bind(id: String) {
        if (stopped) return
        streamId = id
        if (id in earlyClosed) {
            closeClaimed = true
            close("Terminal detached")
            return
        }
        earlyClosed.clear()
        val iterator = chunks.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.streamId != id) { bytes -= entry.frame.data.size; iterator.remove() }
        }
        _status.value = if (writable) "Control" else "Read only"
    }
    @Synchronized
    fun receive(id: String, data: ByteArray, width: Int = 0, height: Int = 0, full: Boolean = false): Boolean {
        if (stopped || (streamId != null && streamId != id)) return true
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
                        invalidateSnapshot()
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
                if (error != null) request.completeExceptionally(RpcException(error.optString("code", "remote"), "Remote operation rejected"))
                else request.complete(m.optJSONObject("result") ?: JSONObject())
            }
            "event" -> if (m.optString("event") == "snapshot.invalidated") invalidateSnapshot()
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
    private suspend fun awaitRequest(request: Pair<String, CompletableDeferred<JSONObject>>): JSONObject =
        try { withTimeout(12_000) { request.second.await() } }
        finally { synchronized(this) { pending.remove(request.first) } }

    private suspend fun rpc(method: String, params: JSONObject = JSONObject(), expectedEpoch: Long? = null): JSONObject =
        awaitRequest(synchronized(this) {
            check(expectedEpoch == null || expectedEpoch == epoch) { "Connection changed" }
            begin(method, params)
        })

    /** Read-only, bounded fallback using the existing Herdr API, independent of ANSI/WebView. */
    suspend fun readPaneText(pane: Pane): String {
        suspend fun read(lines: Int): String {
            val params = JSONObject().put("pane_id", pane.id).put("source", "recent").put("lines", lines)
            pane.terminalId?.let { params.put("terminal_id", it) }
            val result = rpc("pane.read", params)
            return (result.optJSONObject("read") ?: result).getString("text")
        }
        return try { read(60) } catch (e: RpcException) {
            if (e.code != "too_large") throw e
            read(20)
        }
    }

    @Synchronized
    fun refresh() = invalidateSnapshot()

    private fun invalidateSnapshot() {
        dirty = true
        if (step != Step.ACTIVE || refreshJob?.isActive == true) return
        val expected = epoch
        refreshJob = scope.launch {
            try {
                while (true) {
                    val should = synchronized(this@RelayConnection) {
                        val yes = expected == epoch && dirty && step == Step.ACTIVE
                        if (expected == epoch) dirty = false
                        yes
                    }
                    if (!should) break
                    delay(100)
                    val started = System.nanoTime()
                    val result = rpc("snapshot", expectedEpoch = expected)
                    val elapsed = (System.nanoTime() - started) / 1_000_000
                    synchronized(this@RelayConnection) {
                        if (expected == epoch && step == Step.ACTIVE) {
                            _snapshot.value = SessionSnapshot.from(result)
                            _state.value = _state.value.copy(snapshotRttMs = elapsed)
                        }
                    }
                }
            } catch (_: Exception) {
                // Reconnect or a later event can retry this read-only request.
            } finally {
                synchronized(this@RelayConnection) {
                    if (expected == epoch) {
                        refreshJob = null
                        if (dirty && step == Step.ACTIVE) invalidateSnapshot()
                    }
                }
            }
        }
    }

    @Synchronized
    fun openTerminal(pane: Pane, writable: Boolean, cols: Int, rows: Int): TerminalSession {
        if (writable && pane.terminalId.isNullOrBlank()) {
            return TerminalSession(pane, false).apply { close("Refresh sessions before taking control.") }
        }
        val previous = terminal
        previous?.close("Detached")
        val next = TerminalSession(pane, writable)
        terminal = next
        val expected = epoch
        scope.launch {
            terminalMutex.withLock {
                try {
                    previous?.claimClose()?.let { rpc("terminal.close", JSONObject().put("stream_id", it), expected) }
                    if (next.stopped) return@withLock
                    val params = JSONObject().put("pane_id", pane.id)
                        .put("mode", if (writable) "control" else "observe")
                        .put("cols", cols.coerceIn(20, 300)).put("rows", rows.coerceIn(5, 120))
                    pane.terminalId?.let { params.put("terminal_id", it) }
                    val result = rpc("terminal.open", params, expected)
                    val id = result.getString("stream_id")
                    require(id.length in 1..128)
                    if (next.stopped) rpc("terminal.close", JSONObject().put("stream_id", id), expected)
                    else next.bind(id)
                } catch (_: RpcException) {
                    next.close("Terminal could not be opened. Refresh and try again.")
                } catch (_: Exception) {
                    next.close("Terminal operation was not confirmed. Reconnect and try again.")
                    synchronized(this@RelayConnection) { if (expected == epoch && step == Step.ACTIVE) fail("Terminal operation unconfirmed") }
                }
            }
        }
        return next
    }

    @Synchronized
    fun stopTerminal(s: TerminalSession, message: String = "Detached") {
        s.close(message)
        if (terminal === s) terminal = null
        val id = s.claimClose() ?: return
        val expected = epoch
        scope.launch {
            terminalMutex.withLock {
                try { rpc("terminal.close", JSONObject().put("stream_id", id), expected) }
                catch (_: Exception) {
                    // Drop the socket rather than risk leaving a remote control stream behind.
                    synchronized(this@RelayConnection) { if (expected == epoch && step == Step.ACTIVE) fail("Terminal detached") }
                }
            }
        }
    }

    @Synchronized
    fun input(s: TerminalSession, data: ByteArray) {
        val id = s.streamId ?: return
        if (s !== terminal || s.stopped || !s.writable || data.isEmpty()) return
        if (data.size > 4096) { s.report("Input not sent: maximum is 4096 bytes."); return }
        terminalRequest(s, "terminal.input", JSONObject().put("stream_id", id).put("data", b64(data)))
    }

    @Synchronized
    fun resize(s: TerminalSession, cols: Int, rows: Int) {
        val id = s.streamId ?: return
        if (s !== terminal || s.stopped || !s.writable) return
        terminalRequest(s, "terminal.resize", JSONObject().put("stream_id", id)
            .put("cols", cols.coerceIn(20, 300)).put("rows", rows.coerceIn(5, 120)))
    }

    private fun terminalRequest(s: TerminalSession, method: String, params: JSONObject) {
        val request = try { begin(method, params) } catch (_: Exception) { s.report("Input not sent"); return }
        scope.launch {
            try { awaitRequest(request) }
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
