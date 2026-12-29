package de.cramer.zeitachse

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

/** Orte abgleichen: neue Baustellen dazu, beendete raus, Geofences passend setzen. */
object Sync {

    /** Blockiert (Netz) – nur aus einem Hintergrund-Thread aufrufen. */
    @Synchronized
    fun run(context: Context, erzwingen: Boolean): String {
        val app = context.applicationContext
        val auto = try {
            FirebaseApi.autoCreateBaustellenOrte(app)
        } catch (e: Throwable) {
            ""
        }
        val laufend = FirebaseApi.laufendeProjekte()
        // Beendete oder gelöschte Projekte nicht mehr überwachen. Ein noch
        // offener Aufenthalt darf aber erst sauber zu Ende gehen.
        val orte = FirebaseApi.fetchOrte(app).filter {
            it.typ != "baustelle" || laufend == null || it.projectId in laufend ||
                Store.state(app, it.id) != null
        }
        val vorher = kennung(Store.orte(app))
        Store.saveOrte(app, orte)
        SuggestionEngine.finalizeExpired(app)
        val neu = erzwingen || kennung(orte) != vorher ||
            Store.geofencesActive(app) != (Store.isEnabled(app) && WorkSchedule.isActiveNow(app))
        val geo = if (neu) GeofenceManager.registerBlocking(app) else ""
        val senden = SuggestionEngine.flushQueue(app)
        if (erzwingen) Store.setLastEvent(app, "Orte synchronisiert: ${orte.size}")
        val zuViele = if (orte.size > 100) " Achtung: Android überwacht höchstens 100 Orte." else ""
        return auto + "${orte.size} Ort(e) synchronisiert. $geo $senden$zuViele"
    }

    private fun kennung(orte: List<Ort>): Set<String> =
        orte.map { "${it.id}|${it.lat}|${it.lng}|${it.radius}" }.toSet()
}

/**
 * Abgleich im Hintergrund, sobald Netz da ist: alle 3 Stunden sowie nach
 * Arbeitsbeginn, Neustart, Geofence-Fehlern und fehlgeschlagenem Senden.
 */
class SyncJob : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext
        Thread {
            var wiederholen = false
            try {
                if (Store.isLoggedIn(app)) {
                    Sync.run(app, false)
                    // Noch etwas offen (Senden, Standort war aus)? Später erneut.
                    val sollAktiv = Store.isEnabled(app) && WorkSchedule.isActiveNow(app) &&
                        Store.orte(app).isNotEmpty() && GeofenceManager.hasBackgroundLocation(app)
                    wiederholen = params.jobId == EINMALIG &&
                        (Store.queueSize(app) > 0 || (sollAktiv && !Store.geofencesActive(app)))
                }
            } catch (e: Throwable) {
                Log.w("Zeitachse", "Hintergrund-Abgleich fehlgeschlagen", e)
                wiederholen = params.jobId == EINMALIG
            }
            jobFinished(params, wiederholen)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = params.jobId == EINMALIG

    companion object {
        private const val EINMALIG = 71
        private const val REGELMAESSIG = 72

        private fun scheduler(context: Context) =
            context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

        private fun job(context: Context, id: Int) =
            JobInfo.Builder(id, ComponentName(context.applicationContext, SyncJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)

        fun einmalig(context: Context, wartenMs: Long = 0L) {
            try {
                // Läuft oder wartet schon einer, nicht abbrechen.
                if (scheduler(context).getPendingJob(EINMALIG) != null) return
                scheduler(context).schedule(
                    job(context, EINMALIG).setMinimumLatency(maxOf(wartenMs, 30_000L)).build()
                )
            } catch (e: Exception) {
                Log.w("Zeitachse", "Abgleich nicht geplant", e)
            }
        }

        fun regelmaessig(context: Context) {
            try {
                if (scheduler(context).getPendingJob(REGELMAESSIG) != null) return
                scheduler(context).schedule(
                    job(context, REGELMAESSIG).setPeriodic(3 * 60 * 60 * 1000L).build()
                )
            } catch (e: Exception) {
                Log.w("Zeitachse", "Regelmäßiger Abgleich nicht geplant", e)
            }
        }
    }
}
