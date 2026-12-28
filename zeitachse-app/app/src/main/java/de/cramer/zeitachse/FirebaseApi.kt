package de.cramer.zeitachse

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Firebase über REST – ohne Firebase-SDK, ohne google-services.json.
 * Zugangsdaten kommen ausschließlich aus dem Pairing-Code des
 * Baustellenplaners (Base64-JSON mit apiKey, projectId, uid).
 * Es sind keine Secrets im Code hinterlegt.
 */
object FirebaseApi {

    class ApiException(message: String) : Exception(message)

    // ---- Pairing-Code ----

    /** Dekodiert den Pairing-Code (Base64-JSON) und speichert ihn verschlüsselt. */
    fun importPairingCode(context: Context, code: String) {
        val clean = code.trim().replace("\\s".toRegex(), "")
        if (clean.isEmpty()) throw ApiException("Bitte zuerst den Pairing-Code einfügen.")
        val jsonText = try {
            String(Base64.decode(clean, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: Exception) {
            try {
                String(Base64.decode(clean, Base64.URL_SAFE), Charsets.UTF_8)
            } catch (e2: Exception) {
                throw ApiException("Der Code ist kein gültiger Pairing-Code.")
            }
        }
        val json = try {
            JSONObject(jsonText)
        } catch (e: Exception) {
            throw ApiException("Der Code ist kein gültiger Pairing-Code.")
        }
        val apiKey = json.optString("apiKey").trim()
        val projectId = json.optString("projectId").trim()
        val uid = json.optString("uid").trim()
        if (apiKey.isEmpty() || projectId.isEmpty() || uid.isEmpty()) {
            throw ApiException("Im Code fehlen apiKey, projectId oder uid.")
        }
        Store.savePairing(context, apiKey, projectId, uid)
    }

    // ---- Anmeldung (Identity Toolkit REST) ----

    /**
     * Meldet sich mit E-Mail/Passwort wie im Baustellenplaner an.
     * Gespeichert werden nur Refresh- und ID-Token (verschlüsselt),
     * niemals das Passwort.
     */
    fun signIn(context: Context, email: String, password: String) {
        if (!Store.hasPairing(context)) {
            throw ApiException("Bitte zuerst den Pairing-Code übernehmen.")
        }
        val body = JSONObject()
            .put("email", email.trim())
            .put("password", password)
            .put("returnSecureToken", true)
        val url = "https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword" +
            "?key=${enc(Store.apiKey(context))}"
        val (code, text) = request("POST", url, body.toString(), "application/json", null)
        if (code !in 200..299) throw ApiException(friendlyAuthError(text, code))
        val json = JSONObject(text)
        val localId = json.optString("localId")
        if (localId.isNotEmpty() && localId != Store.uid(context)) {
            throw ApiException(
                "Diese Anmeldung gehört nicht zum Pairing-Code. " +
                    "Bitte den Code aus deinem eigenen Baustellenplaner-Zugang verwenden."
            )
        }
        val expiresInSec = json.optString("expiresIn").toLongOrNull() ?: 3600L
        Store.saveSession(
            context,
            email.trim(),
            json.optString("idToken"),
            json.optString("refreshToken"),
            System.currentTimeMillis() + expiresInSec * 1000L
        )
    }

    /** Erneuert das ID-Token über das gespeicherte Refresh-Token. */
    private fun refreshIdToken(context: Context): String {
        val refreshToken = Store.refreshToken(context)
        if (refreshToken.isEmpty()) throw ApiException("Nicht angemeldet. Bitte anmelden.")
        val form = "grant_type=refresh_token&refresh_token=${enc(refreshToken)}"
        val url = "https://securetoken.googleapis.com/v1/token?key=${enc(Store.apiKey(context))}"
        val (code, text) = request(
            "POST", url, form, "application/x-www-form-urlencoded", null
        )
        if (code !in 200..299) {
            throw ApiException("Anmeldung abgelaufen. Bitte erneut anmelden.")
        }
        val json = JSONObject(text)
        val expiresInSec = json.optString("expires_in").toLongOrNull() ?: 3600L
        val newRefresh = json.optString("refresh_token").ifEmpty { refreshToken }
        Store.saveSession(
            context,
            Store.email(context),
            json.optString("id_token"),
            newRefresh,
            System.currentTimeMillis() + expiresInSec * 1000L
        )
        return json.optString("id_token")
    }

    /** Gültiges ID-Token holen; bei Ablauf oder [force] erst erneuern. */
    private fun ensureToken(context: Context, force: Boolean = false): String {
        val token = Store.idToken(context)
        val stillValid = token.isNotEmpty() &&
            Store.tokenExpiresAt(context) > System.currentTimeMillis() + 60_000L
        return if (!force && stillValid) token else refreshIdToken(context)
    }

    /**
     * Firestore-Anfrage mit Bearer-Token. Bei 401 wird das Token einmal
     * erneuert und die Anfrage wiederholt.
     */
    private fun firestoreRequest(
        context: Context,
        method: String,
        url: String,
        body: String?
    ): Pair<Int, String> {
        var result = request(method, url, body, "application/json", ensureToken(context))
        if (result.first == 401) {
            result = request(method, url, body, "application/json", ensureToken(context, force = true))
        }
        return result
    }

    private fun documentsBase(context: Context): String =
        "https://firestore.googleapis.com/v1/projects/${enc(Store.projectId(context))}" +
            "/databases/(default)/documents"

    // ---- Orte lesen (nur eigene uid) ----

    fun fetchOrte(context: Context): List<Ort> {
        if (!Store.isLoggedIn(context)) throw ApiException("Bitte zuerst anmelden.")
        val query = JSONObject().put(
            "structuredQuery", JSONObject()
                .put("from", JSONArray().put(JSONObject().put("collectionId", "zeitachseOrte")))
                .put(
                    "where", JSONObject().put(
                        "fieldFilter", JSONObject()
                            .put("field", JSONObject().put("fieldPath", "uid"))
                            .put("op", "EQUAL")
                            .put("value", JSONObject().put("stringValue", Store.uid(context)))
                    )
                )
        )
        val (code, text) = firestoreRequest(
            context, "POST", "${documentsBase(context)}:runQuery", query.toString()
        )
        if (code !in 200..299) throw ApiException(friendlyFirestoreError(text, code))
        val orte = mutableListOf<Ort>()
        val arr = JSONArray(text)
        for (i in 0 until arr.length()) {
            val doc = arr.optJSONObject(i)?.optJSONObject("document") ?: continue
            val fields = doc.optJSONObject("fields") ?: continue
            val id = doc.optString("name").substringAfterLast("/")
            val ort = Ort(
                id = id,
                uid = stringField(fields, "uid"),
                projectId = stringField(fields, "projectId"),
                projectName = stringField(fields, "projectName"),
                name = stringField(fields, "name"),
                typ = stringField(fields, "typ").ifEmpty { "baustelle" },
                lat = numberField(fields, "lat"),
                lng = numberField(fields, "lng"),
                radius = numberField(fields, "radius").let { if (it.isNaN()) 150.0 else it }
            )
            // Nur eigene Orte übernehmen, auch wenn die Abfrage schon filtert.
            if (ort.uid == Store.uid(context) && !ort.lat.isNaN() && !ort.lng.isNaN()) {
                orte.add(ort)
            }
        }
        return orte.take(100)
    }

    // ---- Zeitvorschlag schreiben ----

    /**
     * Schreibt einen Vorschlag nach `zeitachseVorschlaege`.
     * Die Dokument-ID ist deterministisch (uid+projectId+date+from),
     * deshalb entstehen keine Duplikate. Existiert das Dokument schon
     * (z. B. im Baustellenplaner bereits übernommen/geändert), wird es
     * nicht überschrieben.
     */
    fun writeVorschlag(context: Context, vorschlag: JSONObject) {
        if (!Store.isLoggedIn(context)) throw ApiException("Bitte zuerst anmelden.")
        val docId = vorschlag.optString("docId")
        if (docId.isEmpty()) throw ApiException("Vorschlag ohne Dokument-ID.")
        // createDocument mit fester ID: Existiert das Dokument schon,
        // antwortet Firestore mit 409 und es wird nichts überschrieben.
        val createUrl = "${documentsBase(context)}/zeitachseVorschlaege" +
            "?documentId=${enc(docId)}"

        val fields = JSONObject()
        fun str(key: String) {
            fields.put(key, JSONObject().put("stringValue", vorschlag.optString(key)))
        }
        fun int(key: String) {
            fields.put(
                key,
                JSONObject().put("integerValue", vorschlag.optLong(key).toString())
            )
        }
        str("uid"); str("projectId"); str("projectName"); str("ortName"); str("typ")
        str("date"); str("from"); str("to")
        int("pause")
        str("fahrtVon"); str("fahrtBis")
        int("fahrtMin")
        str("fahrtVonOrt"); str("status"); str("quelle")
        int("createdAt")
        str("originalFrom"); str("originalTo")

        val body = JSONObject().put("fields", fields)
        val (code, text) = firestoreRequest(context, "POST", createUrl, body.toString())
        if (code == 409) return // schon vorhanden – nicht überschreiben
        if (code !in 200..299) throw ApiException(friendlyFirestoreError(text, code))
    }

    // ---- Helfer ----

    private fun stringField(fields: JSONObject, key: String): String =
        fields.optJSONObject(key)?.optString("stringValue") ?: ""

    private fun numberField(fields: JSONObject, key: String): Double {
        val value = fields.optJSONObject(key) ?: return Double.NaN
        return when {
            value.has("doubleValue") -> value.optDouble("doubleValue", Double.NaN)
            value.has("integerValue") ->
                value.optString("integerValue").toDoubleOrNull() ?: Double.NaN
            else -> Double.NaN
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun request(
        method: String,
        url: String,
        body: String?,
        contentType: String,
        bearerToken: String?
    ): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("Content-Type", contentType)
            if (!bearerToken.isNullOrEmpty()) {
                connection.setRequestProperty("Authorization", "Bearer $bearerToken")
            }
            if (body != null) {
                connection.doOutput = true
                OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { it.write(body) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return code to text
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            throw ApiException("Keine Verbindung (${e.message ?: "Netzwerkfehler"}).")
        } finally {
            connection.disconnect()
        }
    }

    private fun friendlyAuthError(body: String, code: Int): String {
        val message = try {
            JSONObject(body).optJSONObject("error")?.optString("message") ?: ""
        } catch (e: Exception) {
            ""
        }
        return when {
            message.contains("INVALID_LOGIN_CREDENTIALS") ||
                message.contains("INVALID_PASSWORD") ||
                message.contains("EMAIL_NOT_FOUND") ->
                "E-Mail oder Passwort stimmt nicht."
            message.contains("USER_DISABLED") -> "Dieses Konto ist deaktiviert."
            message.contains("TOO_MANY_ATTEMPTS") ->
                "Zu viele Versuche. Bitte kurz warten und erneut versuchen."
            else -> "Anmeldung fehlgeschlagen (Fehler $code)."
        }
    }

    private fun friendlyFirestoreError(body: String, code: Int): String {
        val message = try {
            JSONObject(body).optJSONObject("error")?.optString("message") ?: ""
        } catch (e: Exception) {
            ""
        }
        return when {
            code == 403 || message.contains("PERMISSION_DENIED") ->
                "Kein Zugriff auf die Zeitachse-Daten (Firestore-Regeln prüfen)."
            code == 404 -> "Daten nicht gefunden (404)."
            else -> "Firestore-Fehler ($code)${if (message.isNotEmpty()) ": $message" else ""}."
        }
    }
}
