package io.github.herdlink.android

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue

/**
 * Opt-in cross-language test. The companion Go repository's TestInteropServer
 * writes an ephemeral TLS certificate and fresh pairing data and serves a synthetic Herdr.
 * Production always uses platform trust, never this fixture certificate.
 */
class GoInteropTest {
    @Test fun actualGoHostRelayInterop() = runBlocking<Unit> {
        val directory = System.getenv("HERDLINK_INTEROP_DIR")
        assumeTrue(!directory.isNullOrBlank())
        val dir = File(directory!!)
        val pair = File(dir, "pair.json")
        val certFile = File(dir, "cert.pem")
        val directWs = System.getenv("HERDLINK_INTEROP_WS") == "1"
        withTimeout(30_000) { while (!pair.exists() || (!directWs && !certFile.exists())) delay(100) }
        val raw = pair.readText().trim()
        val link = if (raw.startsWith("herdlink://")) raw else "herdlink://pair?data=" +
            Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray())
        val profile = HostProfile.parse(link)
        assertEquals(directWs, profile.cleartextRelay)
        val builder = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        if (!directWs) {
            val cert = certFile.inputStream().use {
                CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
            }
            val certificates = HandshakeCertificates.Builder().addTrustedCertificate(cert).build()
            builder.sslSocketFactory(certificates.sslSocketFactory(), certificates.trustManager)
        }
        val client = builder.build()
        // Fixture-only preflight distinguishes loopback/TLS problems from admission and Noise.
        val httpUrl = if (directWs) profile.relayUrl.replaceFirst("ws://", "http://")
            else profile.relayUrl.replaceFirst("wss://", "https://")
        client.newCall(okhttp3.Request.Builder().url(httpUrl + "/health").build())
            .execute().use { check(it.isSuccessful) { "Fixture health failed: HTTP " + it.code } }
        println("Interop: ${if (directWs) "WS" else "WSS"} connection reached fixture")
        val saved = LinkedBlockingQueue<HostProfile>()
        val connection = RelayConnection(profile, client, { saved.add(it) }, "Interop Android")
        suspend fun expect(session: TerminalSession, marker: String) {
            var received = ""
            withTimeout(10_000) {
                while (!received.contains(marker)) {
                    session.drain()?.let { received += String(it, Charsets.UTF_8) }
                    delay(30)
                }
            }
        }
        try {
            connection.start()
            try {
                withTimeout(12_000) { while (!connection.snapshot.value.loaded) delay(30) }
            } catch (e: Exception) {
                throw AssertionError("Initial snapshot timeout: " + connection.state.value, e)
            }
            println("Interop: authenticated and snapshot loaded")
            assertEquals(LinkPhase.ONLINE, connection.state.value.phase)
            assertNull(saved.take().pairingToken)
            val pane = connection.snapshot.value.panes.single()
            assertEquals("term_abc", pane.terminalId)
            val observer = connection.openTerminal(pane, false, 60, 20)
            expect(observer, "Hello")
            println("Interop: observe received ANSI frame")
            val controller = connection.openTerminal(pane, true, 60, 20)
            expect(controller, "Hello")
            connection.input(controller, "herdlink-interop\r".toByteArray())
            expect(controller, "input ok")
            println("Interop: controlled synthetic terminal")
            connection.stopTerminal(controller)
            // Reconnect with the existing device identity, without one-time pairing token.
            connection.pause()
            connection.start()
            try {
                withTimeout(12_000) { while (connection.state.value.phase != LinkPhase.ONLINE || connection.state.value.snapshotRttMs == null) delay(30) }
            } catch (e: Exception) {
                throw AssertionError("Reconnect timeout: " + connection.state.value, e)
            }
            println("Interop: reauthenticated without pairing token")
        } finally {
            connection.close()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            File(dir, "done").writeText("done")
        }
    }
}
