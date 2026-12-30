package io.github.herdlink.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : ComponentActivity() {
    private val model: FleetModel by viewModels()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xFFB6E5C5), onPrimary = Color(0xFF123B2B),
                background = Color(0xFF101817), surface = Color(0xFF172321),
                onSurface = Color(0xFFE0E8E0), error = Color(0xFFFFB4AB)
            )) {
                Surface(modifier = Modifier.fillMaxSize()) { App(model) }
            }
        }
    }

    override fun onStart() { super.onStart(); model.onForeground() }
    override fun onStop() { model.onBackground(); super.onStop() }
}

@Composable
private fun App(model: FleetModel) {
    val connections by model.connections.collectAsStateWithLifecycle()
    val error by model.error.collectAsStateWithLifecycle()
    val pendingCleartext by model.pendingCleartext.collectAsStateWithLifecycle()
    var selected by remember { mutableStateOf<RelayConnection?>(null) }
    var pane by remember { mutableStateOf<Pane?>(null) }
    var pairDialog by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<RelayConnection?>(null) }
    val qr = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { model.pair(it) }
    }

    BackHandler(enabled = pane != null || selected != null) {
        if (pane != null) pane = null else selected = null
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        val c = selected
        val p = pane
        when {
            c != null && p != null -> TerminalScreen(c, p) { pane = null }
            c != null -> MachineScreen(c, onBack = { selected = null }, onPane = { pane = it })
            else -> {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("HerdLink", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                        Text("Your Herdr sessions", color = MaterialTheme.colorScheme.primary)
                    }
                    Button(onClick = { pairDialog = true }) { Text("Pair host") }
                }
                if (connections.isEmpty()) {
                    Card(Modifier.fillMaxWidth().padding(16.dp)) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("No machines yet", style = MaterialTheme.typography.titleLarge)
                            Text("In Herdr, open the HerdLink pairing action. Scan its one-time QR code or paste the pairing link.")
                            Button(onClick = { pairDialog = true }) { Text("Connect") }
                        }
                    }
                } else {
                    LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(connections, key = { it.profile.hostId }) { connection ->
                            MachineCard(connection, onOpen = { selected = connection }, onRemove = { remove = connection })
                        }
                    }
                }
            }
        }
    }

    if (pairDialog) {
        var link by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pairDialog = false },
            title = { Text("Pair a Herdr host") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Use a fresh pairing code from the computer you trust.")
                    OutlinedButton(onClick = {
                        pairDialog = false
                        qr.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            .setPrompt("Scan the HerdLink host pairing code").setBeepEnabled(false))
                    }, modifier = Modifier.fillMaxWidth()) { Text("Scan QR code") }
                    OutlinedTextField(value = link,
                        onValueChange = { if (it.length <= 8192) link = it },
                        label = { Text("Or paste herdlink:// pair link") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 3)
                }
            },
            confirmButton = {
                TextButton(enabled = link.isNotBlank(), onClick = {
                    val ok = model.pair(link)
                    link = ""
                    pairDialog = false
                    if (ok) selected = null
                }) { Text("Connect") }
            },
            dismissButton = { TextButton(onClick = { pairDialog = false }) { Text("Cancel") } }
        )
    }
    pendingCleartext?.let { profile ->
        AlertDialog(
            onDismissRequest = model::cancelCleartextPair,
            title = { Text("Connect over direct WS?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(profile.relayUrl, fontWeight = FontWeight.SemiBold)
                    Text("The relay address, routing metadata and connection timing are visible to the network. Terminal data remains end-to-end encrypted and the relay uses mutual authentication, but network interference and denial of service are possible.")
                    Text("WSS offers better transport protection when you have a TLS certificate.")
                }
            },
            confirmButton = { TextButton(onClick = model::confirmCleartextPair) { Text("Use WS") } },
            dismissButton = { TextButton(onClick = model::cancelCleartextPair) { Text("Cancel") } }
        )
    }
    remove?.let { c ->
        AlertDialog(onDismissRequest = { remove = null },
            title = { Text("Forget ${c.profile.hostName}?") },
            text = { Text("Remove this device's credentials from the phone. To revoke access on the host, use the HerdLink device management command on that computer.") },
            confirmButton = { TextButton(onClick = { model.remove(c); remove = null }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("Cancel") } })
    }
    error?.let {
        AlertDialog(onDismissRequest = model::clearError, title = { Text("HerdLink") },
            text = { Text(it) },
            confirmButton = { TextButton(onClick = model::clearError) { Text("OK") } })
    }
}

private fun statusLabel(phase: LinkPhase) = when (phase) {
    LinkPhase.ONLINE -> "Online"
    LinkPhase.CONNECTING -> "Connecting"
    LinkPhase.OFFLINE -> "Offline"
    LinkPhase.BLOCKED -> "Blocked"
}

@Composable
private fun MachineCard(c: RelayConnection, onOpen: () -> Unit, onRemove: () -> Unit) {
    val state by c.state.collectAsStateWithLifecycle()
    val snapshot by c.snapshot.collectAsStateWithLifecycle()
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, Color(0xFF344743))) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.profile.hostName, modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(statusLabel(state.phase) + (state.snapshotRttMs?.let { " · ${it} ms" } ?: ""),
                    color = if (state.phase == LinkPhase.ONLINE) MaterialTheme.colorScheme.primary
                    else if (state.phase == LinkPhase.BLOCKED) MaterialTheme.colorScheme.error
                    else Color(0xFFB7C2BF))
            }
            if (c.profile.cleartextRelay) {
                Text("Direct WS · metadata visible", style = MaterialTheme.typography.labelMedium,
                    color = Color(0xFFFFCD86))
            }
            if (snapshot.loaded) {
                Text("${snapshot.panes.count { it.status == "blocked" }} waiting · " +
                    "${snapshot.panes.count { it.status == "working" }} working · ${snapshot.panes.size} panes" +
                    if (state.phase != LinkPhase.ONLINE) " (last seen)" else "")
            } else if (state.phase == LinkPhase.ONLINE) Text("Loading sessions…")
            if (state.message.isNotBlank()) Text(state.message, color = Color(0xFFB7C2BF),
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onOpen) { Text("Sessions") }
                TextButton(onClick = onRemove) { Text("Forget") }
                if (state.phase == LinkPhase.OFFLINE) TextButton(onClick = c::reconnect) { Text("Retry") }
            }
        }
    }
}

@Composable
private fun MachineScreen(c: RelayConnection, onBack: () -> Unit, onPane: (Pane) -> Unit) {
    val state by c.state.collectAsStateWithLifecycle()
    val snapshot by c.snapshot.collectAsStateWithLifecycle()
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onBack) { Text("‹ Hosts") }
        Column(Modifier.weight(1f)) {
            Text(c.profile.hostName, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(statusLabel(state.phase) + (state.snapshotRttMs?.let { " · ${it} ms" } ?: ""))
        }
        TextButton(onClick = { if (state.phase == LinkPhase.ONLINE) c.refresh() else c.reconnect() },
            enabled = state.phase != LinkPhase.BLOCKED) { Text("Refresh") }
    }
    HorizontalDivider()
    if (c.profile.cleartextRelay) {
        Text("Direct WS · metadata visible; terminal encrypted",
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            color = Color(0xFFFFCD86), style = MaterialTheme.typography.labelMedium)
    }
    if (state.phase != LinkPhase.ONLINE && state.message.isNotEmpty()) {
        Text(state.message, Modifier.padding(16.dp))
    }
    if (snapshot.loaded && snapshot.panes.isEmpty()) {
        Text("No open Herdr panes", Modifier.padding(24.dp))
    } else if (!snapshot.loaded) {
        Text(if (state.phase == LinkPhase.ONLINE) "Loading sessions…" else "Waiting for machine",
            Modifier.padding(24.dp))
    }
    LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(snapshot.panes, key = { it.id }) { p ->
            Card(onClick = { onPane(p) }, enabled = state.phase == LinkPhase.ONLINE,
                modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.title, style = MaterialTheme.typography.titleMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(p.workspace + (p.agent?.let { " · $it" } ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(p.status.replaceFirstChar { it.uppercase() },
                        color = when (p.status) {
                            "blocked" -> Color(0xFFFFCD86)
                            "working" -> Color(0xFF9DD6FF)
                            "done" -> Color(0xFFB6E5C5)
                            else -> Color(0xFFB7C2BF)
                        }, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun TerminalScreen(connection: RelayConnection, pane: Pane, onBack: () -> Unit) {
    val state by connection.state.collectAsStateWithLifecycle()
    var writable by remember(pane.id) { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var renderVersion by remember { mutableIntStateOf(0) }
    var current by remember(renderVersion) { mutableStateOf<TerminalSession?>(null) }
    var error by remember(renderVersion) { mutableStateOf<String?>(null) }
    var textMode by remember(pane.id) { mutableStateOf(false) }
    var autoFallbackUsed by remember(pane.id) { mutableStateOf(false) }
    var hasVisibleOutput by remember(renderVersion) { mutableStateOf(false) }
    var renderedChunks by remember(renderVersion) { mutableIntStateOf(0) }
    var textSnapshot by remember(pane.id) { mutableStateOf("") }
    var textStatus by remember(pane.id) { mutableStateOf("Loading recent terminal text…") }
    val status = current?.status?.collectAsStateWithLifecycle()?.value ?: "Opening terminal…"
    // A successfully opened ANSI stream may still return a cropped blank frame,
    // or WebView may not draw it. Never leave the user staring at an empty pane.
    LaunchedEffect(renderVersion, status, error, textMode, writable, state.phase) {
        if (!textMode && !writable && !autoFallbackUsed && state.phase == LinkPhase.ONLINE &&
            (status == "Read only" || error != null || current?.stopped == true)) {
            if (error == null && current?.stopped != true) delay(3500)
            if (!hasVisibleOutput || error != null || current?.stopped == true) {
                autoFallbackUsed = true
                textMode = true
            }
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(textMode, state.phase, pane.id, lifecycle) {
        if (textMode && state.phase == LinkPhase.ONLINE) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                textStatus = "Loading recent terminal text…"
                while (true) {
                    try {
                        textSnapshot = connection.readPaneText(pane)
                        textStatus = if (textSnapshot.isBlank()) "No terminal text yet · refreshing" else "Recent text · auto-refresh"
                    } catch (_: TimeoutCancellationException) { textStatus = "Text request timed out · retrying" }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { textStatus = "Text unavailable · retrying" }
                    delay(2000)
                }
            }
        } else if (textMode) {
            textSnapshot = ""
            textStatus = "Waiting for connection"
        } else {
            textSnapshot = ""
        }
    }
    val canInput = writable && current?.stopped == false && current?.streamId != null &&
        state.phase == LinkPhase.ONLINE
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
            Column(Modifier.weight(1f)) {
                Text(pane.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (writable) "Control" else "Read only", color =
                    if (writable) Color(0xFFFFCD86) else MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(enabled = !textMode && state.phase == LinkPhase.ONLINE && (writable || pane.terminalId != null), onClick = {
                if (writable) { writable = false; renderVersion++ }
                else confirm = true
            }) { Text(if (writable) "Release" else "Take control") }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (textMode) textStatus else error ?: if (status == "Read only" || status == "Control") "$status · $renderedChunks chunks" else status, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            TextButton(enabled = !writable, onClick = {
                autoFallbackUsed = true
                if (textMode) { textMode = false; renderVersion++ }
                else textMode = true
            }) { Text(if (textMode) "Live view" else "Text view") }
            if (!textMode && (current?.stopped == true || error != null)) {
                TextButton(enabled = state.phase == LinkPhase.ONLINE, onClick = {
                    // After reconnect, control must always be explicitly requested again.
                    writable = false
                    renderVersion++
                }) { Text("Reopen") }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (textMode) {
                Column(Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState())) {
                    Text("Read only · recent output (not an interactive terminal) · live chunks: $renderedChunks", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary)
                    SelectionContainer {
                        Text(textSnapshot.ifBlank { textStatus }, modifier = Modifier.padding(top = 8.dp),
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp)
                    }
                }
            } else {
                key(renderVersion) {
                    AndroidView(factory = { context ->
                        TerminalView(context, connection, pane, writable,
                            onSession = { current = it }, onDisplay = { renderedChunks++; if (it) hasVisibleOutput = true }, onError = { error = it })
                    }, modifier = Modifier.fillMaxSize(), onRelease = { it.dispose() })
                }
            }
        }
        var text by remember { mutableStateOf("") }
        if (writable) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val keys = listOf("Esc" to "\u001b", "Tab" to "\t", "Ctrl+C" to "\u0003",
                    "↑" to "\u001b[A", "↓" to "\u001b[B", "←" to "\u001b[D", "→" to "\u001b[C",
                    "⌫" to "\u007f", "Enter" to "\r")
                keys.forEach { (label, code) ->
                    OutlinedButton(enabled = canInput, onClick = {
                        current?.let { connection.input(it, code.toByteArray()) }
                    }) { Text(label) }
                }
            }
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(value = text, onValueChange = { if (it.toByteArray().size <= 4095) text = it },
                    modifier = Modifier.weight(1f), label = { Text("Type into terminal") }, maxLines = 3,
                    enabled = canInput)
                Spacer(Modifier.width(8.dp))
                Button(enabled = canInput && text.isNotEmpty(), onClick = {
                    current?.let { connection.input(it, (text + "\r").toByteArray()) }
                    text = ""
                }) { Text("Send ↵") }
            }
        }
    }
    if (confirm) {
        AlertDialog(onDismissRequest = { confirm = false },
            title = { Text("Take terminal control?") },
            text = { Text("This lets your phone type commands into the live Herdr terminal and may take input ownership from another remote viewer. Release to return to read-only mode.") },
            confirmButton = { TextButton(onClick = { confirm = false; writable = true; renderVersion++ }) { Text("Take control") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
    }
}
