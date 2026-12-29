package de.cramer.zeitachse

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Nach Neustart oder App-Update sind Geofences weg – hier werden sie
 * neu registriert. Außerdem werden abgelaufene EXITs finalisiert und
 * die Offline-Queue gesendet.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        Thread {
            try {
                SuggestionEngine.finalizeExpired(appContext)
                val status = GeofenceManager.registerBlocking(appContext)
                Log.i(TAG, "Nach Boot/Update: $status")
                SuggestionEngine.flushQueue(appContext)
                SyncJob.regelmaessig(appContext)
                SyncJob.einmalig(appContext)
            } catch (e: Exception) {
                Log.w(TAG, "Boot-Registrierung fehlgeschlagen", e)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    companion object {
        private const val TAG = "Zeitachse"
    }
}
