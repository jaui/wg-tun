# Android-App: WireGuard über wstunnel

Umsetzungsplan. Ziel: das bestehende Setup aus *wstunnel-cli unter Termux + offizielle WireGuard-App*
durch eine einzige App ersetzen.

Serverseitig unverändert: wstunnel v10.6.2 bietet den Tunnel über **TCP 443** an, WireGuard läuft
dahinter über **UDP**, Zugriff per `--restrict-to`.

---

## 1. Architekturentscheidung

**All-in-One:** die App bringt den VPN-Dienst selbst mit.

- WireGuard über `com.wireguard.android:tunnel` (wireguard-go via JNI, eigener `VpnService`)
- wstunnel als mitgeliefertes Binary, gestartet als Kindprozess
- Kein zusätzliches Zutun in einer Fremd-App nötig

Verworfen: getrennte Tunnel-App neben der offiziellen WireGuard-App. Die funktioniert nur, wenn der
Nutzer die Tunnel-App manuell in die *Ausgeschlossenen Anwendungen* der WireGuard-App einträgt, und
das Schreiben von Configs in die offizielle App ist ohnehin nicht möglich (keine API).

### Datenfluss

```
Andere Apps
    │
    ▼
  tun0  (VpnService-Interface)
    │
    ▼
┌───────────────────── Deine App (eigene UID) ────────────────────┐
│                                                                 │
│  wireguard-go ──── UDP 127.0.0.1:51820 ────► wstunnel           │
│  (GoBackend)                                 (Kindprozess)      │
│                                                    │            │
└────────────────────────────────────────────────────┼────────────┘
                                                     ▼
                                          wstunnel-Server, wss:// TCP 443
```

### Die Routing-Schleife

Wenn `AllowedIPs = 0.0.0.0/0` gilt, läuft auch die wss-Verbindung zum Server durch den WireGuard-
Tunnel. Auf Linux löst man das mit einer statischen Route — auf Android geht das ohne Root nicht.

`VpnService.protect()` hilft hier **nicht**: das wirkt nur auf Sockets im eigenen Prozess, wstunnel
läuft aber als Kindprozess.

**Lösung:** `addDisallowedApplication()` filtert nach **UID**, nicht nach Prozess. Der Kindprozess
erbt die UID der App. Es reicht also, die eigene App vom eigenen VPN auszunehmen — in der
WireGuard-Config schlicht:

```
ExcludedApplications = <dein.package.name>
```

Das versteht `com.wireguard.config.Interface` direkt, GoBackend setzt es um.

### Nebeneffekt

Weil der Endpoint auf Loopback zeigt, sieht WireGuard nie einen Netzwechsel. Bei WLAN↔LTE bricht nur
die wss-Verbindung ab und wstunnel reconnectet; der WireGuard-Handshake bleibt stehen.

---

## 2. Phase 1 — Prozess-Wrapper

*Ziel: die App startet und stoppt wstunnel. Die offizielle WireGuard-App nutzt ihn wie bisher.
Nach dieser Phase kann Termux weg.*

- [ ] Projekt anlegen: **Empty Activity** (Compose), Android Studio
- [ ] Binary nach `src/main/jniLibs/arm64-v8a/libwstunnel.so`
      → der `lib*.so`-Name ist Pflicht, sonst wird nichts entpackt
- [ ] Gradle: `packaging { jniLibs { useLegacyPackaging = true } }`
- [ ] Manifest: `android:extractNativeLibs="true"`
      → ohne beides bleibt die Datei komprimiert im APK, es gibt nichts zum Ausführen
- [ ] Start über `ProcessBuilder`:
      `File(applicationInfo.nativeLibraryDir, "libwstunnel.so").path`
- [ ] `RUST_LOG` als Env setzen, stdout/stderr in einen Ringbuffer, LogView im UI
- [ ] Foreground Service, `foregroundServiceType="specialUse"` (+ Subtype-Property, ab Android 14)
- [ ] Prozess in `onDestroy` zuverlässig killen (`destroyForcibly`), Zombie-Check beim Start
- [ ] App von der Akkuoptimierung ausnehmen lassen (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`)

Referenz-Kommandozeile:

```
libwstunnel.so client \
  --http-upgrade-path-prefix <secret> \
  -L 'udp://51820:127.0.0.1:51820?timeout_sec=0' \
  wss://<host>:443
```

---

## 3. Phase 2 — WireGuard hinein

*Ziel: eine Verbindung läuft komplett aus der eigenen App.*

- [ ] Dependency: `implementation("com.wireguard.android:tunnel:<aktuell>")`
      → das `tunnel`-Modul ist Apache 2.0, nur die offizielle UI ist GPLv2 (kurz gegenprüfen)
- [ ] `VpnService.prepare(context)` aus einer Activity, Consent-Dialog abfangen
- [ ] `GoBackend.setState(tunnel, UP, config)` mit erstmal hartkodierter Config
- [ ] Startreihenfolge im Service:
      1. wstunnel-Prozess starten
      2. auf `Starting UDP server listening` in stdout warten (**kein** blindes `Thread.sleep`)
      3. erst dann WireGuard hoch
- [ ] Herunterfahren in umgekehrter Reihenfolge

---

## 4. Phase 3 — ZIP-Import und Umschreiben

Der ZIP-Export der WireGuard-App ist flach: eine `.conf` pro Tunnel, Dateiname = Tunnelname.

- [ ] Auswahl per SAF (`ACTION_OPEN_DOCUMENT`), `ZipInputStream` durchlaufen
- [ ] Je Entry `Config.parse(stream)` — der Parser aus der wireguard-Lib, nicht selbst schreiben
- [ ] Tunnelnamen gegen die WireGuard-Regeln prüfen: max. 15 Zeichen, `[a-zA-Z0-9_=+.-]`
- [ ] Original-`.conf` als Text in der DB behalten, getunnelte Variante zur Laufzeit generieren
      → "Tunnel an/aus" wird damit ein Schalter pro Profil statt eines destruktiven Imports

### Transformation

| Feld | Wert | Warum |
|---|---|---|
| `Endpoint` | `127.0.0.1:<lokaler Port>` | zeigt auf den lokalen wstunnel-Listener |
| `MTU` | `1280` | sonst UDP-Fragmentierung durch den zusätzlichen Overhead |
| `ExcludedApplications` | eigenes Package ergänzen | verhindert die Routing-Schleife |
| `ListenPort` | entfernen, falls gesetzt | kollidiert sonst mit dem eigenen Listener |
| `PersistentKeepalive` | `25` | hält die UDP-Session über den Tunnel offen |

### Wichtig: Remote-Ziel nicht ableiten

Das Ziel für wstunnel **nicht** automatisch aus dem originalen `Endpoint` übernehmen. Der Server
läuft mit `--restrict-to localhost:51820`, das Ziel aus Serversicht ist also `127.0.0.1` — nicht die
öffentliche Adresse aus der Config.

Remote-Host und -Port als eigene Felder: vorbelegt aus dem Endpoint, aber editierbar.

---

## 5. Phase 4 — Profile und Orchestrierung

### Datenmodell (Room, eine Entity)

```
id, name, enabled
serverUrl          wss://<host>:443
pathPrefix         <secret>
localBind          127.0.0.1
localPort          51820
remoteHost         127.0.0.1
remotePort         51820
proto              udp | tcp
udpTimeoutSec      0
tlsVerify          true
sniOverride        (optional)
httpProxy          (optional)
wgConfigOriginal   Text der importierten .conf
tunnelEnabled      Schalter Direkt / über Tunnel
```

### Zustandsautomat im Service

```
IDLE → WS_CONNECTING → WS_UP → WG_UP
                  ↘ DEGRADED (wstunnel-Prozess tot) → Neustart mit Backoff
```

- [ ] Notification zeigt den aktuellen Zustand
- [ ] `--connection-retry-max-backoff` setzen
- [ ] `--websocket-ping-frequency` setzen — hält Zwangstrennungen durch Zwischenboxen ab
- [ ] Quick-Settings-Tile (optional, später)

---

## 6. Stolpersteine

| Problem | Ursache | Lösung |
|---|---|---|
| Binary nicht ausführbar | `nativeLibraryDir` ist das einzige beschreibgeschützte Verzeichnis, aus dem seit Android 10 ausgeführt werden darf | `lib*.so`-Name + `useLegacyPackaging` |
| Traffic loopt | wss-Verbindung geht durch den eigenen Tunnel | `ExcludedApplications` = eigenes Package |
| Kein Handshake beim Start | WireGuard war vor wstunnel oben | auf stdout-Marker warten |
| Durchsatz bricht ein | UDP-Fragmentierung | `MTU = 1280` |
| Port belegt | `ListenPort` aus dem Export | Feld entfernen |
| Kindprozess überlebt die App | Android räumt Kindprozesse nicht mit auf | PID persistieren, beim Start aufräumen |

---

## 7. Referenzen

- `erebe/wstunnel` — Referenzimplementierung (Rust), Binaries für `android_arm64`
- `kad/wstunnel-go` — Go-Portierung, Protokolldetails (JWT-Auth, WS-Abweichungen) lesbarer
- `WireGuard/wireguard-android` — `tunnel/`-Modul, `Config`/`Interface`/`Peer`-Parser
- `wgtunnel/android` — existierender FOSS-Client; kann AmneziaWG und lokale Proxys, **kein** wstunnel

---

## 8. Offene Punkte

- [ ] Weitere ABIs (`armeabi-v7a`, `x86_64`) oder nur arm64?
- [ ] Update-Weg für das Binary bei neuen wstunnel-Releases
- [ ] Eigener Kotlin-Client statt Binary — später als Option, spart ~15 MB APK,
      erfordert aber Nachbau von JWT-Pfad-Auth und den RFC-6455-Abweichungen
- [ ] Mehrere Profile gleichzeitig aktiv, oder immer nur eins?
