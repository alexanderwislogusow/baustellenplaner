package de.cramer.zeitachse

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.TimeUnit

/**
 * Registriert die Orte als Geofences bei den Play Services.
 * ENTER / EXIT / DWELL, DWELL nach 5 Minuten Aufenthalt (Loitering),
 * Radius mindestens 100 m, höchstens 100 Orte (Android-Grenze).
 *
 * Die Methoden blockieren kurz (Tasks.await) und dürfen deshalb nur
 * von einem Hintergrund-Thread aufgerufen werden.
 */
object GeofenceManager {

    const val LOITERING_MS = 5 * 60 * 1000
    private const val MIN_RADIUS_M = 100f
    private const val MAX_ORTE = 100

    fun hasFineLocation(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun hasBackgroundLocation(context: Context): Boolean =
        Build.VERSION.SDK_INT < 29 ||
            context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

    fun hasNotificationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, GeofenceReceiver::class.java)
        // FLAG_MUTABLE ist nötig, damit die Play Services das Ereignis eintragen können.
        return PendingIntent.getBroadcast(
            context,
            1001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
    }

    /** Alle Geofences entfernen (Pause oder vor dem Neu-Registrieren). */
    fun removeBlocking(context: Context): Boolean {
        return try {
            val client = LocationServices.getGeofencingClient(context.applicationContext)
            Tasks.await(client.removeGeofences(pendingIntent(context)), 30, TimeUnit.SECONDS)
            Store.setGeofencesActive(context, false)
            true
        } catch (e: Exception) {
            Store.setGeofencesActive(context, false)
            false
        }
    }

    /**
     * Geofences für die gespeicherten Orte (neu) registrieren.
     * Liefert eine deutsche Statusmeldung für die Oberfläche.
     */
    fun registerBlocking(context: Context): String {
        val appContext = context.applicationContext
        if (!Store.isEnabled(appContext)) {
            removeBlocking(appContext)
            return "Zeitachse ist pausiert – keine Geofences aktiv."
        }
        // Arbeitszeiten: außerhalb keine Geofences (Akku sparen),
        // Alarm schaltet zum nächsten Start automatisch wieder an.
        WorkSchedule.scheduleNextAlarm(appContext)
        if (!WorkSchedule.isActiveNow(appContext)) {
            WorkSchedule.lastWindowEnd(appContext)?.let { end ->
                SuggestionEngine.closeOpenStays(appContext, end)
            }
            removeBlocking(appContext)
            return "Außerhalb der Arbeitszeiten – Erfassung aus (Akku sparen). " +
                WorkSchedule.statusText(appContext)
        }
        val orte = Store.orte(appContext)
            .sortedBy { if (it.typ == "baustelle") 1 else 0 }.take(MAX_ORTE)
        if (orte.isEmpty()) {
            removeBlocking(appContext)
            return "Keine Orte gespeichert. Bitte Orte synchronisieren."
        }
        if (!hasFineLocation(appContext) || !hasBackgroundLocation(appContext)) {
            Store.setGeofencesActive(appContext, false)
            return "Standort-Berechtigung fehlt („Immer zulassen“ nötig)."
        }
        val geofences = orte.map { ort ->
            Geofence.Builder()
                .setRequestId(ort.id)
                .setCircularRegion(
                    ort.lat,
                    ort.lng,
                    ort.radius.toFloat().coerceAtLeast(MIN_RADIUS_M)
                )
                .setExpirationDuration(Geofence.NEVER_EXPIRE)
                .setTransitionTypes(
                    Geofence.GEOFENCE_TRANSITION_ENTER or
                        Geofence.GEOFENCE_TRANSITION_EXIT or
                        Geofence.GEOFENCE_TRANSITION_DWELL
                )
                .setLoiteringDelay(LOITERING_MS)
                .build()
        }
        val request = GeofencingRequest.Builder()
            // Steht man beim Registrieren schon am Ort, zählt das als Ankunft.
            // Ist man inzwischen weg (App-Start, Neustart), meldet Android sofort die Abfahrt.
            .setInitialTrigger(
                GeofencingRequest.INITIAL_TRIGGER_ENTER or GeofencingRequest.INITIAL_TRIGGER_EXIT
            )
            .addGeofences(geofences)
            .build()
        return try {
            val client = LocationServices.getGeofencingClient(appContext)
            // Erst alte Geofences entfernen, damit gelöschte Orte verschwinden.
            try {
                Tasks.await(client.removeGeofences(pendingIntent(appContext)), 30, TimeUnit.SECONDS)
            } catch (e: Exception) {
                // Kein alter Stand vorhanden – weiter mit dem Registrieren.
            }
            Tasks.await(
                client.addGeofences(request, pendingIntent(appContext)),
                30,
                TimeUnit.SECONDS
            )
            Store.setGeofencesActive(appContext, true)
            "Geofences aktiv für ${geofences.size} Ort(e)."
        } catch (e: SecurityException) {
            Store.setGeofencesActive(appContext, false)
            "Standort-Berechtigung fehlt („Immer zulassen“ nötig)."
        } catch (e: Exception) {
            Store.setGeofencesActive(appContext, false)
            "Geofences konnten nicht aktiviert werden: ${e.message ?: "unbekannter Fehler"}"
        }
    }
}
