package de.cramer.zeitachse

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Aus Geofence-Ereignissen Zeitvorschläge machen.
 *
 * Ablauf:
 * - ENTER merkt sich die Ankunftszeit (und eine mögliche Fahrt ab dem
 *   letzten EXIT an einem anderen Ort).
 * - DWELL (5 Minuten Aufenthalt) bestätigt den Aufenthalt. Ohne DWELL
 *   war es nur Vorbeifahren und wird beim EXIT verworfen.
 * - EXIT nach bestätigtem Aufenthalt wird nicht sofort finalisiert:
 *   Nach 10 Minuten prüft ein Alarm, ob die Abwesenheit schon 15 Minuten
 *   dauert; erst dann wird der Vorschlag erzeugt. Kommt man innerhalb
 *   von 15 Minuten zurück (ENTER am selben Ort), wird die kurze
 *   Abwesenheit zusammengeführt und die ursprüngliche Ankunft bleibt.
 * - Nur Baustellen erzeugen einen Zeitvorschlag. Werkstatt/Zuhause (und
 *   jede Baustelle) merken sich ihren EXIT als Start der nächsten Fahrt.
 * - Fahrt = Zeit zwischen letztem EXIT (anderer Ort) und ENTER dieser
 *   Baustelle, nur wenn unter 3 Stunden.
 * - Vorschläge landen zuerst in der Offline-Queue und werden danach an
 *   Firestore gesendet (deterministische Dokument-ID, keine Duplikate).
 */
object SuggestionEngine {

    const val MERGE_WINDOW_MS = 15 * 60 * 1000L
    private const val FINALIZE_CHECK_MS = 10 * 60 * 1000L
    private const val MAX_FAHRT_MS = 3 * 60 * 60 * 1000L

    // ---- Ereignisse (vom GeofenceReceiver, Hintergrund-Thread) ----

    fun onEnter(context: Context, ort: Ort, now: Long = System.currentTimeMillis()) {
        if (!Store.isEnabled(context)) return
        // Außerhalb der Arbeitszeiten keine neue Ankunft erfassen
        // (EXIT/DWELL laufen weiter, damit offene Aufenthalte sauber enden).
        if (!WorkSchedule.isActiveNow(context, now)) return
        finalizeExpired(context, now)
        val existing = Store.state(context, ort.id)
        val pendingExitAt = existing?.optLong("pendingExitAt", 0L) ?: 0L
        if (existing != null && pendingExitAt > 0L && now - pendingExitAt < MERGE_WINDOW_MS) {
            // Kurze Abwesenheit am selben Ort: zusammenführen.
            existing.put("pendingExitAt", 0L)
            Store.saveState(context, ort.id, existing)
            Store.setLastEvent(context, "Wieder da: ${displayName(ort)} (kurze Abwesenheit zusammengeführt)")
            return
        }
        if (existing != null && existing.optLong("enterAt", 0L) > 0L && pendingExitAt == 0L) {
            // ENTER doppelt ausgelöst – früheste Ankunft behalten.
            return
        }
        val state = JSONObject()
            .put("enterAt", now)
            .put("confirmed", false)
            .put("pendingExitAt", 0L)
        attachFahrtCandidate(context, ort, now, state)
        Store.saveState(context, ort.id, state)
        Store.setLastEvent(context, "Angekommen: ${displayName(ort)} (Bestätigung nach 5 Min.)")
    }

    fun onDwell(context: Context, ort: Ort, now: Long = System.currentTimeMillis()) {
        if (!Store.isEnabled(context)) return
        finalizeExpired(context, now)
        val existing = Store.state(context, ort.id)
        val state: JSONObject
        if (existing == null || existing.optLong("enterAt", 0L) == 0L) {
            // ENTER verpasst: Ankunft lag mindestens die Loitering-Zeit zurück.
            val enterAt = now - GeofenceManager.LOITERING_MS
            state = JSONObject()
                .put("enterAt", enterAt)
                .put("confirmed", true)
                .put("pendingExitAt", 0L)
            attachFahrtCandidate(context, ort, enterAt, state)
        } else {
            state = existing
            state.put("confirmed", true)
            state.put("pendingExitAt", 0L)
        }
        Store.saveState(context, ort.id, state)
        Store.setLastEvent(context, "Aufenthalt bestätigt: ${displayName(ort)}")
        Notify.show(context, "Ankunft bestätigt", displayName(ort))
    }

    fun onExit(context: Context, ort: Ort, now: Long = System.currentTimeMillis()) {
        if (!Store.isEnabled(context)) return
        finalizeExpired(context, now)
        val state = Store.state(context, ort.id) ?: return
        if (!state.optBoolean("confirmed", false)) {
            // Kein DWELL -> nur vorbeigefahren, verwerfen.
            Store.clearState(context, ort.id)
            Store.setLastEvent(context, "Nur vorbeigefahren: ${displayName(ort)} (verworfen)")
            return
        }
        if (state.optLong("pendingExitAt", 0L) > 0L) return // EXIT schon gemerkt
        state.put("pendingExitAt", now)
        Store.saveState(context, ort.id, state)
        scheduleFinalizeCheck(context, ort.id, now + FINALIZE_CHECK_MS)
        Store.setLastEvent(
            context,
            "Verlassen: ${displayName(ort)} (Vorschlag nach 15 Min. ohne Rückkehr)"
        )
    }

    // ---- Finalisieren ----

    /** Alle abgelaufenen pending EXITs finalisieren (Alarm, Start, Boot, neues Ereignis). */
    fun finalizeExpired(context: Context, now: Long = System.currentTimeMillis()) {
        Store.pendingExitOrtIds(context).forEach { ortId ->
            val state = Store.state(context, ortId) ?: return@forEach
            val pendingExitAt = state.optLong("pendingExitAt", 0L)
            if (pendingExitAt > 0L && now - pendingExitAt >= MERGE_WINDOW_MS) {
                finalize(context, ortId)
            }
        }
    }

    /**
     * Wird vom FinalizeReceiver (Alarm nach 10 Minuten) aufgerufen:
     * Ist die Abwesenheit noch keine 15 Minuten alt, wird die Prüfung
     * um die Restzeit verschoben, sonst finalisiert.
     */
    fun onFinalizeCheck(context: Context, ortId: String, now: Long = System.currentTimeMillis()) {
        val state = Store.state(context, ortId) ?: return
        val pendingExitAt = state.optLong("pendingExitAt", 0L)
        if (pendingExitAt == 0L) return // schon zurückgekehrt oder erledigt
        val remaining = MERGE_WINDOW_MS - (now - pendingExitAt)
        if (remaining > 0L) {
            scheduleFinalizeCheck(context, ortId, now + remaining)
        } else {
            finalize(context, ortId)
        }
    }

    /**
     * Arbeitszeit-Ende: Offene Aufenthalte mit Abfahrt = Fenster-Ende
     * abschließen, damit kein Vorschlag verloren geht, wenn die
     * Geofences danach entfernt werden. Unbestätigte (nur Vorbeifahren)
     * werden verworfen.
     */
    fun closeOpenStays(context: Context, windowEndMs: Long) {
        Store.openStateOrtIds(context).forEach { ortId ->
            val state = Store.state(context, ortId) ?: return@forEach
            val enterAt = state.optLong("enterAt", 0L)
            val pendingExitAt = state.optLong("pendingExitAt", 0L)
            when {
                pendingExitAt > 0L -> finalize(context, ortId)
                !state.optBoolean("confirmed", false) -> Store.clearState(context, ortId)
                enterAt in 1 until windowEndMs -> {
                    state.put("pendingExitAt", windowEndMs)
                    Store.saveState(context, ortId, state)
                    finalize(context, ortId)
                }
                // Ankunft erst nach Fenster-Ende: nichts anfassen.
            }
        }
    }

    private fun finalize(context: Context, ortId: String, test: Boolean = false): JSONObject? {
        val state = Store.state(context, ortId) ?: return null
        val enterAt = state.optLong("enterAt", 0L)
        val exitAt = state.optLong("pendingExitAt", 0L)
        Store.clearState(context, ortId)
        if (enterAt == 0L || exitAt == 0L || exitAt <= enterAt) return null
        val ort = Store.ortById(context, ortId)
        if (ort == null) {
            Store.setLastEvent(context, "Ort nicht mehr vorhanden – Aufenthalt verworfen.")
            return null
        }
        // Jeder bestätigte EXIT ist der mögliche Start der nächsten Fahrt.
        Store.saveLastExit(context, ort, exitAt)
        if (ort.typ != "baustelle" && !test) {
            Store.setLastEvent(context, "Abfahrt gemerkt: ${displayName(ort)}")
            return null
        }
        val vorschlag = buildVorschlag(context, ort, enterAt, exitAt, state)
        if (test) {
            // Eindeutige ID je Testlauf, damit ein verworfener Test den
            // nächsten nicht blockiert (Firestore-Create meldet sonst 409).
            vorschlag.put(
                "docId",
                sanitize(vorschlag.optString("docId") + "_test_" + System.currentTimeMillis() / 1000L)
            )
            vorschlag.put("ortName", "🧪 Test: " + displayName(ort))
            vorschlag.put("quelle", "test-simulation")
            vorschlag.put("pause", 0)
        }
        Store.enqueue(context, vorschlag)
        Store.setLastEvent(
            context,
            (if (test) "Test-Vorschlag erstellt: " else "Zeitvorschlag erstellt: ") +
                "${displayName(ort)} " +
                "${vorschlag.optString("from")}–${vorschlag.optString("to")} Uhr"
        )
        Notify.show(
            context,
            if (test) "Test-Vorschlag erstellt" else "Neuer Zeitvorschlag",
            "${displayName(ort)}: ${vorschlag.optString("from")}–" +
                "${vorschlag.optString("to")} Uhr – im Baustellenplaner prüfen."
        )
        flushQueue(context)
        return vorschlag
    }

    private fun buildVorschlag(
        context: Context,
        ort: Ort,
        enterAt: Long,
        exitAt: Long,
        state: JSONObject
    ): JSONObject {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.GERMANY).format(Date(enterAt))
        val from = timeOf(enterAt)
        val to = timeOf(exitAt)
        var fahrtVon = ""
        var fahrtBis = ""
        var fahrtMin = 0L
        var fahrtVonOrt = ""
        val fahrtVonAt = state.optLong("fahrtVonAt", 0L)
        val fahrtDauer = enterAt - fahrtVonAt
        if (fahrtVonAt > 0L && fahrtDauer in 1 until MAX_FAHRT_MS) {
            fahrtVon = timeOf(fahrtVonAt)
            fahrtBis = from
            fahrtMin = (fahrtDauer / 60_000.0).roundToLong()
            fahrtVonOrt = state.optString("fahrtVonOrt")
        }
        val projectKey = ort.projectId.ifEmpty { ort.id }
        val docId = sanitize("${Store.uid(context)}_${projectKey}_${date}_${from.replace(":", "")}")
        return JSONObject()
            .put("docId", docId)
            .put("uid", Store.uid(context))
            .put("projectId", ort.projectId)
            .put("projectName", ort.projectName)
            .put("ortName", ort.name)
            .put("typ", ort.typ)
            .put("date", date)
            .put("from", from)
            .put("to", to)
            .put("pause", 0) // Pause manuell im Baustellenplaner eintragen
            .put("fahrtVon", fahrtVon)
            .put("fahrtBis", fahrtBis)
            .put("fahrtMin", fahrtMin)
            .put("fahrtVonOrt", fahrtVonOrt)
            .put("status", "vorschlag")
            .put("quelle", "begleit-app")
            .put("createdAt", System.currentTimeMillis())
            .put("originalFrom", from)
            .put("originalTo", to)
    }

    /** Fahrt-Kandidat aus dem letzten EXIT an einem anderen Ort merken. */
    private fun attachFahrtCandidate(context: Context, ort: Ort, enterAt: Long, state: JSONObject) {
        val lastExit = Store.lastExit(context) ?: return
        val exitAt = lastExit.optLong("at", 0L)
        val dauer = enterAt - exitAt
        if (lastExit.optString("ortId") != ort.id && dauer in 1 until MAX_FAHRT_MS) {
            state.put("fahrtVonAt", exitAt)
            state.put("fahrtVonOrt", lastExit.optString("ortName"))
        }
    }

    // ---- Offline-Queue senden ----

    /**
     * Alle wartenden Vorschläge an Firestore senden. Was fehlschlägt
     * (kein Netz, nicht angemeldet), bleibt in der Queue und wird beim
     * nächsten Sync/App-Start/Boot erneut versucht.
     * Liefert eine deutsche Statusmeldung.
     */
    @Synchronized
    fun flushQueue(context: Context): String {
        val queue = Store.queue(context)
        if (queue.isEmpty()) return "Keine wartenden Zeitvorschläge."
        if (!Store.isLoggedIn(context)) {
            return "${queue.size} Zeitvorschlag/-vorschläge warten (nicht angemeldet)."
        }
        val remaining = mutableListOf<JSONObject>()
        var sent = 0
        var lastError = ""
        for (vorschlag in queue) {
            try {
                FirebaseApi.writeVorschlag(context, vorschlag)
                sent++
            } catch (e: Exception) {
                remaining.add(vorschlag)
                lastError = e.message ?: "unbekannter Fehler"
            }
        }
        Store.saveQueue(context, remaining)
        return when {
            remaining.isEmpty() -> "$sent Zeitvorschlag/-vorschläge gesendet."
            sent > 0 -> "$sent gesendet, ${remaining.size} warten noch ($lastError)."
            else -> "${remaining.size} Zeitvorschlag/-vorschläge warten ($lastError)."
        }
    }

    // ---- Test-Ereignis ----

    /**
     * Simuliert Ankunft + Aufenthalt + Abfahrt an einem gesetzten Ort,
     * ohne das Haus verlassen zu müssen:
     * Ankunft vor 76 Min., Aufenthalt nach 5 Min. bestätigt (DWELL),
     * Abfahrt vor 16 Min. – damit ist auch die 15-Minuten-Frist für
     * kurze Abwesenheit schon abgelaufen und der Vorschlag wird sofort
     * erzeugt und gesendet. Echte Zustände (laufender Aufenthalt,
     * letzte Abfahrt) werden danach wiederhergestellt.
     */
    fun simulateArrivalDeparture(context: Context, ort: Ort): String {
        val now = System.currentTimeMillis()
        val exitAt = now - 16 * 60 * 1000L
        val enterAt = exitAt - 60 * 60 * 1000L
        val savedState = Store.stateRaw(context, ort.id)
        val savedLastExit = Store.lastExitRaw(context)
        try {
            val state = JSONObject()
                .put("enterAt", enterAt)
                .put("confirmed", true) // DWELL nach 5 Min. Aufenthalt
                .put("pendingExitAt", exitAt)
            // Fahrt simulieren: 25 Min. vorher an einem anderen Ort losgefahren.
            val other = Store.orte(context).firstOrNull { it.id != ort.id }
            state.put("fahrtVonAt", enterAt - 25 * 60 * 1000L)
            state.put(
                "fahrtVonOrt",
                other?.let { displayName(it) } ?: "Zuhause (Test)"
            )
            Store.saveState(context, ort.id, state)
            Store.setLastEvent(
                context,
                "Test: Ankunft ${timeOf(enterAt)} Uhr, Abfahrt ${timeOf(exitAt)} Uhr " +
                    "an ${displayName(ort)} simuliert"
            )
            val vorschlag = finalize(context, ort.id, test = true)
                ?: return "Test fehlgeschlagen: Vorschlag konnte nicht erstellt werden."
            val queueStatus = if (Store.queueSize(context) == 0) {
                "Vorschlag wurde gesendet."
            } else {
                flushQueue(context)
            }
            return "Test fertig: Ankunft ${vorschlag.optString("from")} Uhr, " +
                "Abfahrt ${vorschlag.optString("to")} Uhr an ${displayName(ort)} simuliert. " +
                "$queueStatus Schau jetzt im Baustellenplaner unter " +
                "Zeiterfassung → Vorschläge nach. Dort kannst du den Test verwerfen."
        } finally {
            // Echte Erfassung darf durch den Test nicht verändert werden.
            Store.restoreStateRaw(context, ort.id, savedState)
            Store.restoreLastExitRaw(context, savedLastExit)
        }
    }

    /** Alter Test ohne Ort: erste Baustelle nehmen, sonst ersten Ort. */
    fun createTestVorschlag(context: Context): String {
        val ort = Store.orte(context).firstOrNull { it.typ == "baustelle" }
            ?: Store.orte(context).firstOrNull()
            ?: return "Bitte zuerst einen Ort setzen („Ich bin hier“), " +
                "dann kann der Test Ankunft und Abfahrt simulieren."
        return simulateArrivalDeparture(context, ort)
    }

    // ---- Alarm für die Finalisierungs-Prüfung ----

    private fun scheduleFinalizeCheck(context: Context, ortId: String, atMs: Long) {
        val intent = Intent(context, FinalizeReceiver::class.java)
            .putExtra(FinalizeReceiver.EXTRA_ORT_ID, ortId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            ortId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        // Inexakter Alarm: keine Exact-Alarm-Berechtigung nötig, weckt das Gerät.
        // Falls er nicht pünktlich kommt, finalisieren App-Start/Boot/nächstes
        // Ereignis über finalizeExpired() nach.
        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pendingIntent)
    }

    // ---- Helfer ----

    fun displayName(ort: Ort): String =
        ort.name.ifEmpty { ort.projectName }.ifEmpty { ort.id }

    private fun timeOf(ms: Long): String =
        SimpleDateFormat("HH:mm", Locale.GERMANY).format(Date(ms))

    private fun sanitize(value: String): String =
        value.replace("[^A-Za-z0-9_-]".toRegex(), "_")
}
