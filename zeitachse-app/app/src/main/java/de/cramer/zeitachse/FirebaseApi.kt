package de.cramer.zeitachse

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Firebase über REST – ohne Firebase-SDK, ohne google-services.json.
 * Die Firebase-Kennung ist fest eingebaut (öffentliche Kennung wie in
 * der Web-App, kein Geheimnis). Anmeldung direkt mit E-Mail/Passwort
 * wie im Baustellenplaner – kein Pairing-Code nötig.
 */
object FirebaseApi {

    class ApiException(message: String) : Exception(message)

    // ---- Anmeldung (Identity Toolkit REST) ----

    /**
     * Meldet sich mit E-Mail/Passwort wie im Baustellenplaner an.
     * Gespeichert werden nur Refresh- und ID-Token (verschlüsselt),
     * niemals das Passwort.
     */
    fun signIn(context: Context, email: String, password: String) {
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
        if (localId.isEmpty()) throw ApiException("Anmeldung fehlgeschlagen.")
        Store.saveUid(context, localId)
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
            throw ApiException(
                if (code == 429 || code >= 500) "Server gerade nicht erreichbar ($code)."
                else "Anmeldung abgelaufen. Bitte erneut anmelden."
            )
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
                val key = ort.projectId.ifEmpty { ort.typ }
                var gefunden = Store.ortGefunden(context, key)
                if (gefunden.isEmpty()) {
                    // Schon gesetzte Orte: Adresse zu den Koordinaten holen,
                    // damit die Prüfliste zeigt, wo der Pin wirklich sitzt.
                    gefunden = AddressGeocoder.reverse(context, ort.lat, ort.lng)
                    if (gefunden.isNotEmpty()) {
                        Store.setOrtGefunden(
                            context, key, gefunden, Store.ortQuelle(context, key)
                        )
                    }
                }
                orte.add(
                    ort.copy(
                        adresse = Store.ortAdresse(context, ort.projectId),
                        gefundeneAdresse = gefunden,
                        quelle = Store.ortQuelle(context, key)
                    )
                )
            }
        }
        return orte
    }


    // ---- Projekte lesen (für „Ich bin hier“ -> Baustelle wählen) ----

    /** Alle sichtbaren Projekte als (id, Name), alphabetisch. */
    fun fetchProjects(context: Context): List<Pair<String, String>> {
        if (!Store.isLoggedIn(context)) throw ApiException("Bitte zuerst anmelden.")
        val query = JSONObject().put(
            "structuredQuery", JSONObject()
                .put("from", JSONArray().put(JSONObject().put("collectionId", "projects")))
                .put("limit", 1000)
        )
        val (code, text) = firestoreRequest(
            context, "POST", "${documentsBase(context)}:runQuery", query.toString()
        )
        if (code !in 200..299) throw ApiException(friendlyFirestoreError(text, code))
        val out = mutableListOf<Pair<String, String>>()
        projectMeta.clear()
        val arr = JSONArray(text)
        for (i in 0 until arr.length()) {
            val doc = arr.optJSONObject(i)?.optJSONObject("document") ?: continue
            val fields = doc.optJSONObject("fields") ?: continue
            val id = doc.optString("name").substringAfterLast("/")
            val name = stringField(fields, "name").ifEmpty { stringField(fields, "projectName") }
            val status = stringField(fields, "status")
            val adresse = stringField(fields, "adresse")
                .ifEmpty { stringField(fields, "address") }
                .ifEmpty { stringField(fields, "anschrift") }
            if (id.isNotEmpty() && name.isNotEmpty()) {
                out.add(id to name)
                projectMeta[id] = Triple(name, status, adresse)
            }
        }
        return out.sortedBy { it.second.lowercase() }
    }

    /** Kundenadresse aus dem letzten [fetchProjects]. */
    fun kundenAdresse(projectId: String): String =
        projectMeta[projectId]?.third.orEmpty().trim()

    /** Laufende Projekte laut letztem [fetchProjects]; null, wenn noch keine geladen sind. */
    fun laufendeProjekte(): Set<String>? =
        if (projectMeta.isEmpty()) null
        else projectMeta.filterValues { it.second.lowercase() !in listOf("beendet", "archiviert") }.keys.toSet()

    // Projekt-Metadaten aus dem letzten fetchProjects (Name, Status, Adresse).
    private val projectMeta = java.util.concurrent.ConcurrentHashMap<String, Triple<String, String, String>>()

    /**
     * Alle aktiven Baustellen automatisch anlegen: Die Adresse kommt aus
     * den Kundendaten des Projekts (Feld `adresse`), sonst wie bisher aus
     * dem Projektnamen (z. B. „Hooverstraße 17“). Koordinaten per
     * Geocoding, kein „Ich bin hier“ nötig. Ändert sich die eingetragene
     * Kundenadresse, wird der Ort aktualisiert; ein danach manuell
     * gesetzter Pin („Ich bin hier“) wird nicht überschrieben, bis sich
     * die Adresse erneut ändert. Gibt eine kurze Zusammenfassung zurück.
     */
    fun autoCreateBaustellenOrte(context: Context): String {
        val projekte = fetchProjects(context)
        val orteNachProjekt = fetchOrte(context)
            .filter { it.typ == "baustelle" }.associateBy { it.projectId }
        val vorhandene = orteNachProjekt.keys
        var neu = 0
        var aktualisiert = 0
        var ohneAdresse = 0
        var nichtGefunden = 0
        for ((pid, pname) in projekte) {
            val meta = projectMeta[pid]
            val status = meta?.second.orEmpty().lowercase()
            if (status == "beendet" || status == "archiviert") continue
            val kundenAdresse = meta?.third.orEmpty().trim()
            val adresse = kundenAdresse.ifEmpty { pname }
            val existiert = pid in vorhandene
            if (existiert) {
                // Nur eine (neue/geänderte) Kundenadresse aktualisiert den
                // bestehenden Ort; ohne sie bleibt alles wie bisher.
                if (kundenAdresse.isEmpty()) continue
                if (Store.ortAdresse(context, pid) == kundenAdresse) continue
                if (Store.ortAdresse(context, pid).isEmpty() &&
                    Store.ortQuelle(context, pid) != "Projektname"
                ) {
                    // Pin stammt aus dem Baustellenplaner, von „Ich bin hier“
                    // oder von einer früheren Installation: nie überschreiben,
                    // nur die Adresse als Ausgangsstand merken.
                    Store.setOrtAdresse(context, pid, kundenAdresse)
                    continue
                }
            } else if (kundenAdresse.isEmpty() &&
                !AddressGeocoder.looksLikeAddress(adresse)
            ) {
                ohneAdresse++
                continue
            }
            if (neu + aktualisiert >= 30) break
            val erg = AddressGeocoder.geocodeErgebnis(context, adresse)
            if (erg == null) {
                nichtGefunden++
                continue
            }
            saveOrt(
                context, "baustelle", pid, pname, pname, erg.lat, erg.lng,
                orteNachProjekt[pid]?.radius ?: 150.0
            )
            Store.setOrtGefunden(
                context, pid, erg.gefundeneAdresse,
                if (kundenAdresse.isNotEmpty()) "Kundenadresse" else "Projektname"
            )
            if (kundenAdresse.isNotEmpty()) {
                Store.setOrtAdresse(context, pid, kundenAdresse)
            }
            if (existiert) aktualisiert++ else neu++
            Thread.sleep(300)
        }
        val teile = mutableListOf<String>()
        if (neu > 0) teile.add("$neu Baustelle(n) automatisch aus der Adresse angelegt")
        if (aktualisiert > 0) teile.add("$aktualisiert Baustelle(n) auf die Kundenadresse aktualisiert")
        if (ohneAdresse > 0) teile.add("$ohneAdresse Projekt(e) ohne Adresse übersprungen")
        if (nichtGefunden > 0) teile.add("$nichtGefunden Adresse(n) nicht gefunden")
        return if (teile.isEmpty()) "" else teile.joinToString(", ") + ". "
    }

    // ---- Ort setzen („Ich bin hier“) ----

    /**
     * Speichert den aktuellen Standort als Ort in `zeitachseOrte`
     * (gleiche Dokument-ID wie im Baustellenplaner, Radius 150 m).
     */
    fun saveOrt(
        context: Context, typ: String, projectId: String, projectName: String,
        name: String, lat: Double, lng: Double, radius: Double = 150.0
    ) {
        if (!Store.isLoggedIn(context)) throw ApiException("Bitte zuerst anmelden.")
        val uid = Store.uid(context)
        val docId = uid + "_" + (projectId.ifEmpty { "ort-$typ" }) + "_" + typ
        fun str(v: String) = JSONObject().put("stringValue", v)
        fun dbl(v: Double) = JSONObject().put("doubleValue", v)
        val fields = JSONObject()
            .put("uid", str(uid))
            .put("projectId", str(projectId))
            .put("projectName", str(projectName))
            .put("name", str(name))
            .put("typ", str(typ))
            .put("lat", dbl(lat))
            .put("lng", dbl(lng))
            .put("radius", JSONObject().put("integerValue", radius.toInt().coerceIn(20, 1000).toString()))
            .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
        val body = JSONObject().put("fields", fields)
        val (code, text) = firestoreRequest(
            context, "PATCH", "${documentsBase(context)}/zeitachseOrte/${enc(docId)}", body.toString()
        )
        if (code !in 200..299) throw ApiException(friendlyFirestoreError(text, code))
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
        str("fahrtVonOrt")
        str("werkstattVon"); str("werkstattBis")
        int("werkstattMin")
        str("werkstattZuordnung")
        str("status"); str("quelle")
        int("createdAt")
        str("originalFrom"); str("originalTo")
        if (vorschlag.optString("hinweis").isNotEmpty()) str("hinweis")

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
