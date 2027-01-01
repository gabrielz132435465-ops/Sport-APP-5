package de.bergform.app

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.contracts.ExerciseRouteRequestContract
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.bergform.app.data.*
import de.bergform.app.health.HealthConnectGateway
import de.bergform.app.maps.RouteMapScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { BergformApp() }
    }
}

private val Pine = Color(0xFF163B35)
private val Lime = Color(0xFFD4F27A)
private val Paper = Color(0xFFF4F5EF)
private val Ink = Color(0xFF17231F)

private val healthRideCandidateSaver = listSaver<HealthRideCandidate?, Any>(
    save = { candidate ->
        if (candidate == null) emptyList() else listOf(
            candidate.recordId, candidate.name, candidate.startEpochMs,
            candidate.endEpochMs, candidate.durationSeconds
        )
    },
    restore = { saved ->
        if (saved.size != 5) null else HealthRideCandidate(
            recordId = saved[0] as String,
            name = saved[1] as String,
            startEpochMs = saved[2] as Long,
            endEpochMs = saved[3] as Long,
            durationSeconds = saved[4] as Double
        )
    }
)

@Composable
private fun BergformApp() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val store = remember { RideStore(context) }
    val featureStore = remember { BergformFeatureStore(context) }
    var bikeProfile by remember { mutableStateOf(featureStore.loadBike()) }
    val rides by store.rides.collectAsStateWithLifecycle(initialValue = emptyList())
    val themeMode by store.themeMode.collectAsStateWithLifecycle(initialValue = "system")
    val dark = when (themeMode) {
        "dark" -> true
        "light" -> false
        else -> androidx.compose.foundation.isSystemInDarkTheme()
    }
    val colors = if (dark) darkColorScheme(
        primary = Lime, onPrimary = Color(0xFF18251A), secondary = Color(0xFFA8C9B5),
        background = Color(0xFF0D1714), surface = Color(0xFF17231F), onSurface = Color(0xFFE9F0E9),
        onBackground = Color(0xFFE9F0E9), surfaceVariant = Color(0xFF26362F)
    ) else lightColorScheme(
        primary = Pine, onPrimary = Color.White, secondary = Color(0xFF567C63),
        background = Paper, surface = Color.White, onSurface = Ink, onBackground = Ink,
        surfaceVariant = Color(0xFFE8ECE3)
    )

    MaterialTheme(colorScheme = colors, typography = Typography()) {
        val scope = rememberCoroutineScope()
        val snackbar = remember { SnackbarHostState() }
        val gateway = remember { HealthConnectGateway(context) }
        var page by rememberSaveable { mutableIntStateOf(0) }
        var pendingFit by remember { mutableStateOf<Ride?>(null) }
        var fitWithoutMotor by remember { mutableStateOf(false) }
        var fitIncludeInAnalysis by remember { mutableStateOf(false) }
        var pendingHealth by rememberSaveable(stateSaver = healthRideCandidateSaver) {
            mutableStateOf<HealthRideCandidate?>(null)
        }
        var healthWithoutMotor by rememberSaveable { mutableStateOf(false) }
        var healthIncludeInAnalysis by rememberSaveable { mutableStateOf(false) }
        var healthCandidates by remember { mutableStateOf<List<HealthRideCandidate>?>(null) }
        var healthBusy by remember { mutableStateOf(false) }
        var importingHealthId by remember { mutableStateOf<String?>(null) }
        var selectedRide by remember { mutableStateOf<Ride?>(null) }
        var healthInfo by remember { mutableStateOf<String?>(null) }

        fun notify(message: String) { scope.launch { snackbar.showSnackbar(message) } }
        suspend fun loadHealthRides() {
            healthBusy = true
            try {
                val granted = gateway.grantedPermissions()
                if (HealthConnectGateway.sessionPermission !in granted) {
                    healthInfo = "Zum Anzeigen deiner Samsung-Health-Radtouren benötigt BERGFORM die Freigabe für Trainingseinheiten. Weitere Messwerte werden erst nach deiner Auswahl einer Tour angefragt."
                    healthCandidates = null
                } else {
                    healthCandidates = withContext(Dispatchers.IO) { gateway.listBikeSessions() }
                    healthInfo = null
                }
            } catch (e: Exception) {
                healthInfo = e.message ?: "Health Connect konnte nicht gelesen werden."
            } finally { healthBusy = false }
        }

        suspend fun finishHealthImport(candidate: HealthRideCandidate, route: ExerciseRoute?) {
            try {
                val ride = withContext(Dispatchers.IO) {
                    gateway.importSelected(candidate, route, healthWithoutMotor)
                        .copy(includeInTrainingAnalysis = healthIncludeInAnalysis)
                }
                when (store.addOrMerge(ride)) {
                    RideSaveResult.ADDED -> notify(if (ride.route.isNotEmpty()) "Ausgewählte Tour mit GPS-Route importiert." else "Ausgewählte Tour ohne GPS-Route importiert.")
                    RideSaveResult.MERGED -> notify("Die ausgewählte Tour wurde mit dem vorhandenen Fahrteintrag zusammengeführt.")
                    RideSaveResult.ALREADY_IMPORTED -> notify("Diese Samsung-Health-Tour wurde bereits importiert.")
                }
            } catch (e: Exception) {
                notify(e.message ?: "Die ausgewählte Tour konnte nicht importiert werden.")
            } finally {
                pendingHealth = null
                importingHealthId = null
                healthCandidates = null
            }
        }

        val routeLauncher = rememberLauncherForActivityResult(ExerciseRouteRequestContract()) { route: ExerciseRoute? ->
            val candidate = pendingHealth
            if (candidate != null) scope.launch { finishHealthImport(candidate, route) }
        }

        suspend fun requestRouteOrImport(candidate: HealthRideCandidate) {
            val result = try {
                withContext(Dispatchers.IO) { gateway.getRouteResult(candidate) }
            } catch (_: Exception) {
                // A route permission/provider problem must not discard the selected
                // activity's other metrics. Import the ride without its GPS track.
                notify("Die GPS-Route war nicht verfügbar. Die übrigen freigegebenen Messwerte werden trotzdem übernommen.")
                finishHealthImport(candidate, null)
                return
            }
            when (result) {
                is ExerciseRouteResult.Data -> finishHealthImport(candidate, result.exerciseRoute)
                is ExerciseRouteResult.ConsentRequired -> routeLauncher.launch(candidate.recordId)
                is ExerciseRouteResult.NoData -> finishHealthImport(candidate, null)
                else -> finishHealthImport(candidate, null)
            }
        }

        val healthSessionPermissionLauncher = rememberLauncherForActivityResult(
            PermissionController.createRequestPermissionResultContract()
        ) { granted ->
            if (HealthConnectGateway.sessionPermission in granted) {
                scope.launch { loadHealthRides() }
            } else {
                healthBusy = false
                notify("Ohne die Freigabe für Trainingseinheiten kann BERGFORM keine Radtouren anzeigen.")
            }
        }

        fun openHealthImport() {
            healthInfo = null
            if (!HealthConnectGateway.isAvailable(context)) {
                healthInfo = "Health Connect ist nicht verfügbar. Installiere bzw. aktualisiere Health Connect und aktiviere die Verbindung mit Samsung Health."
                return
            }
            healthWithoutMotor = false
            healthIncludeInAnalysis = false
            scope.launch {
                try {
                    val granted = gateway.grantedPermissions()
                    if (HealthConnectGateway.sessionPermission !in granted) {
                        healthBusy = true
                        healthSessionPermissionLauncher.launch(setOf(HealthConnectGateway.sessionPermission))
                    } else {
                        loadHealthRides()
                    }
                } catch (e: Exception) {
                    healthBusy = false
                    healthInfo = e.message ?: "Health Connect konnte nicht geöffnet werden."
                }
            }
        }

        val healthMetricPermissionLauncher = rememberLauncherForActivityResult(
            PermissionController.createRequestPermissionResultContract()
        ) { _ ->
            // The result may contain only permissions involved in this request.
            // Read the full current grant set to avoid warning about permissions
            // that had already been granted before this activity was selected.
            scope.launch {
                val grantedNow = runCatching { gateway.grantedPermissions() }.getOrDefault(emptySet())
                val missing = HealthConnectGateway.metricPermissions - grantedNow
                if (missing.isNotEmpty()) {
                    notify("Einige Messwerte wurden nicht freigegeben; diese Werte bleiben im Import leer.")
                }
                pendingHealth?.let { requestRouteOrImport(it) }
            }
        }

        val fitPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                scope.launch {
                    try {
                        val ride = withContext(Dispatchers.IO) {
                            val name = queryDisplayName(context, uri)
                            val mimeType = context.contentResolver.getType(uri).orEmpty()
                            if (name.endsWith(".gpx", ignoreCase = true) || mimeType.contains("gpx", ignoreCase = true)) {
                                GpxImporter.parse(context.contentResolver, uri, name)
                            } else {
                                FitImporter.parse(context.contentResolver, uri, name)
                            }
                        }
                        fitWithoutMotor = false
                        // Make the analysis approval visible and preselected only when
                        // this import actually contains usable power samples.
                        fitIncludeInAnalysis = ride.samples.any { sample ->
                            sample.powerWatts != null && sample.powerWatts in 20.0..2000.0
                        }
                        pendingFit = ride
                    } catch (e: Exception) {
                        notify(e.message ?: "Fahrtdatei konnte nicht gelesen werden.")
                    }
                }
            }
        }

        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    val labels = listOf("Start", "Trainieren", "Karte", "Fahrten", "Mehr")
                    val icons = listOf(Icons.Default.Home, Icons.Default.FitnessCenter, Icons.Default.Map, Icons.Default.DirectionsBike, Icons.Default.Tune)
                    labels.forEachIndexed { index, label ->
                        NavigationBarItem(
                            selected = page == index,
                            onClick = { page = index },
                            icon = { Icon(icons[index], contentDescription = label) },
                            label = { Text(label, fontSize = 11.sp) },
                            alwaysShowLabel = true
                        )
                    }
                }
            }
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                when (page) {
                    0 -> HomeScreen(
                        rides = rides,
                        onGoPlan = { page = 1 },
                        onGoRides = { page = 3 }
                    )
                    1 -> PlanScreen(rides = rides, onOpenMap = { page = 2 })
                    2 -> RouteMapScreen(
                        bikeProfile = bikeProfile,
                        onBikeProfileChange = { updated ->
                            bikeProfile = updated
                            featureStore.saveBike(updated)
                        },
                        onRideRecorded = { recorded ->
                            val result = store.addOrMerge(recorded)
                            when (result) {
                                RideSaveResult.ADDED -> notify("GPS-Fahrt gespeichert. GPS-Daten enthalten keine Watt-, Kadenz- oder Pulsmessung.")
                                RideSaveResult.MERGED -> notify("GPS-Fahrt mit vorhandenem Eintrag zusammengeführt.")
                                RideSaveResult.ALREADY_IMPORTED -> notify("Diese GPS-Fahrt ist bereits vorhanden.")
                            }
                            result
                        },
                        onMessage = { notify(it) }
                    )
                    3 -> RidesScreen(
                        rides = rides,
                        onFitImport = { fitPicker.launch(arrayOf("application/octet-stream", "application/vnd.ant.fit", "application/gpx+xml", "application/xml", "text/xml", "*/*")) },
                        onHealthImport = { openHealthImport() },
                        onManualRide = { ride ->
                            scope.launch {
                                when (store.addOrMerge(ride)) {
                                    RideSaveResult.ADDED -> notify("Manuelle Fahrt gespeichert.")
                                    RideSaveResult.MERGED -> notify("Fahrt mit vorhandenem Eintrag zusammengeführt.")
                                    RideSaveResult.ALREADY_IMPORTED -> notify("Diese Fahrt ist bereits vorhanden.")
                                }
                            }
                        },
                        onRideClick = { selectedRide = it },
                        busy = healthBusy
                    )
                    else -> SettingsScreen(
                        themeMode = themeMode,
                        onThemeChange = { mode -> scope.launch { store.setThemeMode(mode) } },
                        onHealthConnect = { openHealthImport() },
                        bikeProfile = bikeProfile,
                        onBikeProfileChange = { updated ->
                            bikeProfile = updated
                            featureStore.saveBike(updated)
                        }
                    )
                }
            }
        }

        pendingFit?.let { ride ->
            AlertDialog(
                onDismissRequest = { pendingFit = null },
                title = { Text(if (ride.source.startsWith("GPX")) "GPX-Datei erkannt" else "FIT-Datei erkannt") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("${formatDistance(ride.distanceMeters)} · ${formatDuration(ride.durationSeconds)}")
                        Text("${ride.route.size} GPS-Punkte · ${ride.samples.size} Messpunkte")
                        if (ride.source.startsWith("GPX")) {
                            Text("GPX enthält normalerweise keine Watt-, Puls- oder Trittfrequenzdaten.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = fitWithoutMotor, onCheckedChange = { fitWithoutMotor = it })
                            Column {
                                Text("Ohne Motorunterstützung")
                                Text("Nur aktivieren, wenn die Fahrt tatsächlich ohne Motor gefahren wurde.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = fitIncludeInAnalysis, onCheckedChange = { fitIncludeInAnalysis = it })
                            Column {
                                Text("Für Trainingsanalyse freigeben")
                                Text(
                                    if (ride.source.startsWith("FIT")) {
                                        "Bei FIT-Dateien mit Wattdaten vorausgewählt. Du kannst die Freigabe hier abwählen."
                                    } else {
                                        "GPX enthält normalerweise keine Wattdaten. Die Freigabe bleibt deshalb standardmäßig aus."
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        scope.launch {
                            when (store.addOrMerge(ride.copy(
                                withoutMotor = fitWithoutMotor,
                                includeInTrainingAnalysis = fitIncludeInAnalysis
                            ))) {
                                RideSaveResult.ADDED -> notify("Fahrt lokal gespeichert.")
                                RideSaveResult.MERGED -> notify("Die Fahrt wurde mit einem vorhandenen Eintrag zusammengeführt.")
                                RideSaveResult.ALREADY_IMPORTED -> notify("Diese Datei wurde bereits importiert.")
                            }
                            pendingFit = null
                            page = 3
                        }
                    }) { Text("Übernehmen") }
                },
                dismissButton = { TextButton(onClick = { pendingFit = null }) { Text("Abbrechen") } }
            )
        }

        healthCandidates?.let { candidates ->
            AlertDialog(
                onDismissRequest = { if (importingHealthId == null) healthCandidates = null },
                title = { Text("Samsung-Health-Touren") },
                text = {
                    Column(Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
                        Text("Nur die Tour, die du antippst, wird importiert.", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = healthWithoutMotor, onCheckedChange = { healthWithoutMotor = it }, enabled = importingHealthId == null)
                            Column {
                                Text("Ohne Motorunterstützung", style = MaterialTheme.typography.bodyMedium)
                                Text("Standardmäßig aus – nur bei einer Fahrt ohne Motor aktivieren.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = healthIncludeInAnalysis, onCheckedChange = { healthIncludeInAnalysis = it }, enabled = importingHealthId == null)
                            Text("Ausgewählte Tour für Trainingsanalyse freigeben", style = MaterialTheme.typography.bodyMedium)
                        }
                        if (candidates.isEmpty()) Text("Keine Radtouren gefunden. Prüfe die Health-Connect-Synchronisierung.")
                        LazyColumn {
                            items(candidates, key = { it.recordId }) { candidate ->
                                val alreadyImported = rides.any { saved ->
                                    "health-connect:${candidate.recordId}" in saved.sourceId.split('|')
                                }
                                Row(
                                    Modifier.fillMaxWidth().clickable(enabled = importingHealthId == null) {
                                        pendingHealth = candidate
                                        importingHealthId = candidate.recordId
                                        scope.launch {
                                            try {
                                                // Ask for optional metrics only after one concrete activity was selected.
                                                val missing = HealthConnectGateway.metricPermissions - gateway.grantedPermissions()
                                                if (missing.isNotEmpty()) healthMetricPermissionLauncher.launch(missing)
                                                else requestRouteOrImport(candidate)
                                            } catch (e: Exception) {
                                                notify(e.message ?: "Die ausgewählte Tour konnte nicht vorbereitet werden.")
                                                pendingHealth = null
                                                importingHealthId = null
                                            }
                                        }
                                    }.padding(vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(candidate.name, fontWeight = FontWeight.SemiBold)
                                        val activityInfo = "${formatDate(candidate.startEpochMs)} · ${formatDuration(candidate.durationSeconds)}"
                                        Text(
                                            if (alreadyImported) "$activityInfo · bereits importiert – antippen, um fehlende Daten nachzuladen"
                                            else activityInfo,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (importingHealthId == candidate.recordId) {
                                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(
                                            if (alreadyImported) Icons.Default.Refresh else Icons.Default.Add,
                                            contentDescription = if (alreadyImported) "Fehlende Daten erneut laden" else "Diese Tour importieren",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { if (importingHealthId == null) healthCandidates = null }, enabled = importingHealthId == null) { Text("Schließen") } }
            )
        }

        healthInfo?.let { message ->
            AlertDialog(onDismissRequest = { healthInfo = null }, title = { Text("Samsung Health") },
                text = { Text(message) }, confirmButton = { TextButton(onClick = { healthInfo = null }) { Text("OK") } })
        }

        selectedRide?.let { ride ->
            RideDetailDialog(
                ride = ride,
                onDismiss = { selectedRide = null },
                onMotorAssistanceChange = { withoutMotor ->
                    val updated = ride.copy(withoutMotor = withoutMotor)
                    scope.launch {
                        try {
                            store.updateRide(updated)
                            selectedRide = updated
                            notify(if (withoutMotor) "Fahrt als Training ohne Motor markiert." else "Fahrt als motorunterstützt markiert.")
                        } catch (e: Exception) {
                            notify(e.message ?: "Die Fahrt konnte nicht aktualisiert werden.")
                        }
                    }
                },
                onAnalysisInclusionChange = { include ->
                    val updated = ride.copy(includeInTrainingAnalysis = include)
                    scope.launch {
                        try {
                            store.updateRide(updated)
                            selectedRide = updated
                            notify(if (include) "Fahrt für die lokale Trainingsanalyse freigegeben." else "Fahrt aus der Trainingsanalyse ausgeschlossen.")
                        } catch (e: Exception) {
                            notify(e.message ?: "Die Freigabe konnte nicht geändert werden.")
                        }
                    }
                },
                onPerceivedExertionChange = { rpe ->
                    val updated = ride.copy(perceivedExertion = rpe)
                    scope.launch {
                        try {
                            store.updateRide(updated)
                            selectedRide = updated
                            notify(if (rpe == null) "Belastungsbewertung entfernt." else "Belastungsbewertung gespeichert.")
                        } catch (e: Exception) {
                            notify(e.message ?: "Die Fahrt konnte nicht aktualisiert werden.")
                        }
                    }
                },
                onDelete = {
                    scope.launch {
                        store.deleteRide(ride.id)
                        selectedRide = null
                        notify("Fahrt gelöscht.")
                    }
                }
            )
        }
    }
}

private fun queryDisplayName(context: android.content.Context, uri: android.net.Uri): String {
    val cursor = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
    return cursor?.use { if (it.moveToFirst()) it.getString(0)?.takeIf(String::isNotBlank) ?: "Fahrt.fit" else "Fahrt.fit" } ?: "Fahrt.fit"
}

@Composable
private fun Header(title: String, subtitle: String? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.7).sp)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun HomeScreen(
    rides: List<Ride>,
    onGoPlan: () -> Unit,
    onGoRides: () -> Unit
) {
    val trainingRides = rides.filter { it.withoutMotor && !it.isTargetClimbTest }
    val totalKm = trainingRides.sumOf { it.distanceMeters ?: 0.0 } / 1000.0
    val totalAscent = trainingRides.sumOf { it.ascentMeters ?: 0.0 }
    val includesEstimatedValues = trainingRides.any { it.distanceEstimated || it.ascentEstimated }
    val latest = trainingRides.maxByOrNull { it.startEpochMs }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item { Header("BERGFORM", "Dein Training im Überblick") }
        item {
            Card(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                colors = CardDefaults.cardColors(containerColor = Pine),
                shape = RoundedCornerShape(24.dp)
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(color = Lime.copy(alpha = 0.18f), shape = CircleShape) {
                            Icon(Icons.Default.Flag, null, Modifier.padding(9.dp), tint = Lime)
                        }
                        Spacer(Modifier.width(10.dp))
                        Text("DEIN ZIEL", color = Lime, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "Trainingsziel selbst festlegen",
                        color = Color.White,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "BERGFORM schätzt die Dauer und erstellt deinen Trainingsplan.",
                        color = Color(0xFFD7E1D8),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(
                        onClick = onGoPlan,
                        colors = ButtonDefaults.buttonColors(containerColor = Lime, contentColor = Ink),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("Eigenes Ziel festlegen", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.width(8.dp))
                        Icon(Icons.Default.ArrowForward, null)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
        item {
            Column(Modifier.padding(horizontal = 18.dp)) {
                Text("Fahrten ohne Motorunterstützung", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(7.dp))
            }
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatCard("Fahrten", trainingRides.size.toString(), Icons.Default.DirectionsBike, Modifier.weight(1f))
                StatCard("Kilometer", String.format(Locale.GERMANY, "%.1f", totalKm), Icons.Default.Route, Modifier.weight(1f))
                StatCard("Höhenmeter", "${totalAscent.toInt()} m", Icons.Default.Terrain, Modifier.weight(1f))
            }
            if (includesEstimatedValues) {
                Text(
                    "Gesamtwerte enthalten GPS-Schätzungen.",
                    Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Letzte Fahrt", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = onGoRides) { Text("Alle anzeigen") }
            }
        }
        if (latest != null) item { RideRow(latest, Modifier.padding(horizontal = 16.dp)) }
        else item {
            Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(20.dp)) {
                    Icon(Icons.Default.AddRoad, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(8.dp))
                    Text("Noch keine Trainingsfahrt", fontWeight = FontWeight.SemiBold)
                    Text("FIT/GPX importieren oder Health-Tour auswählen.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun StatCard(label: String, value: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier = Modifier) {
    Surface(modifier, color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(12.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(19.dp))
            Spacer(Modifier.height(9.dp))
            Text(value, fontWeight = FontWeight.ExtraBold, fontSize = 19.sp, maxLines = 1)
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

@Composable
private fun PlanScreen(rides: List<Ride>, onOpenMap: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val planStore = remember { TrainingPlanStore(context) }
    val featureStore = remember { BergformFeatureStore(context) }
    val scope = rememberCoroutineScope()

    var manualFtpWatts by remember { mutableStateOf<Int?>(null) }
    var ftpLoaded by remember { mutableStateOf(false) }
    var goal by remember { mutableStateOf(featureStore.loadGoal()) }
    var goalPlan by remember {
        mutableStateOf(featureStore.loadGoalPlan()?.takeIf { saved ->
            val savedGoal = featureStore.loadGoal()
            savedGoal != null && saved.goalId == savedGoal.id &&
                saved.goalRevisionKey.startsWith(IndividualGoalPlanner.revisionKey(savedGoal)) &&
                saved.estimatedWeeksMin in 4..104 &&
                saved.estimatedWeeksMax in saved.estimatedWeeksMin..104
        })
    }
    var showGoalEditor by rememberSaveable { mutableStateOf(false) }
    var showFtpDialog by rememberSaveable { mutableStateOf(false) }
    var activeWorkout by remember { mutableStateOf<GoalWorkout?>(null) }
    var analysis by remember { mutableStateOf(TrainingAnalyst.analyze(emptyList(), null)) }
    var powerProfile by remember { mutableStateOf(emptyList<PowerBestEffort>()) }
    var weeklyLoads by remember { mutableStateOf(emptyList<WeeklyTrainingLoad>()) }
    var climbInsights by remember { mutableStateOf(emptyList<ClimbInsight>()) }

    LaunchedEffect(planStore) {
        runCatching { planStore.load().manualFtpWatts }
            .onSuccess { manualFtpWatts = it }
            .onFailure { Toast.makeText(context, it.message ?: "Trainingsdaten konnten nicht geladen werden.", Toast.LENGTH_LONG).show() }
        ftpLoaded = true
    }

    LaunchedEffect(rides, manualFtpWatts, ftpLoaded) {
        if (!ftpLoaded) return@LaunchedEffect
        val result = withContext(Dispatchers.Default) {
            val now = System.currentTimeMillis()
            val currentAnalysis = TrainingAnalyst.analyze(rides, manualFtpWatts, now)
            val approvedRides = rides.filter {
                it.withoutMotor && it.includeInTrainingAnalysis == true && !it.isTargetClimbTest
            }
            val recentPower = TrainingInsights.powerProfile(approvedRides, now, 28)
            val loads = TrainingInsights.weeklyLoad(approvedRides, now, currentAnalysis.ftpWatts)
            val climbs = TrainingInsights.climbInsights(approvedRides, now, 90)
            Quadruple(currentAnalysis, recentPower, loads, climbs)
        }
        analysis = result.first
        powerProfile = result.second
        weeklyLoads = result.third
        climbInsights = result.fourth
    }

    LaunchedEffect(goal, rides, analysis.ftpWatts, ftpLoaded) {
        if (!ftpLoaded) return@LaunchedEffect
        val currentGoal = goal
        if (currentGoal == null) {
            goalPlan = null
            featureStore.saveGoalPlan(null)
        } else {
            runCatching {
                withContext(Dispatchers.Default) {
                    IndividualGoalPlanner.generate(currentGoal, rides, analysis.ftpWatts)
                }
            }.onSuccess { freshPlan ->
                // Keep completion markers only when the actual workout prescription is unchanged.
                // The workout IDs alone are stable across edits, so they are not enough here.
                val previous = goalPlan?.takeIf {
                    it.goalId == freshPlan.goalId && it.goalRevisionKey == freshPlan.goalRevisionKey
                }
                val generated = freshPlan.copy(
                    completedWorkoutIds = IndividualGoalPlanner.preservedCompletionIds(previous, freshPlan)
                )
                goalPlan = generated
                featureStore.saveGoalPlan(generated)
            }.onFailure { error ->
                goalPlan = null
                Toast.makeText(context, error.message ?: "Trainingsplan konnte nicht berechnet werden.", Toast.LENGTH_LONG).show()
            }
        }
    }

    LazyColumn(contentPadding = PaddingValues(bottom = 28.dp)) {
        item { Header("Trainingsziel", "Dein Plan passt sich deinem Fortschritt an") }
        item {
            IndividualGoalCard(
                goal = goal,
                plan = goalPlan,
                onEdit = { showGoalEditor = true },
                onDelete = {
                    goal = null
                    goalPlan = null
                    featureStore.saveGoal(null)
                    featureStore.saveGoalPlan(null)
                },
                onOpenMap = onOpenMap,
                onStartWorkout = { activeWorkout = it },
                onWorkoutCompletionChanged = { workoutId, completed ->
                    val current = goalPlan
                    if (current != null) {
                        val updatedIds = current.completedWorkoutIds.toMutableSet().apply {
                            if (completed) add(workoutId) else remove(workoutId)
                        }
                        val updated = current.copy(completedWorkoutIds = updatedIds.toList())
                        goalPlan = updated
                        featureStore.saveGoalPlan(updated)
                    }
                }
            )
        }
        item {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Leistungsstand", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text("Aus deinen freigegebenen Fahrten", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { showFtpDialog = true }) { Text("FTP setzen") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("FTP", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(analysis.ftpWatts?.let { "$it W" } ?: "—", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                        Column(Modifier.weight(1f)) {
                            Text("Letzte 7 Tage", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${analysis.recentMinutes} min", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                    }
                    Text(analysis.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (analysis.ftpWatts == null) {
                        Text(
                            "Für eine automatische FTP-Schätzung benötigt BERGFORM eine freigegebene FIT-Fahrt mit mindestens 20 Minuten zusammenhängenden Wattdaten.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        item {
            TrainingInsightsCard(
                powerProfile = powerProfile,
                weeklyLoads = weeklyLoads,
                climbInsights = climbInsights,
                analysis = analysis
            )
        }
    }

    activeWorkout?.let { workout ->
        GoalWorkoutTimerDialog(
            workout = workout,
            ftpWatts = analysis.ftpWatts,
            onDismiss = { activeWorkout = null },
            onCompleted = {
                val current = goalPlan
                if (current != null && workout.id !in current.completedWorkoutIds) {
                    val updated = current.copy(completedWorkoutIds = current.completedWorkoutIds + workout.id)
                    goalPlan = updated
                    featureStore.saveGoalPlan(updated)
                }
            }
        )
    }

    if (showGoalEditor) {
        IndividualGoalEditorDialog(
            initial = goal,
            onDismiss = { showGoalEditor = false },
            onSave = { updated ->
                goal = updated
                featureStore.saveGoal(updated)
                showGoalEditor = false
            }
        )
    }

    if (showFtpDialog) {
        FtpDialog(
            currentValue = manualFtpWatts,
            onDismiss = { showFtpDialog = false },
            onSave = { value ->
                scope.launch {
                    runCatching {
                        planStore.save(TrainingPlanData(manualFtpWatts = value))
                    }.onSuccess {
                        manualFtpWatts = value
                        showFtpDialog = false
                    }.onFailure {
                        Toast.makeText(context, it.message ?: "FTP konnte nicht gespeichert werden.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
    }
}

private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

@Composable
private fun TrainingInsightsCard(
    powerProfile: List<PowerBestEffort>,
    weeklyLoads: List<WeeklyTrainingLoad>,
    climbInsights: List<ClimbInsight>,
    analysis: TrainingAnalysis
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp),
        shape = RoundedCornerShape(20.dp)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.QueryStats, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text("Trainingsübersicht", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    Text("Aus freigegebenen Fahrten · Bestwerte 4 Wochen", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "Weniger" else "Details")
                    Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val status = when {
                    analysis.highLoad -> "Hohe Last"
                    analysis.lowLoad -> "Wiedereinstieg"
                    analysis.heartRateConcern -> "Puls beachten"
                    analysis.recentRideCount == 0 -> "Noch offen"
                    else -> "Unauffällig"
                }
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(10.dp)) {
                    Text(status, Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    when {
                        analysis.highLoad -> "Belastung zuletzt deutlich erhöht – Erholung einplanen."
                        analysis.lowLoad -> "Umfang liegt unter deinem bisherigen Niveau – langsam steigern."
                        analysis.heartRateConcern -> "Puls bei ähnlicher Leistung zuletzt erhöht – Tagesform prüfen."
                        else -> "Keine deutliche Warnung aus den verfügbaren Trainingsdaten."
                    },
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (expanded) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("Leistungsbestwerte · letzte 4 Wochen", fontWeight = FontWeight.SemiBold)
                if (powerProfile.isEmpty()) {
                    Text("Noch keine geeigneten Wattdaten. Gib passende FIT-Fahrten unter „Fahrten“ für die Trainingsanalyse frei.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        powerProfile.forEach { effort ->
                            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("${effort.watts} W", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                Text(when (effort.seconds) { 5 -> "5 s"; 60 -> "1 min"; 300 -> "5 min"; else -> "20 min" }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("Belastung je Woche", fontWeight = FontWeight.SemiBold)
                WeeklyLoadChart(weeklyLoads)
                Text("Die Balken zeigen geschätzte Belastungspunkte, keine medizinische Fitness- oder Erholungsmessung.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("Erkannte Anstiege · letzte 90 Tage", fontWeight = FontWeight.SemiBold)
                if (climbInsights.isEmpty()) {
                    Text("Noch keine einzelnen Anstiege erkannt. Dafür braucht BERGFORM eine GPS-Route mit ausreichend Höhenpunkten.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    climbInsights.forEachIndexed { index, climb ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("${index + 1}.", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text("${String.format(Locale.GERMANY, "%.1f", climb.distanceKm)} km · +${climb.ascentMeters} hm", style = MaterialTheme.typography.bodySmall)
                                Text(formatDate(climb.dateEpochMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text("${String.format(Locale.GERMANY, "%.1f", climb.averageGradientPercent)} %", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WeeklyLoadChart(loads: List<WeeklyTrainingLoad>) {
    val maxLoad = (loads.maxOfOrNull { it.loadPoints } ?: 0).coerceAtLeast(1)
    Row(Modifier.fillMaxWidth().height(118.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
        loads.forEach { week ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Bottom) {
                Text(if (week.loadPoints > 0) "${week.loadPoints}" else "–", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                Box(
                    Modifier.fillMaxWidth(0.65f).height((6f + 46f * week.loadPoints / maxLoad).dp)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = if (week.weekOffset == 3) 1f else 0.55f), RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp))
                )
                Spacer(Modifier.height(5.dp))
                Text(if (week.weekOffset == 3) "Jetzt" else "-${3 - week.weekOffset}W", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("${week.minutes} min", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun FtpDialog(currentValue: Int?, onDismiss: () -> Unit, onSave: (Int?) -> Unit) {
    var value by rememberSaveable { mutableStateOf(currentValue?.toString() ?: "") }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("FTP hinterlegen") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("FTP aus aktuellem Test eintragen. Automatisch nutzt BERGFORM 95 % eines gleichmäßigen 20-Minuten-Abschnitts aus freigegebenen Fahrten ohne Motor (max. 5 s Messabstand).", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it.filter(Char::isDigit).take(3); error = null },
                    label = { Text("FTP in Watt") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val ftp = value.toIntOrNull()
                if (ftp == null || ftp !in 50..600) error = "Bitte einen Wert zwischen 50 und 600 W eingeben."
                else onSave(ftp)
            }) { Text("Speichern") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { onSave(null) }) { Text("Automatisch ermitteln") }
                TextButton(onClick = onDismiss) { Text("Abbrechen") }
            }
        }
    )
}

private data class GoalTimerPhase(
    val label: String,
    val seconds: Int,
    val zone: PowerZone,
    val lowWatts: Int? = null,
    val highWatts: Int? = null
) {
    fun wattTarget(ftpWatts: Int?): String = when {
        lowWatts != null && highWatts != null -> "$lowWatts–$highWatts W"
        lowWatts != null -> "$lowWatts W"
        else -> WorkoutPhase(label, seconds, zone).wattTarget(ftpWatts)
    }
}

private fun GoalWorkout.timerPhases(): List<GoalTimerPhase> = buildList {
    if (warmupMinutes > 0) add(GoalTimerPhase("Aufwärmen", warmupMinutes * 60, PowerZone.EASY))
    val workZone = when (kind) {
        GoalSessionKind.RECOVERY -> PowerZone.RECOVERY
        GoalSessionKind.ENDURANCE, GoalSessionKind.LONG_RIDE -> PowerZone.ENDURANCE
        GoalSessionKind.TEMPO -> PowerZone.TEMPO
        GoalSessionKind.CLIMB_INTERVALS -> PowerZone.THRESHOLD
    }
    repeat(rounds.coerceAtLeast(1)) { index ->
        add(GoalTimerPhase(
            if (rounds > 1) "Belastung ${index + 1}/$rounds" else "Hauptteil",
            workMinutes * 60,
            workZone,
            targetLowWatts,
            targetHighWatts
        ))
        if (recoveryMinutes > 0 && index < rounds - 1) {
            add(GoalTimerPhase("Erholung ${index + 1}/$rounds", recoveryMinutes * 60, PowerZone.RECOVERY))
        }
    }
    if (steadyMinutes > 0) add(GoalTimerPhase("Locker weiterfahren", steadyMinutes * 60, PowerZone.ENDURANCE))
    if (cooldownMinutes > 0) add(GoalTimerPhase("Ausrollen", cooldownMinutes * 60, PowerZone.RECOVERY))
}

@Composable
private fun GoalWorkoutTimerDialog(
    workout: GoalWorkout,
    ftpWatts: Int?,
    onDismiss: () -> Unit,
    onCompleted: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val phases = remember(workout) { workout.timerPhases() }
    var phaseIndex by rememberSaveable(workout.id) { mutableIntStateOf(0) }
    var remaining by rememberSaveable(workout.id) { mutableIntStateOf(phases.firstOrNull()?.seconds ?: 0) }
    var running by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    var completionReported by rememberSaveable(workout.id) { mutableStateOf(false) }

    LaunchedEffect(workout.id) {
        running = false
        phaseIndex = 0
        remaining = phases.firstOrNull()?.seconds ?: 0
        finished = false
        completionReported = false
    }
    DisposableEffect(running) {
        val window = (context as? Activity)?.window
        if (running) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    LaunchedEffect(running, phaseIndex, workout.id) {
        if (running && !finished && phases.isNotEmpty()) {
            val deadline = SystemClock.elapsedRealtime() + remaining * 1000L
            while (true) {
                val millisLeft = deadline - SystemClock.elapsedRealtime()
                remaining = ((millisLeft + 999L) / 1000L).coerceAtLeast(0L).toInt()
                if (millisLeft <= 0L) break
                kotlinx.coroutines.delay(minOf(250L, millisLeft))
            }
            if (phaseIndex < phases.lastIndex) {
                phaseIndex++
                remaining = phases[phaseIndex].seconds
            } else {
                remaining = 0
                finished = true
                running = false
            }
        }
    }
    LaunchedEffect(finished, completionReported) {
        if (finished && !completionReported) {
            completionReported = true
            onCompleted()
        }
    }

    val currentPhase = phases.getOrNull(phaseIndex)
    val totalSeconds = phases.sumOf { it.seconds }.coerceAtLeast(1)
    val completedSeconds = phases.take(phaseIndex).sumOf { it.seconds }
    val elapsedInPhase = (currentPhase?.seconds ?: 0) - remaining
    val progress = if (finished) 1f else ((completedSeconds + elapsedInPhase).toFloat() / totalSeconds).coerceIn(0f, 1f)
    Dialog(onDismissRequest = { running = false; onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("TRAINING", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        Text(workout.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold)
                    }
                    IconButton(onClick = { running = false; onDismiss() }) { Icon(Icons.Default.Close, "Training schließen") }
                }
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(8.dp))
                Spacer(Modifier.height(12.dp))
                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (finished) "Einheit abgeschlossen" else currentPhase?.label ?: "Bereit", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                        Text(String.format(Locale.GERMANY, "%02d:%02d", remaining / 60, remaining % 60), fontSize = 52.sp, fontWeight = FontWeight.ExtraBold)
                        Text("Abschnitt ${if (phases.isEmpty()) 0 else phaseIndex + 1} / ${phases.size} · ${workout.durationMinutes} min", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.height(8.dp))
                        Text(currentPhase?.wattTarget(ftpWatts) ?: "—", fontSize = 28.sp, fontWeight = FontWeight.ExtraBold, color = MaterialTheme.colorScheme.primary)
                        Text(currentPhase?.zone?.cue ?: "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { if (finished) onDismiss() else running = !running },
                    modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(if (running) Icons.Default.Pause else if (finished) Icons.Default.Check else Icons.Default.PlayArrow, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (running) "Pause" else if (finished) "Fertig" else "Training starten", fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        running = false
                        phaseIndex = 0
                        remaining = phases.firstOrNull()?.seconds ?: 0
                        finished = false
                        completionReported = false
                    }, modifier = Modifier.weight(1f)) { Text("Neustart") }
                    OutlinedButton(onClick = {
                        running = false
                        if (phaseIndex < phases.lastIndex) {
                            phaseIndex++
                            remaining = phases[phaseIndex].seconds
                        } else {
                            remaining = 0
                            finished = true
                        }
                    }, enabled = !finished, modifier = Modifier.weight(1f)) { Text("Weiter") }
                }
                Spacer(Modifier.height(14.dp))
                Text("Einheitsablauf", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                phases.forEachIndexed { index, phase ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(top = 5.dp),
                        color = if (index == phaseIndex && !finished) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("${index + 1}.", Modifier.width(28.dp), fontWeight = FontWeight.Bold)
                            Column(Modifier.weight(1f)) {
                                Text(phase.label, fontWeight = FontWeight.SemiBold)
                                Text(phase.zone.cue, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(phase.wattTarget(ftpWatts), fontWeight = FontWeight.Bold)
                                Text("${phase.seconds / 60} min", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RidesScreen(
    rides: List<Ride>,
    onFitImport: () -> Unit,
    onHealthImport: () -> Unit,
    onManualRide: (Ride) -> Unit,
    onRideClick: (Ride) -> Unit,
    busy: Boolean
) {
    var showManual by rememberSaveable { mutableStateOf(false) }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item { Header("Fahrten", "Deine Daten bleiben auf diesem Handy") }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onFitImport, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) {
                    Icon(Icons.Default.FileUpload, null); Spacer(Modifier.width(6.dp)); Text("FIT / GPX")
                }
                OutlinedButton(onClick = onHealthImport, modifier = Modifier.weight(1f), enabled = !busy, shape = RoundedCornerShape(14.dp)) {
                    if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Icon(Icons.Default.Favorite, null)
                    Spacer(Modifier.width(6.dp)); Text("Samsung Health", maxLines = 1)
                }
            }
        }
        item {
            OutlinedButton(onClick = { showManual = true }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Icon(Icons.Default.Add, null); Spacer(Modifier.width(6.dp)); Text("Fahrt manuell hinzufügen")
            }
        }
        item {
            Text("Samsung Health importiert nur die Touren, die du einzeln auswählst. Manuelle Fahrten können auch ohne Sensorwerte erfasst werden.", Modifier.padding(horizontal = 18.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (rides.isEmpty()) item {
            Surface(Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.DirectionsBike, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(8.dp)); Text("Noch keine Fahrten gespeichert", fontWeight = FontWeight.Bold)
                    Text("Importiere eine FIT-/GPX-Datei, wähle eine einzelne Health-Connect-Tour oder lege eine Fahrt manuell an.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        items(rides, key = { it.id }) { ride -> RideRow(ride, Modifier.padding(horizontal = 16.dp, vertical = 5.dp).clickable { onRideClick(ride) }) }
    }
    if (showManual) {
        ManualRideDialog(
            onDismiss = { showManual = false },
            onSave = { ride -> onManualRide(ride); showManual = false }
        )
    }
}

@Composable
private fun ManualRideDialog(onDismiss: () -> Unit, onSave: (Ride) -> Unit) {
    var title by rememberSaveable { mutableStateOf("Manuelle Fahrt") }
    var minutes by rememberSaveable { mutableStateOf("45") }
    var distanceKm by rememberSaveable { mutableStateOf("") }
    var ascent by rememberSaveable { mutableStateOf("") }
    var power by rememberSaveable { mutableStateOf("") }
    var heartRate by rememberSaveable { mutableStateOf("") }
    var exertion by rememberSaveable { mutableFloatStateOf(5f) }
    var includeRpe by rememberSaveable { mutableStateOf(false) }
    var includeInAnalysis by rememberSaveable { mutableStateOf(false) }
    var withoutMotor by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Fahrt manuell hinzufügen") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                OutlinedTextField(title, { title = it.take(40) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(minutes, { minutes = it.filter(Char::isDigit).take(4); error = null }, label = { Text("Fahrtdauer in Minuten *") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(distanceKm, { distanceKm = it.replace(',', '.').filter { c -> c.isDigit() || c == '.' }.take(7) }, label = { Text("Distanz km") }, singleLine = true, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    OutlinedTextField(ascent, { ascent = it.filter(Char::isDigit).take(5) }, label = { Text("Höhenmeter") }, singleLine = true, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(power, { power = it.filter(Char::isDigit).take(4) }, label = { Text("Ø Watt") }, singleLine = true, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    OutlinedTextField(heartRate, { heartRate = it.filter(Char::isDigit).take(3) }, label = { Text("Ø Puls") }, singleLine = true, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = includeRpe, onCheckedChange = { includeRpe = it })
                    Text("Anstrengung bewerten")
                }
                Text("Anstrengung: ${exertion.toInt()}/10", fontWeight = FontWeight.SemiBold, color = if (includeRpe) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                Slider(value = exertion, onValueChange = { exertion = it }, valueRange = 1f..10f, steps = 8, enabled = includeRpe)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = withoutMotor, onCheckedChange = { withoutMotor = it })
                    Column {
                        Text("Ohne Motorunterstützung")
                        Text("Nur aktivieren, wenn die Fahrt tatsächlich ohne Motor gefahren wurde.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = includeInAnalysis, onCheckedChange = { includeInAnalysis = it })
                    Text("Für Trainingsanalyse freigeben")
                }
                Text("Nur Werte eintragen, die du tatsächlich kennst. Leere Felder bleiben leer.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val duration = minutes.toIntOrNull()
                val distance = distanceKm.toDoubleOrNull()
                val elevation = ascent.toDoubleOrNull()
                val avgPower = power.toDoubleOrNull()
                val avgHr = heartRate.toDoubleOrNull()
                if (duration == null || duration !in 1..1440 || (distance != null && distance !in 0.1..2000.0) ||
                    (elevation != null && elevation !in 0.0..30000.0) || (avgPower != null && avgPower !in 1.0..2000.0) ||
                    (avgHr != null && avgHr !in 30.0..240.0)) {
                    error = "Bitte Dauer prüfen; Sensor- und Streckenwerte müssen plausibel sein."
                } else {
                    val now = System.currentTimeMillis()
                    val seconds = duration * 60.0
                    onSave(Ride(
                        source = title.ifBlank { "Manuelle Fahrt" },
                        sourceId = "manual:$now",
                        startEpochMs = now - seconds.toLong() * 1000L,
                        durationSeconds = seconds,
                        distanceMeters = distance?.times(1000.0),
                        ascentMeters = elevation,
                        avgPowerWatts = avgPower,
                        avgHeartRateBpm = avgHr,
                        withoutMotor = withoutMotor,
                        perceivedExertion = exertion.toInt().takeIf { includeRpe },
                        includeInTrainingAnalysis = includeInAnalysis
                    ))
                }
            }) { Text("Speichern") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } }
    )
}

@Composable
private fun RideRow(ride: Ride, modifier: Modifier = Modifier) {
    Card(modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
        Row(Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(12.dp)) {
                Icon(Icons.Default.DirectionsBike, null, Modifier.padding(12.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(ride.sourceLabel(), fontWeight = FontWeight.Bold)
                Text(
                    "${if (ride.startTimeKnown) formatDate(ride.startEpochMs) else "Zeitpunkt unbekannt"} · ${if (ride.withoutMotor) "ohne Motor" else "mit Motor"} · ${if (ride.includeInTrainingAnalysis == true) "Analyse freigegeben" else "Analyse ausgeschlossen"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text("${formatDistance(ride.distanceMeters)} · ${formatDuration(ride.durationSeconds)} · ${ride.ascentMeters?.let { "${it.toInt()} hm" } ?: "— hm"}", style = MaterialTheme.typography.bodySmall)
            }
            Icon(Icons.Default.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun RideDetailDialog(
    ride: Ride,
    onDismiss: () -> Unit,
    onMotorAssistanceChange: (Boolean) -> Unit,
    onAnalysisInclusionChange: (Boolean) -> Unit,
    onPerceivedExertionChange: (Int?) -> Unit,
    onDelete: () -> Unit
) {
    var confirmDelete by rememberSaveable(ride.id) { mutableStateOf(false) }
    var rpeValue by rememberSaveable(ride.id) { mutableFloatStateOf((ride.perceivedExertion ?: 5).toFloat()) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Fahrtdetails") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(if (ride.startTimeKnown) formatDate(ride.startEpochMs) else "Zeitpunkt nicht in der GPX-Datei enthalten", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                DetailLine("Quelle", ride.sourceLabel())
                DetailLine("Fahrrad", ride.bikeName)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Ohne Motorunterstützung", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                        Text("Bestimmt, ob die Fahrt als normale Radbelastung gilt.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                    }
                    Switch(checked = ride.withoutMotor, onCheckedChange = onMotorAssistanceChange)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Für Trainingsanalyse freigegeben", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                        Text("Nur freigegebene Fahrten beeinflussen FTP-Schätzung und Plananpassung.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                    }
                    Switch(checked = ride.includeInTrainingAnalysis == true, onCheckedChange = onAnalysisInclusionChange)
                }
                DetailLine(if (ride.distanceEstimated) "Distanz (aus GPS geschätzt)" else "Distanz", formatDistance(ride.distanceMeters))
                DetailLine("Fahrzeit", formatDuration(ride.durationSeconds))
                DetailLine("Bewegungszeit", formatDuration(ride.movingSeconds))
                DetailLine(
                    if (ride.ascentEstimated) "Höhenmeter (geschätzt)" else "Höhenmeter",
                    ride.ascentMeters?.let { "${it.toInt()} m" } ?: "Nicht vorhanden"
                )
                DetailLine("Ø Geschwindigkeit", ride.avgSpeedMps?.let { String.format(Locale.GERMANY, "%.1f km/h", it * 3.6) } ?: "Nicht vorhanden")
                DetailLine("Max. Geschwindigkeit", ride.maxSpeedMps?.let { String.format(Locale.GERMANY, "%.1f km/h", it * 3.6) } ?: "Nicht vorhanden")
                DetailLine("Ø Leistung", ride.avgPowerWatts?.let { "${it.toInt()} W" } ?: "Nicht vorhanden")
                DetailLine("Max. Leistung", ride.maxPowerWatts?.let { "${it.toInt()} W" } ?: "Nicht vorhanden")
                DetailLine("Ø Trittfrequenz", ride.avgCadenceRpm?.let { "${it.toInt()} rpm" } ?: "Nicht vorhanden")
                DetailLine("Max. Trittfrequenz", ride.maxCadenceRpm?.let { "${it.toInt()} rpm" } ?: "Nicht vorhanden")
                DetailLine("Ø Puls", ride.avgHeartRateBpm?.let { "${it.toInt()} bpm" } ?: "Nicht vorhanden")
                DetailLine("Max. Puls", ride.maxHeartRateBpm?.let { "${it.toInt()} bpm" } ?: "Nicht vorhanden")
                DetailLine("Kalorien", ride.caloriesKcal?.let { "${it.toInt()} kcal" } ?: "Nicht vorhanden")
                if (ride.isTargetClimbTest) DetailLine("Stopps am Zielanstieg", ride.climbStops?.toString() ?: "Nicht angegeben")
                DetailLine("Datenpunkte", "${ride.samples.size} Messungen · ${ride.route.size} GPS-Punkte")
                val report = remember(ride) { TrainingInsights.rideReport(ride) }
                Spacer(Modifier.height(10.dp))
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Fahrtbericht", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                        Text(report.headline, style = MaterialTheme.typography.bodySmall)
                        report.observations.forEach { observation ->
                            Text("• $observation", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(report.nextStep, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("Subjektive Anstrengung", fontWeight = FontWeight.Bold)
                Text(ride.perceivedExertion?.let { "$it/10 · 1 sehr leicht, 10 maximal" } ?: "Noch nicht bewertet · 1 sehr leicht, 10 maximal", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Slider(value = rpeValue, onValueChange = { rpeValue = it }, valueRange = 1f..10f, steps = 8)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onPerceivedExertionChange(null) }, modifier = Modifier.weight(1f)) { Text("Entfernen") }
                    Button(onClick = { onPerceivedExertionChange(rpeValue.toInt()) }, modifier = Modifier.weight(1f)) { Text("RPE speichern") }
                }
                if (ride.samples.any { it.powerWatts != null }) {
                    Spacer(Modifier.height(8.dp)); Text("Leistungsverlauf", fontWeight = FontWeight.Bold)
                    MiniChart(ride.samples.map { it.powerWatts }, "W")
                }
                if (ride.samples.any { it.heartRateBpm != null }) {
                    Spacer(Modifier.height(8.dp)); Text("Pulsverlauf", fontWeight = FontWeight.Bold)
                    MiniChart(ride.samples.map { it.heartRateBpm }, "bpm")
                }
                if (ride.samples.any { it.speedMps != null }) {
                    Spacer(Modifier.height(8.dp)); Text("Geschwindigkeitsverlauf", fontWeight = FontWeight.Bold)
                    MiniChart(ride.samples.map { it.speedMps?.times(3.6) }, "km/h")
                }
                if (ride.samples.any { it.cadenceRpm != null }) {
                    Spacer(Modifier.height(8.dp)); Text("Trittfrequenzverlauf", fontWeight = FontWeight.Bold)
                    MiniChart(ride.samples.map { it.cadenceRpm }, "rpm")
                }
                val sampleAltitudes = ride.samples.mapNotNull { it.altitudeMeters }
                val routeAltitudes = ride.route.mapNotNull { it.altitudeMeters }
                val altitudeValues = if (routeAltitudes.size > sampleAltitudes.size) routeAltitudes else sampleAltitudes
                if (altitudeValues.size >= 2) {
                    Spacer(Modifier.height(8.dp)); Text("Höhenverlauf", fontWeight = FontWeight.Bold)
                    MiniChart(altitudeValues.map { it }, "m")
                }
                if (ride.route.size >= 2) {
                    Spacer(Modifier.height(8.dp)); Text("GPS-Streckenverlauf", fontWeight = FontWeight.Bold)
                    RoutePreview(ride.route)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Schließen") } },
        dismissButton = { TextButton(onClick = { confirmDelete = true }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Löschen") } }
    )
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Fahrt löschen?") },
            text = { Text("Diese Fahrt wird aus BERGFORM auf diesem Handy entfernt.") },
            confirmButton = { TextButton(onClick = onDelete, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Endgültig löschen") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Abbrechen") } }
        )
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Text(value, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
    }
}

private fun downsampleSeries(values: List<Double?>, maxPoints: Int = 400): List<Double?> {
    if (values.size <= maxPoints) return values
    val bucketSize = kotlin.math.ceil(values.size.toDouble() / (maxPoints / 2.0)).toInt().coerceAtLeast(1)
    return values.chunked(bucketSize).flatMap { bucket ->
        val valid = bucket.mapIndexedNotNull { index, value ->
            value?.takeIf { it.isFinite() }?.let { index to it }
        }
        when {
            valid.isEmpty() -> listOf(null)
            valid.size == 1 -> listOf(valid.first().second)
            else -> {
                val low = valid.minBy { it.second }
                val high = valid.maxBy { it.second }
                listOf(low, high).sortedBy { it.first }.map { it.second }
            }
        }
    }
}

@Composable
private fun MiniChart(values: List<Double?>, unit: String) {
    val data = remember(values) { downsampleSeries(values) }
    val valid = data.filterNotNull().filter { it.isFinite() }
    if (valid.size < 2) return
    val minV = valid.minOrNull() ?: 0.0
    val maxV = valid.maxOrNull() ?: 0.0
    val span = (maxV - minV).coerceAtLeast(1.0)
    Column {
        val chartColor = MaterialTheme.colorScheme.primary
        Canvas(Modifier.fillMaxWidth().height(86.dp)) {
            val path = Path()
            var drawingSegment = false
            data.forEachIndexed { index, value ->
                if (value == null || !value.isFinite()) {
                    drawingSegment = false
                } else {
                    val x = size.width * index / (data.size - 1).toFloat()
                    val y = size.height - ((value - minV) / span).toFloat() * (size.height - 8f) - 4f
                    if (drawingSegment) path.lineTo(x, y) else path.moveTo(x, y)
                    drawingSegment = true
                }
            }
            drawPath(path, chartColor, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3f, cap = StrokeCap.Round))
        }
        Text("${minV.toInt()}–${maxV.toInt()} $unit", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RoutePreview(points: List<TrackPoint>) {
    val meanLatitude = points.map { it.latitude }.average()
    val longitudeScale = kotlin.math.cos(Math.toRadians(meanLatitude)).coerceAtLeast(0.01)
    val xValues = points.map { it.longitude * longitudeScale }
    val yValues = points.map { it.latitude }
    val minX = xValues.minOrNull() ?: 0.0
    val maxX = xValues.maxOrNull() ?: 0.0
    val minY = yValues.minOrNull() ?: 0.0
    val maxY = yValues.maxOrNull() ?: 0.0
    val spanX = (maxX - minX).coerceAtLeast(0.000001)
    val spanY = (maxY - minY).coerceAtLeast(0.000001)
    val routeColor = MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxWidth().height(150.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(14.dp)).padding(12.dp)) {
        val inset = 8f
        val availableWidth = (size.width - inset * 2).coerceAtLeast(1f)
        val availableHeight = (size.height - inset * 2).coerceAtLeast(1f)
        val scale = minOf(availableWidth / spanX.toFloat(), availableHeight / spanY.toFloat())
        val drawnWidth = spanX.toFloat() * scale
        val drawnHeight = spanY.toFloat() * scale
        val offsetX = (size.width - drawnWidth) / 2f
        val offsetY = (size.height - drawnHeight) / 2f
        val path = Path()
        points.forEachIndexed { index, point ->
            val x = offsetX + (xValues[index] - minX).toFloat() * scale
            val y = size.height - offsetY - (yValues[index] - minY).toFloat() * scale
            if (index == 0 || point.segmentStart) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, routeColor, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 4f, cap = StrokeCap.Round))
    }
    Text("Schematische GPS-Spur (ohne Online-Karte)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SettingsScreen(
    themeMode: String,
    onThemeChange: (String) -> Unit,
    onHealthConnect: () -> Unit,
    bikeProfile: BikeEquipmentProfile,
    onBikeProfileChange: (BikeEquipmentProfile) -> Unit
) {
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item { Header("Einstellungen", "Einfach, lokal und ohne Hintergrund-Sync") }
        item {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(18.dp)) {
                    Text("Darstellung", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(10.dp))
                    listOf("system" to "Wie das Handy", "light" to "Hell", "dark" to "Dunkel").forEach { (value, label) ->
                        Row(Modifier.fillMaxWidth().clickable { onThemeChange(value) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = themeMode == value, onClick = { onThemeChange(value) })
                            Text(label)
                        }
                    }
                }
            }
        }
        item {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Ausrüstung", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    Text(bikeProfile.name, fontWeight = FontWeight.SemiBold)
                    Text("${bikeProfile.batteryCapacityWh} Wh · ${bikeProfile.wheelSizeInches} Zoll · ca. ${bikeProfile.approximateWeightKg} kg", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Akku montiert")
                            Text(if (bikeProfile.batteryInstalled) "Motorunterstützte Fahrten werden separat geführt." else "Fahrten werden als ohne Motorunterstützung klassifiziert.", style = MaterialTheme.typography.labelSmall)
                        }
                        Switch(checked = bikeProfile.batteryInstalled, onCheckedChange = { onBikeProfileChange(bikeProfile.copy(batteryInstalled = it)) })
                    }
                    HorizontalDivider()
                    Text("Sportsline E15.9 · nicht verbunden", fontWeight = FontWeight.SemiBold)
                    Text("Der Ergometer bleibt vollständig manuell. BERGFORM zeigt Trainingsvorgaben; Displaywerte werden weder übertragen noch als Istwerte gespeichert.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            Card(Modifier.fillMaxWidth().padding(16.dp), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(18.dp)) {
                    Text("Datenquellen", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text("FIT- und GPX-Dateien werden direkt auf diesem Gerät ausgewertet. Samsung-Health-Touren werden über Health Connect einzeln ausgewählt.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(onClick = onHealthConnect, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Favorite, null); Spacer(Modifier.width(8.dp)); Text("Samsung-Health-Touren auswählen")
                    }
                }
            }
        }
        item {
            Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(18.dp)) {
                    Text("Datenschutz", fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    Text("Kein Konto. Fahrten und Einstellungen bleiben lokal. Online-Karten laden Kartendaten; bei der Routenberechnung werden Wegpunkte an BRouter gesendet. FIT/GPX wird lokal ausgewertet. Health-Connect-Daten liest BERGFORM nur nach deiner Auswahl.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item { Text("BERGFORM · Version 2.1.1", Modifier.padding(22.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall) }
    }
}

private fun Ride.sourceLabel(): String = source.split(" + ")
    .map { it.substringBefore(" · ") }
    .distinct()
    .joinToString(" + ")

private fun formatDistance(meters: Double?): String = meters?.let { String.format(Locale.GERMANY, "%.2f km", it / 1000.0) } ?: "— km"
private fun formatDuration(seconds: Double?): String {
    if (seconds == null || seconds <= 0) return "—"
    val total = seconds.toLong(); val h = total / 3600; val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "${h} h ${m} min" else if (m > 0) "$m min ${s} s" else "$s s"
}
private fun formatDate(epochMs: Long): String = SimpleDateFormat("dd.MM.yyyy · HH:mm", Locale.GERMANY).format(Date(epochMs))
