package de.cramer.zeitachse

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import java.util.concurrent.Executors

/**
 * Eine einfache Activity (kein Compose): Status, Pairing-Code, Anmeldung,
 * Orte synchronisieren, Standort-Berechtigung, Test-Ereignis, Pause-Schalter.
 */
class MainActivity : AppCompatActivity() {

    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var statusText: TextView
    private lateinit var lastEventText: TextView
    private lateinit var pauseSwitch: Switch
    private lateinit var codeInput: EditText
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
        codeInput = findViewById(R.id.codeInput)
        emailInput = findViewById(R.id.emailInput)
        passwordInput = findViewById(R.id.passwordInput)

        val codeButton = findViewById<Button>(R.id.codeButton)
        val loginButton = findViewById<Button>(R.id.loginButton)
        val syncButton = findViewById<Button>(R.id.syncButton)
        val permissionButton = findViewById<Button>(R.id.permissionButton)
        val testButton = findViewById<Button>(R.id.testButton)
        actionButtons = listOf(codeButton, loginButton, syncButton, permissionButton, testButton)

        if (emailInput.text.isNullOrEmpty()) emailInput.setText(Store.email(this))

        codeButton.setOnClickListener { onCodeClicked() }
        loginButton.setOnClickListener { onLoginClicked() }
        syncButton.setOnClickListener { onSyncClicked() }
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
        // Beim Start: abgelaufene EXITs finalisieren und Queue senden.
        executor.execute {
            try {
                SuggestionEngine.finalizeExpired(applicationContext)
                SuggestionEngine.flushQueue(applicationContext)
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

    private fun onCodeClicked() {
        var code = codeInput.text?.toString()?.trim().orEmpty()
        if (code.isEmpty()) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip: ClipData? = clipboard.primaryClip
            code = clip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (code.isNotEmpty()) codeInput.setText(code)
        }
        if (code.isEmpty()) {
            toast("Bitte zuerst den Pairing-Code aus dem Baustellenplaner kopieren.")
            return
        }
        runTask {
            FirebaseApi.importPairingCode(applicationContext, code)
            runOnUiThread { codeInput.setText("") }
            "Pairing-Code übernommen. Jetzt mit E-Mail und Passwort anmelden."
        }
    }

    private fun onLoginClicked() {
        val email = emailInput.text?.toString()?.trim().orEmpty()
        val password = passwordInput.text?.toString().orEmpty()
        if (!Store.hasPairing(this)) {
            toast("Bitte zuerst den Pairing-Code übernehmen.")
            return
        }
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

    private fun onSyncClicked() {
        if (!Store.isLoggedIn(this)) {
            toast("Bitte zuerst Pairing-Code übernehmen und anmelden.")
            return
        }
        runTask { syncOrteAndRegister() }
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

    private fun onTestClicked() {
        if (!Store.isLoggedIn(this)) {
            toast("Bitte zuerst Pairing-Code übernehmen und anmelden.")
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
        val verbunden = when {
            Store.isLoggedIn(this) ->
                "Verbunden als ${Store.email(this).ifEmpty { "angemeldet" }}"
            Store.hasPairing(this) -> "Pairing-Code vorhanden, noch nicht angemeldet"
            else -> "Nicht verbunden (Pairing-Code fehlt)"
        }
        val orteText = if (orte.isEmpty()) {
            "Orte: keine synchronisiert"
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
