# ANSI-Farben im Log korrekt rendern

## Context

wstunnel schreibt seine Logs mit `tracing-subscriber` und lässt ANSI-Farben eingeschaltet,
auch wenn die Ausgabe in eine Pipe geht (kein TTY nötig, `with_ansi` ist per Default an).
Die App liest diese Zeilen roh ein und zeigt sie als schlichtes `Text(String)` an — Compose
kennt keine ANSI-Escapes, also erscheinen sie als Müll im Log:

```
[2m2026-07-28T16:23:20.679780Z [0m [33m WARN [0m [2mwstunnel::protocols::dns::resolver [0m ...
```

Ziel: die Escapes werden zu echten Farben, so wie wstunnel sie meint (WARN gelb, ERROR rot,
Zeitstempel/Target gedimmt). Zusätzlich wird der redundante RFC3339-Zeitstempel von wstunnel
entfernt — `LogBuffer` stellt ohnehin schon `HH:mm:ss` voran, und die doppelte Zeitangabe
frisst auf einem Handydisplay die halbe Zeile.

Wichtiger Nebeneffekt, der mitbehandelt werden muss: der „Copy log"-Button
(`MainScreen.kt:327-330`) und die Test-Assertions lesen über `LogBuffer.asText()` **dieselben**
gespeicherten Strings. Da die Escapes bewusst gespeichert bleiben (damit die UI sie rendern
kann), muss `asText()` sie beim Herausgeben strippen — sonst landen sie weiter in jedem
Bug-Report.

## Ansatz

Escapes bleiben in `LogBuffer` erhalten. Ein reiner Kotlin-Parser übersetzt sie beim Rendern
in einen `AnnotatedString`; beim Kopieren werden sie gestrippt.

### 1. Neuer Parser (rein, ohne Compose): `tunnel/AnsiCodes.kt`

Bewusst Compose-frei und im `tunnel`-Paket, damit `LogBuffer.asText()` ihn nutzen kann und
er in `app/src/test` als schneller JVM-Unittest läuft (kein Robolectric).

```kotlin
enum class AnsiColor { BLACK, RED, GREEN, YELLOW, BLUE, MAGENTA, CYAN, WHITE }

data class AnsiStyle(
    val color: AnsiColor? = null,
    val bright: Boolean = false,
    val dim: Boolean = false,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
)

data class AnsiSegment(val text: String, val style: AnsiStyle)

object AnsiCodes {
    fun parse(line: String): List<AnsiSegment>
    fun strip(line: String): String
    fun dropLeadingTimestamp(line: String): String
}
```

Anforderungen an `parse`:
- CSI-Sequenzen `ESC [ <params> <final>` erkennen. Nur `m` (SGR) wird ausgewertet,
  alle anderen Endzeichen (z. B. `K`, `J`) werden verworfen, nicht ausgegeben.
- SGR-Parameter: `0`/leer = Reset, `1` bold, `2` dim, `3` italic, `4` underline,
  `22` intensity normal (hebt bold **und** dim auf), `23`, `24`, `30-37` Farbe,
  `39` Default-Farbe, `90-97` bright. Unbekannte Parameter (inkl. `38;5;n` /
  `38;2;r;g;b`) werden übersprungen, ohne den Rest der Zeile zu zerreissen.
- Ein verwaister `ESC` ohne gültige Sequenz wird verworfen, damit nie ein Tofu-Kästchen
  durchrutscht.
- Aufeinanderfolgende Segmente mit gleichem Stil zusammenfassen; leere Segmente auslassen.
- `strip(line)` = `parse(line).joinToString("") { it.text }` — eine Implementierung, kein
  zweiter Regex, der auseinanderlaufen kann.

Anforderungen an `dropLeadingTimestamp`:
- Entfernt am Zeilenanfang ein optionales Escape-Run, einen RFC3339-Zeitstempel
  (`2026-07-28T16:23:20.679780Z`), ein optionales Escape-Run und die folgenden Leerzeichen.
- Entscheidend: die **öffnende und die schliessende** Escape-Sequenz müssen zusammen
  verschwinden, sonst bleibt ein hängendes `ESC[0m` zurück und der Rest der Zeile wird
  fälschlich gedimmt.
- Passt das Muster nicht (z. B. Panic-Meldungen ohne Zeitstempel, `RUST_LOG`-Formate ohne
  Zeit), bleibt die Zeile unverändert — nie raten.

### 2. Ingestion: `tunnel/WstunnelProcess.kt`

In `pumpOutput` (Zeile 96-119) den Zeitstempel vor dem Puffern kürzen:

```kotlin
val line = stream.readLine() ?: break
LogBuffer.append(AnsiCodes.dropLeadingTimestamp(line))
if (!ready.isCompleted && line.contains(READY_MARKER)) { ... }
```

Der `READY_MARKER`-Vergleich läuft weiter gegen die Originalzeile — er ist von beidem
unberührt, aber so bleibt die Erkennung unabhängig vom Formatierungsschritt.

`LogBuffer.append`/`appendInternal` und das Prefix-Format in `LogBuffer.kt:38` bleiben
unverändert.

### 3. Clipboard sauber halten: `tunnel/LogBuffer.kt`

```kotlin
fun asText(): String = _snapshot.value.joinToString("\n") { AnsiCodes.strip(it) }
```

Damit sind Copy-Button und die Test-Assertions in `RealServerE2ETest`/`WstunnelProcessTest`,
die `asText()` in Fehlermeldungen einbetten, automatisch escape-frei.

### 4. Compose-Brücke: `ui/AnsiText.kt` (neu)

```kotlin
@Composable
internal fun ansiAnnotated(line: String, base: Color): AnnotatedString
```

- `remember(line, base, colorScheme)` um das Parsen pro sichtbarem Item zu cachen.
- Baut über `buildAnnotatedString` je Segment einen `SpanStyle` mit `color`,
  `fontWeight`, `fontStyle`, `textDecoration`.
- `dim` → `color.copy(alpha = 0.6f)` auf die effektive Farbe (bzw. auf `base`, wenn das
  Segment keine eigene Farbe hat). So wird der gedimmte Target-Name grau, ohne dass eine
  feste Graustufe gegen das Theme arbeitet.
- Farbpalette themebewusst: hell/dunkel wird **nicht** über `isSystemInDarkTheme()`
  bestimmt, sondern über die Helligkeit von `MaterialTheme.colorScheme.surface`
  (`luminance() < 0.5f`). Grund: `WgTunTheme` (`ui/Theme.kt:32-40`) nutzt ab API 31
  Dynamic Color und lässt `darkTheme` überschreiben — die Systemabfrage kann also von dem
  abweichen, was tatsächlich gerendert wird.
  Auf hellem Grund brauchen vor allem Gelb und Cyan abgedunkelte Varianten, sonst ist
  WARN praktisch unlesbar.
- Keine Hintergrundfarben (`40-47`) unterstützen — wstunnel nutzt sie nicht, und sie würden
  in einer `LazyColumn`-Zeile nur stören.

### 5. Rendering: `ui/MainScreen.kt`

`LogCard`, Zeilen 353-365 — das `items`-Lambda:

```kotlin
items(lines) { line ->
    val isInternal = line.getOrNull(9) == '*'
    val base = if (isInternal) MaterialTheme.colorScheme.primary else LocalContentColor.current
    Text(
        text = ansiAnnotated(line, base),
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        color = base,
    )
}
```

Zwei Punkte dabei:
- Die Erkennung interner Zeilen wechselt von `line.contains(" * ")` auf eine Spaltenprüfung
  an Index 9. Das Prefix `HH:mm:ss` + Leerzeichen ist von `LogBuffer` fest vorgegeben, also
  ist die Position stabil — und anders als die Substring-Suche kann jetzt keine
  wstunnel-Zeile mehr versehentlich als „intern" eingefärbt werden, nur weil irgendwo `" * "`
  im Text steht.
- `base` wird als Default an den Parser gereicht, damit ungefärbte Segmente interner Zeilen
  weiterhin in `primary` erscheinen.

### 6. Kein `NO_COLOR`

Bewusst **nicht** gesetzt: die Farben werden ja gebraucht. `builder.environment()`
(`WstunnelProcess.kt:85`) bleibt wie es ist, nur mit `RUST_LOG`.

## Zu ändernde Dateien

| Datei | Änderung |
|---|---|
| `app/src/main/java/com/github/jaui/wgtun/tunnel/AnsiCodes.kt` | **neu** — Parser, `strip`, `dropLeadingTimestamp` |
| `app/src/main/java/com/github/jaui/wgtun/ui/AnsiText.kt` | **neu** — `ansiAnnotated`, themebewusste Palette |
| `app/src/main/java/com/github/jaui/wgtun/tunnel/WstunnelProcess.kt` | Zeile 101: Zeitstempel kürzen |
| `app/src/main/java/com/github/jaui/wgtun/tunnel/LogBuffer.kt` | Zeile 51: `asText()` strippt |
| `app/src/main/java/com/github/jaui/wgtun/ui/MainScreen.kt` | Zeilen 353-365: `AnnotatedString` statt `String`, Marker-Prüfung per Spalte |
| `app/src/test/java/com/github/jaui/wgtun/tunnel/AnsiCodesTest.kt` | **neu** |
| `app/src/sharedTest/java/com/github/jaui/wgtun/ui/MainScreenUiTest.kt` | `logLinesAreRendered` erweitern |

## Verifikation

**Unittests** (`app/src/test/.../AnsiCodesTest.kt`, läuft mit `.\gradlew testDebugUnitTest`).
Als Fixture die echte Zeile aus dem Gerätelog verwenden:

```
\u001B[2m2026-07-28T16:23:20.679780Z\u001B[0m \u001B[33m WARN\u001B[0m \u001B[2mwstunnel::protocols::dns::resolver\u001B[0m\u001B[2m:\u001B[0m Fall-backing to system dns resolver.
```

Abzudecken:
- `strip` liefert exakt den Text ohne jedes `\u001B`.
- `parse` markiert ` WARN` als `YELLOW`, den Target-Namen als `dim`.
- `dropLeadingTimestamp` entfernt Zeitstempel **und** beide umschliessenden Escapes; das
  Ergebnis beginnt direkt mit der Escape-Sequenz des Levels.
- Zeile ohne Zeitstempel bleibt unverändert.
- Zeile ganz ohne Escapes: `parse` liefert genau ein ungestyltes Segment.
- Kaputte/abgeschnittene Sequenz (`"foo\u001B[3"`) wirft nicht und lässt kein `\u001B` durch.
- `LogBuffer.asText()` nach `append` mit einer gefärbten Zeile ist escape-frei.

**UI-Test** (`MainScreenUiTest`): `logLinesAreRendered` um eine Zeile mit echten Escapes
erweitern und per `onNodeWithText` gegen den **gestrippten** Text prüfen — der Semantics-Baum
enthält den `AnnotatedString`-Text, also darf dort kein `\u001B` mehr stehen.

**Manuell auf dem Gerät** (das eigentliche Abnahmekriterium, da Farbwirkung nicht testbar ist):
`.\gradlew installDebug`, Tunnel starten und die Logkarte prüfen —
- keine `[2m`/`[0m`-Fragmente und keine Tofu-Kästchen mehr,
- `WARN` gelb, `INFO` normal, Zeitstempel-Rest und Target gedimmt,
- Zeilen sind spürbar kürzer (kein RFC3339-Präfix),
- „Copy log" antippen und in eine Notiz-App einfügen: reiner Text ohne Escapes,
- einmal in Hell- und einmal in Dunkeldesign ansehen (Systemeinstellung umschalten), damit
  Gelb auf hellem Grund lesbar ist.
