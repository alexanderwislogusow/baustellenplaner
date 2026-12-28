package de.cramer.zeitachse

import android.Manifest
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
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
import android.widget.LinearLayout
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
    private lateinit var orteList: LinearLayout
    private var updateRunning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        orteList = findViewById(R.id.orteList)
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
        // Auswahl ZUERST zeigen (Bug bis 1.10): Vorher wurde erst der
        // Standort geholt und nur ein Toast „Standort wird ermittelt …“
        // gezeigt. Hing das GPS (drinnen, schwaches Signal), kam die
        // Auswahl nie und man konnte nichts auswählen.
        askOrtTyp()
    }

    private fun askOrtTyp() {
        val typen = arrayOf("🏭 Werkstatt", "🏠 Zuhause", "🏗️ Baustelle")
        AlertDialog.Builder(this)
            .setTitle("📍 Ich bin hier – was ist das?")
            .setItems(typen) { _, which ->
                when (which) {
                    0 -> obtainLocation { lat, lng ->
                        saveOrtHere("werkstatt", "", "", "Werkstatt", lat, lng)
                    }
                    1 -> obtainLocation { lat, lng ->
                        saveOrtHere("zuhause", "", "", "Zuhause", lat, lng)
                    }
                    else -> askProjekt()
                }
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun askProjekt() {
        toast("Projekte werden geladen …")
        executor.execute {
            val projekte = try {
                FirebaseApi.fetchProjects(applicationContext)
            } catch (e: Throwable) {
                runOnUiThread {
                    toast("Projekte konnten nicht geladen werden: ${e.message ?: "unbekannt"}")
                }
                return@execute
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (projekte.isEmpty()) {
                    toast("Keine Projekte gefunden. Bitte im Baustellenplaner ein Projekt anlegen.")
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("Welche Baustelle ist das?")
                        .setItems(projekte.map { it.second }.toTypedArray()) { _, which ->
                            val (pid, pname) = projekte[which]
                            obtainLocation { lat, lng ->
                                saveOrtHere("baustelle", pid, pname, pname, lat, lng)
                            }
                        }
                        .setNegativeButton("Abbrechen", null)
                        .show()
                }
            }
        }
    }

    /**
     * Standort mit sichtbarem Warte-Dialog in der App, Zeitlimit und
     * Rückfall auf den letzten bekannten Standort – statt endlosem
     * „Standort wird ermittelt …“ ohne Auswahl (Bug bis 1.10).
     */
    private fun obtainLocation(onFound: (Double, Double) -> Unit) {
        if (!isLocationEnabled()) {
            AlertDialog.Builder(this)
                .setTitle("Standort ist aus")
                .setMessage(
                    "Auf dem Handy ist der Standort ausgeschaltet, darum " +
                        "kann die App diesen Ort nicht setzen. Bitte den " +
                        "Standort einschalten und dann erneut „Ich bin hier“ tippen."
                )
                .setPositiveButton("Standort-Einstellungen öffnen") { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    } catch (e: Exception) {
                        openAppSettings()
                    }
                }
                .setNegativeButton("Abbrechen", null)
                .show()
            return
        }

        // WICHTIG applicationContext statt Activity (Crash in 1.11):
        // Die Activity-Variante hängt intern ein Lifecycle-Fragment an
        // und prüft dafür „instanceof FragmentActivity“. Diese
        // AndroidX-Klasse ist im manuellen Build nicht enthalten
        // (kein Fragment-AAR), also stürzte die App beim Antippen von
        // Werkstatt/Zuhause/Baustelle sofort ab
        // (NoClassDefFoundError). Mit applicationContext gibt es
        // diesen Pfad nicht – so macht es GeofenceManager schon immer.
        val client = try {
            LocationServices.getFusedLocationProviderClient(applicationContext)
        } catch (e: Throwable) {
            AlertDialog.Builder(this)
                .setTitle("Standort nicht möglich")
                .setMessage(
                    "Der Standortdienst konnte nicht gestartet werden " +
                        "(${e.message ?: e.javaClass.simpleName}). " +
                        "Bitte die App erneut öffnen und es noch einmal versuchen."
                )
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val tokenSource = CancellationTokenSource()
        val handler = Handler(Looper.getMainLooper())
        var done = false
        var dialog: AlertDialog? = null

        fun finish(loc: Location) {
            if (done) return
            done = true
            handler.removeCallbacksAndMessages(null)
            try { dialog?.dismiss() } catch (_: Throwable) {}
            if (isFinishing || isDestroyed) return
            onFound(loc.latitude, loc.longitude)
        }

        fun fail(message: String) {
            if (done) return
            done = true
            handler.removeCallbacksAndMessages(null)
            try { dialog?.dismiss() } catch (_: Throwable) {}
            if (isFinishing || isDestroyed) return
            AlertDialog.Builder(this)
                .setTitle("Standort nicht gefunden")
                .setMessage(
                    "$message\n\nBitte kurz ans Fenster oder nach draußen " +
                        "gehen und es erneut versuchen."
                )
                .setPositiveButton("Erneut versuchen") { _, _ -> obtainLocation(onFound) }
                .setNegativeButton("Abbrechen", null)
                .show()
        }

        fun tryLastKnown(thenFail: String) {
            try {
                client.lastLocation
                    .addOnSuccessListener { loc ->
                        if (loc != null) finish(loc) else fail(thenFail)
                    }
                    .addOnFailureListener { fail(thenFail) }
            } catch (e: Throwable) {
                fail(thenFail)
            }
        }

        dialog = AlertDialog.Builder(this)
            .setTitle("📍 Standort wird ermittelt …")
            .setMessage("Bitte kurz warten, die App bleibt geöffnet.")
            .setNegativeButton("Abbrechen") { _, _ ->
                done = true
                handler.removeCallbacksAndMessages(null)
                tokenSource.cancel()
            }
            .setCancelable(false)
            .show()

        // Zeitlimit: Hängt das GPS, letzten bekannten Standort nehmen
        // statt für immer zu warten.
        handler.postDelayed({
            if (!done) tryLastKnown("Der Standort konnte nicht ermittelt werden.")
        }, 12000)

        try {
            client.getCurrentLocation(
                Priority.PRIORITY_HIGH_ACCURACY, tokenSource.token
            ).addOnSuccessListener { loc ->
                if (loc != null) {
                    finish(loc)
                } else if (!done) {
                    tryLastKnown("Der Standort konnte nicht ermittelt werden.")
                }
            }.addOnFailureListener {
                if (!done) {
                    tryLastKnown(
                        "Standort nicht möglich: ${it.message ?: "unbekannt"}"
                    )
                }
            }
        } catch (e: SecurityException) {
            done = true
            handler.removeCallbacksAndMessages(null)
            try { dialog?.dismiss() } catch (_: Throwable) {}
            onPermissionClicked()
        } catch (e: Throwable) {
            // Kein Absturz mehr an dieser Stelle: verständlich melden.
            fail("Standort nicht möglich: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun isLocationEnabled(): Boolean {
        return try {
            val manager =
                getSystemService(Context.LOCATION_SERVICE) as LocationManager
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (e: Exception) {
            true
        }
    }

    private fun saveOrtHere(
        typ: String, projectId: String, projectName: String,
        name: String, lat: Double, lng: Double
    ) {
        runTask {
            FirebaseApi.saveOrt(applicationContext, typ, projectId, projectName, name, lat, lng)
            if (typ == "baustelle") Store.setOrtManuell(applicationContext, projectId)
            Store.setOrtGefunden(
                applicationContext, projectId.ifEmpty { typ },
                AddressGeocoder.reverse(applicationContext, lat, lng),
                "Ich bin hier (manuell vor Ort)"
            )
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
        refreshOrteList(orte)
        val last = Store.lastEvent(this)
        lastEventText.text = "Letztes Ereignis: ${last.ifEmpty { "–" }}"
        updatingSwitch = true
        pauseSwitch.isChecked = Store.isEnabled(this)
        updatingSwitch = false
        if (::scheduleSwitch.isInitialized) refreshScheduleUi()
    }


    /** Prüfliste: Adresse, gefundene Adresse, Koordinaten, Karten-Link. */
    private fun refreshOrteList(orte: List<Ort>) {
        if (!::orteList.isInitialized) return
        orteList.removeAllViews()
        if (orte.isEmpty()) {
            orteList.addView(TextView(this).apply {
                text = "Noch keine Orte. App einmal öffnen (Baustellen werden " +
                    "aus der Adresse angelegt) oder unten „Ich bin hier“ setzen."
                textSize = 14f
                setPadding(24, 24, 24, 24)
                setBackgroundColor(0xFFFFFFFF.toInt())
            })
            return
        }
        val sorted = orte.sortedWith(
            compareBy<Ort> { it.typ }.thenBy { SuggestionEngine.displayName(it) }
        )
        for (ort in sorted) {
            val adresseText = when {
                ort.adresse.isNotEmpty() -> "Adresse: ${ort.adresse}"
                ort.typ == "baustelle" -> "Adresse aus Projektname: ${ort.projectName.ifEmpty { ort.name }}"
                else -> "Manuell vor Ort gesetzt"
            }
            val gefundenText = if (ort.gefundeneAdresse.isNotEmpty()) {
                "\nGefunden: ${ort.gefundeneAdresse}"
            } else ""
            val quelleText = if (ort.quelle.isNotEmpty()) " · ${ort.quelle}" else ""
            val row = TextView(this).apply {
                text = "📍 ${SuggestionEngine.displayName(ort)} (${ort.typ}$quelleText)\n" +
                    "$adresseText$gefundenText\n" +
                    "Koordinaten: ${"%.6f".format(java.util.Locale.US, ort.lat)}, " +
                    "${"%.6f".format(java.util.Locale.US, ort.lng)} · Radius ${ort.radius.toInt()} m\n" +
                    "🗺️ Antippen: auf Karte prüfen"
                textSize = 15f
                setPadding(24, 24, 24, 24)
                setBackgroundColor(0xFFFFFFFF.toInt())
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val uri = Uri.parse(
                        "https://www.google.com/maps/search/?api=1&query=" +
                            "${ort.lat},${ort.lng}"
                    )
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                    } catch (e: Exception) {
                        toast("Karte konnte nicht geöffnet werden.")
                    }
                }
            }
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.topMargin = 8
            row.layoutParams = params
            orteList.addView(row)
        }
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
