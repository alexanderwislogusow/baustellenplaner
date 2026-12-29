package de.cramer.zeitachse

import android.content.Context
import android.location.Geocoder
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Adresse -> Koordinaten über den Android-Geocoder (kostenlos, kein API-Key).
 * Projektname ist die Adresse, z. B. „Hooverstraße 17“. Ohne Stadt wird
 * Karlsruhe ergänzt (Firmensitz-Region) und das Ergebnis muss in der
 * Nähe von Karlsruhe liegen, sonst wird es verworfen statt falsch gesetzt.
 */
object AddressGeocoder {

    private const val KA_LAT = 49.0069
    private const val KA_LNG = 8.4037
    private const val MAX_KM = 60.0

    /** Nur Namen, die wie eine Adresse aussehen (Straße + Hausnummer). */
    fun looksLikeAddress(name: String): Boolean {
        val n = name.lowercase(Locale.GERMAN)
        // Straßenendung direkt vor der Hausnummer, damit z. B. „Bergmann 2“
        // oder „Rohrleitung 3“ nicht als Adresse gilt.
        return Regex(
            "(straße|strasse|str\\.?|weg|platz|allee|ring|gasse|damm|ufer|berg|tal)\\s*\\d+"
        ).containsMatchIn(n)
    }

    /** Ergebnis mit der vom Geocoder gefundenen (formatierten) Adresse. */
    data class Ergebnis(val lat: Double, val lng: Double, val gefundeneAdresse: String)

    fun geocode(context: Context, address: String): Pair<Double, Double>? =
        geocodeErgebnis(context, address)?.let { it.lat to it.lng }

    fun geocodeErgebnis(context: Context, address: String): Ergebnis? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context, Locale.GERMANY)
        // Nur mit Postleitzahl ist der Ort eindeutig; sonst muss das
        // Ergebnis in der Nähe von Karlsruhe liegen.
        val hasPlz = Regex("\\b\\d{5}\\b").containsMatchIn(address)
        val queries = if (hasPlz) {
            listOf(address to false)
        } else if (address.contains(",")) {
            listOf("$address, Deutschland" to true, "$address, Karlsruhe, Deutschland" to true)
        } else {
            listOf(
                "$address, Karlsruhe, Deutschland" to true,
                "$address, Deutschland" to true
            )
        }
        for ((query, checkDistance) in queries) {
            try {
                @Suppress("DEPRECATION")
                val results = geocoder.getFromLocationName(query, 3) ?: continue
                for (r in results) {
                    if (!r.hasLatitude() || !r.hasLongitude()) continue
                    if (checkDistance &&
                        distanceKm(KA_LAT, KA_LNG, r.latitude, r.longitude) > MAX_KM
                    ) continue
                    val gefunden = try {
                        r.getAddressLine(0) ?: listOfNotNull(
                            r.thoroughfare?.let { str -> r.subThoroughfare?.let { "$str $it" } ?: str },
                            listOfNotNull(r.postalCode, r.locality).joinToString(" ").ifEmpty { null }
                        ).joinToString(", ")
                    } catch (e: Exception) { "" }
                    return Ergebnis(r.latitude, r.longitude, gefunden)
                }
            } catch (e: Exception) {
                // Nächste Schreibweise versuchen.
            }
        }
        return null
    }

    /** Koordinaten -> Adresse (für die Prüfliste bei schon gesetzten Orten). */
    fun reverse(context: Context, lat: Double, lng: Double): String {
        if (!Geocoder.isPresent()) return ""
        return try {
            @Suppress("DEPRECATION")
            val r = Geocoder(context, Locale.GERMANY)
                .getFromLocation(lat, lng, 1)?.firstOrNull() ?: return ""
            r.getAddressLine(0) ?: ""
        } catch (e: Exception) { "" }
    }

    private fun distanceKm(
        lat1: Double, lng1: Double, lat2: Double, lng2: Double
    ): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLng / 2) * sin(dLng / 2)
        return r * 2 * atan2(sqrt(a), sqrt(1 - a))
    }
}
