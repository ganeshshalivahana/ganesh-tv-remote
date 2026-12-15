# Ganesh TV Remote

A phone remote for your TV over Wi-Fi — one app, five TV families:

| Brand in app | Protocol | Pairing (one-time) | Notes |
|---|---|---|---|
| Android TV | ADB over Wi-Fi (5555) | Tick **Always allow** on the TV prompt | Full shell: fast keys, mouse, text, app launch, screenshots, recording, file pull/push |
| Roku | ECP HTTP (8060) | None (enable network remote on TV) | Keys, text (per-char), app launch via `/query/apps` |
| Samsung | Tizen WSS (8001) | Allow access on TV once; token saved | Keys via `ms.remote.control`; enable "IP Remote" on TV |
| LG webOS | SSAP WS (3000) | Enter PIN shown on TV once; client-key saved | Keys via input socket, volume/launch via SSAP requests |
| Sony Bravia | IRCC SOAP HTTP (80) | Set a PSK on TV (IP control) + same PSK in app | Keys via `X_SendRemoteCommand` IRCC codes |

The Android TV backend is the most capable (and the one this was developed
against, on a low-RAM Allwinner/Android 10 TV). The other four backends are
implemented against their public protocols and verified against local mocks.

## Highlights

- **Lifetime connectivity**: a foreground `RemoteService` auto-discovers the
  TV (cached address → mDNS → subnet scan + Wake-on-LAN), verifies its serial
  number, heartbeats, and reconnects with backoff — including after phone
  reboots. The **Auto-connect toggle** gates *all* of it: OFF = no searching
  or connecting at all.
- **Fast keys (~physical remote)**: after the ADB handshake, a single reader
  thread demultiplexes every stream (no packet races, no head-of-line
  blocking from screencaps). On TVs with a uinput IR device (e.g. Allwinner
  `sunxi-ir-uinput`), a tiny resident daemon (`evinjectd`, C source in
  `native/evinject.c`, binary in `assets/`) writes Linux input events
  directly to the device — a key costs ~1–2 ms on the TV instead of forking
  the JVM `input` command (~1 s on low-RAM TVs). Mapping comes from the TV's
  own `.kl` keylayout. Any failure falls back to `input keyevent`.
- **No reconnect churn (v2.7.0 perf pass)**: the daemon health check used
  to tear down and re-handshake the whole ADB connection every 20 s
  heartbeat (dropping queued keys each time). Probes, health checks and
  execs now all run on the live demultiplexed connection; the health
  check runs at most every 5 min, off-thread (daemon crashes already
  self-heal via the on-TV supervisor in ~1 s). Fast keys keep the FIFO
  fd open for the whole shell session (one `echo` per key on the TV,
  no open+close), queued shell lines drain into single packets, RSA
  key material is parsed once per process, sync pulls/pushes use a
  reusable sliding buffer, and the UI drops live GPU blur blobs,
  full-res preview decodes and per-tick service lookups.
- **Mouse pad**: the same daemon creates a virtual uinput mouse
  (`GaneshTVRemote Mouse`) — drag to move the TV cursor, tap = left click,
  long-press = right click, plus wheel buttons. Touchpad mode converts
  swipes to instant D-pad steps and taps to coordinate clicks.
- **Google Mic**: prominent voice-search button using Google's speech dialog
  (device language), falling back to the embedded `SpeechRecognizer`.
- **VPN-proof LAN connect**: the ADB socket is bound to the Wi-Fi network
  before connecting, so device VPNs (e.g. Cloudflare WARP) can't capture or
  block traffic to the TV.
- Premium glass UI: circular D-pad with hold-to-repeat, rotary volume dial,
  tick sounds/haptics, themes, tilt parallax, TV app grid with real pulled
  icons, Share-to-TV, macros, sleep timer, scheduled actions, screen
  recording, live preview, multi-TV profiles, home-screen widget + QS tile.

## Android TV pairing (one-time)

1. On the TV: enable **Developer options → Network debugging** (ADB over
   Wi-Fi, port 5555). Keep it enabled and the TV on the same LAN.
2. Open the app; it discovers/connects and the TV shows an
   *"Allow USB debugging?"* prompt — tick **Always allow from this computer**.
3. Pairing persists on both devices (phone keypair in app prefs, TV
   `adb_keys`). Treat this app like a physical remote: anyone holding the
   unlocked phone can control the TV while connected. Don't clear the app's
   data, or you'll need to pair again.

## Compatibility

- **Phones**: Android 5.0 (API 21)+ — essentially every Android phone since
  2014 — up to current Android versions. One universal APK (pure Java/dex,
  no native phone libraries; the TV-side daemon binary is pushed over ADB
  at runtime, so phone CPU architecture doesn't matter).
- **All OEM skins** (Pixel, Samsung, Xiaomi/MIUI, Oppo/OnePlus, Vivo,
  Realme, Motorola, …): the lifetime connection runs as a foreground
  service; on aggressive battery savers, tap **🔋 Battery unrestricted**
  in the Connection panel once so Android exempts the app from kill lists.
- Graceful degradation on older Android: QS tile needs API 24+ (absent
  below), battery prompt needs API 23+, background blur blobs need
  API 31+ (plain circles below), mDNS uses the legacy host getter below
  API 31. Android 12+ Wi-Fi IP restrictions are handled via
  ConnectivityManager link properties (no location permission needed).

## Build

Pure Java, no Gradle. Requires JDK 17/21, Android SDK platform
`android-34`, build-tools 34 (aapt2/zipalign/apksigner) and build-tools 36
(d8), all under `%LOCALAPPDATA%\Android\Sdk` (override with
`ANDROID_HOME`/`ANDROID_SDK_ROOT`).

```powershell
.\build.ps1   # -> build\ganesh-tv-remote.apk
```

Signing uses a local `tvremote.keystore` (created on first build if absent).
**Back up the keystore and keep it private — never commit it** (it's in
`.gitignore`). Override the password with `$env:TVREMOTE_KEYSTORE_PASS`;
future in-place updates must be signed with the same key.

The `assets/evinjectd` ARM binary is prebuilt and committed so a normal
build needs no NDK. To rebuild it from `native/evinject.c` (needs the NDK):

```powershell
$clang = "$env:LOCALAPPDATA\Android\Sdk\ndk\28.2.13676358\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe"
& $clang --target=armv7a-linux-androideabi29 -Os -s -o assets\evinjectd native\evinject.c
```

## Layout

- `src/com/ganesh/tvremote/` — app code (`AdbClient` wire protocol +
  demux + evdev fast path, `RemoteService` lifetime loop, `MainActivity` UI,
  `*Backend` protocol families, `TouchpadView`/`MousePadView`/`VolumeDialView`)
- `native/evinject.c` — TV-side evdev injector + virtual mouse daemon
  (supervisor + `run` modes, FIFO command protocol)
- `res/`, `AndroidManifest.xml` — resources/manifest
- `build.ps1` — aapt2 + javac + d8 + zipalign + apksigner pipeline

## Not covered

- Android 11+ Wireless Debugging (SPAKE2/TLS pairing), Apple TV Companion,
  Cast dongles, and IR-only TVs (most phones have no IR blaster).

## Disclaimer

Personal-use project. It only talks to TVs you pair with on your own LAN.
