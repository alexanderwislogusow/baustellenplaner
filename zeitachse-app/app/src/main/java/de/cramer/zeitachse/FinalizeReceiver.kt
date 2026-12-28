package de.cramer.zeitachse

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Alarm-Prüfung: EXIT finalisieren, wenn die Abwesenheit 15 Minuten dauert. */
class FinalizeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val ortId = intent.getStringExtra(EXTRA_ORT_ID) ?: return
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        Thread {
            try {
                SuggestionEngine.onFinalizeCheck(appContext, ortId)
            } catch (e: Exception) {
                Log.w(TAG, "Finalisieren fehlgeschlagen", e)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    companion object {
        const val EXTRA_ORT_ID = "ortId"
        private const val TAG = "Zeitachse"
    }
}
