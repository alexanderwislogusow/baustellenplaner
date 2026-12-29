package de.cramer.zeitachse

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Alarm zum Arbeitszeit-Start/-Ende: Geofences an- bzw. abschalten
 * und den nächsten Wechsel einplanen.
 */
class ScheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        Thread {
            try {
                val status = WorkSchedule.applyBlocking(appContext)
                Log.i(TAG, "Arbeitszeiten-Umschaltung: $status")
                SuggestionEngine.flushQueue(appContext)
                // Neue Baustellen holen, ohne dass jemand die App öffnen muss.
                SyncJob.einmalig(appContext)
            } catch (e: Exception) {
                Log.w(TAG, "Arbeitszeiten-Umschaltung fehlgeschlagen", e)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    companion object {
        private const val TAG = "Zeitachse"
    }
}
