package de.cramer.zeitachse

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Ein Ort aus der Firestore-Collection `zeitachseOrte`. */
data class Ort(
    val id: String,
    val uid: String,
    val projectId: String,
    val projectName: String,
    val name: String,
    val typ: String, // "baustelle" | "werkstatt" | "zuhause"
    val lat: Double,
    val lng: Double,
    val radius: Double,
    // Nur lokal für die Prüfliste (kein Firestore-Feld, keine neue Regel nötig):
    val adresse: String = "",
    val gefundeneAdresse: String = "",
    val quelle: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("uid", uid).put("projectId", projectId)
        .put("projectName", projectName).put("name", name).put("typ", typ)
        .put("lat", lat).put("lng", lng).put("radius", radius)
        .put("adresse", adresse).put("gefundeneAdresse", gefundeneAdresse).put("quelle", quelle)

    companion object {
        fun fromJson(o: JSONObject): Ort = Ort(
            id = o.optString("id"),
            uid = o.optString("uid"),
            projectId = o.optString("projectId"),
            projectName = o.optString("projectName"),
            name = o.optString("name"),
            typ = o.optString("typ", "baustelle"),
            lat = o.optDouble("lat", Double.NaN),
            lng = o.optDouble("lng", Double.NaN),
            radius = o.optDouble("radius", 150.0),
            adresse = o.optString("adresse"),
            gefundeneAdresse = o.optString("gefundeneAdresse"),
            quelle = o.optString("quelle")
        )
    }
}

/**
 * Speicher der App.
 *
 * - [secure]: eigene AES-GCM-Verschlüsselung mit Schlüssel im Android
 *   Keystore (keine Security-Crypto/Tink-Abhängigkeit, die beim Start
 *   abstürzen kann). Hier liegen uid, E-Mail und das Refresh-/ID-Token.
 *   Das Passwort wird nirgends gespeichert.
 * - [prefs]: normale SharedPreferences für Orte, Offline-Queue und
 *   Geofence-Zustände (keine Zugangsdaten).
 */
/** Oeffentliche Firebase-Kennung des Baustellenplaners (wie in der Web-App). */
object FirebaseConfig {
    const val API_KEY = "AIzaSyAOM2mMPa3gqVrpJaRMBz0WU0BqsWARF4s"
    const val PROJECT_ID = "baustellen-5f0ff"
}

object Store {

    private fun secure(context: Context): SecurePrefs = SecurePrefs(context.applicationContext)

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("zeitachse", Context.MODE_PRIVATE)

    // ---- Anmeldung (verschlüsselt) ----
    // Firebase-Kennung ist fest eingebaut (oeffentliche Kennung wie in der
    // Baustellenplaner-Web-App, kein Geheimnis) – kein Pairing-Code noetig.
    // Die uid kommt beim Anmelden direkt von Firebase.

    fun apiKey(context: Context): String = FirebaseConfig.API_KEY
    fun projectId(context: Context): String = FirebaseConfig.PROJECT_ID
    fun uid(context: Context): String = secure(context).getString("uid", "") ?: ""

    fun saveUid(context: Context, uid: String) {
        secure(context).edit().putString("uid", uid).apply()
    }

    fun saveSession(
        context: Context,
        email: String,
        idToken: String,
        refreshToken: String,
        expiresAtMs: Long
    ) {
        secure(context).edit()
            .putString("email", email)
            .putString("idToken", idToken)
            .putString("refreshToken", refreshToken)
            .putLong("tokenExpiresAt", expiresAtMs)
            .apply()
    }

    fun email(context: Context): String = secure(context).getString("email", "") ?: ""
    fun idToken(context: Context): String = secure(context).getString("idToken", "") ?: ""
    fun refreshToken(context: Context): String =
        secure(context).getString("refreshToken", "") ?: ""

    fun tokenExpiresAt(context: Context): Long = secure(context).getLong("tokenExpiresAt", 0L)
    fun isLoggedIn(context: Context): Boolean = uid(context).isNotEmpty() && refreshToken(context).isNotEmpty()

    // ---- Schalter / Status ----

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean("enabled", true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("enabled", enabled).apply()
    }

    fun geofencesActive(context: Context): Boolean =
        prefs(context).getBoolean("geofencesActive", false)

    fun setGeofencesActive(context: Context, active: Boolean) {
        prefs(context).edit().putBoolean("geofencesActive", active).apply()
    }

    fun lastEvent(context: Context): String =
        prefs(context).getString("lastEvent", "") ?: ""

    fun setLastEvent(context: Context, text: String) {
        val stamp = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY).format(Date())
        prefs(context).edit().putString("lastEvent", "$stamp – $text").apply()
    }

    // ---- Orte (lokale Kopie der Firestore-Orte) ----

    fun saveOrte(context: Context, orte: List<Ort>) {
        val arr = JSONArray()
        orte.forEach { arr.put(it.toJson()) }
        prefs(context).edit().putString("orte", arr.toString()).apply()
    }

    fun orte(context: Context): List<Ort> {
        val raw = prefs(context).getString("orte", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { Ort.fromJson(arr.getJSONObject(it)) }
                .filter { it.id.isNotEmpty() && !it.lat.isNaN() && !it.lng.isNaN() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun ortById(context: Context, id: String): Ort? = orte(context).firstOrNull { it.id == id }

    // ---- Kundenadresse je Projekt (lokal, kein neues Firestore-Feld nötig) ----
    // ortAdresse: Adresse, aus der der Ort zuletzt automatisch angelegt wurde.
    // ortManuell: Adresse, die galt, als der Ort per „Ich bin hier“ gesetzt
    // wurde – dann überschreibt die Automatik den Pin nicht, bis sich die
    // eingetragene Adresse ändert.

    fun ortAdresse(context: Context, projectId: String): String =
        prefs(context).getString("ortAdresse_$projectId", "") ?: ""

    fun setOrtAdresse(context: Context, projectId: String, adresse: String) {
        prefs(context).edit().putString("ortAdresse_$projectId", adresse).apply()
    }

    fun ortManuellAdresse(context: Context, projectId: String): String =
        prefs(context).getString("ortManuell_$projectId", "") ?: ""

    fun ortGefunden(context: Context, key: String): String =
        prefs(context).getString("ortGefunden_$key", "") ?: ""

    fun setOrtGefunden(context: Context, key: String, adresse: String, quelle: String) {
        if (key.isEmpty()) return
        prefs(context).edit()
            .putString("ortGefunden_$key", adresse)
            .putString("ortQuelle_$key", quelle)
            .apply()
    }

    fun ortQuelle(context: Context, key: String): String =
        prefs(context).getString("ortQuelle_$key", "") ?: ""

    /** Pin vor Ort gesetzt: gilt, bis sich die Kundenadresse [adresse] ändert. */
    fun setOrtManuell(context: Context, projectId: String, adresse: String) {
        if (adresse.isNotEmpty()) setOrtAdresse(context, projectId, adresse)
        if (projectId.isEmpty()) return
        prefs(context).edit()
            .putString("ortManuell_$projectId", ortAdresse(context, projectId))
            .apply()
    }

    // ---- Geofence-Zustand je Ort + letzter EXIT (für Fahrtzeit) ----

    fun state(context: Context, ortId: String): JSONObject? {
        val raw = prefs(context).getString("state_$ortId", null) ?: return null
        return try { JSONObject(raw) } catch (e: Exception) { null }
    }

    fun saveState(context: Context, ortId: String, state: JSONObject) {
        prefs(context).edit().putString("state_$ortId", state.toString()).apply()
    }

    fun clearState(context: Context, ortId: String) {
        prefs(context).edit().remove("state_$ortId").apply()
    }

    /** Rohzustand sichern/wiederherstellen (Test-Simulation darf echte Daten nicht zerstören). */
    fun stateRaw(context: Context, ortId: String): String? =
        prefs(context).getString("state_$ortId", null)

    fun restoreStateRaw(context: Context, ortId: String, raw: String?) {
        val editor = prefs(context).edit()
        if (raw == null) editor.remove("state_$ortId") else editor.putString("state_$ortId", raw)
        editor.apply()
    }

    fun lastExitRaw(context: Context): String? =
        prefs(context).getString("lastExit", null)

    fun restoreLastExitRaw(context: Context, raw: String?) {
        val editor = prefs(context).edit()
        if (raw == null) editor.remove("lastExit") else editor.putString("lastExit", raw)
        editor.apply()
    }

    /** Alle Orte mit noch nicht finalisiertem EXIT (pendingExitAt > 0). */
    fun pendingExitOrtIds(context: Context): List<String> =
        prefs(context).all.keys
            .filter { it.startsWith("state_") }
            .map { it.removePrefix("state_") }
            .filter { (state(context, it)?.optLong("pendingExitAt", 0L) ?: 0L) > 0L }

    /** Alle Orte mit offenem Aufenthalt (enterAt > 0). */
    fun openStateOrtIds(context: Context): List<String> =
        prefs(context).all.keys
            .filter { it.startsWith("state_") }
            .map { it.removePrefix("state_") }
            .filter { (state(context, it)?.optLong("enterAt", 0L) ?: 0L) > 0L }

    fun lastExit(context: Context): JSONObject? {
        val raw = prefs(context).getString("lastExit", null) ?: return null
        return try { JSONObject(raw) } catch (e: Exception) { null }
    }

    fun saveLastExit(context: Context, ort: Ort, atMs: Long) {
        val o = JSONObject()
            .put("ortId", ort.id).put("ortName", ort.name)
            .put("typ", ort.typ).put("projectId", ort.projectId).put("at", atMs)
        prefs(context).edit().putString("lastExit", o.toString()).apply()
    }

    // ---- Werkstatt-Zuordnung (Laden/Abladen zählt zur Baustelle) ----
    // pendingWerkstatt: bestätigter Werkstatt-Aufenthalt, der noch keiner
    // Baustelle zugeordnet ist. Er geht an die nächste Baustelle desselben
    // Tages (Laden), sonst an die vorherige (Abladen).
    // lastBaustelle: zuletzt abgeschlossene Baustelle als Ablade-Ziel.

    fun pendingWerkstatt(context: Context): JSONObject? {
        val raw = prefs(context).getString("pendingWerkstatt", null) ?: return null
        return try { JSONObject(raw) } catch (e: Exception) { null }
    }

    fun savePendingWerkstatt(context: Context, value: JSONObject) {
        prefs(context).edit().putString("pendingWerkstatt", value.toString()).apply()
    }

    fun clearPendingWerkstatt(context: Context) {
        prefs(context).edit().remove("pendingWerkstatt").apply()
    }

    fun pendingWerkstattRaw(context: Context): String? =
        prefs(context).getString("pendingWerkstatt", null)

    fun restorePendingWerkstattRaw(context: Context, raw: String?) {
        val editor = prefs(context).edit()
        if (raw == null) editor.remove("pendingWerkstatt")
        else editor.putString("pendingWerkstatt", raw)
        editor.apply()
    }

    fun lastBaustelle(context: Context): JSONObject? {
        val raw = prefs(context).getString("lastBaustelle", null) ?: return null
        return try { JSONObject(raw) } catch (e: Exception) { null }
    }

    fun saveLastBaustelle(context: Context, value: JSONObject) {
        prefs(context).edit().putString("lastBaustelle", value.toString()).apply()
    }

    fun lastBaustelleRaw(context: Context): String? =
        prefs(context).getString("lastBaustelle", null)

    fun restoreLastBaustelleRaw(context: Context, raw: String?) {
        val editor = prefs(context).edit()
        if (raw == null) editor.remove("lastBaustelle")
        else editor.putString("lastBaustelle", raw)
        editor.apply()
    }

    // ---- Offline-Queue für Zeitvorschläge ----

    @Synchronized
    fun enqueue(context: Context, vorschlag: JSONObject) {
        val queue = queue(context)
        val docId = vorschlag.optString("docId")
        // Gleiche deterministische ID nicht doppelt in die Queue legen.
        if (queue.any { it.optString("docId") == docId }) return
        queue.add(vorschlag)
        saveQueue(context, queue)
    }

    @Synchronized
    fun queue(context: Context): MutableList<JSONObject> {
        val raw = prefs(context).getString("queue", "[]") ?: "[]"
        val list = mutableListOf<JSONObject>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
        } catch (e: Exception) {
            // Kaputte Queue verwerfen statt die App zu blockieren.
        }
        return list
    }

    @Synchronized
    fun removeFromQueue(context: Context, docId: String) {
        saveQueue(context, queue(context).filter { it.optString("docId") != docId })
    }

    @Synchronized
    fun saveQueue(context: Context, queue: List<JSONObject>) {
        val arr = JSONArray()
        queue.forEach { arr.put(it) }
        prefs(context).edit().putString("queue", arr.toString()).apply()
    }

    fun queueSize(context: Context): Int = queue(context).size
}

/**
 * Kleine verschlüsselte Ablage für Zugangsdaten.
 * AES-GCM mit Schlüssel im Android Keystore; schlägt die Verschlüsselung
 * fehl, wird unverschlüsselt in den privaten App-Einstellungen gespeichert
 * statt abzustürzen (Start darf nie an der Ablage scheitern).
 */
class SecurePrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("zeitachse_secure2", Context.MODE_PRIVATE)

    private fun key(): javax.crypto.SecretKey {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? java.security.KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = javax.crypto.KeyGenerator.getInstance(
            android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        )
        gen.init(
            android.security.keystore.KeyGenParameterSpec.Builder(
                ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                    android.security.keystore.KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String = try {
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key())
        val data = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        "v1:" + android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP)
    } catch (e: Throwable) {
        "plain:" + plain
    }

    private fun decrypt(stored: String?): String? {
        if (stored == null) return null
        return try {
            when {
                stored.startsWith("plain:") -> stored.removePrefix("plain:")
                stored.startsWith("v1:") -> {
                    val data = android.util.Base64.decode(
                        stored.removePrefix("v1:"), android.util.Base64.NO_WRAP
                    )
                    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(
                        javax.crypto.Cipher.DECRYPT_MODE, key(),
                        javax.crypto.spec.GCMParameterSpec(128, data.copyOfRange(0, 12))
                    )
                    String(cipher.doFinal(data.copyOfRange(12, data.size)), Charsets.UTF_8)
                }
                else -> null
            }
        } catch (e: Throwable) {
            null
        }
    }

    fun getString(key: String, def: String?): String? =
        decrypt(prefs.getString(key, null)) ?: def

    fun getLong(key: String, def: Long): Long =
        getString(key, null)?.toLongOrNull() ?: def

    fun edit(): Editor = Editor()

    inner class Editor {
        private val values = mutableMapOf<String, String>()
        fun putString(key: String, value: String): Editor { values[key] = encrypt(value); return this }
        fun putLong(key: String, value: Long): Editor { values[key] = encrypt(value.toString()); return this }
        fun apply() {
            val e = prefs.edit()
            values.forEach { (k, v) -> e.putString(k, v) }
            e.apply()
        }
    }

    companion object { private const val ALIAS = "zeitachse_master" }
}
