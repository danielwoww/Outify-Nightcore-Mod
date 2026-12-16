# Outify Nightcore Mod

A fork of [iTomKo/Outify](https://github.com/iTomKo/Outify) (currently based on **Outify
2.1.0**) that adds nightcore-style playback speed, plus a set of playback fixes.

<p align="center">
  <img src="images/nightcore-player.jpg" alt="Player with the speed slider on the album art" width="300">
</p>

## Download

Get the latest APK from the
[Releases page](https://github.com/danielwoww/Outify-Nightcore-Mod/releases/latest):

| APK | For |
|---|---|
| `…-arm64-v8a.apk` | most phones |
| `…-armeabi-v7a.apk` | older 32-bit phones |
| `…-universal.apk` | either (larger download) |

`SHA256SUMS.txt` lists the checksums of the APKs.

**Installing:** release APKs are signed with this fork's own key (certificate SHA-256
`820b607080e4c077580b34505cc9ad6b9a28890b3b15d75a2655e5d7a70006e7`). The app
has its own ID, `io.github.danielwoww.outify.nightcore`, so it installs next to the official
Outify app. Android won't let a release APK update a self-built debug version, so uninstall
that first.

Releases up to `v2.1.0-nightcore.2` used Outify's ID, `cc.tomko.outify`. Newer versions
install as a separate app instead of updating those, and you will have to log in again.

Like Outify, this mod requires **Spotify Premium**.

## Features

- **Nightcore playback speed:** changing the speed raises (or lowers) tempo *and* pitch
  together, like speeding up a record. Upstream Outify keeps the pitch the same.
- **Speed slider:** an always-visible 0.5x – 3x slider on the album art. It snaps to 0.05
  steps, the speed changes live while dragging, and tapping the speed label resets to 1x.
- **Speed is remembered** across app restarts and updates.
- **Reliable playback on this phone:** when Outify is the playback device, song taps and
  play / next / previous / seek are never silently dropped because librespot still thinks
  another device is active. While another device (PC, speaker) is actually playing, Outify
  controls that device instead (upstream's Connect remote control, since 2.1.0). Nightcore
  speed only applies to audio played on this phone, so pick Outify Nightcore under *Playback devices*
  to play here. The speed slider always shows this phone's speed.
- **Playback stability fixes:** no more random stops, no ANR kill while waiting for
  playback, and no dropouts at high speeds. See below.
- **Spotify Connect fixes:** Outify keeps one entry in Spotify's device list, handing
  playback to Outify from another device works reliably, and *Play next* no longer makes
  the current song jump back.

## Technical details

### Nightcore playback speed
Upstream Outify uses Media3's `SonicAudioProcessor`, which changes speed while keeping the
pitch (time-stretch). This mod removes Sonic and *resamples* instead.

`playback/AudioEngine.kt`:
- **Preferred path:** `AudioTrack.setPlaybackRate(sampleRate * speed)`. Android's own
  resampler does the work. It sounds good and costs no CPU or allocations.
- **Fallback:** some devices reject rates above ~2x their native output rate. In that case a
  software linear-interpolation resampler is used. It keeps its fractional position and the
  last frame between PCM chunks so there are no clicks at chunk boundaries, and it reuses
  its output buffer.
- The `AudioTrack` buffer is sized for the maximum speed. At N x the track drains N times
  faster, and a 1x-sized buffer underran at 3x.

`playback/Player.kt` reports `PlaybackParameters(speed, pitch = speed)` to media controllers.

### Speed slider
`ui/screens/player/PlaybackSpeedControl.kt` replaces upstream's preset buttons and
custom-speed sheet with the slider. `ui/screens/player/PlayerContent.kt` shows it on the
album art permanently, so it no longer needs a tap on the cover to appear.

### Speed is remembered
The speed is stored in DataStore (`playback_speed` in `SettingsRepository`). `Player`
restores it on startup without overwriting a speed the user already changed while it
loaded. It saves changes debounced, so dragging the slider writes once when it settles.
Since upstream 2.1.0 rebuilds `PlaybackState` whenever Connect ownership changes, the speed
lives in its own `PlaybackStateHolder.localSpeed` flow. Every state not owned by a remote
device gets that speed, `AudioEngine` and the persistence read it directly, and a remote
device's speed is never saved over it.

### Reliable playback on this phone
librespot ignores every command except Activate/Transfer while another Spotify Connect
device (PC, speaker, web player) is the active device:

```
SpircCommand::... will be ignored while Not Active
```

Smart transfer deliberately doesn't take over on startup when another device is active,
so tapping a song used to do nothing until Outify was picked manually under *Playback
devices*. In `core/spirc/SpircWrapper.kt`:
- `makeThisDeviceActive()` sends `Activate` before every user-started playback (`load`,
  `shuffleLoad`, `localLoad`, `setQueue`). It's always sent, because the active-device flag
  can be stale, and librespot ignores it when already active.
- `takeOverIfInactive()` transfers the Connect session (track, queue, position) here before
  play / next / previous / seek. Without it those commands were ignored, and the native
  command watchdog restarted the whole runtime after 30 s, interrupting playback.
- Since upstream 2.1.0 both only run on the local branch: when the Connect state says
  another device owns playback, upstream's `routeRemote()` / `dispatchPlaybackLoad()` send
  the command to that device instead, and never fall back to taking over.

### Fix: ANR kill while waiting for playback
`PlaybackService` used to be started with `startForegroundService()`. Media3 only calls
`startForeground()` once audio actually plays. If playback never started (for example, no
device selected), Android killed the app:

```
ANR in cc.tomko.outify
Reason: Context.startForegroundService() did not then call Service.startForeground()
```

The service is now started with a plain `startService()` while the app is visible. Only if
Android refuses that (background start) is `startForegroundService()` used. In that case
`PlaybackService.onStartCommand` satisfies it immediately with a short-lived placeholder
notification. If Android 12+ refuses the foreground start as well, the error is caught
instead of crashing.

### Fix: random playback stops
`PlaybackService` requested audio focus on its own, next to `Player`'s Media3
`AudioFocusManager`. Android tracks focus per listener, even within one app. When the
service was created while audio was already playing (e.g. playback transferred from another
device, or the service recreated), the player received `AUDIOFOCUS_LOSS` and paused. The
service no longer requests focus, and `Player` handles it alone.

### Poor connectivity mode

Under **Settings > Playback**, poor connectivity mode is on by default. It increases
the current track's read-ahead target from 5 to 30 seconds of source audio. At 1.4x,
30 seconds covers about 21 seconds of listening if the buffer is full. Skipping can
use more data. Restart the app after changing this setting because librespot reads
its fetch parameters once per process.

When the streaming session drops, Outify keeps the current local decoder alive while
it delivers audio, for up to 30 seconds (5 seconds with the mode off). Once Android validates
the network, Outify reconnects without waiting out that timer. A pause, loss
of local ownership, or a 1.5 second stall also ends the grace period. If the decoder is still delivering audio when the network returns, Outify
keeps that decoder running and attaches the new Connect session to its live
position. Reconnection still respects pause intent and Connect transfer settings.
For playback inherited from Spotify without a saved context, recovery uses the
current track and known upcoming queue. If the decoder stalls, a fresh load uses
the latest reported position. If native recovery fails, the mode allows one more
retry after Android validates the network. Starting another track or launching the app offline still requires
a connection to Spotify.

For a debug build, read the private trace with
`adb shell run-as io.github.danielwoww.outify.nightcore tail -n 80 cache/playback.log`. Look for
`Internet validated=false`, `Playing buffered audio`, and the Connect state changes.
On a short outage with local audio playing, expect `Rebuilding with live decoder=true`
in the trace and `Reattached Connect to the running decoder` in logcat. Check that
a pause during a dropout stays paused after reconnection.

Keeping the decoder through a reconnect needs a librespot change too
(`playback/src/player.rs`, `connect/src/spirc.rs`). It is on the submodule's branch,
`nightcore/live-decoder-reconnect`, on top of the autoplay fix below.

### Fix: one Connect device ID
Every session rebuild used to create a new random Connect device ID, so Spotify's device
list filled up with stale "Outify" entries. `rust/librespot-ffi/src/session.rs` now creates
the ID once, stores it in the app's files dir and reuses it for every session.

### Fix: taking playback over from another device
When another device (e.g. the Spotify app) hands playback to Outify, the native player
activates before the Dealer cluster update reaches the device roster. The app kept treating
the old device as active, muted local output and sent song taps to it. The FFI layer now
tracks native activation per runtime and reports this device as active until the roster
catches up, and `SpircController` waits up to 3 s for that snapshot instead of checking once.

### Fix: "Play next" jumped back
*Play next* ("Inserted to queue") passed the inserted track to `setQueue` as the playing
track. librespot's `handle_set_queue` then set the current track again and seeked to its
wall-clock position estimate, which lags the real position above 1x (the player only
corrects it when playback falls behind), so the song stalled and jumped back a few seconds.
`SpircWrapper.playNext()` now passes no playing track, so only the upcoming tracks are
replaced. Trade-off: librespot clears its previous-tracks history on that path, so
*previous* restarts the current song after an insert. The full fix belongs in librespot and
was reported as [iTomKo/Outify#60](https://github.com/iTomKo/Outify/issues/60).

### Fix: playback stopped after the autoplay songs
After an album or playlist ends, autoplay plays a batch of similar songs and fetches the
next batch when they run low. librespot added that batch to the album's list, which playback
had already left, so once the first batch (about 50 songs) was used up playback stopped and
jumped back to the first autoplay song, paused. librespot now adds it to the autoplay list
(`connect/src/state/context.rs`, `connect/src/context_resolver.rs`). This is a librespot
change, so the `rust/deps/librespot` submodule points at
[danielwoww/librespot](https://github.com/danielwoww/librespot). The fix is proposed
upstream as [iTomKo/librespot#4](https://github.com/iTomKo/librespot/pull/4).

### What's upstream
The default-device activation and the ANR fix were contributed back and merged as
[iTomKo/Outify#50](https://github.com/iTomKo/Outify/pull/50). The "Play next" bug is
reported as [iTomKo/Outify#60](https://github.com/iTomKo/Outify/issues/60). The other fixes
(audio focus, transport-control takeover, always-activate, background-start crash, Connect
device ID, takeover from another device) are currently fork-only. The autoplay fix is
proposed as [iTomKo/librespot#4](https://github.com/iTomKo/librespot/pull/4).

## Building on Windows

Prerequisites:
- JDK 17 (e.g. Eclipse Adoptium Temurin 17)
- Android SDK with NDK 29.x (Android Studio's SDK manager)
- Visual Studio 2022 with the C++ workload (MSVC linker, needed by Rust build scripts)
- Rust via rustup (`winget install Rustlang.Rustup`). The toolchain version and Android
  targets are pinned in `rust/rust-toolchain.toml` and installed automatically.
- `cargo install cargo-ndk`

### 1. Clone
```bash
git clone --recurse-submodules https://github.com/danielwoww/Outify-Nightcore-Mod
cd Outify-Nightcore-Mod
```

### 2. Spotify credentials
Copy `keystore.properties.example` to `keystore.properties` and fill in your Spotify app's
client ID and secret (see [CONTRIBUTING.md](./CONTRIBUTING.md)). This file is gitignored,
so never commit it. The values are compiled into the APK.

### 3. Build the native librespot library
From Git Bash:
```bash
export ANDROID_NDK_HOME="$LOCALAPPDATA/Android/Sdk/ndk/<29.x version>"
cd rust/librespot-ffi
cargo ndk -t arm64-v8a -t armeabi-v7a --platform 21 -o ../../app/src/main/jniLibs build --release
cd ../..
```
This produces `app/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/liblibrespot_ffi.so`. Rebuild
it whenever the Rust code or the `rust/deps/librespot` submodule changes (e.g. after
merging upstream).

> `build-librespot.ps1` does the same, but under Windows PowerShell 5.1 it aborts on
> cargo's normal progress output (`$ErrorActionPreference = "Stop"` treats stderr as an
> error). Use the command above or PowerShell 7.

**Non-ASCII Windows user name:** if your user folder contains characters like `ë`, linking
fails with `ld.lld: error: cannot open C:/Users/...` for `crtbegin_so.o`, the Rust standard
library and `-lc` / `-llog`. Pointing the environment at ASCII junctions isn't enough,
because `rustc` and the NDK's `clang` resolve junctions back to the real path. Create the
junctions once (from `cmd`), then pass both sysroots explicitly:
```bat
mklink /J C:\asdk "%LOCALAPPDATA%\Android\Sdk"
mklink /J C:\rustup-ascii "%USERPROFILE%\.rustup"
```
```bash
T="C:/rustup-ascii/toolchains/<toolchain, e.g. 1.97.1-x86_64-pc-windows-msvc>"
N="C:/asdk/ndk/<29.x version>/toolchains/llvm/prebuilt/windows-x86_64"
F="--sysroot=$T -Clink-arg=--sysroot=$N/sysroot -Clink-arg=-resource-dir=$N/lib/clang/<clang version, e.g. 20>"
export RUSTUP_HOME="C:/rustup-ascii" ANDROID_SDK_ROOT="C:/asdk" ANDROID_HOME="C:/asdk" \
  ANDROID_NDK_HOME="C:/asdk/ndk/<29.x version>" ANDROID_NDK_ROOT="C:/asdk/ndk/<29.x version>" \
  CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="$F" \
  CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="$F"
cd rust/librespot-ffi
cargo ndk -t arm64-v8a -t armeabi-v7a --platform 21 -o ../../app/src/main/jniLibs build --release
```

### 4. Build the APK
```bash
export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-17.<version>-hotspot"
./gradlew assembleDebug
```
APKs land in `app/build/outputs/apk/debug/` (`arm64-v8a` for most phones, plus
`armeabi-v7a` and `universal`).

If Gradle fails with `java.io.IOException: Unable to establish loopback connection`, the
JDK can't create its local socket in your temp folder (this happens with non-ASCII
characters in the Windows user name). Point it at an ASCII path:
```bash
mkdir -p .gradle/tmp
export JAVA_TOOL_OPTIONS="-Djdk.net.unixdomain.tmpdir=$(pwd -W)/.gradle/tmp"
```
With such a user name, `./gradlew testDebugUnitTest` may also fail with
`Could not find or load main class worker.org.gradle.process.internal.worker.GradleWorkerMain`.
The test worker fails to start, so no tests run. The tests themselves haven't failed, and
the app build isn't affected.

`gradle.properties` sets `org.gradle.java.installations.auto-download=false`, so Gradle
uses your installed JDK 17 instead of downloading toolchains.

### 5. Install
```bash
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```
Debug builds are signed with your local debug key (`~/.android/debug.keystore`). Keep using
the same PC/key, or Android will refuse to update over an existing install.

### 6. Release build
`./gradlew assembleRelease` builds minified APKs in `app/build/outputs/apk/release/`.
They are signed with a release key when these environment variables are set. Otherwise
they fall back to the debug key:

```bash
ANDROID_KEYSTORE_FILE=C:/path/to/release.jks
ANDROID_KEYSTORE_PASSWORD=...
ANDROID_KEY_ALIAS=...
ANDROID_KEY_PASSWORD=...
```

Keep these values in a file outside the repository and load it before building:
```bash
set -a; . /c/path/to/signing.env; set +a
./gradlew assembleRelease
```

Create a key once with
`keytool -genkeypair -keystore release.jks -storetype PKCS12 -alias outify -keyalg RSA -keysize 4096 -validity 10000`.
Back up the keystore and its password. Without them, later releases can't update existing
installs. APKs signed with a different key than the installed app (e.g. debug vs. release)
can't update it in place, so the app must be uninstalled first.

**Credentials in public releases:** the Spotify client ID and secret from
`keystore.properties` are compiled into the APK and can be extracted from it. If they are
ever misused, rotate the secret in the Spotify developer dashboard and rebuild.

### 7. Publishing a release
Tags follow `v<upstream version>-nightcore.<n>`, e.g. `v2.1.0-nightcore.1`.
Set `modVersion` in `app/build.gradle.kts` to the same `<n>` before building: the app's update
check compares it with the latest release's tag.
```bash
git tag -a v2.0.0-nightcore.2 -m "..." && git push origin v2.0.0-nightcore.2
gh release create v2.0.0-nightcore.2 --title "..." --notes-file notes.md <apks> SHA256SUMS.txt
```

## Keeping up with upstream
```bash
git remote add upstream https://github.com/iTomKo/Outify   # once
git fetch --no-recurse-submodules upstream
git merge upstream/master
git submodule update --init rust/deps/librespot
```
Then rebuild the native library (step 3) and the APK. The native library must be built from
source: this fork changes `rust/librespot-ffi` (Connect device ID, takeover from another
device), so the library in upstream's official APK lacks those fixes. The
`rust/deps/librespot` submodule points at
[danielwoww/librespot](https://github.com/danielwoww/librespot): upstream's librespot plus the
autoplay fix ([iTomKo/librespot#4](https://github.com/iTomKo/librespot/pull/4)) and the
live decoder reconnect (branch `nightcore/live-decoder-reconnect`).

When upstream moves its librespot pointer, a merge conflicts on `rust/deps/librespot`. Rebase
the fix branch in `danielwoww/librespot` onto upstream's new librespot commit, push it, and
commit the rebased commit. Once #4 is merged upstream, only the reconnect commit is left to rebase. If the librespot commit
upstream points at isn't public yet (this happened with 2.1.0), the library can't be rebuilt
until it is.

Files to check when upstream changes them: `playback/AudioEngine.kt`, `playback/Player.kt`,
`core/spirc/SpircWrapper.kt`, `core/spirc/SpircController.kt`, `services/PlaybackService.kt`,
`ui/screens/player/PlaybackSpeedControl.kt`, and in `rust/librespot-ffi/src/`: `session.rs`,
`spirc.rs` and `remote_playback.rs`.

## License
Outify is licensed under [GPL-3.0](../LICENSE), and so is this fork. The full source of
every release is in this repository.
