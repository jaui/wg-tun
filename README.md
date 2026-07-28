# wg-tun

Android app that carries WireGuard traffic over [wstunnel](https://github.com/erebe/wstunnel),
replacing the previous setup of *wstunnel-cli under Termux + the official WireGuard app*.

See [PLAN_wstunnel_wireguard.md](PLAN_wstunnel_wireguard.md) for the full design and the
phased roadmap.

## Status

**Phase 4 complete.** Profiles are stored in Room, the transport restarts itself with backoff
when it drops, and a quick-settings tile toggles the active profile.

Import the WireGuard app's ZIP export (or a single `.conf`) and the whole connection is driven
from here: wstunnel comes up first, and only once it reports its local UDP listener does
WireGuard start on top of it. Leaving the config empty keeps the phase 1 arrangement — the app
is then a pure transport and the official WireGuard app drives the tunnel.

### Profiles

Each profile holds its own transport settings and WireGuard config, plus a **Route through
wstunnel** switch: off runs WireGuard straight at its original endpoint with nothing rewritten,
which is the same tunnel without the transport.

**Only one profile can be active at a time**, and that is not a policy choice: `GoBackend` tears
down a running tunnel before bringing up another, and Android permits a single `VpnService`.
The active profile is therefore stored once, not as a per-row flag that could contradict itself.

An existing single configuration from phases 1–3 is migrated into the profile table on first
launch, so an upgrade does not silently present an empty app.

### State machine

```
IDLE → STARTING → WS_UP → WG_UP
                    ↘ DEGRADED (wstunnel died) → restart with backoff
```

`WS_UP` is a resting state, not just a step: without a WireGuard config the app is a pure
transport. In `DEGRADED` the WireGuard interface is deliberately **left up** — its endpoint is
loopback, so it resumes by itself once the transport returns, and tearing it down would drop
every connection over an outage that is usually momentary.

## Using it

1. Install the APK on an **arm64 device** (see the ABI note below).
2. Enter the server URL, e.g. `wss://<host>:443`. The HTTP upgrade path prefix is **optional** —
   fill it in only if the server was started with one.
3. Either:
   - **import the WireGuard app's ZIP export** (or paste a `.conf`) and press *Start*. Confirm
     the VPN dialog. The state chip goes to *Connected*. Endpoint, MTU, keepalive and the
     excluded package are rewritten for you — import the original file unchanged; or
   - **leave it empty** and press *Start* for transport-only mode. The chip goes to
     *Transport up*; then point the official WireGuard app at `127.0.0.1:51820` with `MTU 1280`.

Grant the battery-optimisation exemption when the app offers it, otherwise Android will
eventually kill the transport in the background.

### What the rewrite does

| Field | Value | Why |
|---|---|---|
| `Endpoint` | `127.0.0.1:<local port>` | points at the local wstunnel listener |
| `MTU` | 1280 | the extra encapsulation otherwise causes UDP fragmentation |
| `ExcludedApplications` | this package added | breaks the routing loop |
| `ListenPort` | dropped | would collide with the local listener |
| `PersistentKeepalive` | 25 | holds the UDP session open through the tunnel |

The imported text is stored verbatim and the tunnelled variant is derived on each start, so the
original stays the source of truth. Multi-peer configs are rejected for now: only one endpoint
can be pointed at the local listener.

### What the import does and does not fill in

The ZIP export is flat — one `.conf` per tunnel, file name = tunnel name. Every entry is parsed
with the WireGuard library's own parser; a broken one is reported next to the others rather than
failing the whole import, and names are trimmed to WireGuard's rules (15 characters from
`[a-zA-Z0-9_=+.-]`) with the rename shown.

From the original `Endpoint`, **only the host** is used, and only to pre-fill an empty server
field, as `wss://<host>:443`. Two things are deliberately not derived from it:

- **the port** — the endpoint port is WireGuard's UDP port and says nothing about where wstunnel
  listens, so 443 is assumed;
- **`remoteHost` / `remotePort`** — the server runs with `--restrict-to localhost:51820`, so from
  its point of view the forwarding target is its own loopback. Taking the public address from the
  config would produce a setting that looks right and never works.

## Build

```powershell
.\gradlew.bat :app:assembleDebug      # emulator-capable, carries x86_64 too
.\gradlew.bat :app:assembleRelease    # arm64-only, signed if keystore.properties exists
```

Requires JDK 17+ (JDK 21 is used here) and an Android SDK with platform 37.
Gradle, AGP and Kotlin versions are pinned in [gradle/libs.versions.toml](gradle/libs.versions.toml).

### Signing the release

`keystore.properties` in the repository root supplies the signing material:

```properties
storeFile=C:/dev/wg-tun/keystore/wgtun-release.jks
storePassword=...
keyAlias=wgtun
keyPassword=...
```

Both that file and `keystore/` are gitignored. Without them the release build still succeeds,
just unsigned — so a fresh clone is not blocked.

**Keep the keystore.** Android only accepts an update signed with the same key; losing it means
the app can be reinstalled from scratch but never upgraded in place.

## Tests

```powershell
.\gradlew.bat :app:testDebugUnitTest          # JVM: unit tests + Compose UI tests via Robolectric
.\gradlew.bat :app:connectedDebugAndroidTest  # same UI tests on a device or emulator
```

The Compose UI tests live in `app/src/sharedTest/java` and are compiled into **both** variants,
so one body of tests covers the fast JVM loop and the real runtime. Note that with AGP 9 the
shared directory has to be wired up via `sourceSets[...].kotlin.srcDir` — hanging it off `.java`
is accepted silently but the tests then never run.

## Emulator

The app is arm64-only, but x86_64 system images from API 30 onward ship ARM binary translation
(`libndk_translation`, hooked in through `binfmt_misc`), which covers executables and not just
shared objects. Verified on `system-images;android-36;google_apis;x86_64`: the arm64-only APK
installs, and `libwstunnel.so --version` prints `wstunnel-cli 10.6.2`.

One consequence worth knowing, because it silently broke orphan cleanup: under translation
`binfmt_misc` rewrites the command line, so `/proc/<pid>/cmdline` starts with the translator
and the real binary only appears in later arguments:

```
/system/bin/ndk_translation_program_runner_binfmt_misc_arm64
/data/app/.../lib/arm64/libwstunnel.so      <- argv[1]
/data/app/.../lib/arm64/libwstunnel.so      <- argv[2], the real argv[0]
client ...
```

`WstunnelProcess.killOrphans` therefore matches the binary against every argument, not just
`argv[0]`.

**wireguard-go does not survive the translator.** `libwg-go.so` dies with `SIGILL` inside
`berberis::UndefinedInsnThunk` — an instruction Berberis does not implement. Debug builds
therefore also carry `x86_64`, so the WireGuard libraries run natively on the emulator while
wstunnel keeps being translated. Release builds stay arm64-only. The staging of the arm64
wstunnel binary into the x86_64 folder is done by the `emulatorWstunnelBinary` Gradle task, not
by a second copy in the repository.

The WireGuard bring-up test needs VPN consent, which cannot be clicked from a test:

```powershell
adb shell appops set com.github.jaui.wgtun.debug ACTIVATE_VPN allow
```

Without it that test skips rather than fails.

### End-to-end against a real server

`RealServerE2ETest` is the only test that proves the whole chain: it waits for wireguard-go to
report an actual handshake and non-zero received bytes. It skips unless a server and config are
supplied, and it never writes the config to the app's DataStore, so no key material is left on
the device.

```powershell
$b64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes('C:\dev\wg-tun\config\wg.conf'))
adb shell "am instrument -w \
  -e class com.github.jaui.wgtun.tunnel.RealServerE2ETest \
  -e serverUrl 'wss://<host>:443' -e wgConfigB64 '$b64' -e mtu 1280 \
  com.github.jaui.wgtun.debug.test/androidx.test.runner.AndroidJUnitRunner"
adb logcat -d -s E2E:I
```

```powershell
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
& "$sdk\cmdline-tools\latest\bin\avdmanager.bat" create avd -n wgtun-api36 `
    -k "system-images;android-36;google_apis;x86_64" -d pixel_7
& "$sdk\emulator\emulator.exe" -avd wgtun-api36
```

Confirm the image really advertises the ABI before trusting a result:

```powershell
adb shell getprop ro.product.cpu.abilist   # must contain arm64-v8a
```

## TLS certificate verification is off by default

wstunnel does not verify the server certificate unless `--tls-verify-certificate` is passed, and
this app follows that default. That was measured, not assumed: with the flag, wstunnel loops
forever on `Doing TLS handshake` and never completes the upgrade; the identical run without it
connects on the first attempt.

Defaulting it on would therefore have broken every existing setup. It is defensible here in a way
it would not be for an ordinary HTTPS client — WireGuard inside the tunnel authenticates and
encrypts end to end, so the transport's TLS is not the security boundary. An attacker who
intercepts it still cannot read or forge VPN traffic, but they can confirm and disrupt the
tunnel, so switch it on for servers whose certificate actually validates.

## Throughput: MTU 1280 vs 1420

Measured with `iperf3` from `adb shell` through a real tunnel, emulator → wss:443 → server.
Three runs each, download direction (`-R`), 12 s per run:

| MTU | runs (Mbit/s) | mean | spread |
|---|---|---|---|
| 1280 | 20.8 / 19.2 / 19.4 | **19.8** | 1.6 |
| 1420 | 21.9 / 19.7 / 16.9 | **19.5** | 5.0 |

Upload was 2.00 vs 1.97 Mbit/s — identical, and clearly capped by something else on that path.

**No measurable difference.** The 1420 spread alone swallows the gap, so the ~14 % edge that the
first single run seemed to show was noise. 1280 stays the default: it matches the server's `wg0`,
it is the safe value against fragmentation, and it costs nothing here.

Two caveats before generalising this. The measurement ran through the emulator's NAT on a guest
network whose uplink looks like the real ceiling (the ~20/2 Mbit/s asymmetry is not the tunnel).
And a mobile path with a smaller path MTU is exactly where 1420 would start to fragment and 1280
would pull ahead — this measurement cannot see that. The field is there so it can be re-measured
rather than argued about.

Note that the throughput cannot be measured from inside the app: its own package is in
`ExcludedApplications`, so any socket it opens bypasses the tunnel it just built. Measure from
`adb shell` or a separate app.

## The wstunnel binary

`app/src/main/jniLibs/arm64-v8a/libwstunnel.so` is the upstream **v10.6.2** `android_arm64`
release binary, committed as-is so the repo builds without network access.

To re-fetch or bump it:

```powershell
pwsh tools/fetch-wstunnel.ps1          # download, verify SHA256 + ELF header, install
pwsh tools/fetch-wstunnel.ps1 -Verify  # only check the committed binary
```

Two things about that file are load-bearing:

- **The `lib*.so` name.** `nativeLibraryDir` is the only directory an unrooted app may execute
  from since Android 10, and only files matching that pattern are extracted there.
- **`packaging { jniLibs { useLegacyPackaging = true } }`** in `app/build.gradle.kts`. Without it
  the binary stays compressed inside the APK and is never unpacked — there would be nothing to run.

## ABI support

arm64-v8a only. Upstream publishes an `android_arm64` build and nothing else, so `armeabi-v7a`
and `x86_64` would require cross-compiling wstunnel from its Rust sources. A standard x86_64
emulator therefore cannot run this app's tunnel.

## Licences

- wstunnel — see `tools/download/LICENSE` after fetching, or the upstream repository
- `com.wireguard.android:tunnel` — Apache 2.0 (only the official WireGuard *UI* is GPLv2)
