# wg-tun

[![Release](https://img.shields.io/github/v/release/jaui/wg-tun?label=release&color=1f6feb)](https://github.com/jaui/wg-tun/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/jaui/wg-tun/total?label=downloads&color=2da44e)](https://github.com/jaui/wg-tun/releases)
![Android](https://img.shields.io/badge/Android-8.0%2B-3ddc84?logo=android&logoColor=white)
[![ABI](https://img.shields.io/badge/ABI-arm64--v8a-lightgrey)](#abi-support)
[![Last commit](https://img.shields.io/github/last-commit/jaui/wg-tun?label=last%20commit)](https://github.com/jaui/wg-tun/commits/main)

Android app that carries WireGuard traffic over [wstunnel](https://github.com/erebe/wstunnel),
replacing a setup of *wstunnel-cli under Termux + the official WireGuard app* with a single app.

Useful where UDP is blocked but TCP 443 is not — a guest network, a hotel, a mobile carrier that
filters. WireGuard's UDP is wrapped in a websocket over TLS and unwrapped on the server.

```mermaid
flowchart TD
    apps["Other apps"]
    tun["tun0 — VpnService"]
    subgraph wgtun["wg-tun — own UID"]
        direction LR
        wg["wireguard-go<br/>GoBackend"]
        ws["wstunnel<br/>child process"]
        wg -->|"UDP 127.0.0.1:51820"| ws
    end
    srv["wstunnel server<br/>wss:// TCP 443"]

    apps --> tun
    tun --> wg
    ws --> srv
```

---

## Using it

1. Install the APK on an **arm64 device** (see [ABI support](#abi-support)).
2. Tap **+** and add a tunnel: from a file (a WireGuard ZIP export, a single `.conf`, or a
   photograph of a QR code), by scanning a QR code, or from scratch.
3. Open it, tap the pencil, and fill in the **wstunnel** card: the server URL,
   e.g. `wss://<host>:443`. The HTTP upgrade path prefix is **optional** — fill it in only if the
   server was started with one.
4. Flip the switch on the row. Confirm the VPN dialog. The row says *Connected* once the server
   has answered through the tunnel, see [Connected](#is-it-actually-working).
   A profile with **no WireGuard config** is transport-only: it stops at *Transport up*, and the
   official WireGuard app is then pointed at `127.0.0.1:51820`, `MTU 1280`.
5. Grant the battery-optimisation exemption from *Settings*, or Android will eventually kill the
   transport in the background.

A quick-settings tile switches the active profile on and off and shows its name. Add it from the
tile editor in the shade; if VPN consent has not been granted yet it opens the app, because a tile
cannot show that dialog. On a locked device, switching *on* works right away, switching *off* asks
for the device to be unlocked first — otherwise anyone holding the phone could drop the protection.
The same goes for *Stop* in the notification. Since Android 12 the system asks for that itself;
before, a tap on the locked device does nothing and is noted in the log.

### Screens

Laid out after the official WireGuard app, so the two work the same way where they do the same
thing:

| Screen | What is on it |
|---|---|
| **Tunnel list** | one row per profile, name and switch; long-press for multi-select (delete, export); **+** opens the add sheet; overflow has *Export all*, *Log*, *Settings* |
| **Detail** | read-only cards: *Interface*, ***wstunnel***, one per *Peer* — with live counters while the tunnel is up — and last the whole thing as text; overflow shows the QR code, exports, or deletes |
| **Editor** | the same cards, editable, plus a collapsed *Raw configuration* field |
| **Log** | wstunnel's output and the app's own notes, with ANSI colours rendered |
| **Settings** | export all, log, blocking traffic after a failure, battery optimisation, version |

Three things differ from the original on purpose. The *wstunnel* card has no counterpart there — it
is a third section of the configuration. The running row and the detail screen show *what* the
tunnel is doing (`Connecting…`, `Transport up`, `Transport lost, reconnecting…`) or why it failed,
because wg-tun has states between off and on that belong where the user is looking rather than only
in the log. And the detail screen ends with the whole configuration as text — collapsed, and
showing the *export* form, comment block included, so the format is checkable rather than something
to take on trust.

### Is it actually working?

An interface can be "up" and carrying nothing, and that is not a hypothetical — a split-tunnel
config routes only the home network, so the public IP stays the carrier's and every page still
loads. The *Peer* card answers it directly while the tunnel runs:

```
Latest handshake    20 seconds ago
Transfer            ↓ 4.0 MiB   ↑ 812 KiB
```

WireGuard rekeys about every two minutes while there is traffic, so a handshake older than three
minutes is shown in amber: nothing is getting through, or nothing was sent. `never` means there
has not been one yet, and says whether that is because nobody answered or because nothing was sent.

**The app only says *Connected* once the server has answered**, in the list, the tile and the
notification. Everything WireGuard counts as received is authenticated, so a handshake or any
received byte is proof; an interface that is up is not. Until then it says *Waiting for the
server*. If the device keeps sending for half a minute without an answer, it says that the server
does not answer — also later on, when a connection that worked stops doing so. The tunnel stays up
meanwhile and holds the traffic back. A direct profile without `PersistentKeepalive` stays at
*Waiting for the server* until there is something to send, because WireGuard does not call before
that.

Half a minute is enough because WireGuard acknowledges data within ten seconds, if need be with an
empty packet, and asks for a new handshake if that does not come. Its keepalives are the exception:
nobody has to answer those, so they do not count (`PeerWatch`). What follows from that:

- **On an idle connection it takes longer** to notice that the server is gone, up to about four
  minutes with a keepalive: it takes the next handshake to come due. Without a keepalive and
  without traffic there is nothing to notice it by, and *Connected* stays.
- **With several peers each one counts.** One that is being sent to and does not answer is named, and
  the profile is not called connected, even if the others work. A peer nothing is sent to is not
  taken for broken.
- **After a change of network** a quarter of a minute of silence is enough to go back to *Waiting for
  the server*, and ten seconds without any network. A change the connection survives does not show.

None of this starts or stops anything, it only decides what is displayed.

The counters come from `Backend.getStatistics`, polled every two seconds by `TunnelService` — not by
`TunnelOrchestrator`, where a `delay` loop on the injected scope would keep `advanceUntilIdle()`
from ever finishing and hang every test of the state machine.

### Profiles

Each profile carries its own transport settings and WireGuard config, plus a **Route through
wstunnel** switch.

There is **one name**. The profile name is what you type; the network interface's name — what
Android's VPN settings show, `[a-zA-Z0-9_=+.-]{1,15}` — is derived from it by
`WgTunnel.sanitiseName`, and the editor says what it will be. It used to be a second field, which
carried no decision the first had not already made and was read as a duplicate of it. For the same
reason the export's comment block has no `TunnelName` key: two copies of one thing can disagree.

**Off, the app behaves like the official WireGuard app.** The config is used exactly as written —
no endpoint rewrite, no forced MTU, no excluded package, and wstunnel is never started. Multi-peer
configs are accepted, because the one-peer rule is a wstunnel constraint (the forwarder points a
single endpoint at the local listener), not a WireGuard one. Importing a multi-peer config
therefore produces a direct profile rather than an error, and the switch is locked off for it with
the reason given.

The wstunnel card stays on screen either way, greyed out with a *Tunnel off* notice. It was hidden
at first, and that was wrong: a server URL and a path prefix that vanish look deleted, and the
only way to check they had survived would have been to switch the transport back on.

**Only one profile can be active at a time.** That is not a policy choice: `GoBackend` tears down
a running tunnel before bringing up another, and Android permits a single `VpnService`. The
active profile is therefore stored once, rather than as a per-row flag that could contradict
itself. It is the one that was switched on last, and what the tile starts; adding or importing
another profile does not change it. Switching on a second profile stops the first.

Editing the running profile does not touch its tunnel. The app offers to restart it after saving.
Deleting it stops the tunnel first.

A single configuration from an earlier version is migrated into the profile table on first
launch, so an upgrade does not silently present an empty app. The old values are only deleted once
a profile holds the same configuration, server and path prefix. If there are other profiles
already, they become one more, called *Imported*, and the active profile stays the one it was.

### What a profile needs to start

A config can be valid for WireGuard and still carry nothing: without `AllowedIPs` Android routes
no traffic into the tunnel, and everything goes past it while the interface is up. The same check
therefore applies in the form, to the raw text, on import and on every start:

- through wstunnel, the peer needs `AllowedIPs`; its endpoint is replaced anyway,
- directly, at least one peer needs both `AllowedIPs` and an `Endpoint`. Further peers may lack an
  endpoint, because they may be the ones that call,
- `IncludedApplications` with nothing but this app in it is refused with wstunnel: the app has to be
  taken off that list, and an empty list means *all apps* to Android.

`AllowedIPs` for a few networks only are a choice and accepted. A stored profile that fails the
check stays where it is, can be edited, and says what is wrong when it is switched on. The same
goes for a user name or password in the server URL or proxy with an unencoded `/`, `?` or `#`, and
for a path prefix with a space or another character that cannot be sent in a path.

### What the import rewrites

The ZIP export is flat — one `.conf` per tunnel, file name = tunnel name. Every entry is parsed
with the WireGuard library's own parser; a broken one is reported next to the others instead of
failing the import. The profile keeps the file's name as it is; only the network interface's name
is trimmed to WireGuard's rules (15 characters from `[a-zA-Z0-9_=+.-]`).

A file from somebody else can carry transport settings as well (see below). They are applied, and
the ones that decide who gets to see the connection — a server URL without encryption (`ws://`),
certificate verification that is off, a local bind address other devices can reach, a proxy, a
forwarding target other than the server itself, a log level — are listed after the import. A plain
WireGuard config says nothing about certificates either. It is imported with verification off, as
ever, and the list says so.

| Field | Value | Why |
|---|---|---|
| `Endpoint` | `127.0.0.1:<local port>` | points at the local wstunnel listener |
| `MTU` | 1280 (configurable) | the extra encapsulation otherwise causes UDP fragmentation |
| `ExcludedApplications` | this package added | breaks the routing loop |
| `ListenPort` | dropped | would collide with the local listener |
| `PersistentKeepalive` | 25 | holds the UDP session open through the tunnel |

The imported text is stored verbatim and the tunnelled variant derived on each start, so "direct
or through the tunnel" stays a switch rather than a destructive import. **None of the above
happens with the switch off** — the config goes to `GoBackend` exactly as it came in.

From the original `Endpoint`, **only the host** is used, and only to pre-fill an empty server
field as `wss://<host>:443`. Two things are deliberately *not* derived from it:

- **the port** — the endpoint port is WireGuard's UDP port and says nothing about where wstunnel
  listens, so 443 is assumed;
- **`remoteHost` / `remotePort`** — the server runs with `--restrict-to localhost:51820`, so from
  its point of view the forwarding target is its own loopback. Taking the public address from the
  config would produce a setting that looks right and never works.

Multi-peer configs cannot be tunnelled — only one endpoint can be pointed at the local listener —
so they are imported as direct profiles instead of being refused.

### Export, and the `# [WSTunnel]` block

Exports come back out in the same shape they went in: a flat ZIP, one `.conf` per profile, plus
a single-`.conf` and a QR-code route for one profile at a time. All of them are gated behind
`BiometricPrompt` — an export carries every private key, and on wg-tun also the path prefix. So is
showing the configuration as text, which is the same thing on screen. A device without any screen
lock has nothing to ask for and is not held up.

Keys copied as text are marked as sensitive, so that Android 13 and later does not show them in its
clipboard preview. A server URL with a user name and password in it cannot be copied from the
editor at all, only edited and pasted over: what is hidden behind dots there would come out as text.

The wstunnel settings ride along as a block of **comments** at the top of the file:

```
# [WSTunnel]
# Name = Zuhause
# ServerUrl = wss://vpn.example.net:443
# PathPrefix = s3cr3t
# TlsVerify = true

[Interface]
PrivateKey = ...
```

Comments, not a real `[WSTunnel]` section, and that is forced rather than chosen.
`com.wireguard.config.Config.parse` strips everything from `#` onwards, but throws
`UNKNOWN_SECTION` on a section it does not recognise and `UNKNOWN_ATTRIBUTE` on a key it does not.
A real section would make every exported file unreadable for `wg-quick`, for the official app —
and for wg-tun itself, which parses with that very class. `ConfigExporterTest` asserts exactly
this: an exported `.conf` still parses to the same `Config` as the original.

Two consequences worth knowing:

- **Values at their default are left out**, keeping the block short. It competes with the
  WireGuard config for room inside one QR code (~2.9 KB at the limit; a config plus block is
  around 600 bytes, but a long `AllowedIPs` list can reach it — the dialog says so rather than
  drawing nothing).
- **Parsing is deliberately lax** — unknown keys ignored, unparseable numbers falling back — which
  is the opposite of WireGuard's strictness. The block is optional metadata, so a file written by
  a newer wg-tun has to stay readable by an older one.

`Name` is written even when it equals the default: it is the profile's identity, not a setting,
and leaving it out would let an export be renamed by whatever the file happened to be called.

### State machine

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> STARTING: start
    STARTING --> WS_UP: local listener reported in
    STARTING --> FAILED: listener never came, or profile unusable
    WS_UP --> WG_UP: WireGuard config present
    WG_UP --> CONNECTED: server answered
    CONNECTED --> WG_UP: no answer any more
    WS_UP --> DEGRADED: wstunnel died, or refused
    WG_UP --> DEGRADED: wstunnel died, or refused
    CONNECTED --> DEGRADED: wstunnel died, or refused
    DEGRADED --> WS_UP: restarted, transport only
    DEGRADED --> WG_UP: restarted
    WS_UP --> STOPPING: stop
    WG_UP --> STOPPING: stop
    CONNECTED --> STOPPING: stop
    DEGRADED --> STOPPING: stop
    WG_UP --> FAILED: Android took the VPN away
    CONNECTED --> FAILED: Android took the VPN away
    STARTING --> BLOCKED: failed, blocking switched on
    BLOCKED --> STOPPING: stop
    BLOCKED --> FAILED: Android took the VPN away
    STOPPING --> IDLE
    FAILED --> STARTING: next start
```

`WS_UP` is a resting state, not just a step: without a WireGuard config the app is a pure
transport. In `DEGRADED` the WireGuard interface is deliberately **left up** — its endpoint is
loopback, so it resumes by itself once the transport returns, and tearing it down would drop
every connection over an outage that is usually momentary.

wstunnel's own backoff only covers a server it cannot reach. One that answers and refuses, because
of a wrong path prefix for example, is asked again without a pause, several hundred times a
second. After five refusals within 30 seconds the app stops the process, goes to `DEGRADED` with
the reason on display, and tries again with pauses that grow to a minute until something gets
through. This only applies to the UDP forward; with TCP wstunnel connects once per connection.

`BLOCKED` is only reached with *Block traffic if the tunnel fails* switched on, see the next
section.

### When the tunnel is gone

What happens to your traffic depends on how the tunnel ended:

| What happened | Traffic the tunnel would have carried |
|---|---|
| wstunnel died, cannot reach the server or is refused by it | held back until the connection returns |
| the server does not answer (*Waiting for the server*) | held back until it does |
| the tunnel failed for good (`FAILED`) | **goes out unprotected**, unless blocking is switched on |
| another VPN app took over, or VPN was disconnected in Android's dialog | **goes out unprotected**, always |
| the app was swiped out of the recents list | the tunnel is switched off: **goes out unprotected** |
| Android killed the app, or the device was restarted | **goes out unprotected** until you switch it on again |

**Block traffic if the tunnel fails** in *Settings* covers the row with `FAILED`, and only that one. It is
off by default. When a tunnel with a WireGuard config fails, for example because its local port is
taken, the app replaces it with an interface that claims the same addresses and apps and has nobody
at the other end. If the tunnel carries all traffic, the device is then offline until you switch
the tunnel off, in the app, with the tile, or from the notification. The setting is read when a
tunnel is started. While one is still starting, or being restarted, nothing is held back. If another
VPN app takes over in the middle of a start, that is the row below `FAILED` and not a failure: the
block would take the VPN away from it again.

Android's own *Always-on VPN* and *Block connections without VPN* are not supported: Android would
start the app's VPN service, but no tunnel comes up from that. With the second switched on, the
device has no connection until you start the tunnel yourself.

---

## Things that will bite you

These are the failure modes that cost time, all of them found the hard way.

### The binary must be named `lib*.so`

`nativeLibraryDir` is the only directory an unrooted app may execute from since Android 10, and
only files matching that pattern are extracted there. Hence
`app/src/main/jniLibs/arm64-v8a/libwstunnel.so`.

### `useLegacyPackaging` must be on

```kotlin
packaging { jniLibs { useLegacyPackaging = true } }
```

Without it the binary stays compressed inside the APK and is never unpacked — there is nothing to
execute. This is the authoritative setting; `android:extractNativeLibs` in the manifest is
redundant and AGP warns about it.

### TLS certificate verification needs Android's CAs

New profiles verify the server's certificate. Imported ones, and those from before this was the
default, keep the setting they came with, which is usually *off*.

**Without verification, the path prefix is up for grabs.** Whoever sits between the device and the
server — in the kind of network this app is made for — can pose as the server and is sent the
prefix in the upgrade request. It is the only thing keeping strangers off the wstunnel server, and
they can use the server with it from then on. What they cannot do is read or forge VPN traffic:
WireGuard inside the tunnel authenticates and encrypts end to end.

wstunnel looks for CA certificates where a Linux distribution keeps them. Android keeps them
somewhere else, so on its own it finds none, trusts nobody, and with `--tls-verify-certificate`
loops forever on `Doing TLS handshake` without an error — for any server, valid certificate or
not. `SystemCertificates` therefore writes the CAs this device trusts, including any you added
yourself, to a file in the app's private directory on every start, and passes it on as
`SSL_CERT_FILE`.

A certificate that really cannot be verified still ends in that silent loop. The app recognises it
by the repeated handshakes and says so (not for a TCP forward, where many handshakes are normal).
For a server with a self-signed certificate, either switch verification off in the profile or
install its CA in Android's settings.

With `ws://` there is no TLS at all: nothing is verified, and the path prefix is sent in the clear.
The editor says so and shows the switch as off.

### The VPN service outlives its tunnel for a moment

`GoBackend` stops its `VpnService` without waiting for it, and the service takes down whatever is
up by the time Android ends it — including the next tunnel, without anybody being told.
`GoBackendWireGuard` therefore waits for the service to be gone, and checks after every start that
the interface is still there. It also looks up the server's address itself, because `GoBackend`
does that in a way that cannot be interrupted.

### The app cannot measure its own tunnel

Its package is in `ExcludedApplications` — the very thing that breaks the routing loop — so any
socket it opens bypasses the tunnel it just built. Measure from `adb shell` or a separate app.

### Orphaned child processes

Android does not reap an app's children, so a crash or a swipe can leave wstunnel holding the
local UDP port. `WstunnelProcess.killOrphans` scans `/proc` and matches the binary against
**every** argument, not just `argv[0]` — see the emulator note below for why.

---

## Build

```powershell
.\gradlew.bat :app:assembleDebug      # emulator-capable, carries x86_64 too
.\gradlew.bat :app:assembleRelease    # arm64-only, signed if keystore.properties exists
```

Requires JDK 17+ (JDK 21 here) and an Android SDK with platform 37. Gradle, AGP, Kotlin and
library versions are pinned in [gradle/libs.versions.toml](gradle/libs.versions.toml).

Note that AGP 9 compiles Kotlin itself — applying `org.jetbrains.kotlin.android` on top is
rejected. `compileSdk` is 37 because androidx requires it; `targetSdk` stays at 36 on purpose,
since compiling against newer APIs is independent of opting into a release's behaviour changes.

### Signing the release

`keystore.properties` in the repository root supplies the signing material:

```properties
storeFile=C:/dev/wg-tun/keystore/wgtun-release.jks
storePassword=...
keyAlias=wgtun
keyPassword=...
```

Both that file and `keystore/` are gitignored. Without them the release build still succeeds,
just unsigned, so a fresh clone is not blocked.

**Keep the keystore.** Android only accepts an update signed with the same key; losing it means
the app can be reinstalled from scratch but never upgraded in place — taking every stored
profile with it.

### Releasing

Two tasks in the `distribution` group, the second building on the first:

```powershell
.\gradlew.bat :app:publishRelease    # signed APK into dist/, where Syncthing picks it up
.\gradlew.bat :app:releaseToGithub   # APK plus R8 mapping as a GitHub release
```

Both refuse to run with uncommitted changes, because the short hash in the file name would then
name a commit that does not contain the build. New files only count in `app/` and `gradle/`; a
Syncthing marker elsewhere does not stand in the way. And both need the signing key: an unsigned
APK is not published.

`releaseToGithub` tags `v<version>` at the exact commit it built and attaches two assets: the APK,
and R8's mapping file zipped. The release build is minified, so a stack trace without that file
names `kh2.a()` and nothing more — and it has to be the mapping from that exact build, because the
next build renames everything differently. Retrieve it with:

```powershell
gh release download v<version> --pattern "*-mapping.zip"
.\gradlew.bat :app:packageReleaseMapping   # or rebuild it, if the build is still around
```

The task needs the [GitHub CLI](https://cli.github.com/) authenticated (`gh auth status`) and
nothing else — the token lives in the OS keyring, so no credentials file is needed in the project
at all. The signing key stays local: the APK is signed before any of this runs, and only finished
files are uploaded. Re-running for a version that already has a release replaces the assets, as
long as it is the same commit. From another commit it fails, and the version has to be raised.

Since the asset name carries the hash, the download URL changes with every release.
[Obtainium](https://github.com/ImranR98/Obtainium) handles that by selecting the asset with a
regex — point it at this repository and use `wg-tun-.*-arm64\.apk`.

### The wstunnel binary

`app/src/main/jniLibs/arm64-v8a/libwstunnel.so` is the upstream **v10.6.2** `android_arm64`
release binary, committed as-is so the repo builds without network access.

```powershell
pwsh tools/fetch-wstunnel.ps1          # download, verify SHA256 + ELF header, install
pwsh tools/fetch-wstunnel.ps1 -Verify  # only check the committed binary
```

### ABI support

arm64-v8a only. Upstream publishes an `android_arm64` build and nothing else, so `armeabi-v7a`
and `x86_64` would require cross-compiling wstunnel from its Rust sources.

---

## Tests

```powershell
.\gradlew.bat :app:testDebugUnitTest          # JVM: unit tests + Compose UI via Robolectric
.\gradlew.bat :app:connectedDebugAndroidTest  # the same UI tests, plus device-only ones
```

Roughly 460 JVM tests and 176 instrumented, 164 of them the same ones. The Compose UI tests live in
`app/src/sharedTest/java` and are compiled into **both** variants, so one body of tests covers the
fast JVM loop and the real runtime. With AGP 9 the shared directory has to be wired up via
`sourceSets[...].kotlin.srcDir` — hanging it off `.java` is accepted silently but the tests then
never run, and the build still reports success.

Device-only tests cover what the JVM cannot: that the binary survives packaging and is
executable, that `GoBackend` can create the TUN interface, and that the ready marker still
matches what this wstunnel build prints.

`RealConfigRealityCheckTest` runs the transformer against real exports in `config/` and skips
itself when they are absent — that directory is gitignored because it holds live keys.

### End-to-end against a real server

`RealServerE2ETest` is the only test that proves the whole chain: it waits for wireguard-go to
report an actual handshake and non-zero received bytes. It skips unless a server and config are
supplied, and never stores the config, neither in Room nor in DataStore, so no key material is left
behind.

```powershell
$b64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes('C:\dev\wg-tun\config\wg.conf'))
adb shell "am instrument -w \
  -e class com.github.jaui.wgtun.tunnel.RealServerE2ETest \
  -e serverUrl 'wss://<host>:443' -e wgConfigB64 '$b64' -e mtu 1280 \
  -e pathPrefix '<prefix, if the server has one>' \
  com.github.jaui.wgtun.debug.test/androidx.test.runner.AndroidJUnitRunner"
adb logcat -d -s E2E:I
```

`-e holdSeconds <n>` keeps the tunnel up after the handshake so throughput can be measured from
outside the app.

---

## Emulator

The app is arm64-only, but x86_64 system images from API 30 onward ship ARM binary translation
(`libndk_translation`, hooked in through `binfmt_misc`), which covers executables and not just
shared objects. Verified on `system-images;android-36;google_apis;x86_64`: the arm64-only APK
installs and `libwstunnel.so --version` prints `wstunnel-cli 10.6.2`.

```powershell
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
& "$sdk\cmdline-tools\latest\bin\avdmanager.bat" create avd -n wgtun-api36 `
    -k "system-images;android-36;google_apis;x86_64" -d pixel_7
& "$sdk\emulator\emulator.exe" -avd wgtun-api36
adb shell getprop ro.product.cpu.abilist   # must contain arm64-v8a
```

Two consequences worth knowing.

**Translation rewrites the command line.** Under `binfmt_misc`, `/proc/<pid>/cmdline` starts with
the translator and the real binary only appears in later arguments:

```
/system/bin/ndk_translation_program_runner_binfmt_misc_arm64
/data/app/.../lib/arm64/libwstunnel.so      <- argv[1]
/data/app/.../lib/arm64/libwstunnel.so      <- argv[2], the real argv[0]
```

Matching `argv[0]` alone silently finds nothing, which is why orphan cleanup checks every
argument. On real hardware the naive version works — the emulator exposed a fragility that would
not have shown up otherwise.

**wireguard-go does not survive the translator.** `libwg-go.so` dies with `SIGILL` inside
`berberis::UndefinedInsnThunk` — an instruction Berberis does not implement. Debug builds
therefore also carry `x86_64` so the WireGuard libraries run natively while wstunnel keeps being
translated; release builds stay arm64-only. The arm64 wstunnel binary is staged into the x86_64
folder by the `emulatorWstunnelBinary` Gradle task rather than committed twice.

The WireGuard bring-up test needs VPN consent, which cannot be clicked from a test:

```powershell
adb shell appops set com.github.jaui.wgtun.debug ACTIVATE_VPN allow
```

Without it that test skips rather than fails.

---

## Throughput: MTU 1280 vs 1420

Measured with `iperf3` from `adb shell` through a real tunnel, emulator → wss:443 → server.
Three runs each, download direction, 12 s per run:

| MTU | runs (Mbit/s) | mean | spread |
|---|---|---|---|
| 1280 | 20.8 / 19.2 / 19.4 | **19.8** | 1.6 |
| 1420 | 21.9 / 19.7 / 16.9 | **19.5** | 5.0 |

Upload was 2.00 vs 1.97 Mbit/s — identical, and clearly capped by something else on that path.

**No measurable difference.** The 1420 spread alone swallows the gap, so the ~14 % edge that the
first single run seemed to show was noise. 1280 stays the default: it matches the server's `wg0`,
it is the safe value against fragmentation, and it costs nothing here.

Two caveats before generalising. The measurement ran through the emulator's NAT on a guest
network whose uplink looks like the real ceiling (the ~20/2 Mbit/s asymmetry is not the tunnel).
And a mobile path with a smaller path MTU is exactly where 1420 would start to fragment and 1280
would pull ahead — this measurement cannot see that. The field is configurable so it can be
re-measured rather than argued about.

---

## Open questions

| Question | Where it stands |
|---|---|
| More ABIs than `arm64-v8a`? | Upstream wstunnel publishes an `android_arm64` build only, so a second ABI means building it first. See [ABI support](#abi-support). |
| Updating the bundled wstunnel binary | Manual: `tools/fetch-wstunnel.ps1` fetches a named version. Nothing watches upstream for new releases. |
| A Kotlin wstunnel client instead of the binary | Would save roughly 15 MB of APK, but means reimplementing the JWT path authentication and wstunnel's deviations from RFC 6455. Not attempted. |
| More than one profile active at once | One today. The question was never settled, because nothing has needed it. |
| An automated test for `TunnelTileService` | The decision behind a tap is tested (`TileActionTest`). The rest is still manual on purpose — driving system dialogs costs more than the tile is worth. |
| Android's *Always-on VPN* | Not supported, see [When the tunnel is gone](#when-the-tunnel-is-gone). `GoBackend.setAlwaysOnCallback` would be the way in, but it changes when a tunnel starts without being asked. |
| Should the service survive being killed? | `onStartCommand` returns `START_NOT_STICKY`, so a tunnel the system kills under memory pressure stays down, silently. `START_STICKY` would need `onStartCommand` to cope with a null intent and decide for itself whether the tunnel was meant to be up. Never settled. |
| A coverage target that means something | Only meaningful against the pure logic (`Profile`, `ConfigImporter`, `WgConfigTransformer`, `TunnelOrchestrator`), not against the total, which the Android glue drags down. |

## Deliberately not done

**Separate Gradle modules** (`:data`, `:tunnel`, `:ui`). The tempting version of this — pulling the
pure logic into a plain JVM library so its coverage is measurable without Robolectric — does not
work: `com.wireguard.android:tunnel` ships as an **AAR**, and a `java-library` module cannot consume
one. `WgConfigTransformer` needs `com.wireguard.config.*`, `ConfigImporter` also `backend.Tunnel`,
and `Profile` and `TunnelOrchestrator` depend on them transitively. A `:core` would therefore be a
`com.android.library` whose unit tests run exactly where they already run. What was left was tidier
dependency direction, which does not pay for the build files it costs at this size.

**A separate tunnel-only app** beside the official WireGuard app. It only works if the user enters
the tunnel app into WireGuard's *excluded applications* by hand, and writing a config into the
official app is impossible anyway — there is no API for it.

**Screenshot tests.** The existing Compose tests cover behaviour; screenshots would mostly cover
appearance, and mostly generate maintenance.

---

## Layout

| Path | What |
|---|---|
| `data/Profile.kt` | the Room entity, and the wstunnel command line built from it |
| `data/ConfigImporter.kt` | ZIP / `.conf` import, with caps against untrusted archives |
| `data/ConfigExporter.kt` | the way back out: single `.conf`, QR payload, flat ZIP |
| `data/WsTunnelConf.kt` | the `# [WSTunnel]` comment block, in both directions |
| `data/WgConfigForm.kt` | a WireGuard config as editable fields, via the official builders |
| `data/QrCode.kt` | encoding a profile, and reading one out of a picked image |
| `data/AppSettings.kt` | settings that apply to the app rather than to a profile |
| `data/LogRedactor.kt` | takes a profile's secrets out of wstunnel's output |
| `data/ProfileRepository.kt` | profile store plus the single active-profile pointer |
| `data/LegacySettings.kt` | one-time migration from the pre-profile DataStore |
| `tunnel/WstunnelProcess.kt` | child process, output pump, ready marker, orphan cleanup |
| `tunnel/WstunnelOutput.kt` | what is read out of wstunnel's log: the ready marker, a stuck handshake, a refusal |
| `tunnel/SystemCertificates.kt` | hands Android's CAs to wstunnel |
| `tunnel/WgConfigTransformer.kt` | the rewrite table above |
| `tunnel/TunnelOrchestrator.kt` | the state machine, with no Android in it |
| `tunnel/PeerStatistics.kt` | the counters, flattened away from the backend's own types |
| `tunnel/PeerWatch.kt` | whether a peer answers, judged by those counters |
| `ui/StatisticsFormat.kt` | binary units and handshake ages, testable without a screen |
| `service/TunnelService.kt` | intents, foreground service, notification |
| `service/GoBackendWireGuard.kt` | brings the interface up and down, on top of `VpnBackend.kt` |
| `service/Teardown.kt` | finishes taking a tunnel down when its service is gone |
| `service/NetworkWatch.kt` | reports a change of network, for the display only |
| `service/TunnelTileService.kt` | quick-settings tile; what a tap does is in `TileAction.kt` |
| `ui/MainViewModel.kt` | navigation stack, selection, editor, import and export |
| `ui/EditorState.kt` | unsaved edits across the death of the process, minus the secrets |
| `ui/BiometricGate.kt` | the confirmation in front of everything that shows a key |
| `ui/WgTunApp.kt` | the launchers, the dialogs, and what needs a `Context` |
| `ui/screen/` | list, detail, editor, log, settings |
| `ui/` | the cards those screens are built from |

## Licences

- wstunnel — see the upstream repository
- `com.wireguard.android:tunnel` — Apache 2.0 (only the official WireGuard *UI* is GPLv2)
