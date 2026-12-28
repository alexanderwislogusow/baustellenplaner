# Zeitachse Begleit-App (Android)

Native Begleit-App nur für Alexander: Sie erkennt über Geofences, wann du an
einer Baustelle, in der Werkstatt oder zuhause ankommst und wieder gehst, und
legt daraus **Zeitvorschläge** im Baustellenplaner an (Firestore-Collection
`zeitachseVorschlaege`). Dort prüfst du jeden Vorschlag und übernimmst oder
verwirfst ihn. Es wird **kein Weg aufgezeichnet** – nur Betreten/Verlassen
deiner Orte.

## APK bekommen und installieren

1. Im GitHub-Repo unter **Actions** den Lauf „Zeitachse Begleit-App APK“
   öffnen (er startet automatisch bei Änderungen an `zeitachse-app/`, oder
   von Hand über „Run workflow“).
2. Unten bei **Artifacts** die Datei `zeitachse-debug-apk` herunterladen
   und entpacken – darin liegt `app-debug.apk`.
3. Die APK aufs Handy kopieren (oder direkt dort herunterladen) und öffnen.
   Android fragt ggf., ob Apps aus dieser Quelle installiert werden dürfen –
   einmal erlauben. Es ist eine Debug-APK ohne Play Store.

## Einrichtung (einmalig)

Voraussetzung: Im Baustellenplaner sind deine Orte angelegt
(Collection `zeitachseOrte`: Baustellen, Werkstatt, Zuhause mit Koordinate
und Radius) und du hast dort den **Pairing-Code** kopiert.

1. App öffnen.
2. **Code einfügen und übernehmen** tippen – der Code wird auch direkt aus
   der Zwischenablage übernommen.
3. Mit derselben **E-Mail und demselben Passwort** wie im Baustellenplaner
   **anmelden**. Das Passwort wird nicht gespeichert; nur ein
   Refresh-Token liegt verschlüsselt auf dem Handy (Android Keystore).
   Danach werden die Orte automatisch synchronisiert.
4. **Standort-Berechtigung erlauben** tippen und beim Standort
   **„Immer zulassen“** wählen. Ohne das erkennt die App Ankunft/Abfahrt
   nicht, wenn sie geschlossen ist. Benachrichtigungen ebenfalls erlauben,
   dann meldet sich die App bei bestätigter Ankunft und neuem Vorschlag.
5. Optional: **Test-Ereignis senden** – erstellt einen Zeitvorschlag für die
   letzte Stunde. Er muss im Baustellenplaner auftauchen (danach verwerfen).
6. **Pause-Schalter**: „Zeitachse aktiv“ aus = keine Erfassung, Geofences
   werden entfernt. Wieder an = Geofences werden neu gesetzt.

### Samsung-Tipp (Akku)

Damit Android die App im Hintergrund nicht schlafen legt:
Einstellungen → Apps → Zeitachse Begleit-App → Akku → **„Nicht
eingeschränkt“**. Außerdem die App nicht per „Alle schließen“ wegwischen,
wenn du es vermeiden kannst (Geofences laufen zwar über die Play Services,
aber ein Force-Stop beendet alles bis zum nächsten Öffnen).

## So läuft die Erfassung

- **Ankunft (ENTER)** wird gemerkt, zählt aber erst, wenn du **5 Minuten**
  am Ort bleibst (**DWELL**). Nur Vorbeifahren wird verworfen.
- **Abfahrt (EXIT)** nach bestätigtem Aufenthalt wird nicht sofort
  abgeschlossen: Kommst du innerhalb von **15 Minuten** zurück, wird die
  kurze Abwesenheit zusammengeführt (z. B. kurz zum Auto). Erst danach
  entsteht der Zeitvorschlag (Alarm-Prüfung nach 10 Minuten, final nach
  15 Minuten; falls der Alarm nicht pünktlich kommt, finalisieren
  App-Start/Neustart/nächstes Ereignis nach).
- Nur **Baustellen** erzeugen einen Zeitvorschlag
  (`from` = Ankunft, `to` = Abfahrt, `pause` = 30). Werkstatt/Zuhause
  merken sich nur ihre Abfahrt.
- **Fahrtzeit**: Zeit zwischen letztem EXIT (Werkstatt/Zuhause/letzte
  Baustelle) und Ankunft an dieser Baustelle – nur wenn anderer Ort und
  unter 3 Stunden (`fahrtVon`, `fahrtBis`, `fahrtMin`, `fahrtVonOrt`).
- **Offline**: Vorschläge landen zuerst in einer Warteschlange auf dem
  Handy und werden bei Netz/App-Start/Sync gesendet. Die Dokument-ID ist
  fest aus uid + Projekt + Datum + Startzeit gebaut, es entstehen keine
  Duplikate; ein schon übernommener Vorschlag wird nicht überschrieben.
- Nach **Neustart oder App-Update** registriert die App die Geofences
  automatisch neu.

## Grenzen, ehrlich gesagt

- Radius mindestens **100 m** (kleinere Werte werden angehoben), höchstens
  **100 Orte** (Android-Grenze). In Gebäuden/Tiefgaragen kann GPS ungenau
  sein, Ankunft/Abfahrt können sich um einige Minuten verschieben – darum
  sind es Vorschläge zum Prüfen, keine fertigen Zeiten.
- Orte ändern sich nicht von allein: Nach Änderungen im Baustellenplaner
  einmal **Orte synchronisieren** tippen.
- Über Mitternacht: Das Datum ist der Ankunftstag, `to` die Uhrzeit der
  Abfahrt am Folgetag – im Baustellenplaner ggf. von Hand korrigieren.
- Die App liest nur Orte mit deiner eigenen uid und schreibt nur deine
  Vorschläge. Dafür müssen die Firestore-Regeln `zeitachseOrte` (lesen,
  eigene uid) und `zeitachseVorschlaege` (lesen/anlegen, eigene uid)
  erlauben – sonst meldet die App „Kein Zugriff … (Firestore-Regeln
  prüfen)“.

## Technik

- Kotlin, eine einfache Activity (kein Compose), Gradle (AGP 8.5.2,
  Kotlin 2.0.20, minSdk 26, targetSdk 35).
- Kein Firebase-SDK und keine `google-services.json`: Anmeldung über
  Identity Toolkit REST (`signInWithPassword`), Token-Erneuerung über
  Secure Token REST, Firestore über REST v1 (`runQuery` mit
  `where uid ==`, Anlegen mit deterministischer Dokument-ID,
  Refresh bei 401).
- Pairing-Code = Base64-JSON `{apiKey, projectId, uid}` aus dem
  Baustellenplaner. Keine Secrets im Code.
- Geofences über Play Services Location (ENTER/EXIT/DWELL,
  Loitering 5 Minuten).

## Lokal bauen (optional)

Voraussetzung: JDK 17 und Android SDK. Es liegt kein Gradle Wrapper im
Repo; einmalig erzeugen und dann bauen:

```bash
cd zeitachse-app
gradle wrapper --gradle-version 8.7
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Normalerweise reicht der GitHub-Actions-Workflow
`.github/workflows/zeitachse-apk.yml` (Debug-APK als Artifact).
