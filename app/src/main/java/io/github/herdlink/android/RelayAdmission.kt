package io.github.herdlink.android

import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal const val MAX_ADMISSION_TEXT = 1024

internal class RelayAuthRejected : Exception("Relay authentication failed")

/**
 * v2 mutually authenticated relay admission. This is independent of the Noise
 * handshake with the pinned Herdr Host; only proofs and fresh public nonces go
 * over the relay transport, never the admission secret.
 */
internal object RelayAdmission {
    private val hex64 = Regex("[0-9a-f]{64}")
    private val hex32 = Regex("[0-9a-f]{32}")
    fun nonce(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.toLowerHex()

    fun parse(text: String, expectedType: String, keys: Set<String>): JSONObject {
        if (text.length > MAX_ADMISSION_TEXT ||
            text.toByteArray(Charsets.UTF_8).size > MAX_ADMISSION_TEXT
        ) throw RelayAuthRejected()
        return try {
            val tokener = JSONTokener(text)
            val m = tokener.nextValue() as? JSONObject ?: throw RelayAuthRejected()
            if (tokener.nextClean() != '\u0000' || m.keys().asSequence().toSet() != keys || m.get("type") !is String ||
                m.getString("type") != expectedType
            ) throw RelayAuthRejected()
            m
        } catch (_: Exception) {
            throw RelayAuthRejected()
        }
    }

    private fun ByteArray.toLowerHex(): String {
        val digits = "0123456789abcdef"
        return buildString(size * 2) {
            for (b in this@toLowerHex) {
                val v = b.toInt() and 255
                append(digits[v ushr 4])
                append(digits[v and 15])
            }
        }
    }

    fun proof(
        token: String,
        role: String,
        endpoint: String,
        hostId: String,
        connectionId: String,
        clientNonce: String,
        serverNonce: String,
    ): String {
        require(role == "server" || role == "client")
        require(endpoint in setOf("/v1/host", "/v1/client", "/v1/data"))
        require(hex32.matches(hostId))
        require(if (endpoint == "/v1/data") hex32.matches(connectionId) else connectionId.isEmpty())
        require(hex64.matches(clientNonce) && hex64.matches(serverNonce))
        require(token.length in 32..256 && token.all { it.code in 33..126 })
        val key = token.toByteArray(Charsets.UTF_8)
        return try {
            val message = listOf("herdlink-relay-auth-v2", role, endpoint, hostId, connectionId,
                clientNonce, serverNonce).joinToString("\n").toByteArray(Charsets.UTF_8)
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            mac.doFinal(message).toLowerHex()
        } finally { key.fill(0) }
    }

    fun hello(clientNonce: String): JSONObject {
        require(hex64.matches(clientNonce))
        return JSONObject().put("type", "relay.hello").put("client_nonce", clientNonce)
    }

    fun responseToChallenge(text: String, profile: HostProfile, clientNonce: String): JSONObject {
        val m = parse(text, "relay.challenge", setOf("type", "server_nonce", "proof"))
        if (m.get("server_nonce") !is String || m.get("proof") !is String) throw RelayAuthRejected()
        val serverNonce = m.getString("server_nonce")
        val serverProof = m.getString("proof")
        if (!hex64.matches(serverNonce) || !hex64.matches(serverProof) || serverNonce == clientNonce) {
            throw RelayAuthRejected()
        }
        val expected = proof(profile.relayToken, "server", "/v1/client", profile.hostId, "", clientNonce, serverNonce)
        // Both hex strings are exactly 64 ASCII bytes. Use constant-time comparison.
        if (!MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII), serverProof.toByteArray(Charsets.US_ASCII))) {
            throw RelayAuthRejected()
        }
        return JSONObject().put("type", "relay.proof").put("proof",
            proof(profile.relayToken, "client", "/v1/client", profile.hostId, "", clientNonce, serverNonce))
    }

    fun requireAck(text: String) {
        parse(text, "relay.auth.ok", setOf("type"))
    }
}
