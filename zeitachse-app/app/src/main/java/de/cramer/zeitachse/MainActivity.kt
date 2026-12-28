package de.cramer.zeitachse

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.util.concurrent.Executors

/**
 * Eine einfache Activity (kein Compose): Anmelden wie im Baustellenplaner,
 * „Ich bin hier“ setzt einen Ort, der Rest läuft automatisch
 * (Orte laden, Geofences, Vorschläge senden). Kein Pairing-Code.
 */
class MainActivity : AppCompatActivity() {

    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var statusText: TextView
    private lateinit var lastEventText: TextView
    private lateinit var pauseSwitch: Switch
    private lateinit var emailInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var actionButtons: List<Button>
    private var updatingSwitch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        lastEventText = findViewById(R.id.lastEventText)
        pauseSwitch = findViewById(R.id.pauseSwitch)
        emailInput = findViewById(R.id.emailInput)
        passwordInput = findViewById(R.id.passwordInput)

        val loginButton = findViewById<Button>(R.id.loginButton)
        val hereButton = findViewById<Button>(R.id.hereButton)
        val permissionButton = findViewById<Button>(R.id.permissionButton)
        val testButton = findViewById<Button>(R.id.testButton)
        actionButtons = listOf(loginButton, hereButton, permissionButton, testButton)

        if (emailInput.text.isNullOrEmpty()) emailInput.setText(Store.email(this))

        loginButton.setOnClickListener { onLoginClicked() }
        hereButton.setOnClickListener { onHereClicked() }
        permissionButton.setOnClickListener { onPermissionClicked() }
        testButton.setOnClickListener { onTestClicked() }

        pauseSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (updatingSwitch) return@setOnCheckedChangeListener
            Store.setEnabled(this, isChecked)
            runTask {
                if (isChecked) {
                    GeofenceManager.registerBlocking(applicationContext)
                } else {
                    GeofenceManager.removeBlocking(applicationContext)
                    "Zeitachse pausiert – es wird nichts erfasst."
                }
            }
        }

        refreshStatus()
        // Rest automatisch: beim Start Orte laden, Geofences setzen,
        // abgelaufene EXITs finalisieren und Queue senden.
        executor.execute {
            try {
                if (Store.isLoggedIn(applicationContext)) {
                    syncOrteAndRegister()
                } else {
                    SuggestionEngine.finalizeExpired(applicationContext)
                    SuggestionEngine.flushQueue(applicationContext)
                }
            } catch (e: Exception) {
                // Still bleiben, Status zeigt den Stand.
            }
            runOnUiThread { refreshStatus() }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        // Falls die Berechtigung über die Einstellungen erteilt wurde:
        if (Store.isEnabled(this) && Store.orte(this).isNotEmpty() &&
            GeofenceManager.hasFineLocation(this) &&
            GeofenceManager.hasBackgroundLocation(this) &&
            !Store.geofencesActive(this)
        ) {
            executor.execute {
                GeofenceManager.registerBlocking(applicationContext)
                runOnUiThread { refreshStatus() }
            }
        }
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    // ---- Aktionen ----

    private fun onLoginClicked() {
        val email = emailInput.text?.toString()?.trim().orEmpty()
        val password = passwordInput.text?.toString().orEmpty()
        if (email.isEmpty() || password.isEmpty()) {
            toast("Bitte E-Mail und Passwort eingeben.")
            return
        }
        runTask {
            FirebaseApi.signIn(applicationContext, email, password)
            runOnUiThread { passwordInput.setText("") }
            "Angemeldet. " + syncOrteAndRegister()
        }
    }

    /** Orte von Firestore holen, speichern, Geofences setzen, Queue senden. */
    private fun syncOrteAndRegister(): String {
        val orte = FirebaseApi.fetchOrte(applicationContext)
        Store.saveOrte(applicationContext, orte)
        SuggestionEngine.finalizeExpired(applicationContext)
        val geofenceStatus = GeofenceManager.registerBlocking(applicationContext)
        val queueStatus = SuggestionEngine.flushQueue(applicationContext)
        Store.setLastEvent(applicationContext, "Orte synchronisiert: ${orte.size}")
        return "${orte.size} Ort(e) synchronisiert. $geofenceStatus $queueStatus"
    }


    // ---- „Ich bin hier“: Ort direkt setzen, Rest automatisch ----

    private fun onHereClicked() {
        if (!Store.isLoggedIn(this)) {
            toast("Bitte zuerst anmelden.")
            return
        }
        if (!GeofenceManager.hasFineLocation(this)) {
            onPermissionClicked()
            return
        }
        toast("Standort wird ermittelt …")
        val client = LocationServices.getFusedLocationProviderClient(this)
        try {
            client.getCurrentLocation(
                Priority.PRIORITY_HIGH_ACCURACY, CancellationTokenSource().token
            ).addOnSuccessListener { loc ->
                if (loc == null) {
                    toast("Standort nicht gefunden. Bitte kurz warten und erneut tippen.")
                } else {
                    askOrtTyp(loc.latitude, loc.longitude)
                }
            }.addOnFailureListener {
                toast("Standort nicht möglich: ${it.message ?: "unbekannt"}")
            }
        } catch (e: SecurityException) {
            onPermissionClicked()
        }
    }

    private fun askOrtTyp(lat: Double, lng: Double) {
        val typen = arrayOf("Baustelle", "Werkstatt", "Zuhause")
        AlertDialog.Builder(this)
            .setTitle("Was ist das hier?")
            .setItems(typen) { _, which ->
                when (which) {
                    0 -> askProjekt(lat, lng)
                    1 -> saveOrtHere("werkstatt", "", "", "Werkstatt", lat, lng)
                    else -> saveOrtHere("zuhause", "", "", "Zuhause", lat, lng)
                }
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun askProjekt(lat: Double, lng: Double) {
        runTask {
            val projekte = FirebaseApi.fetchProjects(applicationContext)
            if (projekte.isEmpty()) {
                "Keine Projekte gefunden. Bitte im Baustellenplaner ein Projekt anlegen."
            } else {
                runOnUiThread {
                    AlertDialog.Builder(this)
                        .setTitle("Welche Baustelle ist das?")
                        .setItems(projekte.map { it.second }.toTypedArray()) { _, which ->
                            val (pid, pname) = projekte[which]
                            saveOrtHere("baustelle", pid, pname, pname, lat, lng)
                        }
                        .setNegativeButton("Abbrechen", null)
                        .show()
                }
                "Projekt wählen …"
            }
        }
    }

    private fun saveOrtHere(
        typ: String, projectId: String, projectName: String,
        name: String, lat: Double, lng: Double
    ) {
        runTask {
            FirebaseApi.saveOrt(applicationContext, typ, projectId, projectName, name, lat, lng)
            "Ort „$name“ gesetzt. " + syncOrteAndRegister() +
                if (!GeofenceManager.hasBackgroundLocation(applicationContext)) {
                    " Bitte noch Standort „Immer zulassen“ erlauben."
                } else {
                    ""
                }
        }
    }

    private fun onTestClicked() {
        if (!Store.isLoggedIn(this)) {
            toast("Bitte zuerst anmelden.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Test-Ereignis senden?")
            .setMessage(
                "Es wird ein Zeitvorschlag für die letzte Stunde erstellt " +
                    "(erste Baustelle oder „Test-Ereignis“). Du kannst ihn im " +
                    "Baustellenplaner danach verwerfen."
            )
            .setPositiveButton("Senden") { _, _ ->
                runTask { "Test-Ereignis: " + SuggestionEngine.createTestVorschlag(applicationContext) }
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    // ---- Berechtigungen ----

    private fun onPermissionClicked() {
        when {
            !GeofenceManager.hasFineLocation(this) -> {
                AlertDialog.Builder(this)
                    .setTitle("Standort erlauben")
                    .setMessage(
                        "Die App erkennt nur, ob du an einem deiner Orte " +
                            "(Baustelle, Werkstatt, Zuhause) ankommst oder ihn " +
                            "verlässt. Es wird kein Weg aufgezeichnet und nichts " +
                            "an Dritte gesendet.\n\n" +
                            "Bitte im nächsten Schritt den genauen Standort erlauben. " +
                            "Danach fragt die App noch nach „Immer zulassen“, damit " +
                            "Ankunft und Abfahrt auch bei geschlossener App erkannt werden."
                    )
                    .setPositiveButton("Weiter") { _, _ -> requestFineLocation() }
                    .setNegativeButton("Abbrechen", null)
                    .show()
            }
            !GeofenceManager.hasBackgroundLocation(this) -> askBackgroundLocation()
            else -> {
                toast("Standort-Berechtigung ist schon erteilt („Immer zulassen“).")
                runTask { GeofenceManager.registerBlocking(applicationContext) }
            }
        }
    }

    private fun requestFineLocation() {
        val permissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 33) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityCompat.requestPermissions(this, permissions.toTypedArray(), REQUEST_FINE)
    }

    private fun askBackgroundLocation() {
        AlertDialog.Builder(this)
            .setTitle("„Immer zulassen“ nötig")
            .setMessage(
                "Damit Ankunft und Abfahrt auch bei geschlossener App erkannt " +
                    "werden, braucht die App den Standort „Immer zulassen“.\n\n" +
                    "Bitte im nächsten Schritt „Immer zulassen“ wählen. " +
                    "Falls Android das nicht anbietet: App-Einstellungen öffnen " +
                    "und dort unter Berechtigungen → Standort „Immer zulassen“ einstellen."
            )
            .setPositiveButton("Weiter") { _, _ ->
                if (Build.VERSION.SDK_INT >= 29) {
                    ActivityCompat.requestPermissions(
                        this,
                        arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                        REQUEST_BACKGROUND
                    )
                }
            }
            .setNeutralButton("App-Einstellungen") { _, _ -> openAppSettings() }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)
        )
        startActivity(intent)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatus()
        when (requestCode) {
            REQUEST_FINE -> {
                if (GeofenceManager.hasFineLocation(this)) {
                    if (!GeofenceManager.hasBackgroundLocation(this)) {
                        askBackgroundLocation()
                    } else {
                        runTask { GeofenceManager.registerBlocking(applicationContext) }
                    }
                } else {
                    toast("Ohne genauen Standort kann die App keine Ankunft erkennen.")
                }
            }
            REQUEST_BACKGROUND -> {
                if (GeofenceManager.hasBackgroundLocation(this)) {
                    runTask { GeofenceManager.registerBlocking(applicationContext) }
                } else {
                    toast("Bitte „Immer zulassen“ wählen, sonst läuft die Erfassung nicht im Hintergrund.")
                }
            }
        }
    }

    // ---- Status / Helfer ----

    private fun refreshStatus() {
        val orte = Store.orte(this)
        val verbunden = if (Store.isLoggedIn(this)) {
            "Angemeldet als ${Store.email(this).ifEmpty { "angemeldet" }}"
        } else {
            "Nicht angemeldet"
        }
        val orteText = if (orte.isEmpty()) {
            "Orte: noch keine – auf der Baustelle „Ich bin hier“ tippen"
        } else {
            "Orte: ${orte.size} – " + orte.joinToString(", ") {
                "${SuggestionEngine.displayName(it)} (${it.typ}, ${it.radius.toInt()} m)"
            }
        }
        val standort = when {
            !GeofenceManager.hasFineLocation(this) -> "Standort: nicht erlaubt"
            !GeofenceManager.hasBackgroundLocation(this) ->
                "Standort: nur bei geöffneter App („Immer zulassen“ fehlt)"
            else -> "Standort: immer erlaubt"
        }
        val geofences = when {
            !Store.isEnabled(this) -> "Geofences: pausiert"
            Store.geofencesActive(this) -> "Geofences: aktiv"
            else -> "Geofences: nicht aktiv"
        }
        val queue = Store.queueSize(this)
        val queueText = if (queue == 0) {
            "Wartende Zeitvorschläge: keine"
        } else {
            "Wartende Zeitvorschläge: $queue (werden bei Netz gesendet)"
        }
        statusText.text = listOf(verbunden, orteText, standort, geofences, queueText)
            .joinToString("\n")
        val last = Store.lastEvent(this)
        lastEventText.text = "Letztes Ereignis: ${last.ifEmpty { "–" }}"
        updatingSwitch = true
        pauseSwitch.isChecked = Store.isEnabled(this)
        updatingSwitch = false
    }

    /** Aufgabe im Hintergrund ausführen, Ergebnis als Toast + Status zeigen. */
    private fun runTask(block: () -> String) {
        actionButtons.forEach { it.isEnabled = false }
        executor.execute {
            val message = try {
                block()
            } catch (e: Exception) {
                e.message ?: "Unbekannter Fehler."
            }
            runOnUiThread {
                actionButtons.forEach { it.isEnabled = true }
                toast(message)
                refreshStatus()
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val REQUEST_FINE = 2001
        private const val REQUEST_BACKGROUND = 2002
    }
}
