package de.cramer.zeitachse

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build

/** Rückmeldung der Update-Installation (PackageInstaller). */
class InstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE
        )
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent
                }
                if (confirm != null) {
                    // Benachrichtigung zusätzlich, weil Android den
                    // Activity-Start aus dem Hintergrund still blockiert.
                    Updater.notifyConfirm(context, Intent(confirm))
                    try {
                        context.startActivity(
                            Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } catch (e: Exception) {
                        // Benachrichtigung reicht dann.
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Updater.clearCommitted(context)
                Updater.cancelConfirm(context)
                Notify.show(
                    context,
                    "Update installiert",
                    "Die Zeitachse Begleit-App wurde aktualisiert."
                )
            }
            else -> {
                // Fehler/Abbruch: Sperre lösen, nächster Versuch geht sofort.
                Updater.clearCommitted(context)
                Updater.cancelConfirm(context)
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                Notify.show(
                    context,
                    "Update nicht installiert",
                    (message ?: "Installation abgebrochen.") +
                        " Bitte in der App erneut „Update prüfen“ tippen."
                )
            }
        }
    }

    companion object {
        const val ACTION = "de.cramer.zeitachse.INSTALL_STATUS"
    }
}
