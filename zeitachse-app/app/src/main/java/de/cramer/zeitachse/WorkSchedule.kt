package de.cramer.zeitachse

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Arbeitszeiten: Die Zeitachse läuft nur an den gewählten Wochentagen
 * zwischen Start- und Endzeit (Standard: Mo–So, 06:30–17:00 Uhr).
 * Außerhalb werden die Geofences entfernt – kein Standort, kein Akku.
 * Ein Alarm schaltet zum nächsten Start/Ende automatisch um.
 *
 * Wichtig: Endzeit mit Puffer wählen (z. B. 30 Min. nach Feierabend).
 * Wer zum Ende noch an einem Ort ist, bekommt die Abfahrt auf die
 * Endzeit gesetzt, damit der Zeitvorschlag nicht verloren geht.
 */
object WorkSchedule {

    // Calendar.DAY_OF_WEEK: Mo=2 … Sa=7, So=1
    val DAY_ORDER = listOf(
        Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
        Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY, Calendar.SUNDAY
    )
    val DAY_LABELS = listOf("Mo", "Di", "Mi", "Do", "Fr", "Sa", "So")

    private const val DEFAULT_START_MIN = 6 * 60 + 30
    private const val DEFAULT_END_MIN = 17 * 60

    fun isScheduleEnabled(context: Context): Boolean =
        Store.prefs(context).getBoolean("scheduleEnabled", true)

    fun setScheduleEnabled(context: Context, enabled: Boolean) {
        Store.prefs(context).edit().putBoolean("scheduleEnabled", enabled).apply()
    }

    fun days(context: Context): Set<Int> {
        val raw = Store.prefs(context).getString("scheduleDays", null)
            ?: return DAY_ORDER.toSet() // Standard: Mo–So
        return raw.split(",").mapNotNull { it.trim().toIntOrNull() }
            .filter { it in DAY_ORDER }.toSet()
    }

    fun setDays(context: Context, days: Set<Int>) {
        Store.prefs(context).edit()
            .putString("scheduleDays", days.joinToString(",")).apply()
    }

    fun startMin(context: Context): Int =
        Store.prefs(context).getInt("scheduleStartMin", DEFAULT_START_MIN)

    fun endMin(context: Context): Int =
        Store.prefs(context).getInt("scheduleEndMin", DEFAULT_END_MIN)

    fun setTimes(context: Context, startMin: Int, endMin: Int) {
        Store.prefs(context).edit()
            .putInt("scheduleStartMin", startMin)
            .putInt("scheduleEndMin", endMin).apply()
    }

    fun formatMin(min: Int): String = String.format(Locale.GERMANY, "%02d:%02d", min / 60, min % 60)

    /** Läuft die Erfassung nach Arbeitszeiten gerade? (Ohne Hauptschalter.) */
    fun isActiveNow(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        if (!isScheduleEnabled(context)) return true
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        if (cal.get(Calendar.DAY_OF_WEEK) !in days(context)) return false
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return minute >= startMin(context) && minute < endMin(context)
    }

    /** Nächster Umschalt-Zeitpunkt (Start oder Ende) nach [now], oder null. */
    fun nextTransition(context: Context, now: Long = System.currentTimeMillis()): Long? {
        if (!isScheduleEnabled(context) || days(context).isEmpty()) return null
        var best: Long? = null
        for (offset in 0..8) {
            for (min in listOf(startMin(context), endMin(context))) {
                val cal = Calendar.getInstance().apply {
                    timeInMillis = now
                    add(Calendar.DAY_OF_YEAR, offset)
                    set(Calendar.HOUR_OF_DAY, min / 60)
                    set(Calendar.MINUTE, min % 60)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (cal.get(Calendar.DAY_OF_WEEK) !in days(context)) continue
                val t = cal.timeInMillis
                if (t > now && (best == null || t < best!!)) best = t
            }
        }
        return best
    }

    /** Letztes Fenster-Ende vor [now] (für offene Aufenthalte), oder null. */
    fun lastWindowEnd(context: Context, now: Long = System.currentTimeMillis()): Long? {
        if (!isScheduleEnabled(context) || days(context).isEmpty()) return null
        var best: Long? = null
        for (offset in 0 downTo -8) {
            val cal = Calendar.getInstance().apply {
                timeInMillis = now
                add(Calendar.DAY_OF_YEAR, offset)
                set(Calendar.HOUR_OF_DAY, endMin(context) / 60)
                set(Calendar.MINUTE, endMin(context) % 60)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (cal.get(Calendar.DAY_OF_WEEK) !in days(context)) continue
            val t = cal.timeInMillis
            if (t <= now && (best == null || t > best!!)) best = t
        }
        return best
    }

    /** Arbeitsende an dem Tag, in dem [ms] liegt; null ohne feste Arbeitszeiten. */
    fun windowEndFor(context: Context, ms: Long): Long? {
        if (!isScheduleEnabled(context)) return null
        val end = endMin(context)
        return Calendar.getInstance().apply {
            timeInMillis = ms
            set(Calendar.HOUR_OF_DAY, end / 60)
            set(Calendar.MINUTE, end % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    fun statusText(context: Context): String {
        if (!isScheduleEnabled(context)) return "Arbeitszeiten: aus – Erfassung läuft immer."
        val dayText = DAY_ORDER.zip(DAY_LABELS)
            .filter { it.first in days(context) }.joinToString(", ") { it.second }
            .ifEmpty { "kein Tag gewählt" }
        val window = "$dayText, ${formatMin(startMin(context))}–${formatMin(endMin(context))} Uhr"
        val next = nextTransition(context)
        val nextText = if (next == null) "" else {
            val fmt = SimpleDateFormat("EEE HH:mm", Locale.GERMANY)
            if (isActiveNow(context)) " Schaltet ab: ${fmt.format(Date(next))} Uhr."
            else " Schaltet an: ${fmt.format(Date(next))} Uhr."
        }
        val state = if (isActiveNow(context)) "gerade aktiv" else "gerade aus (Akku sparen)"
        return "Arbeitszeiten: $window – $state.$nextText"
    }

    /**
     * Arbeitszeiten durchsetzen: Alarm für den nächsten Wechsel stellen,
     * innerhalb der Zeiten Geofences registrieren, außerhalb entfernen
     * (offene Aufenthalte werden mit Abfahrt = Fenster-Ende abgeschlossen).
     * Blockiert kurz – nur von Hintergrund-Threads aufrufen.
     */
    fun applyBlocking(context: Context): String {
        val appContext = context.applicationContext
        scheduleNextAlarm(appContext)
        if (!Store.isEnabled(appContext)) {
            GeofenceManager.removeBlocking(appContext)
            return "Zeitachse ist pausiert – keine Geofences aktiv."
        }
        if (!isActiveNow(appContext)) {
            lastWindowEnd(appContext)?.let { end ->
                SuggestionEngine.closeOpenStays(appContext, end)
            }
            GeofenceManager.removeBlocking(appContext)
            Store.setLastEvent(appContext, "Außerhalb der Arbeitszeiten – Erfassung aus.")
            return "Außerhalb der Arbeitszeiten – Erfassung aus (Akku sparen). " +
                statusText(appContext)
        }
        return GeofenceManager.registerBlocking(appContext)
    }

    /** Alarm auf den nächsten Start/Ende setzen (inexakt, kein Sonderrecht nötig). */
    fun scheduleNextAlarm(context: Context) {
        val appContext = context.applicationContext
        val intent = Intent(appContext, ScheduleReceiver::class.java)
        val pendingIntent = PendingIntent.getBroadcast(
            appContext, 3001, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val alarmManager =
            appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val next = if (Store.isEnabled(appContext)) nextTransition(appContext) else null
        if (next == null) {
            alarmManager.cancel(pendingIntent)
            return
        }
        // Inexakt + WhileIdle: weckt das Gerät, braucht keine Exact-Alarm-
        // Berechtigung. Kleine Verzögerung durch Doze ist möglich; App-Start
        // und Boot setzen den Stand zusätzlich richtig.
        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pendingIntent)
    }
}
