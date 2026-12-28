package de.cramer.zeitachse

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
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
    val radius: Double
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("uid", uid).put("projectId", projectId)
        .put("projectName", projectName).put("name", name).put("typ", typ)
        .put("lat", lat).put("lng", lng).put("radius", radius)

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
            radius = o.optDouble("radius", 150.0)
        )
    }
}

/**
 * Speicher der App.
 *
 * - [secure]: EncryptedSharedPreferences (Schlüssel im Android Keystore).
 *   Hier liegen uid, E-Mail und das Refresh-/ID-Token.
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

    private fun secure(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context.applicationContext,
            "zeitachse_secure",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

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

    /** Alle Orte mit noch nicht finalisiertem EXIT (pendingExitAt > 0). */
    fun pendingExitOrtIds(context: Context): List<String> =
        prefs(context).all.keys
            .filter { it.startsWith("state_") }
            .map { it.removePrefix("state_") }
            .filter { (state(context, it)?.optLong("pendingExitAt", 0L) ?: 0L) > 0L }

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
    fun saveQueue(context: Context, queue: List<JSONObject>) {
        val arr = JSONArray()
        queue.forEach { arr.put(it) }
        prefs(context).edit().putString("queue", arr.toString()).apply()
    }

    fun queueSize(context: Context): Int = queue(context).size
}
