# HerdLink Android

A lightweight companion for an **existing Herdr TUI session**, not another agent runtime. Run the [HerdLink Host and Relay](https://github.com/8DE4732A/herdlink) on your computer and VPS; this phone app connects through the relay with no SSH or inbound home-network port.

## MVP

- Multiple paired Hosts and their existing saved Herdr remote machines. Each paired Host shows Local first and enabled saved machines if sharing is enabled on the Host. Only the selected server is queried; no separate pairing for its saved machines. Pane selection, read and control are scoped by machine and terminal identity, even if pane IDs collide.
- Pair with a one-time QR code or pasted `herdlink://pair?data=…` link from the trusted computer.
- Live ANSI terminal parsed by locally bundled xterm.js, with the current buffer painted by a native Android text surface rather than WebView DOM compositing. Pinch to zoom, use −/+ or Fit for a wider view, drag horizontally/vertically to inspect cells, and re-enable Follow to return to the cursor. Zoom is local-only and never resizes the remote terminal. Copy explicitly copies the current screen to the local clipboard; no input or clipboard sync occurs automatically. No remote web pages or agent-specific transcript parsing. Native Text view displays recent output independently of the renderer. After explicit Take control confirmation, Text view opens a real terminal control stream, discards its ANSI frames, and enables the same native keyboard/command input; it releases ownership on navigation, machine switch or disconnect.
- Read-only by default; explicitly take and release terminal control. Input and resize go to the same remote terminal as Herdr, not a newly spawned shell. Each input request is limited to 4096 UTF-8 bytes and oversized input is rejected, never partly sent.
- Live ANSI frames use the host-reported dimensions; read-only mode waits for a measured viewport, and captures at least 120×60 cells without resizing the desktop PTY. If the live screen remains blank, the app switches to a bounded read-only recent-text view (refreshes every two seconds); switch between **Text view** and **Live view**. Text mode also supports explicit Take control confirmation.
- Automatic foreground reconnection and session refresh. Closing/backgrounding the app disconnects and releases control. Reopen terminal in observe mode after disconnect; input is never automatically replayed.
- Status, device identities and session payload are authenticated using the Noise XX protocol. An HMAC-SHA256 challenge/response mutually authenticates the relay and the phone using fresh nonces, without transmitting the configured admission token. The host static key from the pairing code is pinned before sending the phone identity. Paired-device credentials are stored in app-private AES-GCM ciphertext, using Android Keystore; one-time pairing tokens are never persisted.
- No analytics, cloud account, file access, background service, or third-party push notification service.

## Install / pair

1. Install the debug APK from the CI run's `herdlink-android-debug` artifact (verify the SHA256SUMS entry). This is a test build; production signing/release distribution is not configured yet. Debug builds from different CI runs can have different signing keys; upgrading may require uninstalling and pairing again.
2. Configure your VPS relay with a publicly trusted TLS certificate for `wss://`, or explicitly choose a direct `ws://IP:port` address when you do not have a domain or certificate. Start the matching HerdLink Host on the computer. Enable remote access only on computers you trust. Use a securely generated, high-entropy admission token.
3. In HerdLink Android, tap **Pair host** and scan the fresh pairing QR or paste the complete link. Pairing links contain secrets: don't share or screenshot them. Direct WS requires an additional confirmation before the app makes any connection.
4. Open a paired Host's **Sessions** list, select Local or an enabled saved Herdr machine, and tap a pane. If saved machines are absent, update the Host and enable saved-machine sharing in its HerdLink plugin. A saved remote relies on the Host computer's existing SSH authentication: authenticate there if the app reports the machine unavailable. The app does not initiate a separate SSH login from your phone or fall back to Local when a remote fails.
5. Use **Take control** only when you want to type into its terminal, in Live or Text view. **Release** returns to read-only. Hide/show the key panel to maximize the terminal; toggle Append Enter to send text without executing it immediately. Text output refreshes more slowly on saved remote machines to avoid busy SSH polling. Switching sources or reconnecting always requires a new control confirmation.
6. To revoke a lost phone, remove its trusted key on the host. **Forget** only deletes the phone's local credentials, not the host's authorization.

Android 8.0+ (API 26) with a modern Android System WebView is required. Camera is optional; pasted links work without camera permission. WSS uses normal platform TLS verification; self-signed TLS is intentionally not bypassed. Direct WS is optional; the selected transport is never automatically downgraded and redirects are disabled. Without TLS, the relay endpoint, host routing ID, nonces/proofs, timing and traffic sizes are visible to the network. A weak token can be guessed offline from an observed proof, so use a long, randomly generated secret. An active network attacker may still relay, interrupt, or exhaust transport resources. The authenticated, pinned Noise channel protects the device identity, pairing token, messages and terminal contents even over WS; neither transport is a defense against every denial-of-service attempt. The app's cleartext permission enables only its explicitly selected WS relay path; the locally bundled terminal WebView still denies external navigation, network assets, and file access.

## Build / test

Prerequisites: JDK 17, Gradle 8.9, Android SDK 35, Node.js 22/npm (build-time only).

```sh
npm ci --ignore-scripts
gradle --no-daemon testDebugUnitTest lintDebug assembleDebug
```

The APK is at `app/build/outputs/apk/debug/app-debug.apk`. CI uploads the APK and SHA256SUMS on the main branch, feature branches and pull requests. CI runs deterministic renderer tests and a real Chromium ANSI-paint regression. A separate PR/dispatch emulator smoke job exercises native startup and painting in an actual Android System WebView and native screen rendering. The pinned npm package is copied into generated local assets during Gradle build. No JavaScript is downloaded or executed from the network at runtime. Android unit tests cover pairing validation, pinned Noise handshake, authenticated transport, replay rejection, snapshot ordering and bounded terminal streams, including WS and WSS mock relays that check explicit control, HMAC test vectors, wrong-token and reflected/replayed-proof rejection, and rejection of obsolete bearer/ready-only relays.

### Optional real Go relay interoperability test

The companion Host/Relay repository provides `TestInteropServer`, an opt-in WS/WSS fixture with a synthetic Herdr socket and terminal (it never opens your actual sessions). Warm the Android unit test build before starting the short-lived fixture:

```sh
# From the Android repository, with ../herdlink checked out
gradle --no-daemon testDebugUnitTest
export HERDLINK_INTEROP_DIR="$(mktemp -d)"
(cd ../herdlink && go test -v -run '^TestInteropServer$' -timeout=3m) &
fixture_pid=$!
gradle --no-daemon testDebugUnitTest --rerun --tests '*GoInteropTest'
wait "$fixture_pid"
rm -rf "$HERDLINK_INTEROP_DIR"
unset HERDLINK_INTEROP_DIR
```

To exercise saved-machine federation against the synthetic remote Herdr SSH fixture, set `HERDLINK_INTEROP_FEDERATION=1` for both peers. It verifies selecting a saved remote, a colliding pane ID that must not route to Local, remote recent text and terminal control. Use a fresh fixture directory for every run. For domainless direct WS, repeat with `export HERDLINK_INTEROP_WS=1` before starting both peers (use a fresh fixture directory), then unset that flag.

Run both peers in the same local network namespace. This test uses the fixture's ephemeral pairing data and test certificate, checks mutual relay HMAC and pinned Noise authentication on the selected transport, authoritative snapshot, ANSI observe, explicit control and input, and reconnection without the one-time pairing token. A physical Android device is still required to verify camera, Android Keystore, WebView rendering and mobile network lifecycle.

## Protocol v1, relay admission v2

**Upgrade the Host, Relay and Android app together.** Pairing link `v=1` and application RPC schema are unchanged, but old bearer-auth builds are intentionally incompatible with admission v2. There is no bearer fallback.

See [HerdLink's protocol documentation](https://github.com/8DE4732A/herdlink). The phone connects to `/v1/client?host_id=...` using the explicitly paired WS or WSS origin, without an Authorization header. Over the upgraded socket it sends a fresh 32-byte nonce, validates the relay's HMAC-SHA256 challenge proof in constant time, replies with its own role-bound proof, and requires the admission acknowledgment before accepting the ready frame. The transport then performs Noise XX (Curve25519/ChaChaPoly/SHA-256, pinned responder), and transmits only Noise ciphertext thereafter. A fresh device pairs using a short-lived token inside the encrypted channel. The phone uses `machines.list`, `snapshot`, `pane.read`, `terminal.open`, `terminal.input`, `terminal.resize`, and `terminal.close` RPCs. Snapshot/read/open include `machine_id` only for a selected saved remote; stream operations use the already machine-bound stream ID. Older Hosts remain local-only. No mutating call is retried automatically.

## Limits

The app bounds accepted message lengths and internal request/output queues; OkHttp buffers incoming WebSocket messages before callback validation, so a malicious or compromised relay/network may still attempt memory or network denial of service. This MVP targets foreground use with macOS/Linux Herdr servers exposing direct terminal sessions. It does not implement push notifications, file management, native agent conversation rendering, or remote starts of agents. Device UI/rendering, phone network transitions and real Herdr host integration require physical-device verification; CI exercises cryptographic and protocol logic on JVM.

## License

GPL-3.0; see LICENSE. Third-party terminal/crypto dependencies retain their licenses; see THIRD_PARTY_NOTICES.md.


## Stable APK signing (repository owner)

A debug APK is signed by a runner-local debug key and is for testing only.
To get a stable, non-debuggable release APK that can be upgraded in place,
configure the repository's signing credentials once **on your own computer**.
Install GitHub CLI and a JDK (17 or newer), authenticate `gh auth login` if needed,
then from this checkout run:

```sh
bash scripts/setup-android-signing.sh
```

The script creates a long-lived PKCS#12 signing key and random password under
`~/.config/herdlink/android-signing/`, or reuses your existing matching key.
It uploads the keystore (base64) and password to GitHub Actions Secrets with
`gh secret set` via stdin and records the public SHA-256 certificate fingerprint
as an Actions variable:

- Secret: `HERDLINK_ANDROID_KEYSTORE_B64`
- Secret: `HERDLINK_ANDROID_KEYSTORE_PASSWORD`
- Variable: `HERDLINK_ANDROID_CERT_SHA256` (public certificate pin)

Keep an encrypted backup of **both** local files outside Git and do not share
the private key or password in chat, issue comments, or build artifacts. If the
original key disappears, restore the backup rather than generating a new key.
The setup script refuses to replace a pinned certificate and is safe to rerun
with the same backup. If both secrets already exist but one value is incorrect,
delete the incorrect secret in repository Settings and rerun using the original
local files.

After configuration, a new push to `main` or `feature/mvp` in this repository
produces the **herdlink-android-signed** Actions artifact. It contains
`herdlink-android.apk`, `SHA256SUMS`, and the public `SIGNING_CERT_SHA256.txt`.
The signing job runs only after regular CI passes and refuses a mismatched
certificate. PRs and forks do not use signing credentials; debug artifacts
remain for testing. Do not run untrusted Actions workflows with repository
signing secrets available. Use the signed APK for normal installs going forward.
The first transition from an old ephemeral debug certificate requires uninstalling
that old APK once (this removes the old local pairing/configuration); re-pair
after installing the signed APK. Subsequent versions signed by the same
certificate and having the same application ID / non-decreasing version code
can be installed over the existing app without losing pairing.

The normal CI build tests the identical APK signer twice with a disposable key
and checks rejection of a mismatched certificate; neither fixture key nor
fixture APK is ever uploaded. Production credentials are exposed only to the
final signing step, not to Gradle, and temporary keystore files are deleted.


## Publishing a release

The first stable release, v0.1.0, is created by merging the initial release
marker into `main`. For subsequent releases, update `versionCode` (increase it)
and `versionName` in `app/build.gradle.kts`, merge the tested change to main,
then push a matching version tag:

```sh
git switch main
git pull --ff-only
git tag v0.1.1
git push origin v0.1.1
```

The [Android Release workflow](.github/workflows/release.yml) validates the
tag against the app version and main ancestry, runs tests/lint, builds and
signs the APK with the pinned certificate, verifies the assets, and publishes
a GitHub Release without replacing an existing tag or release assets.
Download production builds from [GitHub Releases](https://github.com/8DE4732A/herdlink-android/releases).
