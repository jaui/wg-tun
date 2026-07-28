# Modularisierung und Testabdeckung

Bestandsaufnahme nach Abschluss der vier Phasen aus `PLAN_wstunnel_wireguard.md`, plus ein
Umbauplan. Stand: 4.566 Zeilen Kotlin, 75 JVM-Tests, 38 instrumentierte Tests, alle grün.

Ziel ist nicht „mehr Struktur" um ihrer selbst willen, sondern zwei konkrete Dinge: den
untestbaren Teil testbar machen, und die Dateien so schneiden, dass eine Änderung nicht 450
Zeilen Kontext erfordert.

---

## 1. Was gemessen wurde, und was die Messung nicht sagt

JaCoCo läuft über `./gradlew :app:jacocoTestReport`. Zwei Fallstricke, beide still:

- **AGP 9 kompiliert Kotlin selbst** und schreibt nach `intermediates/built_in_kotlinc/…`, nicht
  in das `tmp/kotlin-classes`, das jedes Rezept im Netz nennt. Mit dem alten Pfad entsteht ein
  leerer Report und der Build meldet Erfolg.
- **JaCoCo sieht Robolectric-Tests nicht.** Robolectric lädt Klassen über einen eigenen
  `SandboxClassLoader`, an dem der Agent vorbeigreift. Alles, was nur über Robolectric getestet
  wird, steht auf 0 %, obwohl 22 Tests es durchlaufen.

Die Gesamtzahl (13 % Instruktionen) ist deshalb eine **Untergrenze und keine Aussage**. Belastbar
ist sie nur für reine JVM-Logik:

| Klasse | Instruktionen | Abdeckung |
|---|---|---|
| `LegacySettings` | 198 | **100 %** |
| `ConfigImporter` | 439 | **95 %** |
| `Profile` | 618 | **94 %** |

## 2. Abdeckung nach Baustein

Ermittelt über die Frage, welche Tests einen Baustein tatsächlich aufrufen — nicht über
Prozentwerte.

| Baustein | Zeilen | Tests | Bewertung |
|---|---|---|---|
| `Profile` | 165 | 16 JVM | gut, gemessen |
| `ConfigImporter` | 168 | 16 JVM | gut, gemessen |
| `LegacySettings` | 58 | 6 JVM | gut, gemessen |
| `WgConfigTransformer` | 113 | 12 JVM | gut |
| `WstunnelProcess` | 182 | 5 Gerät | gut |
| `ProfileDao` | 53 | 6 Gerät | gut |
| Cards + `ImportDialog` | 554 | 22 Robolectric + Gerät | gut, nicht messbar |
| **`TunnelService`** | **466** | **keine** | **größte Lücke** |
| **`ProfileRepository`** | **97** | **keine** | Lücke |
| `ProfileBar` | 124 | keine | Lücke |
| `TunnelTileService` | 114 | nur manuell verifiziert | vertretbar |
| `MainActivity` | 74 | keine | vertretbar |

`TunnelService` ist der wunde Punkt. Die einzige Fundstelle in der gesamten Testsuite ist ein
**Kommentar** in `WireGuardBringUpTest`. Dort liegen Zustandsautomat, Backoff-Schleife und
Start-/Stoppreihenfolge — genau die Sorte Logik, deren Fehler sich als „der Tunnel bleibt
manchmal hängen" äußern und die man durch Ausprobieren nicht findet.

---

## 3. Befunde zur Struktur

### A. `TunnelService` macht vier Dinge

Orchestrierung, Zustandsautomat, Backoff-Wiederanlauf, Notification-Bau — alles in einer Klasse,
die von `Service` erbt. Das ist zugleich der Grund für die Testlücke: nichts davon lässt sich
ohne Android-Laufzeit anfassen.

### B. Der UI-Zustand überlebt keine Konfigurationsänderung

`MainScreen` hält das Formular in `remember`, nicht `rememberSaveable`. Bei Bildschirmdrehung
wird die Activity neu erzeugt, `LaunchedEffect(Unit)` lädt frisch aus der Datenbank, und
ungespeicherte Eingaben sind weg.

> Das ist aus dem Code abgeleitet, **nicht gemessen**. Der Versuch, es am Emulator vorzuführen,
> endete in einem ANR, dessen Stack vollständig in Compose' Textmessung lag
> (`TextFieldSize.computeMinSize`) — Software-Rendering plus `input text`, das schneller tippt
> als ein Mensch. Kein App-Fehler, aber auch kein Beweis für die These.

Nebenbefund derselben Stelle: `rememberCoroutineScope` wird beim Verlassen der Komposition
abgebrochen. Ein Speichervorgang, der gerade läuft, kann dabei mittendrin enden.

### C. Dateien zu groß geschnitten

| Datei | Zeilen | Problem |
|---|---|---|
| `TunnelService.kt` | 466 | vier Zuständigkeiten |
| `Cards.kt` | 450 | drei unabhängige Karten |
| `MainScreen.kt` | 369 | Bildaufbau plus Repository-Orchestrierung |

Für Menschen grenzwertig, für Agenten konkret hinderlich: eine Änderung an einer Karte zwingt
dazu, alle drei in den Kontext zu holen.

Der ANR liefert dazu ein Argument, das sonst gefehlt hätte: `Column` mit `verticalScroll`
komponiert und **misst alle** Kinder, auch die außerhalb des Bildschirms — hier rund 15
Textfelder plus die Log-Liste. Auf echter Hardware unkritisch, aber ein Beleg dafür, dass der
Screen zu viel auf einmal ist.

---

## 4. Umbauplan

Nach Nutzen pro Aufwand geordnet. Schritte 1 und 2 sind reine Gewinne, Schritt 3 ändert die
Architektur der UI-Schicht spürbar.

### Schritt 1 — Zustandsautomat aus dem Service lösen

*Behebt zugleich die größte Testlücke.*

- [ ] `tunnel/TunnelOrchestrator.kt`: reine Klasse ohne Android-Bezug, die die Reihenfolge und
      den Zustandsautomaten hält. Abhängigkeiten als Interfaces hereingereicht:
      `Transport` (start/stop/awaitReady/killOrphans) und `WireGuard` (up/down)
- [ ] `WstunnelProcess` und `GoBackend` implementieren diese Interfaces; `TunnelService` baut sie
      zusammen und reicht sie hinein
- [ ] Backoff wird über eine injizierte Zeitquelle gesteuert, damit ein Test 60 Sekunden Wartezeit
      nicht real abwarten muss (`kotlinx-coroutines-test` mit virtueller Zeit)
- [ ] `TunnelService` behält nur: Intents entgegennehmen, Vordergrunddienst, Notification

**Tests, die damit möglich werden** (JVM, `runTest`):

- Startreihenfolge: WireGuard wird erst nach dem Ready-Marker hochgefahren
- Abbau in umgekehrter Reihenfolge, auch im Fehlerfall
- Transport stirbt → `DEGRADED`, Neustart nach 2 s, dann 4 s, dann 8 s, Deckel bei 60 s
- Erfolgreicher Wiederanlauf setzt den Backoff zurück
- WireGuard bleibt während `DEGRADED` oben
- `Stop` während `DEGRADED` bricht die Wiederanlaufschleife ab
- Transport-only-Profil hält bei `WS_UP` an
- Direkt-Profil startet wstunnel gar nicht

### Schritt 2 — `ProfileRepository` testen

Kein Umbau nötig, nur Tests. Instrumentiert, weil Room echtes SQLite braucht; die Datenbank wird
per `inMemoryDatabaseBuilder` gestellt.

- [ ] `WgTunDatabase.get()` so öffnen, dass ein Test eine Instanz hereinreichen kann (derzeit
      fest verdrahteter Singleton)
- [ ] Migration: leerer Speicher → nichts; gefüllter DataStore → genau ein Profil, danach als
      erledigt markiert und nicht erneut ausgeführt
- [ ] Aktives Profil: Rückfall auf das erste, wenn keines gesetzt ist
- [ ] Löschen des aktiven Profils setzt den Zeiger auf ein verbleibendes
- [ ] Löschen des letzten Profils hinterlässt keinen Zeiger ins Leere

### Schritt 3 — ViewModel für den Screen

*Behebt Befund B.*

- [ ] `ui/MainViewModel.kt` übernimmt Formularzustand, Repository-Aufrufe, Import-Behandlung
- [ ] Zustand über `SavedStateHandle`, damit Drehung ungespeicherte Eingaben nicht verwirft
- [ ] Repository-Aufrufe in `viewModelScope` statt `rememberCoroutineScope`
- [ ] `MainScreen` wird auf reine Darstellung reduziert und bleibt damit so testbar wie jetzt
- [ ] Abhängigkeit: `androidx.lifecycle:lifecycle-viewmodel-compose`

### Schritt 4 — Dateien schneiden

- [ ] `Cards.kt` → `StatusCard.kt`, `ServerCard.kt`, `WireGuardCard.kt`, `FormFields.kt`
- [ ] `TunnelService.kt` → Notification-Bau nach `service/TunnelNotification.kt`
- [ ] Prüfen, ob der Screen von `Column` + `verticalScroll` auf `LazyColumn` wechseln sollte —
      erst messen, ob es auf echter Hardware überhaupt spürbar ist

---

## 5. Bewusst nicht vorgeschlagen

**Getrennte Gradle-Module** (`:data`, `:tunnel`, `:ui`). Bei 4.566 Zeilen und einem Entwickler
zahlt sich der Aufwand nicht aus: Build-Dateien, Sichtbarkeiten und Abhängigkeitsrichtungen
kosten mehr, als die Trennung einbringt.

Ein Modul wäre allerdings begründbar, sobald Schritt 1 steht: die reine Logik (`Profile`,
`WgConfigTransformer`, `ConfigImporter`, `TunnelOrchestrator`) als JVM-Bibliothek ohne
Android-Abhängigkeit. Dann liefe sie ohne Robolectric — und die Abdeckung wäre endlich messbar
statt strukturell unsichtbar. Das ist die einzige Modultrennung mit einem Argument, das über
Ordnungsliebe hinausgeht.

**Compose-UI-Tests durch Screenshot-Tests ersetzen.** Die bestehenden decken Verhalten ab, nicht
Aussehen; Screenshot-Tests würden vor allem Wartungsaufwand erzeugen.

---

## 6. Stolpersteine

| Problem | Ursache | Lösung |
|---|---|---|
| Abdeckungsreport ist leer, Build grün | AGP 9 schreibt nach `built_in_kotlinc` | Klassenpfad dort hinzeigen |
| Robolectric-getestete Klassen zeigen 0 % | eigener `SandboxClassLoader` umgeht den Agenten | Logik nach JVM ziehen (Schritt 1), nicht die Zahl schönen |
| Backoff-Tests dauern Minuten | echte `delay`-Aufrufe | virtuelle Zeit aus `kotlinx-coroutines-test` |
| `WgTunDatabase` ist ein fester Singleton | `get(context)` ohne Einstiegspunkt für Tests | Instanz injizierbar machen |
| ANR beim UI-Automatisieren | Software-Rendering plus zu schnelle Eingaben | kein App-Fehler; nicht „beheben" |

## 7. Offene Punkte

- [ ] Lohnt `LazyColumn` für den Screen? Erst auf echter Hardware messen.
- [ ] Soll `TunnelTileService` automatisiert getestet werden, oder bleibt manuelle Prüfung
      angemessen? Der Nutzen ist gering, der Aufwand für Systemdialoge hoch.
- [ ] Nach Schritt 1: Abdeckungsziel festlegen, das etwas bedeutet — sinnvollerweise auf die
      reine Logik bezogen, nicht auf die Gesamtzahl.
