package de.cramer.zeitachse

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.util.Log
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent

/** Empfängt ENTER/EXIT/DWELL von den Play Services. */
class GeofenceReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) {
            Log.w(TAG, "Geofence-Fehler: ${event.errorCode}")
            Store.setLastEvent(context, "Geofence-Fehler (Code ${event.errorCode}) – wird erneut versucht.")
            // Android wirft alle Geofences weg, wenn der Standort aus war.
            Store.setGeofencesActive(context, false)
            SyncJob.einmalig(context, 10 * 60 * 1000L)
            return
        }
        val transition = event.geofenceTransition
        val ortIds = event.triggeringGeofences?.map { it.requestId } ?: return
        if (ortIds.isEmpty()) return
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        Thread {
            try {
                val now = System.currentTimeMillis()
                for (ortId in ortIds) {
                    val ort = Store.ortById(appContext, ortId) ?: continue
                    val dist = event.triggeringLocation?.let {
                        val r = FloatArray(1)
                        Location.distanceBetween(it.latitude, it.longitude, ort.lat, ort.lng, r)
                        r[0].toDouble()
                    } ?: -1.0
                    when (transition) {
                        Geofence.GEOFENCE_TRANSITION_ENTER ->
                            SuggestionEngine.onEnter(appContext, ort, now, dist)
                        Geofence.GEOFENCE_TRANSITION_DWELL ->
                            SuggestionEngine.onDwell(appContext, ort, now, dist)
                        Geofence.GEOFENCE_TRANSITION_EXIT ->
                            SuggestionEngine.onExit(appContext, ort, now)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Geofence-Ereignis fehlgeschlagen", e)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    companion object {
        private const val TAG = "Zeitachse"
    }
}
