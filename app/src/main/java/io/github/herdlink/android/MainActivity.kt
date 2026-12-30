package io.github.herdlink.android

import android.os.Bundle
import android.os.PersistableBundle
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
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
    val selection by c.selection.collectAsStateWithLifecycle()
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
                Text("${selection.machine.label} · ${snapshot.panes.count { it.status == "blocked" }} waiting · " +
                    "${snapshot.panes.count { it.status == "working" }} working · ${snapshot.panes.size} panes" +
                    if (state.phase != LinkPhase.ONLINE) " (last seen)" else "")
            } else if (state.phase == LinkPhase.ONLINE) {
                Text(snapshot.error ?: "Loading ${selection.machine.label} sessions…",
                    style = MaterialTheme.typography.bodySmall)
            }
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
    val directory by c.directory.collectAsStateWithLifecycle()
    val selection by c.selection.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(c, state.phase, lifecycle) {
        if (state.phase == LinkPhase.ONLINE) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var first = true
                while (true) {
                    c.refreshMachines()
                    // Local uses lifecycle invalidation events. Only the selected
                    // remote server gets a periodic snapshot, not all saved hosts.
                    if (first || c.selection.value.machine.remote || !c.snapshot.value.loaded) c.refresh()
                    first = false
                    delay(15_000)
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onBack) { Text("‹ Hosts") }
        Column(Modifier.weight(1f)) {
            Text(c.profile.hostName, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Host " + statusLabel(state.phase) + (state.snapshotRttMs?.let { " · ${it} ms" } ?: ""))
        }
        TextButton(onClick = {
            if (state.phase == LinkPhase.ONLINE) { c.refreshMachines(); c.refresh() } else c.reconnect()
        }, enabled = state.phase != LinkPhase.BLOCKED) { Text("Refresh") }
    }
    HorizontalDivider()
    if (c.profile.cleartextRelay) {
        Text("Direct WS · metadata visible; terminal encrypted",
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            color = Color(0xFFFFCD86), style = MaterialTheme.typography.labelMedium)
    }
    Text("Herdr machines", Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelLarge)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        directory.machines.forEach { machine ->
            val label = if (machine.remote) machine.label else "Local"
            if (selection.machine.id == machine.id) Button(onClick = { c.refresh() },
                enabled = state.phase == LinkPhase.ONLINE) { Text(label, maxLines = 1) }
            else OutlinedButton(onClick = { c.selectMachine(machine.id) },
                enabled = state.phase == LinkPhase.ONLINE) { Text(label, maxLines = 1) }
        }
    }
    val directoryNote = when {
        !directory.loaded -> "Loading saved machines…"
        directory.legacy -> "Update Host to browse saved Herdr machines."
        directory.warning != null -> directory.warning
        !directory.shared -> "Enable saved-machine sharing in the HerdLink plugin on the Host."
        directory.machines.size == 1 -> "No saved machines shared by this Host."
        else -> null
    }
    if (directoryNote != null) Text(directoryNote, Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        color = Color(0xFFB7C2BF), style = MaterialTheme.typography.bodySmall)
    Text(if (selection.machine.remote) "Remote · ${selection.machine.label}" else "Local · ${c.profile.hostName}",
        Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.titleMedium)
    if (state.phase != LinkPhase.ONLINE && state.message.isNotEmpty()) {
        Text(state.message, Modifier.padding(16.dp))
    }
    if (snapshot.error != null) {
        Text(snapshot.error!!, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error)
    } else if (snapshot.loaded && snapshot.panes.isEmpty()) {
        Text("No open Herdr panes", Modifier.padding(24.dp))
    } else if (!snapshot.loaded) {
        Text(if (state.phase != LinkPhase.ONLINE) "Waiting for Host"
            else if (selection.machine.remote) "Connecting to ${selection.machine.label}…"
            else "Loading sessions…", Modifier.padding(24.dp))
    } else if (snapshot.loading) {
        Text("Refreshing…", Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.labelSmall)
    }
    val scopedPanes = if (snapshot.machineId == selection.machine.id && snapshot.generation == selection.generation)
        snapshot.panes else emptyList()
    LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(scopedPanes, key = { "${it.machineId}/${it.generation}/${it.id}" }) { p ->
            Card(onClick = { onPane(p) }, enabled = state.phase == LinkPhase.ONLINE && snapshot.error == null,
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
    val selection by connection.selection.collectAsStateWithLifecycle()
    var controlEpoch by remember(pane) { mutableStateOf<Long?>(null) }
    val writable = controlEpoch != null
    var confirm by remember(pane) { mutableStateOf(false) }
    var renderVersion by remember(pane) { mutableIntStateOf(0) }
    var current by remember(pane, renderVersion) { mutableStateOf<TerminalSession?>(null) }
    var error by remember(pane, renderVersion) { mutableStateOf<String?>(null) }
    var textMode by remember(pane) { mutableStateOf(false) }
    var fontSp by rememberSaveable(pane.machineId, pane.id) { mutableStateOf(12f) }
    var fitWidth by rememberSaveable(pane.machineId, pane.id) { mutableStateOf(false) }
    var follow by rememberSaveable(pane.machineId, pane.id) { mutableStateOf(true) }
    var keyboardPanel by remember(pane) { mutableStateOf(true) }
    var appendEnter by remember(pane) { mutableStateOf(true) }
    var nativeSurface by remember(pane, renderVersion) { mutableStateOf<NativeTerminalSurface?>(null) }
    val viewport = TerminalViewport(fontSp, fitWidth, follow)
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var hasVisibleOutput by remember(pane, renderVersion) { mutableStateOf(false) }
    var renderedChunks by remember(pane, renderVersion) { mutableIntStateOf(0) }
    var textSnapshot by remember(pane) { mutableStateOf("") }
    var textStatus by remember(pane) { mutableStateOf("Loading recent terminal text…") }
    var textHealthy by remember(pane) { mutableStateOf(false) }
    val status = current?.status?.collectAsStateWithLifecycle()?.value ?: "Opening terminal…"
    val paneCurrent = selection.permits(pane)
    val paneMachineLabel = remember(pane) { selection.machine.label }

    // A grant never survives disconnection, machine switch or stream closure.
    LaunchedEffect(state.phase, status, current, paneCurrent) {
        if (writable && (state.phase != LinkPhase.ONLINE || current?.stopped == true || !paneCurrent)) {
            controlEpoch = null
            confirm = false
            renderVersion++
        }
        if (state.phase != LinkPhase.ONLINE || !paneCurrent) confirm = false
    }

    // On display error or visible-output timeout, release any live controller
    // before showing text. Control on the fallback is a new explicit action.
    LaunchedEffect(renderVersion, status, error, textMode, writable, state.phase) {
        if (!textMode && state.phase == LinkPhase.ONLINE &&
            (status == "Read only" || status == "Control" || error != null || current?.stopped == true)) {
            if (error == null && current?.stopped != true) delay(3500)
            if (!hasVisibleOutput || error != null || current?.stopped == true) {
                current?.let { connection.stopTerminal(it) }
                controlEpoch = null
                textMode = true
                renderVersion++
            }
        }
    }

    // Text viewing itself stays read-only. An explicit confirmed grant opens
    // a separate true Herdr control stream that discards ANSI frames instead
    // of rendering them. Input uses that exact stream and terminal identity.
    if (textMode) {
        DisposableEffect(connection, pane, controlEpoch, renderVersion) {
            val grant = controlEpoch
            val session = if (grant != null) connection.openTerminal(pane, true, 80, 30,
                controlEpoch = grant, discardOutput = true) else null
            current = session
            onDispose { session?.let { connection.stopTerminal(it) } }
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(textMode, state.phase, pane, paneCurrent, lifecycle) {
        if (textMode && state.phase == LinkPhase.ONLINE && paneCurrent) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                textStatus = "Loading recent terminal text…"
                textHealthy = false
                while (true) {
                    try {
                        textHealthy = false
                        textStatus = "Refreshing recent terminal text…"
                        textSnapshot = connection.readPaneText(pane)
                        textHealthy = true
                        textStatus = if (textSnapshot.isBlank()) "No terminal text yet · refreshing" else "Recent text · auto-refresh"
                    } catch (_: TimeoutCancellationException) {
                        textSnapshot = ""
                        textHealthy = false
                        textStatus = "Text request timed out · retrying"
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        textSnapshot = ""
                        textHealthy = false
                        textStatus = if (pane.machineId == LOCAL_MACHINE_ID) "Text unavailable · retrying"
                            else "Remote text unavailable. Check SSH authentication on Host."
                    }
                    delay(if (pane.machineId == LOCAL_MACHINE_ID) 2000 else 5000)
                }
            }
        } else {
            textHealthy = false
            textSnapshot = ""
            if (textMode) textStatus = "Waiting for connection"
        }
    }
    val canInput = writable && current?.stopped == false && current?.streamId != null &&
        state.phase == LinkPhase.ONLINE && paneCurrent && (if (textMode) textHealthy else hasVisibleOutput)
    fun zoomBy(delta: Float) {
        val base = if (fitWidth && !textMode) nativeSurface?.currentFontSp ?: fontSp else fontSp
        fontSp = TerminalViewport.boundFont(base + delta)
        fitWidth = false
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
            Column(Modifier.weight(1f)) {
                Text(pane.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("$paneMachineLabel · ${if (writable) "Control" else "Read only"}", color =
                    if (writable) Color(0xFFFFCD86) else MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(enabled = writable || state.phase == LinkPhase.ONLINE && paneCurrent && pane.terminalId != null, onClick = {
                if (writable) {
                    current?.let { connection.stopTerminal(it) }
                    controlEpoch = null
                    renderVersion++
                } else confirm = true
            }) { Text(if (writable) "Release" else "Take control") }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            val displayStatus = if (!paneCurrent) "Machine changed. Return to sessions."
                else if (textMode) (if (writable) "$status · " else "") + textStatus
                else error ?: if (status == "Read only" || status == "Control") "$status · $renderedChunks frames" + if (!hasVisibleOutput) " · waiting for text" else "" else status
            Text(displayStatus, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            TextButton(enabled = !writable && state.phase == LinkPhase.ONLINE && paneCurrent, onClick = {
                current?.let { connection.stopTerminal(it) }
                textMode = !textMode
                renderVersion++
            }) { Text(if (textMode) "Live view" else "Text view") }
            if (!textMode && (current?.stopped == true || error != null)) {
                TextButton(enabled = state.phase == LinkPhase.ONLINE && paneCurrent, onClick = {
                    current?.let { connection.stopTerminal(it) }
                    controlEpoch = null
                    renderVersion++
                }) { Text("Reopen") }
            }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { zoomBy(-1f) }) { Text("−", fontSize = 18.sp) }
            TextButton(onClick = { fontSp = 12f; fitWidth = false }) {
                Text(if (fitWidth && !textMode) "Reset" else "${fontSp.toInt()}sp")
            }
            TextButton(onClick = { zoomBy(1f) }) { Text("+", fontSize = 18.sp) }
            if (!textMode) {
                TextButton(onClick = { fitWidth = !fitWidth }) {
                    Text(if (fitWidth) "✓ Fit" else "Fit")
                }
                TextButton(onClick = { follow = !follow }) {
                    Text(if (follow) "✓ Follow" else "Follow")
                }
            }
            TextButton(enabled = paneCurrent && state.phase == LinkPhase.ONLINE &&
                (if (textMode) textHealthy && textSnapshot.isNotBlank() else hasVisibleOutput), onClick = {
                val content = if (textMode) textSnapshot else nativeSurface?.copyScreenText()
                if (!content.isNullOrBlank()) {
                    val clip = ClipData.newPlainText("Terminal screen", content)
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
                    Toast.makeText(context, "Terminal copied", Toast.LENGTH_SHORT).show()
                }
            }) { Text("Copy") }
            if (writable) TextButton(onClick = {
                keyboardPanel = !keyboardPanel
                if (!keyboardPanel) { keyboard?.hide(); focusManager.clearFocus() }
            }) { Text(if (keyboardPanel) "Hide keys" else "Show keys") }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (textMode) {
                Column(Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState())) {
                    Text(if (writable) "Control · recent output snapshots" else "Read only · recent output",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    SelectionContainer {
                        Text(textSnapshot.ifBlank { textStatus }, modifier = Modifier.padding(top = 8.dp),
                            fontFamily = FontFamily.Monospace, fontSize = fontSp.sp, lineHeight = (fontSp * 1.3f).sp)
                    }
                }
            } else {
                key(pane.machineId, pane.generation, renderVersion) {
                    AndroidView(factory = { context ->
                        NativeTerminalSurface(context, connection, pane, writable, controlEpoch,
                            onSession = { current = it }, onDisplay = { renderedChunks++; hasVisibleOutput = it },
                            onError = { error = it },
                            onViewportChange = { changed ->
                                fontSp = changed.fontSp
                                fitWidth = changed.fitWidth
                                follow = changed.follow
                            }, initialViewport = viewport).also { nativeSurface = it }
                    }, modifier = Modifier.fillMaxSize(), update = { it.updateViewport(viewport) },
                        onRelease = {
                            if (nativeSurface === it) nativeSurface = null
                            it.dispose()
                        })
                }
            }
        }
        var text by remember(pane, renderVersion) { mutableStateOf("") }
        if (writable && keyboardPanel) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val keys = listOf("Esc" to "\u001b", "Tab" to "\t", "Ctrl+C" to "\u0003",
                    "↑" to "\u001b[A", "↓" to "\u001b[B", "←" to "\u001b[D", "→" to "\u001b[C",
                    "⌫" to "\u007f", "Enter" to "\r",
                    "Ctrl+D" to "\u0004", "Ctrl+L" to "\u000c", "Shift+Tab" to "\u001b[Z",
                    "Home" to "\u001b[H", "End" to "\u001b[F", "PgUp" to "\u001b[5~", "PgDn" to "\u001b[6~")
                OutlinedButton(enabled = canInput, onClick = { appendEnter = !appendEnter }) {
                    Text(if (appendEnter) "↵ on" else "↵ off")
                }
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
                    current?.let { connection.input(it, (text + if (appendEnter) "\r" else "").toByteArray()) }
                    text = ""
                }) { Text(if (appendEnter) "Send ↵" else "Send") }
            }
        }
    }
    if (confirm) {
        AlertDialog(onDismissRequest = { confirm = false },
            title = { Text("Take terminal control?") },
            text = { Text("You can type into this live Herdr terminal on $paneMachineLabel. This may take input ownership from another viewer. Release to return to read-only mode.") },
            confirmButton = { TextButton(onClick = {
                confirm = false
                val grant = connection.grantControl(pane)
                if (grant != null) {
                    // Stop any old observer, then open a new stream with the
                    // current authenticated socket's explicit grant.
                    current?.let { connection.stopTerminal(it) }
                    controlEpoch = grant
                    keyboardPanel = true
                    renderVersion++
                }
            }) { Text("Take control") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
    }
}
