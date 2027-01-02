# PCL — Android Bluetooth Call Companion

[![Latest release](https://img.shields.io/github/v/release/N2K02/PCL?label=download)](https://github.com/N2K02/PCL/releases/latest) ![Android](https://img.shields.io/badge/platform-Android-3DDC84?logo=android&logoColor=white) ![Kotlin](https://img.shields.io/badge/language-Kotlin-7F52FF?logo=kotlin&logoColor=white)

**Keep your SIM in one Android phone and handle its calls from a second Android phone nearby.**

The phone with the SIM is the **Gateway**. The phone you hold is the **Remote**. Over Bluetooth, the Remote handles SIM calls on the Gateway: incoming calls, dialing, answer, decline and hang up. Calls stay on the Gateway. Audio stays there by default; the experimental, explicitly authorized live-audio option described below can redirect it. The Remote needs no SIM or internet. Third-party calling and notification mirroring are not supported.

**[⬇ Download the latest APK](https://github.com/N2K02/PCL/releases/latest)** · [All releases](https://github.com/N2K02/PCL/releases)

## How it works

Install the same app on both phones and pick a role on each.

```text
┌─────────────────────────┐
│ GATEWAY PHONE           │  SIM and Phone app,     
│ PCL in Gateway role     │  mobile data. Call audio
└────────────┬────────────┘  stays on this phone.
             │
             │  paired Bluetooth (RFCOMM):
             │  SIM call state,         
             │  contacts and commands
             │
┌────────────┴────────────┐
│ REMOTE PHONE            │  Rings for Gateway calls;
│ PCL in Remote role      │  answer, decline, end, dial.
└─────────────────────────┘  No SIM or internet.      
```

The Bluetooth link carries SIM call state, contacts and commands. It does **not** carry internet or copy app accounts. Ordinary call control carries no audio. The experimental live-audio option requires a separate permission and consent flow. You hear and speak through the Gateway's earpiece, loudspeaker or a Bluetooth headset connected to it. No PCL server is involved.

## Setup

1. Install PCL on both phones, and keep both on the same version. Each phone updates separately; Home shows a warning when the two versions differ.
2. Pair the two phones in Android **Settings → Bluetooth**.
3. **On the Gateway**, open PCL, choose **Gateway** in Settings, and grant:
   - Phone, Nearby devices and Notifications (required)
   - Contacts (optional: contact sync and caller names)
4. **On the Remote**, choose **Remote** and grant Nearby devices and Notifications. Contacts is optional. Neither phone needs Notification access or Accessibility for SIM calling.
5. On **Home**, each phone selects the other one from its paired devices, then press **Start** on both. The Gateway only accepts connections from the Remote you selected.
6. Let PCL run in the background. On Xiaomi/Redmi/POCO, Huawei/Honor, OPPO/realme/OnePlus, vivo and some Samsung builds, set PCL's battery usage to **Unrestricted**, allow auto-start if offered, and lock it in Recents. Menu names vary.

While the link is on, PCL tries to restart by itself after the phone reboots, after an update, or if Android stops it. **Stop** or **Quit** turns that off until you press Start again.

PCL needs Android 8.0 or newer. Ordinary call control never needs microphone access. The optional foreground microphone test and experimental live audio request it only on demand.

## Features

| Feature | What it does |
|---|---|
| SIM calls | The Remote rings for incoming Gateway calls and shows the caller (and contact name, with Contacts permission on the Gateway). It can answer, decline, end, and dial through the Gateway's SIM. A call answered or placed on the Gateway stops Remote ringing but remains visible as an ongoing call with volume and output controls. Missed calls appear in Calls → Recents without persistent alerts. |
| Calls tab | On the Remote, next to Home. See [Calls tab](#calls-tab). |
| Contacts | The Gateway's contacts are copied to the Remote for offline search. On each connection the phones compare a fingerprint and only resync when the list changed; the sync button in **Calls → Contacts** forces a refresh. |
| Call alerts | Incoming and active SIM calls appear on the Remote only while the call is ongoing. Missed or ended calls do not leave alerts. |
| Link traffic | Home and the status notification show what PCL sends between the phones over Bluetooth. |
| Activity log | Home keeps a short log for troubleshooting, with a Copy button. It never shows full phone numbers or contact names (only the last two digits). |

## Calls tab

The Remote has a **Calls** tab next to Home, laid out like a phone's dialer:

- **Keypad.** A dial pad with key tones (when the ringer is on) and haptics. Hold **0** for **+**, tap ⌫ to delete and hold it to clear, and long-press the number to paste one. Typing on the keys also searches contacts by name, like a phone's smart dial: 5‑6‑2 finds "Joan". Below the keys: **SIM call** (through the Gateway's SIM). Three- and four-digit service numbers can be dialled; codes with `*` or `#` can't. Emergency numbers are refused: call those directly on a phone with a SIM.
- **Likely now.** Above the keypad, PCL suggests who you probably want to call next. It learns from the SIM calls it has seen: who you call often, at this time of day, and missed callers nobody has called back. The guess is worked out on the phone and nothing is sent anywhere. PCL never calls by itself.
- **Recents.** SIM calls on the Gateway, grouped by day: incoming, outgoing (with talk time), missed and declined. Missed calls show as a badge on the Calls icon until you open Recents. The list stays on the Remote only; **Clear** empties it.
- **Contacts.** Search the synced contacts, sync again, and star **favourites**. Favourites appear at the top of Contacts and above the keypad.
- Tap a call in **Recents** to reveal Favourite, Edit, Copy, Share, Delete and verified SIM-selection actions; the phone icon calls immediately. Tap a person in **Contacts** for Favourite and Edit.
- While a SIM call rings or is connected, the top of the tab shows it with **Answer / Decline** or **Hang up** and a call timer. Tapping a call notification opens this tab, and on a locked Remote a ringing call opens it straight away.

With PCL authorized as the Gateway’s default phone app, the authenticated Remote can use per-call DTMF, hold, resume, swap and conference controls when Android exposes the relevant capabilities.

## Internet

The Remote needs no internet: other-app calls run on the Gateway with the Gateway's mobile data. The Remote only needs internet (Wi-Fi, for example) to download PCL updates; otherwise install the new APK on it by hand.

## Remote control of Gateway call audio

- In **Calls → active call**, the Remote can adjust the Gateway's reported volume and request **Earpiece**, **Speaker** or **Bluetooth**. Only call-capable audio endpoints detected on the Gateway are offered; Bluetooth media-only A2DP speakers are not call endpoints.
- **AUTO** selects Gateway voice-call volume while a call is active. Select **CALL** explicitly for voice volume; **MEDIA** and **RING** change different Android audio streams.
- The volume slider transmits a single request when you release it, rather than flooding the Bluetooth connection. Gateway responses report the actual level and audio route, including when Android refuses to apply a request.
- The Bluetooth output option refers to a **hands-free headset paired to the Gateway**, not the PCL Remote phone. PCL transports control commands over Bluetooth, **not call audio**.
- Android grants priority for cellular-call audio routing to the native phone application. On some devices, PCL's `AudioManager.setCommunicationDevice` request may not override the system dialer, even when the endpoint is available. The Remote displays the detected route, never promises the audio was rerouted merely because a request was sent. For reliable cellular-call routing use the Gateway's native call screen.

## Concurrent calls and call waiting

- Install the **same PCL build on both phones** (Bluetooth protocol v12). Remote Answer, Decline and Hangup now carry the exact Gateway call identifier, so delayed actions from an older call cannot control a newer call.
- If PCL observes a waiting call while another SIM call is connected, or detects multiple busy SIM subscriptions, it stops Remote ringing, disables Remote call controls and asks you to use the **Gateway's native dialer**. Ambiguous call-history entries are not saved.
- Android's ordinary phone-state APIs do not expose reliable individual call objects during call waiting, especially with two calls on the same SIM. Full separate-call hold/swap/answer/end controls would require an authorized default-dialer/InCallService architecture; PCL does not claim these capabilities.
- On both devices, verify answering, declining, rapid consecutive calls, Bluetooth loss/reconnect, lock-screen notification actions, dual-SIM selection and call waiting before promoting the experimental build.

## Limitations

- **SIM call controls depend on Android and the manufacturer.** PCL uses the public Android Telecom API. Some phones restrict answering or ending cellular calls for non-default dialers. PCL does not currently implement notification-button fallback, hidden APIs, root or ADB. Ending a call through this API requires Android 9 (API 28) or newer. Android 8 devices can still pair and view call state, but cannot use PCL to end calls.
- **Optional Call Log enrichment is installer-restricted.** PCL declares READ_CALL_LOG but Android may refuse to grant it unless the installer explicitly allowlists the restricted permission. Normal SIM calling and contact synchronization do not depend on this permission; optional post-call caller recovery may be unavailable.
- **Locked Remote call alerts:** Only a minimal incoming-call interface can appear above the keyguard, not private Recents, Contacts or Settings. On Android 14 and newer, full-screen alerts may need to be enabled in system settings.
- **Caller numbers aren't always available.** Android may report an outgoing call without its number. On startup PCL reads the current call state, but not the number or direction.
- **Bluetooth uses the secure, paired RFCOMM socket** and never falls back to an insecure one. If the phones can't connect, remove the pairing on both, pair again, and restart PCL on both.
- **Battery:** PCL connects only to the selected paired phone and never scans. Reconnect attempts back off from 3 to 30 seconds while the other phone is unreachable. Turning off notification mirroring saves a little more.

## Build

Pushes to `main` that change the app build an APK and publish it as a GitHub release; documentation-only pushes don't. To build locally: `./gradlew assembleDebug` (JDK 17 and the Android SDK required). Local builds are versioned 0.1, below every release, so a release can always be installed over them.

## Links

- **Latest APK:** [GitHub Releases — latest](https://github.com/N2K02/PCL/releases/latest)
- **All releases:** [GitHub Releases](https://github.com/N2K02/PCL/releases)
- **Source and issues:** [github.com/N2K02/PCL](https://github.com/N2K02/PCL)

### Bounded native contact parsing
The existing app-owned Rust library scans ASCII UTF-16 contact snapshots and
returns checked row offsets. The managed code alone builds and trims Contact
objects. Non-ASCII, oversized or unsupported input uses the original Kotlin
parser; no wire format, checksum, Bluetooth session ownership, call ordering,
contact permission, or persistent storage changes. Native scanning is capped at
100,000 rows and the existing 8-million-character limit, with no retained JNI
references or contact logging. Synthetic host parity and signed-emulator JNI
checks exercise the path; real Gateway/Remote hardware remains a device test.

### Native dialpad search
The existing dialpad lookup now delegates T9 prefix/word and numeric substring
matching, ordered name-first selection and canonical-digit deduplication to the
app-owned Rust core. Kotlin preserves the original Unicode normalization and
digit extraction; a bounded read-only direct-buffer index contains canonical
digits only, is constructed with contact loading off the UI thread, belongs
to that list snapshot, and is never persisted or logged. A newer contact refresh
cannot be replaced by an older index build. Small, oversized, unavailable or
invalid native inputs use the managed path with identical ordering. Signed
release instrumentation invokes the same production search class on synthetic
contacts, plus malformed-buffer and seeded parity tests.

### Native outbound contact snapshots
Large ASCII contact lists now use the existing app-owned Rust module to
sanitize and assemble bounded snapshot chunks in a batch, preserving the
exact TSV format, original chunk thresholds, outgoing SHA-256, framing and
two-frame urgent call-control yield. Non-ASCII, small or unsupported input
uses the unchanged Kotlin serializer. No contact data is retained by native
code. Synthetic 30k-contact host trial measured median assembly wall/CPU
around 2.29/2.29 ms before vs 1.54/1.54 ms after and Java allocations
7.93→5.53 MB; not a physical Bluetooth throughput or battery claim.

### Rust contact receive and call-session safeguards
The native domain core now decides contact receive lifecycle/length limits and
validates the exact hash format, local ring deadlines/correlated heartbeat
extensions, and disconnect suppression. Kotlin retains socket/lease identity,
actual hash and SHA-256 verification, address-book atomic storage, Android
telephony permissions, real commands and Bluetooth. No contact contents cross
the state-reducer JNI boundary. Synthetic parity tests and actual signed target
instrumentation exercise stale heartbeat, oversized receive and reconnection
states. Unused Compose preview tooling declarations removed, with runtime UI
libraries retained. Equivalent 10,000 synthetic receive/ring sessions measured
managed→native median wall 3.89→1.84ms, CPU 3.88→1.84ms and JVM allocated bytes
13.93→3.61MB; not a real call latency or device battery claim.

### Optional application-layer Bluetooth encryption (experimental)

With both phones updated, stop both links, select the paired peer on each Home screen, generate a random pairing key on one phone and enter that exact key on the other. Transfer the key privately; it is a 32-byte random secret, not a password or PIN. Start both links. The Home card reports when the authenticated Rust Noise transport is active. This uses Noise NNpsk0 (X25519, ChaCha20-Poly1305, BLAKE2s) and a fresh session per connection above secure RFCOMM. The key is stored per selected peer, wrapped by Android Keystore. When configured, handshake or record authentication failure closes the link; there is no automatic downgrade. Explicitly removing the extra encryption on both devices returns to standard secure RFCOMM. No QR camera permission, internet service, or cellular audio capture is added.

### Local audio diagnostics (experimental)

Home provides a two-second microphone level and Rust codec test, and a short synthesized Rust/Opus output test on the existing media route. No microphone samples are stored, played back or transmitted. Tests stop when the activity leaves the foreground or a call/communication session begins. They do not capture cellular-call PCM or imply that two-way SIM audio is supported on the device.

### Advanced SIM call controls (experimental)

On the Gateway, stop the link, select Authorize advanced controls and explicitly approve PCL as Android's default phone app. PCL provides local incoming and ongoing phone screens independently of the Bluetooth service. Enable secure pairing on both phones before starting the link. The Remote Calls page shows actual per-call states and capabilities, including hold, resume, swap, conference and DTMF when supported. Actions are bound to the current call snapshot and real Telecom call objects; state-changing requests wait for confirmation rather than claiming success from a void API. DTMF requests use a bounded tone duration. Emergency or unverified non-SIM calls remain local. Restore the original phone app in Android default apps when desired. Cellular PCM access is separate from the dialer role and is not granted by this authorization.

## Experimental advanced calling and live audio

Advanced call control requires secure PCL pairing and the optional Gateway default-phone-app role. Telecom and carrier capabilities determine available buttons. DTMF sends one bounded tone per tap. Emergency calls stay local.

Live audio is an opt-in experiment, not a universal Android feature. The Gateway must run Android 13 or newer with explicitly authorized Shizuku started via ADB/wireless debugging and working PSTN call interception and redirection system APIs. PCL checks shell permissions, the system feature, and audio endpoints before redirecting; unsupported devices retain normal Gateway audio. The Remote must grant microphone access. Keep the Gateway in-call screen and Remote app visible. On the Gateway, check cellular audio access and allow remote audio for the current call; then tap Start live audio on the Remote. Consent is bound to that encrypted link and call, expires after 60 seconds and is consumed by one offer. The audio path uses Rust Opus, bounded jitter buffering, packet loss concealment and authenticated encrypted transport. PCL does not save audio. Stop, call changes, permission or endpoint loss, leaving the foreground and link loss end the stream and relinquish its audio mode. Do not rely on experimental live audio until tested on your two phones. Ordinary calling and manual-only updates remain available without Shizuku.
