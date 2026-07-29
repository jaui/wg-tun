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
- **JaCoCo sah Robolectric-Tests nicht.** Robolectric lädt Klassen über einen eigenen
  `SandboxClassLoader`; die entstehen ohne Source-Location, und die überspringt der Agent per
  Default. Alles, was nur über Robolectric getestet wurde, stand auf 0 %, obwohl die Tests
  durchliefen.

  **Behoben** über `testOptions.unitTests.all { jacoco { isIncludeNoLocationClasses = true } }`
  plus `excludes = ["jdk.internal.*"]` (ohne den Ausschluss stirbt die JVM beim
  Instrumentieren). Das war eine Konfigurationszeile, kein Strukturproblem — und hat die
  Gesamtzahl von **13 % auf 58 %** gehoben, ohne einen einzigen neuen Test:

| Klasse | Instr. | vorher | nachher |
|---|---|---|---|
| `ProfileRepository` | 452 | 0 % | **96 %** |
| `ImportDialogKt` | 682 | 0 % | **98 %** |
| `CardsKt` | 3.165 | 0 % | **79 %** |
| `AnsiTextKt` | 308 | 0 % | **86 %** |
| `FormState` | 434 | 0 % | **67 %** |
| `MainScreenKt` | 1.958 | 0 % | 18 % |

Weiterhin bei 0 % und zu Recht: `WstunnelProcess`, `TunnelService`, `TunnelTileService`,
`MainActivity`, `ProfileBar` — die ersten vier sind Android-Klebstoff, `ProfileBar` ist die
verbleibende echte Lücke.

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
| `TunnelOrchestrator` (aus `TunnelService` gelöst) | 268 | 19 JVM | gut, messbar |
| `TunnelService` (Rest) | 240 | keine | vertretbar, nur noch Android-Klebstoff |
| `ProfileRepository` | 112 | 12 Robolectric + Gerät | gut |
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

### Schritt 1 — Zustandsautomat aus dem Service lösen — **erledigt**

*Behebt zugleich die größte Testlücke.*

- [x] `tunnel/TunnelOrchestrator.kt`: reine Klasse ohne Android-Bezug, die die Reihenfolge und
      den Zustandsautomaten hält. Abhängigkeiten als Interfaces hereingereicht:
      `Transport` (start/stop/awaitReady/killOrphans) und `WireGuard` (up/down)
- [x] Adapter statt direkter Implementierung: `service/WstunnelTransport.kt` und
      `service/GoBackendWireGuard.kt`. **Abweichung vom Plan** — `WstunnelProcess` selbst das
      Interface implementieren zu lassen hätte seine Signaturen auf `suspend` umstellen müssen,
      wofür die fünf bestehenden Gerätetests umzuschreiben gewesen wären, ohne dass irgendetwas
      dadurch besser testbar würde. Die Adapter setzen zugleich das `Dispatchers.IO` dorthin, wo
      die blockierende Arbeit tatsächlich passiert, und `BackendException.Reason` wird im
      WireGuard-Adapter in Klartext übersetzt statt im Orchestrator.
- [x] Backoff über den injizierten `CoroutineScope`: unter `runTest` liefert dessen Scheduler die
      virtuelle Zeit, ohne dass eine eigene Zeitquelle nötig wird
- [x] `TunnelService` behält nur: Intents entgegennehmen, Vordergrunddienst, Notification —
      466 → 240 Zeilen. Die Companion-Flows spiegeln jetzt die des Orchestrators, weil sie den
      Service überleben müssen (ein `FAILED` braucht seine Begründung auch danach noch).

**Tests** — `TunnelOrchestratorTest`, 19 Stück, JVM, laufen in ~1 s statt in Minuten:

- [x] Startreihenfolge: WireGuard wird erst nach dem Ready-Marker hochgefahren
- [x] Abbau in umgekehrter Reihenfolge, auch im Fehlerfall
- [x] Transport stirbt → `DEGRADED`, Neustart nach 2/4/8/16/32 s, Deckel bei 60 s
- [x] Erfolgreicher Wiederanlauf setzt den Backoff zurück
- [x] WireGuard bleibt während `DEGRADED` oben
- [x] `Stop` während `DEGRADED` bricht die Wiederanlaufschleife ab
- [x] Transport-only-Profil hält bei `WS_UP` an und kommt auch als `WS_UP` zurück
- [x] Direkt-Profil startet wstunnel gar nicht
- [x] Dazu: `STARTING` steht synchron an, bevor `start()` zurückkehrt (sonst tötet Android den
      Dienst); zweiter Start wird ignoriert; fehlendes/ungültiges Profil, nicht startbarer
      Transport und ausbleibender Listener scheitern mit Begründung statt zu hängen

### Schritt 2 — `ProfileRepository` testen — **erledigt**

- [x] Seam im Konstruktor von `ProfileRepository(dao, store)`, der Zweitkonstruktor
      `(context)` bleibt die Produktionsverdrahtung. **Abweichung vom Plan** — den
      `WgTunDatabase`-Singleton für Tests zu öffnen hätte einen beschreibbaren `@Volatile`-Static
      bedeutet, der zwischen Tests durchschlägt, sobald einer das Zurücksetzen vergisst. Der
      DataStore musste ohnehin mit injizierbar werden, sonst teilen sich alle Tests dieselbe
      Datei im App-Verzeichnis und werden reihenfolgeabhängig.
- [x] Die Tests liegen in `src/sharedTest`, nicht nur in `androidTest`: Room läuft unter
      Robolectric mit echtem SQLite, also laufen dieselben 12 Tests im schnellen Loop **und**
      auf dem Gerät.
- [x] Migration: leerer Speicher → nichts; gefüllter DataStore → genau ein Profil, danach als
      erledigt markiert und nicht erneut ausgeführt; vorhandene Profile unterdrücken sie;
      leere Alt-Schlüssel erzeugen kein sinnloses Leerprofil
- [x] Aktives Profil: Rückfall auf das erste, wenn keines gesetzt ist — und auch dann, wenn der
      Zeiger auf eine verschwundene Zeile steht
- [x] Löschen des aktiven Profils setzt den Zeiger auf ein verbleibendes
- [x] Löschen des letzten Profils hinterlässt keinen Zeiger ins Leere

### Schritt 3 — ViewModel für den Screen — **erledigt**

*Behebt Befund B.* Fiel mit dem UI-Umbau auf WireGuard-Optik zusammen und war dort keine Option
mehr: mit fünf Screens braucht es ohnehin einen Ort für den Navigationszustand.

- [x] `ui/MainViewModel.kt` übernimmt Navigation, Auswahl, Repository-Aufrufe, Import
- [x] Zustand über `SavedStateHandle` — Backstack als `ArrayList<String>`, Auswahl als `LongArray`,
      beides ohne `Parcelable` und damit auch prozesstodfest
- [x] Repository-Aufrufe in `viewModelScope` statt `rememberCoroutineScope`
- [x] Abhängigkeit: `androidx.lifecycle:lifecycle-viewmodel-compose`
- [x] **Abweichung vom Plan** — der Formularzustand des Editors liegt *nicht* im ViewModel,
      sondern in `WgTunApp` (`remember`), weil er nur so lange lebt wie der Editor offen ist.
      `FormState` ist dafür `Serializable` geworden. Und: `TunnelService.start/stop` bleibt
      bewusst draußen, weil der VPN-Zustimmungsdialog eine Activity braucht; `activate()` erledigt
      nur den persistenten Teil und gibt das Profil zurück.

**Nebenbefund, beim Testen gefunden:** `profiles` lief zuerst als
`stateIn(…, SharingStarted.WhileSubscribed)`. Das ist falsch, sobald `.value` von etwas anderem
als einer Composable gelesen wird — `activate()` und `delete()` sahen dann eine leere Liste,
je nachdem wer gerade sammelte. Jetzt `Eagerly`, und die Schreibpfade gehen über
`ProfileRepository.byId` statt über den UI-Cache.

### Schritt 4 — Dateien schneiden — **erledigt**

- [x] `Cards.kt` (521 Z.) → `FormFields.kt` (gemeinsame Widgets), `WsTunnelCard.kt`,
      `WireGuardCards.kt`; Testtags nach `TestTags.kt`
- [x] `MainScreen.kt` und `ProfileBar.kt` entfallen ersatzlos — die Tunnel-Liste ersetzt das
      Profil-Dropdown und schließt damit auch die Testlücke aus Abschnitt 2
- [x] `LazyColumn` für die Liste; Detail und Editor bleiben `Column` + `verticalScroll`, weil sie
      eine feste, kleine Zahl von Karten haben
- [ ] `TunnelService.kt` → Notification-Bau nach `service/TunnelNotification.kt` (offen; die Datei
      liegt mit 240 Zeilen aber nicht mehr im kritischen Bereich)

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

> **Nachtrag — das Argument trägt nicht.** Zwei Gründe, beide nachgemessen:
>
> 1. **Die vier Klassen sind längst gemessen.** Sie laufen schon heute als reine JUnit-Tests
>    ohne Robolectric: `Profile` 99 %, `ConfigImporter` 95 %, `WgConfigTransformer` 88 %,
>    `TunnelOrchestrator` 87 %. Unsichtbar waren die Compose-Klassen und `ProfileRepository` —
>    und die können in kein JVM-Modul, weil sie Context, Room und DataStore brauchen. Das
>    eigentliche Problem war die JaCoCo-Konfiguration (siehe Abschnitt 1), nicht der Schnitt.
> 2. **Technisch versperrt.** `com.wireguard.android:tunnel` wird als **AAR** ausgeliefert, und
>    ein `java-library`-Modul kann kein AAR konsumieren. `WgConfigTransformer` hängt an
>    `com.wireguard.config.*`, `ConfigImporter` zusätzlich an `backend.Tunnel`, `WgTunnel`
>    implementiert es sogar — und `Profile` sowie `TunnelOrchestrator` hängen transitiv daran.
>    Ein `:core` wäre also eine `com.android.library`, deren Unit-Tests genau dort liefen, wo
>    sie heute schon liegen.
>
> Bleibt als Nutzen die Abhängigkeitsrichtung — Ordnungsliebe, und damit laut demselben
> Abschnitt kein hinreichender Grund. **Nicht umgesetzt.**

**Compose-UI-Tests durch Screenshot-Tests ersetzen.** Die bestehenden decken Verhalten ab, nicht
Aussehen; Screenshot-Tests würden vor allem Wartungsaufwand erzeugen.

---

## 6. Stolpersteine

| Problem | Ursache | Lösung |
|---|---|---|
| Abdeckungsreport ist leer, Build grün | AGP 9 schreibt nach `built_in_kotlinc` | Klassenpfad dort hinzeigen |
| Robolectric-getestete Klassen zeigen 0 % | Robolectrics Klassen haben keine Source-Location, die überspringt JaCoCo per Default | `isIncludeNoLocationClasses = true` plus `excludes = ["jdk.internal.*"]`; ohne den Ausschluss stirbt die JVM beim Instrumentieren |
| Backoff-Tests dauern Minuten | echte `delay`-Aufrufe | virtuelle Zeit aus `kotlinx-coroutines-test` |
| `advanceUntilIdle()` führt gar nichts aus | die getestete Arbeit lief im `backgroundScope`, den `advanceUntilIdle` bewusst nicht mittreibt — sonst würde eine endlose Hintergrundschleife den Test aufhängen, und die Wiederanlaufschleife ist genau so eine | eigener `CoroutineScope` auf `StandardTestDispatcher(testScheduler)`; nur der Scheduler wird geteilt |
| Backoff-Test driftet nach vorn | `advanceTimeBy(n)` führt die auf `n` fällige Aufgabe noch nicht aus, die nötige Extra-Millisekunde summiert sich über die Runden | Fälligkeiten absolut rechnen, `advanceTimeBy(due - currentTime)` |
| `WgTunDatabase` ist ein fester Singleton | `get(context)` ohne Einstiegspunkt für Tests | am Repository injizieren statt den Singleton beschreibbar zu machen |
| ANR beim UI-Automatisieren | Software-Rendering plus zu schnelle Eingaben | kein App-Fehler; nicht „beheben" |

## 7. Offene Punkte

- [x] Lohnt `LazyColumn` für den Screen? Erledigt durch den Umbau: die Tunnel-Liste ist eine,
      die übrigen Screens brauchen keine.
- [ ] Soll `TunnelTileService` automatisiert getestet werden, oder bleibt manuelle Prüfung
      angemessen? Der Nutzen ist gering, der Aufwand für Systemdialoge hoch.
- [ ] Nach Schritt 1: Abdeckungsziel festlegen, das etwas bedeutet — sinnvollerweise auf die
      reine Logik bezogen, nicht auf die Gesamtzahl.
- [x] Peer-Statistiken (übertragene Bytes, letzter Handshake) im Detail-Screen — **erledigt**,
      siehe Abschnitt 9.

## 8. Nachtrag zum UI-Umbau

Der Umbau auf die Struktur der offiziellen WireGuard-App (Tunnel-Liste → Detail → Editor, plus
Log und Einstellungen) hat drei Fehler sichtbar gemacht, die vorher niemand bemerkt hatte:

| Fehler | Wie er auffiel |
|---|---|
| `WgTunnel.sanitiseName` ließ `ü` durch (`isLetterOrDigit()` ist dafür true), obwohl `Tunnel.NAME_PATTERN` ASCII-only ist — ein Import namens `Büro.conf` wäre erst viel später am `require` im Konstruktor gescheitert | Round-Trip-Test des ZIP-Exports |
| `profiles` als `WhileSubscribed`, aber `.value` aus Nicht-Composables gelesen | `MainViewModelTest`, wo niemand sammelt |
| `painterResource(R.mipmap.ic_launcher)` kann ein Adaptive Icon gar nicht laden | erster Lauf von `TunnelListUiTest` |

Dazu ein Stolperstein beim Testen selbst: `viewModelScope` hängt an `Dispatchers.Main`, den
Robolectric mit dem echten Main-Looper hinterlegt. `advanceUntilIdle()` treibt dann den
Test-Scheduler, während die zu prüfende Arbeit woanders läuft — und Room und DataStore arbeiten
ohnehin auf eigenen Threads. Lösung: `Dispatchers.setMain(UnconfinedTestDispatcher())` plus ein
`await`-Helfer, der über `withContext(Dispatchers.Default)` auf echte Zeit zurückwechselt.

## 9. Peer-Statistiken und der Direktmodus

Beides ausgelöst durch eine Diagnose am echten Gerät, die drei Runden gekostet hat: der Tunnel
stand, die öffentliche IP änderte sich aber nicht. Die Ursache war ein Split Tunnel — völlig
korrekt, nur von außen nicht von einem toten Tunnel zu unterscheiden.

**Peer-Statistiken.** `Backend.getStatistics` über `GoBackendWireGuard` in ein flaches
`PeerStatistics` (Base64-Schlüssel statt `com.wireguard.crypto.Key`), Anzeige in der Peer-Karte.
Ein Handshake älter als drei Minuten wird bernsteinfarben — WireGuard erneuert etwa alle zwei
Minuten, alles darüber heißt, dass nichts durchkommt.

> **Abweichung vom ersten Entwurf.** Die Poll-Schleife lag zuerst im `TunnelOrchestrator`. Das war
> falsch, und zwar hart: eine `delay`-Schleife auf dem injizierten Scope lässt `advanceUntilIdle()`
> nie fertig werden, und damit hätten alle 19 Zustandsautomat-Tests gehangen. Sie liegt jetzt im
> `TunnelService`, der Orchestrator bietet nur `currentStatistics()` an. Ein Auffrischtakt ist
> ohnehin eine Anzeigefrage, keine Frage der Startreihenfolge.

**Direktmodus.** Der `tunnelEnabled`-Schalter gab es schon, aber die App verhielt sich nur zur
Hälfte danach: `verbatim()` war korrekt, die Oberfläche zeigte trotzdem alle wstunnel-Felder, und
der Ein-Peer-Zwang galt global. Jetzt gilt er nur für getunnelte Profile — er ist eine
wstunnel-Bedingung (ein Endpunkt auf einen lokalen Listener), keine von WireGuard. Ein
Mehr-Peer-Import wird dadurch zu einem Direktprofil statt zu einem Fehler.

> **Korrektur nach Rückmeldung.** Der erste Wurf ließ die wstunnel-Karte bei ausgeschaltetem
> Transport ganz verschwinden — begründet damit, dass ein Direktprofil aussehen soll wie die
> offizielle App. Das war aus Nutzersicht falsch: eine eingetragene Server-URL, die verschwindet,
> sieht gelöscht aus, und ob sie noch da ist, ließ sich nur durch Wiedereinschalten prüfen. Jetzt
> bleibt die Karte stehen, ausgegraut (`alpha 0.38`, Materials Disabled-Wert) mit einer Zeile
> *Tunnel off*. Der Schalter selbst bleibt bedienbar — er ist der Weg zurück.

**Ein dritter Fehler nebenbei:** `"%.1f".format(…)` nimmt die Standard-Locale und lieferte auf
einem deutschen Gerät `9,4 MiB` mitten in einer englischen Oberfläche — und der Test dafür wäre je
nach Rechner durchgelaufen oder nicht. Jetzt `Locale.ROOT`, passend zu dem, was `wg show` druckt.
