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
 * - DWELL (5 Minuten Aufenthalt) bestätigt den Aufenthalt. Kommt das
 *   Signal nicht, entscheidet beim EXIT die Dauer (unter 5 Minuten =
 *   nur vorbeigefahren).
 * - EXIT nach bestätigtem Aufenthalt wird nicht sofort finalisiert:
 *   Nach 10 Minuten prüft ein Alarm, ob die Abwesenheit schon 15 Minuten
 *   dauert; erst dann wird der Vorschlag erzeugt. Kommt man innerhalb
 *   von 15 Minuten zurück (ENTER am selben Ort), wird die kurze
 *   Abwesenheit zusammengeführt und die ursprüngliche Ankunft bleibt.
 * - Baustellen erzeugen einen Zeitvorschlag. Zuhause merkt sich nur
 *   seinen EXIT als Start der nächsten Fahrt.
 * - Werkstatt (Laden/Abladen) zählt zur Baustelle: Ein bestätigter
 *   Werkstatt-Aufenthalt wird als eigener Vorschlag dem Projekt
 *   zugeordnet – vor der ersten bzw. zwischen zwei Baustellen der
 *   nächsten Baustelle desselben Tages (Laden für diese Baustelle),
 *   nach der letzten Baustelle der vorherigen (Abladen). Er wird erst
 *   zugeordnet, wenn die nächste Baustelle bestätigt ist, spätestens
 *   bei Arbeitszeit-Ende oder 4 Stunden nach Werkstatt-Abfahrt.
 *   Eigener Vorschlag statt verlängerter Baustellen-Zeit, damit die
 *   Fahrt dazwischen nicht heimlich als Arbeitszeit mitzählt – Fahrt
 *   bleibt wie bisher reine Info am Vorschlag.
 * - Fahrt = Zeit zwischen letztem EXIT (anderer Ort) und ENTER dieser
 *   Baustelle, nur wenn unter 3 Stunden.
 * - Vorschläge landen zuerst in der Offline-Queue und werden danach an
 *   Firestore gesendet (deterministische Dokument-ID, keine Duplikate).
 */
object SuggestionEngine {

    const val MERGE_WINDOW_MS = 15 * 60 * 1000L
    private const val FINALIZE_CHECK_MS = 10 * 60 * 1000L
    private const val MAX_FAHRT_MS = 3 * 60 * 60 * 1000L
    private const val MAX_STAY_MS = 16 * 60 * 60 * 1000L
    // So lange wartet ein Werkstatt-Aufenthalt auf die nächste Baustelle,
    // bevor er der vorherigen zugeordnet wird (Abladen nach Feierabend).
    private const val WERKSTATT_WAIT_MS = 4 * 60 * 60 * 1000L

    // Ereignisse, Alarme und App-Start laufen in verschiedenen Threads:
    // Zustände nur unter diesem Lock ändern. Senden läuft außerhalb davon.
    private val lock = Any()
    private val flushLock = Any()

    // ---- Ereignisse (vom GeofenceReceiver, Hintergrund-Thread) ----

    fun onEnter(context: Context, ort: Ort, now: Long = System.currentTimeMillis(), dist: Double = -1.0) {
        synchronized(lock) { enterIntern(context, ort, now, dist) }
        flushQueue(context)
    }

    private fun enterIntern(context: Context, ort: Ort, now: Long, dist: Double) {
        if (!Store.isEnabled(context)) return
        // Außerhalb der Arbeitszeiten keine neue Ankunft erfassen
        // (EXIT/DWELL laufen weiter, damit offene Aufenthalte sauber enden).
        if (!WorkSchedule.isActiveNow(context, now)) return
        expireIntern(context, now)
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
            .put("dist", dist)
        attachFahrtCandidate(context, ort, now, state)
        Store.saveState(context, ort.id, state)
        Store.setLastEvent(context, "Angekommen: ${displayName(ort)} (Bestätigung nach 5 Min.)")
    }

    fun onDwell(context: Context, ort: Ort, now: Long = System.currentTimeMillis(), dist: Double = -1.0) {
        synchronized(lock) { dwellIntern(context, ort, now, dist) }
        flushQueue(context)
    }

    private fun dwellIntern(context: Context, ort: Ort, now: Long, dist: Double) {
        if (!Store.isEnabled(context)) return
        expireIntern(context, now)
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
        if (dist >= 0.0) state.put("dist", dist)
        Store.saveState(context, ort.id, state)
        Store.setLastEvent(context, "Aufenthalt bestätigt: ${displayName(ort)}")
        Notify.show(context, "Ankunft bestätigt", displayName(ort))
        // Werkstatt davor (Laden) gehört zu dieser Baustelle.
        if (ort.typ == "baustelle") {
            assignPendingWerkstattToNext(context, ort, state.optLong("enterAt", now))
        }
    }

    fun onExit(context: Context, ort: Ort, now: Long = System.currentTimeMillis()) {
        synchronized(lock) { exitIntern(context, ort, now) }
        flushQueue(context)
    }

    private fun exitIntern(context: Context, ort: Ort, now: Long) {
        if (!Store.isEnabled(context)) return
        expireIntern(context, now)
        val state = Store.state(context, ort.id) ?: return
        if (!state.optBoolean("confirmed", false)) {
            if (now - state.optLong("enterAt", now) < GeofenceManager.LOITERING_MS) {
                // Unter 5 Minuten: nur vorbeigefahren, verwerfen.
                Store.clearState(context, ort.id)
                Store.setLastEvent(context, "Nur vorbeigefahren: ${displayName(ort)} (verworfen)")
                return
            }
            // Lange genug da, nur das DWELL-Signal von Android kam nicht
            // (z. B. Doze): Aufenthalt zählt trotzdem.
            state.put("confirmed", true)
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
        synchronized(lock) { expireIntern(context, now) }
        flushQueue(context)
    }

    private fun expireIntern(context: Context, now: Long) {
        closeStaleStays(context, now)
        Store.pendingExitOrtIds(context).forEach { ortId ->
            val state = Store.state(context, ortId) ?: return@forEach
            val pendingExitAt = state.optLong("pendingExitAt", 0L)
            if (pendingExitAt > 0L && now - pendingExitAt >= MERGE_WINDOW_MS) {
                finalize(context, ortId)
            }
        }
        // (offene Aufenthalte von früheren Tagen sind oben schon abgeschlossen)
        // Werkstatt ohne nächste Baustelle: nach Wartezeit oder am
        // Folgetag der vorherigen Baustelle zuordnen (Abladen).
        val pending = Store.pendingWerkstatt(context)
        if (pending != null) {
            val exitAt = pending.optLong("exitAt", 0L)
            if (exitAt > 0L && (now - exitAt >= WERKSTATT_WAIT_MS ||
                    dateOf(exitAt) != dateOf(now))
            ) {
                flushPendingWerkstatt(context)
            }
        }
    }

    /**
     * Wird vom FinalizeReceiver (Alarm nach 10 Minuten) aufgerufen:
     * Ist die Abwesenheit noch keine 15 Minuten alt, wird die Prüfung
     * um die Restzeit verschoben, sonst finalisiert.
     */
    fun onFinalizeCheck(context: Context, ortId: String, now: Long = System.currentTimeMillis()) {
        synchronized(lock) { checkIntern(context, ortId, now) }
        flushQueue(context)
    }

    private fun checkIntern(context: Context, ortId: String, now: Long) {
        // Alarm kann auch die Werkstatt-Wartezeit sein (kein offener Zustand).
        expireIntern(context, now)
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
     * Aufenthalte, die an einem früheren Tag begonnen haben und nie
     * beendet wurden (Handy aus, App gestoppt): am damaligen Arbeitsende
     * abschließen und zum Prüfen markieren. Sonst würden zwei Tage zu
     * einem Vorschlag verschmelzen.
     */
    private fun closeStaleStays(context: Context, now: Long) {
        Store.openStateOrtIds(context).forEach { ortId ->
            val state = Store.state(context, ortId) ?: return@forEach
            val enterAt = state.optLong("enterAt", 0L)
            if (state.optLong("pendingExitAt", 0L) > 0L || dateOf(enterAt) == dateOf(now)) return@forEach
            val end = WorkSchedule.windowEndFor(context, enterAt)
            val name = Store.ortById(context, ortId)?.let { displayName(it) } ?: "Ort"
            if (end == null) {
                // Erfassung ohne Arbeitszeiten: Nachtarbeit nicht abschneiden.
                if (now - enterAt < MAX_STAY_MS) return@forEach
                Store.clearState(context, ortId)
                Store.setLastEvent(context, "Abfahrt nicht erkannt: $name – bitte Zeit nachtragen")
                Notify.show(
                    context, "Abfahrt nicht erkannt",
                    "$name am ${dateOf(enterAt)}: bitte die Zeit im Baustellenplaner nachtragen."
                )
                return@forEach
            }
            if (end - enterAt < GeofenceManager.LOITERING_MS) {
                Store.clearState(context, ortId)
                return@forEach
            }
            state.put("confirmed", true)
            state.put("pendingExitAt", end)
            state.put("hinweis", "Abfahrt nicht erkannt – Ende auf ${timeOf(end)} Uhr gesetzt, bitte prüfen.")
            Store.saveState(context, ortId, state)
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
        synchronized(lock) { closeIntern(context, windowEndMs) }
        flushQueue(context)
    }

    private fun closeIntern(context: Context, windowEndMs: Long) {
        closeStaleStays(context, windowEndMs)
        Store.openStateOrtIds(context).forEach { ortId ->
            val state = Store.state(context, ortId) ?: return@forEach
            val enterAt = state.optLong("enterAt", 0L)
            val pendingExitAt = state.optLong("pendingExitAt", 0L)
            when {
                pendingExitAt > 0L -> finalize(context, ortId)
                enterAt in 1 until windowEndMs && !state.optBoolean("confirmed", false) &&
                    windowEndMs - enterAt < GeofenceManager.LOITERING_MS ->
                    Store.clearState(context, ortId)
                enterAt in 1 until windowEndMs -> {
                    state.put("confirmed", true)
                    state.put("pendingExitAt", windowEndMs)
                    Store.saveState(context, ortId, state)
                    finalize(context, ortId)
                }
                // Ankunft erst nach Fenster-Ende: nichts anfassen.
            }
        }
        // Arbeitszeit-Ende: keine nächste Baustelle mehr heute – eine
        // wartende Werkstatt-Zeit gehört zur vorherigen Baustelle.
        flushPendingWerkstatt(context)
    }

    private fun finalize(context: Context, ortId: String, test: Boolean = false): JSONObject? {
        val state = Store.state(context, ortId) ?: return null
        var enterAt = state.optLong("enterAt", 0L)
        var exitAt = state.optLong("pendingExitAt", 0L)
        Store.clearState(context, ortId)
        if (enterAt == 0L || exitAt == 0L || exitAt <= enterAt) return null
        val ort = Store.ortById(context, ortId)
        if (ort == null) {
            Store.setLastEvent(context, "Ort nicht mehr vorhanden – Aufenthalt verworfen.")
            return null
        }
        if (!test) {
            val rest = resolveNearby(context, ort, state, enterAt, exitAt)
            if (rest == null) {
                Store.setLastEvent(
                    context,
                    "${displayName(ort)} nicht gezählt: ein Ort direkt daneben passt besser."
                )
                return null
            }
            enterAt = rest.first
            exitAt = rest.second
        }
        // Jeder bestätigte EXIT ist der mögliche Start der nächsten Fahrt.
        Store.saveLastExit(context, ort, exitAt)
        if (!test && ort.typ == "werkstatt") {
            // Laden/Abladen: vormerken und der nächsten bzw. vorherigen
            // Baustelle zuordnen, sobald klar ist, ob noch eine kommt.
            rememberPendingWerkstatt(context, ort, enterAt, exitAt)
            Store.setLastEvent(
                context,
                "Werkstatt gemerkt: ${timeOf(enterAt)}–${timeOf(exitAt)} Uhr " +
                    "(wird der Baustelle zugeordnet)"
            )
            return null
        }
        if (ort.typ != "baustelle" && !test) {
            Store.setLastEvent(context, "Abfahrt gemerkt: ${displayName(ort)}")
            return null
        }
        if (!test) {
            // Falls DWELL verpasst wurde: Werkstatt davor trotzdem zuordnen.
            assignPendingWerkstattToNext(context, ort, enterAt)
            Store.saveLastBaustelle(
                context,
                JSONObject()
                    .put("ortId", ort.id)
                    .put("projectId", ort.projectId)
                    .put("projectName", ort.projectName)
                    .put("ortName", displayName(ort))
                    .put("enterAt", enterAt)
                    .put("exitAt", exitAt)
            )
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
        return vorschlag
    }

    /**
     * Zwei Orte dicht nebeneinander: Beide Kreise melden dann Ankunft.
     * Dieselbe Zeit darf nur einmal zählen, und zwar beim Ort, dessen
     * Mittelpunkt bei der Ankunft näher war. Der andere behält nur, was
     * außerhalb der gemeinsamen Zeit liegt. Liefert Ankunft/Abfahrt oder
     * null, wenn nichts übrig bleibt.
     */
    private fun resolveNearby(
        context: Context, ort: Ort, state: JSONObject, enterAt: Long, exitAt: Long
    ): Pair<Long, Long>? {
        if (ort.typ == "zuhause") return enterAt to exitAt
        var von = enterAt
        var bis = exitAt
        val eigene = distOf(state)
        for (otherId in Store.openStateOrtIds(context)) {
            if (otherId == ort.id) continue
            val other = Store.ortById(context, otherId) ?: continue
            if (other.typ == "zuhause") continue
            val nah = distanceM(ort, other) < maxOf(ort.radius, 100.0) + maxOf(other.radius, 100.0)
            if (!nah) continue
            val o = Store.state(context, otherId) ?: continue
            val oVon = o.optLong("enterAt", 0L)
            val oExit = o.optLong("pendingExitAt", 0L)
            val oBis = if (oExit > 0L) oExit else Long.MAX_VALUE
            if (minOf(bis, oBis) <= maxOf(von, oVon)) continue
            // Der andere war nur ein Vorbeigehen: ignorieren.
            if (minOf(oBis, bis) - oVon < GeofenceManager.LOITERING_MS) continue
            val fremde = distOf(o)
            val namen = displayName(ort) + " / " + displayName(other)
            val hinweis = "Orte liegen dicht beieinander ($namen) – bitte Baustelle prüfen."
            if (eigene <= fremde) {
                val rest = cutOut(oVon, oBis, von, bis)
                if (rest == null) {
                    Store.clearState(context, otherId)
                } else {
                    o.put("enterAt", rest.first)
                    if (rest.second != Long.MAX_VALUE) o.put("pendingExitAt", rest.second)
                    o.put("hinweis", hinweis)
                    Store.saveState(context, otherId, o)
                }
            } else {
                val rest = cutOut(von, bis, oVon, oBis) ?: return null
                von = rest.first
                bis = rest.second
            }
            state.put("hinweis", hinweis)
        }
        return von to bis
    }

    /** [von, bis] ohne [aVon, aBis]; das längere Reststück ab 5 Minuten, sonst null. */
    private fun cutOut(von: Long, bis: Long, aVon: Long, aBis: Long): Pair<Long, Long>? =
        listOf(von to minOf(bis, aVon), maxOf(von, aBis) to bis)
            .filter { it.second > it.first && it.second - it.first >= GeofenceManager.LOITERING_MS }
            .maxByOrNull { it.second - it.first }

    private fun distOf(state: JSONObject): Double =
        state.optDouble("dist", -1.0).let { if (it < 0.0) Double.MAX_VALUE else it }

    private fun distanceM(a: Ort, b: Ort): Double {
        val dLat = (a.lat - b.lat) * 111_320.0
        val dLng = (a.lng - b.lng) * 111_320.0 * Math.cos(Math.toRadians(a.lat))
        return Math.sqrt(dLat * dLat + dLng * dLng)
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
            .put("werkstattVon", "")
            .put("werkstattBis", "")
            .put("werkstattMin", 0L)
            .put("werkstattZuordnung", "")
            .put("hinweis", state.optString("hinweis"))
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

    // ---- Werkstatt-Zuordnung (Laden/Abladen) ----

    /**
     * Bestätigten Werkstatt-Aufenthalt vormerken. Als mögliche vorherige
     * Baustelle gilt die zuletzt abgeschlossene oder noch offene
     * Baustelle desselben Tages, deren Abfahrt vor der Werkstatt lag.
     */
    private fun rememberPendingWerkstatt(
        context: Context, ort: Ort, enterAt: Long, exitAt: Long
    ) {
        // Ältere wartende Werkstatt erst abschließen, nie überschreiben.
        if (Store.pendingWerkstatt(context) != null) flushPendingWerkstatt(context)
        var prev: JSONObject? = Store.lastBaustelle(context)
        // Baustelle, die noch nicht finalisiert ist (Abfahrt < 15 Min. her).
        Store.openStateOrtIds(context).forEach { ortId ->
            val st = Store.state(context, ortId) ?: return@forEach
            val bOrt = Store.ortById(context, ortId) ?: return@forEach
            val bExit = st.optLong("pendingExitAt", 0L)
            if (bOrt.typ == "baustelle" && bExit in 1..enterAt &&
                bExit > (prev?.optLong("exitAt", 0L) ?: 0L)
            ) {
                prev = JSONObject()
                    .put("ortId", bOrt.id)
                    .put("projectId", bOrt.projectId)
                    .put("projectName", bOrt.projectName)
                    .put("ortName", displayName(bOrt))
                    .put("enterAt", st.optLong("enterAt", 0L))
                    .put("exitAt", bExit)
            }
        }
        val pending = JSONObject()
            .put("ortId", ort.id)
            .put("ortName", displayName(ort))
            .put("enterAt", enterAt)
            .put("exitAt", exitAt)
        if (prev != null && prev.optString("projectId").isNotEmpty() &&
            dateOf(prev.optLong("exitAt", 0L)) == dateOf(enterAt) &&
            enterAt - prev.optLong("exitAt", 0L) in 0 until MAX_FAHRT_MS
        ) {
            pending.put("prevProjectId", prev.optString("projectId"))
                .put("prevProjectName", prev.optString("projectName"))
                .put("prevOrtName", prev.optString("ortName"))
                .put("prevExitAt", prev.optLong("exitAt", 0L))
        }
        Store.savePendingWerkstatt(context, pending)
        // Spätestens nach der Wartezeit der vorherigen Baustelle geben.
        scheduleFinalizeCheck(context, ort.id, exitAt + WERKSTATT_WAIT_MS)
    }

    /**
     * Wartende Werkstatt der nächsten Baustelle zuordnen (Laden), wenn
     * sie am selben Tag und innerhalb von 3 Stunden nach der
     * Werkstatt-Abfahrt beginnt. Sonst bleibt sie wartend und geht
     * später an die vorherige Baustelle.
     */
    private fun assignPendingWerkstattToNext(
        context: Context, baustelle: Ort, baustelleEnterAt: Long
    ) {
        val pending = Store.pendingWerkstatt(context) ?: return
        val wExit = pending.optLong("exitAt", 0L)
        val gap = baustelleEnterAt - wExit
        if (wExit == 0L || gap !in 0 until MAX_FAHRT_MS ||
            dateOf(pending.optLong("enterAt", 0L)) != dateOf(baustelleEnterAt) ||
            baustelle.projectId.isEmpty()
        ) return
        Store.clearPendingWerkstatt(context)
        enqueueWerkstattVorschlag(
            context, pending,
            projectId = baustelle.projectId,
            projectName = baustelle.projectName,
            zuordnung = "naechste-baustelle",
            fahrtVonAt = wExit,
            fahrtBisAt = baustelleEnterAt,
            fahrtVonOrt = pending.optString("ortName").ifEmpty { "Werkstatt" }
        )
    }

    /**
     * Wartende Werkstatt abschließen: der vorherigen Baustelle zuordnen
     * (Abladen). Ohne Baustelle davor/danach (z. B. nur kurz in der
     * Werkstatt gewesen) kommt sie als Vorschlag ohne Projekt – im
     * Baustellenplaner per „Zusammenführen“ einer Baustelle zuordnen
     * oder verwerfen. Früher verfiel sie still, das wirkte wie ein Fehler.
     */
    private fun flushPendingWerkstatt(context: Context) {
        val pending = Store.pendingWerkstatt(context) ?: return
        Store.clearPendingWerkstatt(context)
        val prevProjectId = pending.optString("prevProjectId")
        if (prevProjectId.isEmpty()) {
            enqueueWerkstattVorschlag(
                context, pending,
                projectId = "",
                projectName = "",
                zuordnung = "ohne-baustelle",
                fahrtVonAt = 0L,
                fahrtBisAt = 0L,
                fahrtVonOrt = ""
            )
            return
        }
        enqueueWerkstattVorschlag(
            context, pending,
            projectId = prevProjectId,
            projectName = pending.optString("prevProjectName"),
            zuordnung = "vorherige-baustelle",
            fahrtVonAt = pending.optLong("prevExitAt", 0L),
            fahrtBisAt = pending.optLong("enterAt", 0L),
            fahrtVonOrt = pending.optString("prevOrtName")
        )
    }

    /** Werkstatt-Vorschlag bauen, in die Queue legen und senden. */
    private fun enqueueWerkstattVorschlag(
        context: Context,
        pending: JSONObject,
        projectId: String,
        projectName: String,
        zuordnung: String,
        fahrtVonAt: Long,
        fahrtBisAt: Long,
        fahrtVonOrt: String
    ) {
        val enterAt = pending.optLong("enterAt", 0L)
        val exitAt = pending.optLong("exitAt", 0L)
        if (enterAt == 0L || exitAt <= enterAt) return
        val date = dateOf(enterAt)
        val from = timeOf(enterAt)
        val to = timeOf(exitAt)
        val werkstattMin = ((exitAt - enterAt) / 60_000.0).roundToLong()
        val fahrtDauer = fahrtBisAt - fahrtVonAt
        val hatFahrt = fahrtVonAt > 0L && fahrtDauer in 1 until MAX_FAHRT_MS
        val docId = sanitize(
            "${Store.uid(context)}_${projectId.ifEmpty { "werkstatt" }}_${date}_" +
                "${from.replace(":", "")}_werkstatt"
        )
        val vorschlag = JSONObject()
            .put("docId", docId)
            .put("uid", Store.uid(context))
            .put("projectId", projectId)
            .put("projectName", projectName)
            .put("ortName", pending.optString("ortName").ifEmpty { "Werkstatt" })
            .put("typ", "werkstatt")
            .put("date", date)
            .put("from", from)
            .put("to", to)
            .put("pause", 0) // Pause manuell im Baustellenplaner eintragen
            .put("fahrtVon", if (hatFahrt) timeOf(fahrtVonAt) else "")
            .put("fahrtBis", if (hatFahrt) timeOf(fahrtBisAt) else "")
            .put("fahrtMin", if (hatFahrt) (fahrtDauer / 60_000.0).roundToLong() else 0L)
            .put("fahrtVonOrt", if (hatFahrt) fahrtVonOrt else "")
            .put("werkstattVon", from)
            .put("werkstattBis", to)
            .put("werkstattMin", werkstattMin)
            .put("werkstattZuordnung", zuordnung)
            .put("status", "vorschlag")
            .put("quelle", "begleit-app")
            .put("createdAt", System.currentTimeMillis())
            .put("originalFrom", from)
            .put("originalTo", to)
        Store.enqueue(context, vorschlag)
        val ziel = projectName.ifEmpty { "Baustelle" }
        val art = when (zuordnung) {
            "naechste-baustelle" -> "Laden für"
            "ohne-baustelle" -> "noch keiner Baustelle zugeordnet –"
            else -> "Abladen von"
        }
        val zielText = if (zuordnung == "ohne-baustelle") {
            "im Baustellenplaner per „Zusammenführen“ zuordnen"
        } else "$art $ziel"
        Store.setLastEvent(
            context,
            "Werkstatt-Vorschlag erstellt: $from–$to Uhr ($werkstattMin Min., $zielText)"
        )
        Notify.show(
            context,
            "Neuer Werkstatt-Vorschlag",
            "$from–$to Uhr, $zielText – im Baustellenplaner prüfen."
        )
    }

    private fun dateOf(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.GERMANY).format(Date(ms))

    // ---- Offline-Queue senden ----

    /**
     * Alle wartenden Vorschläge an Firestore senden. Was fehlschlägt
     * (kein Netz, nicht angemeldet), bleibt in der Queue und wird beim
     * nächsten Sync/App-Start/Boot erneut versucht.
     * Liefert eine deutsche Statusmeldung.
     */
    fun flushQueue(context: Context): String = synchronized(flushLock) {
        val queue = Store.queue(context)
        if (queue.isEmpty()) return "Keine wartenden Zeitvorschläge."
        if (!Store.isLoggedIn(context)) {
            return "${queue.size} Zeitvorschlag/-vorschläge warten (nicht angemeldet)."
        }
        var sent = 0
        var lastError = ""
        for (vorschlag in queue) {
            try {
                FirebaseApi.writeVorschlag(context, vorschlag)
                // Genau diesen entfernen: Was während des Sendens dazukam, bleibt stehen.
                Store.removeFromQueue(context, vorschlag.optString("docId"))
                sent++
            } catch (e: Exception) {
                lastError = e.message ?: "unbekannter Fehler"
            }
        }
        val offen = queue.size - sent
        if (offen > 0) SyncJob.einmalig(context)
        when {
            offen == 0 -> "$sent Zeitvorschlag/-vorschläge gesendet."
            sent > 0 -> "$sent gesendet, $offen warten noch ($lastError)."
            else -> "$offen Zeitvorschlag/-vorschläge warten ($lastError)."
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
    fun simulateArrivalDeparture(context: Context, ort: Ort): String = synchronized(lock) {
        val now = System.currentTimeMillis()
        val exitAt = now - 16 * 60 * 1000L
        val enterAt = exitAt - 60 * 60 * 1000L
        val savedState = Store.stateRaw(context, ort.id)
        val savedLastExit = Store.lastExitRaw(context)
        val savedPendingWerkstatt = Store.pendingWerkstattRaw(context)
        val savedLastBaustelle = Store.lastBaustelleRaw(context)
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
            Store.restorePendingWerkstattRaw(context, savedPendingWerkstatt)
            Store.restoreLastBaustelleRaw(context, savedLastBaustelle)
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
