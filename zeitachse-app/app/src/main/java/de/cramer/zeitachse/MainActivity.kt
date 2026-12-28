package de.cramer.zeitachse

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.app.TimePickerDialog
import android.widget.Button
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.app.Activity
import android.app.AlertDialog
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.util.concurrent.Executors

/**
 * Eine einfache Activity (kein Compose): Anmelden wie im Baustellenplaner,
 * „Ich bin hier“ setzt einen Ort, der Rest läuft automatisch
 * (Orte laden, Geofences, Vorschläge senden). Kein Pairing-Code.
 */
class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var statusText: TextView
    private lateinit var lastEventText: TextView
    private lateinit var pauseSwitch: Switch
    private lateinit var emailInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var actionButtons: List<Button>
    private lateinit var scheduleSwitch: Switch
    private lateinit var scheduleStatusText: TextView
    private lateinit var startTimeButton: Button
    private lateinit var endTimeButton: Button
    private lateinit var dayCheckBoxes: List<CheckBox>
    private var updatingSwitch = false
    private var updatingSchedule = false
    private lateinit var updateStatusText: TextView
    private lateinit var updateProgress: ProgressBar
    private lateinit var updateButton: Button
    private var updateRunning = false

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

        updateStatusText = findViewById(R.id.updateStatusText)
        updateProgress = findViewById(R.id.updateProgress)
        updateButton = findViewById(R.id.updateButton)
        updateButton.setOnClickListener { checkUpdate(manual = true) }
        updateStatusText.text =
            "Version ${Updater.currentVersionName(this)}. " +
                "Die App prüft beim Start automatisch auf neue Versionen."

        pauseSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (updatingSwitch) return@setOnCheckedChangeListener
            Store.setEnabled(this, isChecked)
            runTask {
                if (isChecked) {
                    WorkSchedule.applyBlocking(applicationContext)
                } else {
                    WorkSchedule.scheduleNextAlarm(applicationContext)
                    GeofenceManager.removeBlocking(applicationContext)
                    "Zeitachse pausiert – es wird nichts erfasst."
                }
            }
        }

        // Arbeitszeiten: Schalter, Wochentage Mo–So, Start-/Endzeit.
        scheduleSwitch = findViewById(R.id.scheduleSwitch)
        scheduleStatusText = findViewById(R.id.scheduleStatusText)
        startTimeButton = findViewById(R.id.startTimeButton)
        endTimeButton = findViewById(R.id.endTimeButton)
        dayCheckBoxes = listOf(
            findViewById(R.id.dayMo), findViewById(R.id.dayDi),
            findViewById(R.id.dayMi), findViewById(R.id.dayDo),
            findViewById(R.id.dayFr), findViewById(R.id.daySa),
            findViewById(R.id.daySo)
        )
        scheduleSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (updatingSchedule) return@setOnCheckedChangeListener
            WorkSchedule.setScheduleEnabled(this, isChecked)
            applySchedule()
        }
        dayCheckBoxes.forEach { box ->
            box.setOnCheckedChangeListener { _, _ ->
                if (updatingSchedule) return@setOnCheckedChangeListener
                val days = WorkSchedule.DAY_ORDER.filterIndexed { i, _ ->
                    dayCheckBoxes[i].isChecked
                }.toSet()
                WorkSchedule.setDays(this, days)
                applySchedule()
            }
        }
        startTimeButton.setOnClickListener { pickTime(isStart = true) }
        endTimeButton.setOnClickListener { pickTime(isStart = false) }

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
            } catch (e: Throwable) {
                // Still bleiben, Status zeigt den Stand.
            }
            runOnUiThread { refreshStatus() }
        }
        // Automatisch auf Update prüfen (still, wenn nichts Neues da ist).
        checkUpdate(manual = false)
    }

    /** Update prüfen, bei neuer Version mit Fortschritt laden und installieren. */
    private fun checkUpdate(manual: Boolean) {
        if (updateRunning) return
        if (!packageManager.canRequestPackageInstalls()) {
            if (manual) {
                AlertDialog.Builder(this)
                    .setTitle("Installation erlauben")
                    .setMessage(
                        "Damit die App sich selbst aktualisieren kann, bitte " +
                            "„Apps aus dieser Quelle installieren“ für die " +
                            "Zeitachse Begleit-App erlauben."
                    )
                    .setPositiveButton("Einstellungen öffnen") { _, _ ->
                        try {
                            startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:$packageName")
                                )
                            )
                        } catch (e: Exception) {
                            openAppSettings()
                        }
                    }
                    .setNegativeButton("Abbrechen", null)
                    .show()
            }
            return
        }
        updateRunning = true
        updateButton.isEnabled = false
        executor.execute {
            val message = try {
                Updater.checkAndInstall(applicationContext) { text, pct ->
                    runOnUiThread {
                        updateStatusText.text = text
                        if (pct >= 0) {
                            updateProgress.visibility = android.view.View.VISIBLE
                            updateProgress.progress = pct
                        }
                    }
                }
            } catch (e: Throwable) {
                e.message ?: "Update-Prüfung fehlgeschlagen."
            }
            runOnUiThread {
                updateRunning = false
                updateButton.isEnabled = true
                updateProgress.visibility = android.view.View.GONE
                updateStatusText.text =
                    "Version ${Updater.currentVersionName(this)}. $message"
                if (manual) toast(message)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        // Falls die Berechtigung über die Einstellungen erteilt wurde:
        if (Store.isEnabled(this) && Store.orte(this).isNotEmpty() &&
            GeofenceManager.hasFineLocation(this) &&
            GeofenceManager.hasBackgroundLocation(this) &&
            Store.geofencesActive(this) != WorkSchedule.isActiveNow(this)
        ) {
            executor.execute {
                WorkSchedule.applyBlocking(applicationContext)
                runOnUiThread { refreshStatus() }
            }
        }
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    /** Arbeitszeiten übernehmen: Alarm stellen, Geofences an/aus. */
    private fun applySchedule() {
        refreshScheduleUi()
        executor.execute {
            val message = try {
                WorkSchedule.applyBlocking(applicationContext)
            } catch (e: Throwable) {
                e.message ?: "Arbeitszeiten konnten nicht übernommen werden."
            }
            runOnUiThread {
                toast(message)
                refreshStatus()
            }
        }
    }

    private fun pickTime(isStart: Boolean) {
        val current = if (isStart) WorkSchedule.startMin(this) else WorkSchedule.endMin(this)
        TimePickerDialog(
            this,
            { _, hour, minute ->
                val picked = hour * 60 + minute
                val start = if (isStart) picked else WorkSchedule.startMin(this)
                val end = if (isStart) WorkSchedule.endMin(this) else picked
                if (end <= start) {
                    toast("Die Endzeit muss nach der Startzeit liegen.")
                } else {
                    WorkSchedule.setTimes(this, start, end)
                    applySchedule()
                }
            },
            current / 60, current % 60, true
        ).show()
    }

    private fun refreshScheduleUi() {
        updatingSchedule = true
        scheduleSwitch.isChecked = WorkSchedule.isScheduleEnabled(this)
        val days = WorkSchedule.days(this)
        WorkSchedule.DAY_ORDER.forEachIndexed { i, day ->
            dayCheckBoxes[i].isChecked = day in days
        }
        startTimeButton.text = "Start ${WorkSchedule.formatMin(WorkSchedule.startMin(this))}"
        endTimeButton.text = "Ende ${WorkSchedule.formatMin(WorkSchedule.endMin(this))}"
        scheduleStatusText.text = WorkSchedule.statusText(this)
        updatingSchedule = false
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
        // Baustellen automatisch aus der Adresse im Projektnamen anlegen,
        // kein „Ich bin hier“ nötig (bleibt als Korrektur möglich).
        val auto = try {
            FirebaseApi.autoCreateBaustellenOrte(applicationContext)
        } catch (e: Throwable) {
            ""
        }
        val orte = FirebaseApi.fetchOrte(applicationContext)
        Store.saveOrte(applicationContext, orte)
        SuggestionEngine.finalizeExpired(applicationContext)
        val geofenceStatus = GeofenceManager.registerBlocking(applicationContext)
        val queueStatus = SuggestionEngine.flushQueue(applicationContext)
        Store.setLastEvent(applicationContext, "Orte synchronisiert: ${orte.size}")
        return auto + "${orte.size} Ort(e) synchronisiert. $geofenceStatus $queueStatus"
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
        // Orte frisch laden, falls sie im Baustellenplaner gesetzt wurden.
        runTask {
            val orte = try {
                val fetched = FirebaseApi.fetchOrte(applicationContext)
                Store.saveOrte(applicationContext, fetched)
                fetched
            } catch (e: Throwable) {
                Store.orte(applicationContext)
            }
            if (orte.isEmpty()) {
                "Bitte zuerst einen Ort setzen („📍 Ich bin hier“), " +
                    "dann kann der Test Ankunft und Abfahrt simulieren."
            } else {
                val sorted = orte.sortedWith(
                    compareByDescending<Ort> { it.typ == "baustelle" }
                        .thenBy { SuggestionEngine.displayName(it) }
                )
                runOnUiThread { askTestOrt(sorted) }
                "Ort für den Test wählen …"
            }
        }
    }

    private fun askTestOrt(orte: List<Ort>) {
        val labels = orte.map {
            "${SuggestionEngine.displayName(it)} (${it.typ})"
        }.toTypedArray()
        // Kein setMessage zusammen mit setItems: Android zeigt dann nur
        // den Text und blendet die Ort-Liste aus (Bug in 1.5).
        AlertDialog.Builder(this)
            .setTitle("🧪 Test: Welcher Ort?")
            .setItems(labels) { _, which ->
                val ort = orte[which]
                runTask {
                    SuggestionEngine.simulateArrivalDeparture(applicationContext, ort)
                }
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
        requestPermissions(permissions.toTypedArray(), REQUEST_FINE)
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
                    requestPermissions(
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
        try { refreshStatusInternal() } catch (e: Throwable) {
            try { statusText.text = "Status konnte nicht geladen werden: ${e.message ?: e.javaClass.simpleName}" } catch (_: Throwable) {}
        }
    }

    private fun refreshStatusInternal() {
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
            !WorkSchedule.isActiveNow(this) ->
                "Geofences: aus (außerhalb der Arbeitszeiten)"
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
        if (::scheduleSwitch.isInitialized) refreshScheduleUi()
    }

    /** Aufgabe im Hintergrund ausführen, Ergebnis als Toast + Status zeigen. */
    private fun runTask(block: () -> String) {
        actionButtons.forEach { it.isEnabled = false }
        executor.execute {
            val message = try {
                block()
            } catch (e: Throwable) {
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
