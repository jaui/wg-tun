# wg-tun

Android app that carries WireGuard traffic over [wstunnel](https://github.com/erebe/wstunnel),
replacing the previous setup of *wstunnel-cli under Termux + the official WireGuard app*.

See [PLAN_wstunnel_wireguard.md](PLAN_wstunnel_wireguard.md) for the full design and the
phased roadmap.

## Status

**Phase 1 complete — process wrapper.** The app starts and stops wstunnel as a child process
and shows its output. WireGuard itself still runs in the official app, pointed at the local
listener. Termux is no longer needed.

Phases 2–4 (embedded WireGuard via `GoBackend`, ZIP config import, profiles) are not implemented yet.

## Using phase 1

1. Install the APK on an **arm64 device** (see the ABI note below).
2. Enter the server URL (`wss://<host>:443`) and the HTTP upgrade path prefix, then press **Start**.
   The state chip goes to *Running* once wstunnel reports its local UDP listener.
3. In the official WireGuard app, edit the tunnel:
   - `Endpoint = 127.0.0.1:51820`
   - `MTU = 1280` — without this the extra tunnel overhead causes UDP fragmentation
   - remove `ListenPort` if the exported config has one; it would collide with the local listener
4. Connect the tunnel as usual.

Grant the battery-optimisation exemption when the app offers it, otherwise Android will
eventually kill the transport in the background.

## Build

```powershell
.\gradlew.bat :app:assembleDebug
```

Requires JDK 17+ (JDK 21 is used here) and an Android SDK with platform 37.
Gradle, AGP and Kotlin versions are pinned in [gradle/libs.versions.toml](gradle/libs.versions.toml).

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
