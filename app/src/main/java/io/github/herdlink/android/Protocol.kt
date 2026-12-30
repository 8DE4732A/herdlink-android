package io.github.herdlink.android

import com.southernstorm.noise.protocol.CipherStatePair
import com.southernstorm.noise.protocol.HandshakeState
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.Base64

internal const val MAX_FRAME = 65_535
internal const val MAX_PAYLOAD = MAX_FRAME - 16
internal const val PROTOCOL = "Noise_XX_25519_ChaChaPoly_SHA256"
internal fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
internal fun unb64(s: String): ByteArray = Base64.getDecoder().decode(s)

internal class PairingException(message: String = "Invalid pairing link") : Exception(message)
internal class PinMismatch : Exception("Host identity changed; connection refused")
internal class AuthRejected : Exception("Device authentication failed. Pair again on the host.")
internal class RpcException(val code: String, message: String) : Exception(message)

internal data class HostProfile(
    val hostId: String,
    val hostName: String,
    val relayUrl: String,
    val hostKey: String,
    val relayToken: String,
    val privateKey: String,
    val pairingToken: String? = null,
) {
    override fun toString(): String = "HostProfile(${hostName.take(80)}, credentials redacted)"
    fun encode(includePairing: Boolean = false) = JSONObject()
        .put("host_id", hostId).put("host_name", hostName).put("relay_url", relayUrl)
        .put("host_key", hostKey).put("relay_token", relayToken).put("private_key", privateKey)
        .apply { if (includePairing) pairingToken?.let { put("pair_token", it) } }

    val cleartextRelay: Boolean get() = URI(relayUrl).scheme == "ws"
    fun socketUrl(): String {
        val origin = validateRelay(relayUrl)
        val httpScheme = if (cleartextRelay) "http" else "https"
        val wsScheme = if (cleartextRelay) "ws" else "wss"
        return ("$httpScheme://" + URI(origin).rawAuthority).toHttpUrl()
            .newBuilder().addPathSegments("v1/client").addQueryParameter("host_id", hostId).build().toString()
            .replaceFirst("$httpScheme://", "$wsScheme://")
    }

    companion object {
        private val idPattern = Regex("[0-9a-f]{32}")
        internal fun validateRelay(url: String): String {
            val u = try { URI(url) } catch (_: Exception) { throw PairingException() }
            if (u.scheme !in setOf("ws", "wss") || u.host == null || u.rawUserInfo != null ||
                u.rawQuery != null || u.rawFragment != null ||
                (u.rawPath != "" && u.rawPath != "/") ||
                u.port == 0 || u.port > 65535
            ) throw PairingException("Relay must be a ws:// or wss:// origin")
            // Validate host syntax without changing the explicitly selected scheme.
            val httpScheme = if (u.scheme == "ws") "http" else "https"
            try { ("$httpScheme://" + u.rawAuthority).toHttpUrl() } catch (_: Exception) { throw PairingException() }
            return u.scheme + "://" + u.rawAuthority
        }
        private fun checked(j: JSONObject, priv: String, token: String?): HostProfile {
            val id = j.getString("host_id")
            val name = j.getString("host_name")
            val key = j.getString("host_key")
            val admission = j.getString("relay_token")
            if (!idPattern.matches(id) ||
                name.isBlank() || name.length > 128 || name.any(Char::isISOControl) ||
                unb64(key).size != 32 ||
                admission.length !in 32..256 || admission.any { it.code !in 33..126 } ||
                unb64(priv).size != 32 ||
                (token != null && (token.length !in 16..512 || token.any { it.code !in 33..126 }))
            ) throw PairingException()
            return HostProfile(id, name, validateRelay(j.getString("relay_url")), key, admission, priv, token)
        }
        fun parse(link: String): HostProfile {
            if (link.length > 8192) throw PairingException()
            try {
                val uri = URI(link.trim())
                if (uri.scheme != "herdlink" || uri.rawAuthority != "pair" ||
                    !uri.rawPath.isNullOrEmpty() || uri.rawFragment != null ||
                    !uri.rawQuery.orEmpty().matches(Regex("data=[A-Za-z0-9_-]+"))
                ) throw PairingException()
                val data = Base64.getUrlDecoder().decode(uri.rawQuery.substring(5))
                val j = JSONObject(String(data, Charsets.UTF_8))
                if (j.getInt("v") != 1) throw PairingException("Unsupported pairing version")
                val key = NoiseInitiator.newPrivateKey()
                return try { checked(j, b64(key), j.getString("pair_token")) } finally { key.fill(0) }
            } catch (e: PairingException) {
                throw e
            } catch (_: Exception) {
                throw PairingException()
            }
        }
        fun decode(j: JSONObject): HostProfile = checked(j, j.getString("private_key"), null)
    }
}

/** Delegates all cryptography and nonce management to Signal's Noise-Java fork. */
internal class NoiseInitiator(privateKey: ByteArray, private val hostKey: ByteArray) : AutoCloseable {
    private var handshake: HandshakeState? = HandshakeState(PROTOCOL, HandshakeState.INITIATOR).apply {
        require(privateKey.size == 32 && hostKey.size == 32)
        localKeyPair.setPrivateKey(privateKey, 0)
        start()
    }
    private var pair: CipherStatePair? = null
    private fun writeHandshake(h: HandshakeState): ByteArray {
        val out = ByteArray(256)
        val len = h.writeMessage(out, 0, null, 0, 0)
        return out.copyOf(len)
    }
    fun first(): ByteArray = writeHandshake(checkNotNull(handshake))
    fun complete(second: ByteArray): ByteArray {
        val h = checkNotNull(handshake)
        require(second.size == 96) { "Unexpected handshake frame" }
        val payload = ByteArray(1)
        require(h.readMessage(second, 0, second.size, payload, 0) == 0)
        val remote = ByteArray(32)
        h.remotePublicKey.getPublicKey(remote, 0)
        // Crucially, compare the responder's static key before producing message 3.
        if (!MessageDigest.isEqual(remote, hostKey)) {
            close()
            throw PinMismatch()
        }
        val third = writeHandshake(h)
        pair = h.split()
        h.destroy()
        handshake = null
        return third
    }
    fun encrypt(data: ByteArray): ByteArray {
        require(data.size <= MAX_PAYLOAD)
        val sender = checkNotNull(pair).sender
        val out = ByteArray(data.size + sender.macLength)
        return out.copyOf(sender.encryptWithAd(null, data, 0, out, 0, data.size))
    }
    fun decrypt(frame: ByteArray): ByteArray {
        require(frame.size in 16..MAX_FRAME)
        val receiver = checkNotNull(pair).receiver
        val out = ByteArray(frame.size - receiver.macLength)
        return out.copyOf(receiver.decryptWithAd(null, frame, 0, out, 0, frame.size))
    }
    override fun close() {
        handshake?.destroy()
        handshake = null
        pair?.destroy()
        pair = null
    }
    companion object {
        fun newPrivateKey(): ByteArray {
            val h = HandshakeState(PROTOCOL, HandshakeState.INITIATOR)
            return try {
                h.localKeyPair.generateKeyPair()
                ByteArray(32).also { h.localKeyPair.getPrivateKey(it, 0) }
            } finally { h.destroy() }
        }
    }
}

internal const val LOCAL_MACHINE_ID = "local"

internal data class HerdrMachine(val id: String, val label: String, val kind: String) {
    val remote: Boolean get() = id != LOCAL_MACHINE_ID
    companion object {
        val LOCAL = HerdrMachine(LOCAL_MACHINE_ID, "Local", "local")
    }
}

internal data class MachineDirectory(
    val machines: List<HerdrMachine> = listOf(HerdrMachine.LOCAL),
    val shared: Boolean = false,
    val loaded: Boolean = false,
    val legacy: Boolean = false,
    val warning: String? = null,
) {
    companion object {
        private val remoteId = Regex("[0-9a-f]{32}")
        fun from(result: JSONObject): MachineDirectory {
            val shared = result.optBoolean("shared", false)
            val remote = if (shared) result.objects("machines").mapNotNull { item ->
                val id = item.optString("id")
                val label = item.optString("label")
                if (!remoteId.matches(id) || item.optString("kind") != "remote" ||
                    !item.optBoolean("enabled", false) || label.isBlank() ||
                    label.length > 128 || label.any(Char::isISOControl)
                ) null else HerdrMachine(id, label, "remote")
            }.distinctBy(HerdrMachine::id).take(128) else emptyList()
            val warning = if (result.optString("warning").isNotBlank()) "Saved machines unavailable on Host" else null
            return MachineDirectory(listOf(HerdrMachine.LOCAL) + remote, shared, true, warning = warning)
        }
    }
}

internal data class MachineSelection(val machine: HerdrMachine = HerdrMachine.LOCAL, val generation: Long = 0) {
    fun permits(pane: Pane): Boolean = pane.machineId == machine.id && pane.generation == generation
}

/** Local operations omit the routing field for compatibility with older Hosts. */
internal fun JSONObject.routeTo(machineId: String): JSONObject = apply {
    require(machineId == LOCAL_MACHINE_ID || machineId.matches(Regex("[0-9a-f]{32}")))
    if (machineId != LOCAL_MACHINE_ID) put("machine_id", machineId)
}

internal data class Pane(
    val id: String,
    val terminalId: String?,
    val title: String,
    val workspace: String,
    val status: String,
    val agent: String?,
    val machineId: String = LOCAL_MACHINE_ID,
    val generation: Long = 0,
)
internal data class SessionSnapshot(
    val panes: List<Pane> = emptyList(),
    val loaded: Boolean = false,
    val machineId: String = LOCAL_MACHINE_ID,
    val generation: Long = 0,
    val loading: Boolean = false,
    val error: String? = null,
) {
    companion object {
        fun from(result: JSONObject, selection: MachineSelection = MachineSelection()): SessionSnapshot {
            val snap = result.optJSONObject("snapshot") ?: result
            val names = mutableMapOf<String, String>()
            val tabs = mutableMapOf<String, String>()
            val agents = mutableMapOf<String, JSONObject>()
            snap.objects("workspaces").forEach { names[it.optString("workspace_id")] = it.optString("label", "Workspace") }
            snap.objects("tabs").forEach { tabs[it.optString("tab_id")] = it.optString("label", "") }
            snap.objects("agents").forEach { agents[it.optString("pane_id")] = it }
            val panes = snap.objects("panes").mapNotNull { p ->
                val id = p.optString("pane_id").takeIf(String::isNotBlank) ?: return@mapNotNull null
                val a = agents[id]
                val w = names[p.optString("workspace_id")] ?: p.optString("workspace_id", "Workspace")
                val title = listOf(a?.optString("title"), p.optString("title"), p.optString("label"),
                    a?.optString("display_agent"), a?.optString("name"), p.optString("display_agent"),
                    tabs[p.optString("tab_id")], id).first { !it.isNullOrBlank() && it != "null" }!!
                val agent = listOf(a?.optString("display_agent"), a?.optString("agent"), a?.optString("name"),
                    p.optString("display_agent"), p.optString("agent")).firstOrNull { !it.isNullOrBlank() && it != "null" }
                Pane(id, p.optString("terminal_id").takeIf { it.isNotBlank() && it != "null" }, title, w, a?.optString("agent_status", p.optString("agent_status", "unknown"))
                    ?: p.optString("agent_status", "unknown"), agent, selection.machine.id, selection.generation)
            }.distinctBy(Pane::id).sortedWith(compareBy<Pane> {
                when (it.status) { "blocked" -> 0; "working" -> 1; "done" -> 2; else -> 3 }
            }.thenBy { it.workspace }.thenBy { it.title })
            return SessionSnapshot(panes, true, selection.machine.id, selection.generation)
        }
    }
}
internal fun JSONObject.objects(key: String): List<JSONObject> = optJSONArray(key)?.let { a ->
    (0 until a.length().coerceAtMost(2_000)).mapNotNull { a.optJSONObject(it) }
} ?: emptyList()
