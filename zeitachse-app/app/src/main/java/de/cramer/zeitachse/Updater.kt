package de.cramer.zeitachse

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64

/**
 * Einfacher Selbst-Updater wie bei FamilyGuard (Stand 0.2.122):
 * latest.json + eigene APK-Datei je Version aus dem öffentlichen
 * Baustellenplaner-Repo (raw, kein GitHub-API, kein Resume, keine
 * parallelen Quellen, kein Cache-Buster an der APK-URL).
 * Die APK liegt als Base64-Textdatei (.apk.b64) im Repo, weil über den
 * GitHub-Connector nur Textdateien gepusht werden können; sie wird beim
 * Download direkt dekodiert und per SHA-256 geprüft.
 * Keine Sperre nach Download-Fehler: gesperrt wird erst, wenn die Version
 * an Android übergeben wurde (Bestätigung steht dann noch aus).
 */
object Updater {

    private const val BASE =
        "https://raw.githubusercontent.com/alexanderwislogusow/baustellenplaner/main/"
    private const val LATEST = BASE + "zeitachse-latest.json"
    private const val PREFS = "updater"
    private const val CHANNEL_ID = "update"
    const val NOTIFICATION_ID = 4711

    fun currentVersionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }

    private fun currentVersionCode(context: Context): Long = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (e: Exception) {
        0L
    }

    /**
     * Prüft auf ein Update und installiert es bei Bedarf.
     * Blockierend – aus einem Hintergrund-Thread aufrufen.
     * onProgress meldet Statustext und Prozent (-1 = kein Balken).
     */
    fun checkAndInstall(
        context: Context,
        onProgress: (String, Int) -> Unit
    ): String {
        val app = context.applicationContext
        onProgress("Prüfe auf Update …", -1)
        val json = JSONObject(fetchText(LATEST))
        val code = json.optLong("versionCode", 0)
        val name = json.optString("versionName", "?")
        val file = json.optString("file", "")
        val sha = json.optString("sha256", "").lowercase()
        val size = json.optLong("size", 0)
        val base64 = json.optString("encoding", "") == "base64"
        if (code <= 0 || file.isEmpty()) {
            return "Update-Datei ist ungültig. Bitte später erneut prüfen."
        }
        if (code <= currentVersionCode(app)) {
            return "Du hast die neueste Version (${currentVersionName(app)})."
        }
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val committedCode = prefs.getLong("committedCode", 0)
        val committedAt = prefs.getLong("committedAt", 0)
        if (committedCode == code &&
            System.currentTimeMillis() - committedAt < 60 * 60 * 1000L
        ) {
            return "Update $name wurde schon an Android übergeben. " +
                "Bitte die Bestätigung in der Benachrichtigung antippen."
        }

        val wakeLock = try {
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zeitachse:update")
                .apply { acquire(10 * 60 * 1000L) }
        } catch (e: Exception) {
            null
        }
        try {
            val apk = download(app, BASE + file, base64, name, onProgress)
            if (size > 0 && apk.length() != size) {
                apk.delete()
                return "Download unvollständig. Bitte erneut „Update prüfen“ tippen."
            }
            if (sha.isNotEmpty() && sha256(apk) != sha) {
                apk.delete()
                return "Prüfsumme stimmt nicht. Bitte erneut „Update prüfen“ tippen."
            }
            onProgress("Update $name wird installiert …", 100)
            install(app, apk)
            // Sperre erst jetzt: Version ist an Android übergeben.
            prefs.edit()
                .putLong("committedCode", code)
                .putLong("committedAt", System.currentTimeMillis())
                .apply()
            return "Update $name heruntergeladen. " +
                "Bitte die Installation bestätigen (Benachrichtigung oder Dialog)."
        } finally {
            try {
                if (wakeLock?.isHeld == true) wakeLock.release()
            } catch (e: Exception) {
                // egal
            }
        }
    }

    fun clearCommitted(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove("committedCode").remove("committedAt").apply()
    }

    private fun fetchText(url: String): String {
        val conn = open(url)
        try {
            if (conn.responseCode !in 200..299) {
                throw Exception("Update-Prüfung fehlgeschlagen (HTTP ${conn.responseCode}).")
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun download(
        context: Context,
        url: String,
        base64: Boolean,
        versionName: String,
        onProgress: (String, Int) -> Unit
    ): File {
        val conn = open(url)
        try {
            if (conn.responseCode !in 200..299) {
                throw Exception("Download fehlgeschlagen (HTTP ${conn.responseCode}). " +
                    "Bitte erneut „Update prüfen“ tippen.")
            }
            val total = conn.contentLengthLong
            val target = File(context.cacheDir, "zeitachse-update.apk")
            if (target.exists()) target.delete()
            val raw = conn.inputStream
            val input = if (base64) Base64.getMimeDecoder().wrap(raw) else raw
            var readRaw = 0L
            // Fortschritt über die rohen Bytes messen, auch bei Base64.
            val counting = object : java.io.FilterInputStream(raw) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(b, off, len)
                    if (n > 0) {
                        readRaw += n
                        if (total > 0) {
                            val pct = (readRaw * 100 / total).toInt().coerceIn(0, 100)
                            onProgress(
                                "Update $versionName wird geladen: $pct % " +
                                    "(${readRaw / 1024} von ${total / 1024} KB)",
                                pct
                            )
                        }
                    }
                    return n
                }
            }
            val source = if (base64) Base64.getMimeDecoder().wrap(counting) else counting
            source.use { src ->
                FileOutputStream(target).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = src.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                    out.flush()
                }
            }
            return target
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        conn.useCaches = false
        conn.setRequestProperty("User-Agent", "Zeitachse-Begleit-App")
        conn.instanceFollowRedirects = true
        return conn
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        // Liegengebliebene eigene Sessions verwerfen.
        try {
            installer.mySessions.forEach { session ->
                try {
                    installer.abandonSession(session.sessionId)
                } catch (e: Exception) {
                    // egal
                }
            }
        } catch (e: Exception) {
            // egal
        }
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        )
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(
                PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
            )
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                    session.fsync(out)
                }
            }
            val intent = Intent(context, InstallReceiver::class.java)
                .setAction(InstallReceiver.ACTION)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
            session.commit(pending.intentSender)
        }
    }

    /** Bestätigung per Benachrichtigung, weil Android Hintergrund-Starts blockiert. */
    fun notifyConfirm(context: Context, confirmIntent: Intent) {
        val app = context.applicationContext
        val manager =
            app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Update",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply { description = "Update der Zeitachse Begleit-App" }
            )
        }
        val pending = PendingIntent.getActivity(
            app,
            4712,
            confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(app, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Update bereit")
            .setContentText("Antippen, um die Installation zu bestätigen.")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // Ohne Benachrichtigungs-Berechtigung bleibt der Dialog.
        }
    }

    fun cancelConfirm(context: Context) {
        try {
            val manager = context.applicationContext
                .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(NOTIFICATION_ID)
        } catch (e: Exception) {
            // egal
        }
    }
}
