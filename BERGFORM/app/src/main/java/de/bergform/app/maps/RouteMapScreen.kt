package de.bergform.app.maps

import android.Manifest
import android.content.Context
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.GpsFixed
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import de.bergform.app.data.BergformFeatureStore
import de.bergform.app.data.BikeEquipmentProfile
import de.bergform.app.data.IndividualGoalType
import de.bergform.app.data.IndividualTrainingGoal
import de.bergform.app.data.BRouterRoutingClient
import de.bergform.app.data.PlannedRoute
import de.bergform.app.data.RouteDraft
import de.bergform.app.data.RouteWaypoint
import de.bergform.app.data.RouteGeometry
import de.bergform.app.data.Ride
import de.bergform.app.data.RideSaveResult
import de.bergform.app.data.TrackPoint
import de.bergform.app.data.distanceBetweenMeters
import de.bergform.app.data.toGpx
import de.bergform.app.recording.RideRecordingRuntime
import de.bergform.app.recording.RideRecordingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.lineCap
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineJoin
import org.maplibre.android.style.layers.PropertyFactory.lineWidth
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val BERGFORM_MAP_STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"

@Composable
fun RouteMapScreen(
    bikeProfile: BikeEquipmentProfile,
    onBikeProfileChange: (BikeEquipmentProfile) -> Unit,
    onRideRecorded: suspend (Ride) -> RideSaveResult,
    onMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val featureStore = remember { BergformFeatureStore(context) }
    val recording by RideRecordingRuntime.state.collectAsState()
    val completedRide by RideRecordingRuntime.completedRide.collectAsState()
    val initialRoutes = remember { featureStore.loadSavedRoutes().sortedByDescending { it.createdAtEpochMs } }
    val initialDraft = remember { featureStore.loadRouteDraft() }
    val activeGoal = remember { featureStore.loadGoal() }
    var waypoints by remember { mutableStateOf(initialDraft.waypoints) }
    var route by remember { mutableStateOf(initialRoutes.firstOrNull { it.id == initialDraft.selectedRouteId }) }
    var navigationActive by remember { mutableStateOf(initialDraft.navigationActive) }
    var pendingNavigationStart by remember { mutableStateOf(false) }
    var pendingRecoveryResume by remember { mutableStateOf(false) }
    var savedRoutes by remember { mutableStateOf(initialRoutes) }
    var focusOn by remember { mutableStateOf(initialDraft.waypoints.firstOrNull()) }
    var completedSaveError by remember { mutableStateOf<String?>(null) }
    var savingCompletedRide by remember { mutableStateOf(false) }
    var routeBusy by remember { mutableStateOf(false) }
    var loopDistance by remember(activeGoal?.id) {
        mutableStateOf(
            activeGoal?.takeIf { it.type != IndividualGoalType.CLIMB }?.targetDistanceKm?.let { String.format(Locale.US, "%.1f", it.coerceIn(5.0, 250.0)) }
                ?: activeGoal?.takeIf { it.type != IndividualGoalType.CLIMB }?.targetDurationMinutes?.let { String.format(Locale.US, "%.1f", (it / 60.0 * 16.0).coerceIn(5.0, 250.0)) }
                ?: "35"
        )
    }
    var exportRoute by remember { mutableStateOf<PlannedRoute?>(null) }

    LaunchedEffect(Unit) {
        RideRecordingRuntime.refreshRecovery(context)
    }
    LaunchedEffect(waypoints, route?.id, navigationActive) {
        featureStore.saveRouteDraft(RouteDraft(waypoints, route?.id, navigationActive))
    }
    suspend fun persistCompletedRide(ride: Ride) {
        if (savingCompletedRide) return
        savingCompletedRide = true
        completedSaveError = null
        try {
            onRideRecorded(ride)
            RideRecordingRuntime.clearCompleted(context)
            navigationActive = false
        } catch (error: Exception) {
            completedSaveError = error.message ?: "GPS-Fahrt konnte nicht gespeichert werden."
        } finally {
            savingCompletedRide = false
        }
    }
    LaunchedEffect(completedRide?.id) {
        completedRide?.let { persistCompletedRide(it) }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gpx+xml")) { uri ->
        val selected = exportRoute
        if (uri != null && selected != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(selected.toGpx()) }
                    ?: throw IllegalStateException("Die GPX-Datei konnte nicht geschrieben werden.")
            }.onSuccess { onMessage("GPX-Route exportiert.") }
                .onFailure { onMessage(it.message ?: "GPX-Export fehlgeschlagen.") }
        }
        exportRoute = null
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true || grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true) {
            val location = lastKnownLocation(context)
            if (location != null) {
                val start = RouteWaypoint(location.latitude, location.longitude, "Start")
                waypoints = listOf(start)
                focusOn = start
                route = null
                navigationActive = false
            } else onMessage("Noch kein GPS-Fix vorhanden. Aktiviere den Standort und versuche es draußen erneut.")
        } else onMessage("Ohne Standortfreigabe kann BERGFORM keinen GPS-Startpunkt verwenden oder aufzeichnen.")
    }

    val recordPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val preciseGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (preciseGranted) {
            if (pendingRecoveryResume) {
                navigationActive = navigationActive && route != null
                RideRecordingService.resume(context)
            } else {
                navigationActive = pendingNavigationStart && route != null
                RideRecordingService.start(context, bikeProfile)
            }
        } else {
            navigationActive = false
            onMessage("Für eine brauchbare GPS-Fahrtaufzeichnung braucht BERGFORM präzisen Standortzugriff. Bitte aktiviere 'Genauer Standort' in den App-Berechtigungen.")
        }
        pendingNavigationStart = false
        pendingRecoveryResume = false
    }

    fun startFreeRideRecording(forNavigation: Boolean = false) {
        val fineGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        pendingNavigationStart = forNavigation
        pendingRecoveryResume = false
        if (fineGranted) {
            navigationActive = forNavigation && route != null
            RideRecordingService.start(context, bikeProfile)
        } else {
            recordPermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(0.44f)) {
            RouteMapView(
                plannedRoutePoints = route?.points.orEmpty(),
                recordedRoutePoints = recording.points,
                markerPoints = waypoints,
                focusOn = focusOn,
                followLocation = recording.points.lastOrNull()?.takeIf { recording.isRecording && recording.points.size % 5 == 0 },
                currentPosition = recording.points.lastOrNull()?.takeIf { recording.isRecording },
                onMapTap = { tapped ->
                    if (!recording.isRecording) {
                        if (waypoints.size >= 12) onMessage("Maximal 12 Wegpunkte pro Route. Entferne zuerst einen Punkt.")
                        else {
                            waypoints = relabelWaypoints(waypoints + tapped)
                            route = null
                            navigationActive = false
                            focusOn = tapped
                        }
                    }
                }
            )
            Surface(
                Modifier.align(Alignment.TopStart).padding(10.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
            ) {
                Text("Karte · OpenStreetMap", Modifier.padding(horizontal = 12.dp, vertical = 7.dp), style = MaterialTheme.typography.labelMedium)
            }
            Surface(
                Modifier.align(Alignment.BottomStart).padding(10.dp),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
            ) {
                Text("OpenFreeMap © OpenMapTiles · Daten: © OpenStreetMap-Mitwirkende", Modifier.padding(horizontal = 8.dp, vertical = 5.dp), style = MaterialTheme.typography.labelSmall)
            }
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(0.56f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Strecke planen", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text("Wegpunkte auf der Karte antippen.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = {
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        ) {
                            val location = lastKnownLocation(context)
                            if (location != null) {
                                val start = RouteWaypoint(location.latitude, location.longitude, "Start")
                                waypoints = listOf(start)
                                focusOn = start
                                route = null
                                navigationActive = false
                            } else onMessage("Noch kein GPS-Fix vorhanden. Standort aktivieren und erneut versuchen.")
                        } else locationPermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }) {
                        Icon(Icons.Default.GpsFixed, null); Spacer(Modifier.width(4.dp)); Text("GPS-Start")
                    }
                }
            }
            item {
                if (!recording.isRecording) {
                    OutlinedButton(
                        onClick = { startFreeRideRecording(forNavigation = false) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.GpsFixed, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Freie Fahrt ohne Route aufzeichnen")
                    }
                }
            }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Wegpunkte: ${waypoints.size}", fontWeight = FontWeight.SemiBold)
                        waypoints.forEachIndexed { index, point ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("${index + 1}. ${point.label.ifBlank { "Wegpunkt" }}", style = MaterialTheme.typography.bodyMedium)
                                    Text("${point.latitude.formatCoord()}, ${point.longitude.formatCoord()}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                IconButton(
                                    onClick = {
                                        val updated = waypoints.toMutableList().apply { add(index - 1, removeAt(index)) }
                                        waypoints = relabelWaypoints(updated)
                                        route = null
                                        navigationActive = false
                                    }, enabled = index > 0 && !recording.isRecording
                                ) { Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Wegpunkt nach oben") }
                                IconButton(
                                    onClick = {
                                        val updated = waypoints.toMutableList().apply { add(index + 1, removeAt(index)) }
                                        waypoints = relabelWaypoints(updated)
                                        route = null
                                        navigationActive = false
                                    }, enabled = index < waypoints.lastIndex && !recording.isRecording
                                ) { Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Wegpunkt nach unten") }
                                IconButton(
                                    onClick = {
                                        waypoints = relabelWaypoints(waypoints.filterIndexed { pointIndex, _ -> pointIndex != index })
                                        route = null
                                        navigationActive = false
                                    }, enabled = !recording.isRecording
                                ) { Icon(Icons.Default.Delete, contentDescription = "Wegpunkt entfernen") }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { waypoints = emptyList(); route = null; navigationActive = false; focusOn = null }, enabled = waypoints.isNotEmpty(), modifier = Modifier.weight(1f)) {
                                Icon(Icons.Default.Delete, null); Spacer(Modifier.width(5.dp)); Text("Zurücksetzen")
                            }
                            OutlinedButton(onClick = { waypoints = relabelWaypoints(waypoints.dropLast(1)); route = null; navigationActive = false }, enabled = waypoints.isNotEmpty(), modifier = Modifier.weight(1f)) {
                                Text("Letzten Punkt entfernen")
                            }
                            Button(
                                onClick = {
                                    val selected = waypoints
                                    scope.launch {
                                        routeBusy = true
                                        try {
                                            val planned = withContext(Dispatchers.IO) {
                                                val router = BRouterRoutingClient()
                                                (activeGoal?.let { router.routeForGoal(selected, it, "BERGFORM-Zielroute") }
                                                    ?: router.route(selected)).also(featureStore::saveRoute)
                                            }
                                            route = planned
                                            navigationActive = false
                                            savedRoutes = featureStore.loadSavedRoutes().sortedByDescending { it.createdAtEpochMs }
                                            focusOn = planned.waypoints.firstOrNull()
                                            onMessage("Route berechnet und lokal gespeichert.")
                                        } catch (error: Exception) {
                                            onMessage(error.message ?: "Route konnte nicht berechnet werden.")
                                        } finally { routeBusy = false }
                                    }
                                },
                                enabled = waypoints.size >= 2 && !routeBusy,
                                modifier = Modifier.weight(1f)
                            ) {
                                if (routeBusy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                else Icon(Icons.Default.Navigation, null)
                                Spacer(Modifier.width(5.dp)); Text(if (routeBusy) "Vergleiche …" else "Route")
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = loopDistance,
                                onValueChange = { input -> loopDistance = input.filter { it.isDigit() || it == '.' || it == ',' }.take(5) },
                                label = { Text("Rundtour km") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                            OutlinedButton(onClick = {
                                val start = waypoints.firstOrNull()
                                val distance = loopDistance.replace(',', '.').toDoubleOrNull()
                                if (start == null) onMessage("Lege zuerst einen Startpunkt über GPS oder einen Kartentipp fest.")
                                else if (distance == null || distance !in 5.0..250.0) onMessage("Rundtouren müssen zwischen 5 und 250 km liegen.")
                                else {
                                    scope.launch {
                                        routeBusy = true
                                        try {
                                            val generated = withContext(Dispatchers.IO) {
                                                val router = BRouterRoutingClient()
                                                val loopPoints = router.loopWaypoints(start, distance)
                                                (activeGoal?.let { router.routeForGoal(loopPoints, it, "BERGFORM-Zielrundtour") }
                                                    ?: router.route(loopPoints, "BERGFORM-Rundtour")).also(featureStore::saveRoute)
                                            }
                                            route = generated
                                            navigationActive = false
                                            waypoints = generated.waypoints
                                            savedRoutes = featureStore.loadSavedRoutes().sortedByDescending { it.createdAtEpochMs }
                                            focusOn = generated.waypoints.firstOrNull()
                                            onMessage("Rundtour berechnet: ${formatKm(generated.distanceMeters)}. Die tatsächliche Länge hängt vom Wegenetz ab.")
                                        } catch (error: Exception) {
                                            onMessage(error.message ?: "Rundtour konnte nicht berechnet werden.")
                                        } finally { routeBusy = false }
                                    }
                                }
                            }, enabled = waypoints.isNotEmpty() && !routeBusy) { Text("Rundtour") }
                        }
                        Text("Trekkingrad · Radwege und gut fahrbare Straßen.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            route?.let { planned ->
                item {
                    Card(shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(planned.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                RouteMetric("Distanz", formatKm(planned.distanceMeters))
                                RouteMetric("Anstieg", planned.ascentMeters?.let { "${it.roundToInt()} m" } ?: "—")
                                RouteMetric("ca. Zeit", planned.estimatedDurationSeconds?.let(::formatDuration) ?: "—")
                            }
                            Text("Zeit ist geschätzt.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            activeGoal?.let { goal ->
                                Text(goalRouteDescription(goal), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { exportRoute = planned; exportLauncher.launch("${planned.name.replace(' ', '-')}.gpx") }, modifier = Modifier.weight(1f)) {
                                    Icon(Icons.Default.SaveAlt, null); Spacer(Modifier.width(5.dp)); Text("GPX exportieren")
                                }
                                Button(
                                    onClick = { startFreeRideRecording(forNavigation = true) },
                                    modifier = Modifier.weight(1f),
                                    enabled = !recording.isRecording
                                ) { Text("Losfahren") }
                            }
                            if (planned.instructions.isNotEmpty()) {
                                HorizontalDivider()
                                Text("Abbiegehinweise", fontWeight = FontWeight.SemiBold)
                                planned.instructions.take(8).forEachIndexed { index, instruction ->
                                    Text("${index + 1}. ${instruction.text}", style = MaterialTheme.typography.bodySmall)
                                }
                                if (planned.instructions.size > 8) Text("+ ${planned.instructions.size - 8} weitere Hinweise", style = MaterialTheme.typography.labelSmall)
                            } else Text("Keine Abbiegehinweise verfügbar. Die Route bleibt als GPS-Spur nutzbar.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            if (savedRoutes.isNotEmpty()) {
                item {
                    Card(shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.History, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text("Gespeicherte Routen", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                            }
                            savedRoutes.take(8).forEach { saved ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(saved.name, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                        Text("${formatKm(saved.distanceMeters)} · ${saved.waypoints.size} Wegpunkte", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    TextButton(onClick = {
                                        route = saved
                                        waypoints = saved.waypoints
                                        navigationActive = false
                                        focusOn = saved.waypoints.firstOrNull()
                                    }) { Text("Öffnen") }
                                    IconButton(onClick = {
                                        featureStore.deleteRoute(saved.id)
                                        savedRoutes = featureStore.loadSavedRoutes().sortedByDescending { it.createdAtEpochMs }
                                        if (route?.id == saved.id) {
                                            route = null
                                            navigationActive = false
                                        }
                                    }) { Icon(Icons.Default.Delete, contentDescription = "Route löschen") }
                                }
                            }
                        }
                    }
                }
            }
            if (recording.isRecording && navigationActive && route != null) {
                val currentPoint = recording.points.lastOrNull()
                val hint = currentPoint?.let { nextRouteInstruction(route!!, it) }
                val routeDeviation = currentPoint?.let { distanceToRouteMeters(route!!, it) }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer), shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Text-Navigation", fontWeight = FontWeight.Bold)
                            if (hint != null) {
                                Text(hint.first, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text("Noch etwa ${if (hint.second < 1000.0) "${hint.second.roundToInt()} m" else formatKm(hint.second)} bis zum Hinweis", style = MaterialTheme.typography.bodySmall)
                            } else {
                                Text("Keine weiteren Hinweise. Folge der Route und achte auf den Verkehr.", style = MaterialTheme.typography.bodySmall)
                            }
                            if (routeDeviation != null && routeDeviation > 100.0) {
                                Text("Du bist etwa ${routeDeviation.roundToInt()} m von der geplanten Strecke entfernt.", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                                OutlinedButton(
                                    onClick = {
                                        val position = currentPoint
                                        val destination = route?.waypoints?.lastOrNull()
                                        if (position != null && destination != null) scope.launch {
                                            routeBusy = true
                                            try {
                                                val updated = withContext(Dispatchers.IO) {
                                                    val router = BRouterRoutingClient()
                                                    val remaining = listOf(RouteWaypoint(position.latitude, position.longitude, "Hier"), destination)
                                                    (activeGoal?.let { router.routeForGoal(remaining, it, "BERGFORM-Zielroute ab hier") }
                                                        ?: router.route(remaining, "BERGFORM-Route ab hier")).also(featureStore::saveRoute)
                                                }
                                                route = updated
                                                waypoints = updated.waypoints
                                                savedRoutes = featureStore.loadSavedRoutes().sortedByDescending { it.createdAtEpochMs }
                                                onMessage("Route ab deinem aktuellen Standort neu berechnet.")
                                            } catch (error: Exception) {
                                                onMessage(error.message ?: "Neuberechnung fehlgeschlagen. Du kannst der gespeicherten Route weiter folgen.")
                                            } finally { routeBusy = false }
                                        }
                                    },
                                    enabled = !routeBusy
                                ) { Text("Route ab hier neu berechnen") }
                            }
                        }
                    }
                }
            }
            if (recording.recoveryAvailable && !recording.isRecording) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer), shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text("GPS-Zwischenstand gefunden", fontWeight = FontWeight.Bold)
                            Text("${formatKm(recording.recoveryDistanceMeters)} · ${formatDuration(recording.recoveryElapsedSeconds.toDouble())} gesichert.", style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    val fineGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                                    pendingRecoveryResume = true
                                    pendingNavigationStart = false
                                    if (fineGranted) {
                                        navigationActive = navigationActive && route != null
                                        pendingRecoveryResume = false
                                        RideRecordingService.resume(context)
                                    } else recordPermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                                }, modifier = Modifier.weight(1f)) { Text("Fortsetzen") }
                                TextButton(onClick = { RideRecordingRuntime.discardRecovery(context) }) { Text("Verwerfen") }
                            }
                        }
                    }
                }
            }
            if (recording.isRecording) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer), shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("GPS-Aufzeichnung läuft", fontWeight = FontWeight.Bold)
                            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                RouteMetric("Distanz", formatKm(recording.distanceMeters))
                                RouteMetric("Zeit", formatDuration(recording.elapsedSeconds.toDouble()))
                                RouteMetric("GPS-Punkte", "${recording.points.size}")
                            }
                            recording.lastAccuracyMeters?.let { Text("GPS-Genauigkeit zuletzt: ±${it.roundToInt()} m", style = MaterialTheme.typography.labelSmall) }
                            recording.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                            Button(onClick = { RideRecordingService.stop(context) }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
                                Icon(Icons.Default.Stop, null); Spacer(Modifier.width(6.dp)); Text("Fahrt beenden und speichern")
                            }
                        }
                    }
                }
            } else if (recording.error != null) {
                item { Text(recording.error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
            completedSaveError?.let { message ->
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(message, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
                            Button(onClick = { completedRide?.let { ride -> scope.launch { persistCompletedRide(ride) } } }, enabled = !savingCompletedRide && completedRide != null) {
                                Text(if (savingCompletedRide) "Speichere …" else "Erneut speichern")
                            }
                        }
                    }
                }
            }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Bike-Profil", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(bikeProfile.name, fontWeight = FontWeight.SemiBold)
                        Text("${bikeProfile.batteryCapacityWh} Wh · ${bikeProfile.wheelSizeInches} Zoll · ca. ${bikeProfile.approximateWeightKg} kg", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Akku montiert", fontWeight = FontWeight.Medium)
                                Text(if (bikeProfile.batteryInstalled) "Motorunterstützt" else "Ohne Motorunterstützung", style = MaterialTheme.typography.labelSmall)
                            }
                            Switch(checked = bikeProfile.batteryInstalled, onCheckedChange = { onBikeProfileChange(bikeProfile.copy(batteryInstalled = it)) }, enabled = !recording.isRecording)
                        }
                    }
                }
            }
            item {
                Card(shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Sportsline E15.9 · nicht verbunden", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("Werte manuell einstellen. Keine Datenübertragung.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun goalRouteDescription(goal: IndividualTrainingGoal): String = when (goal.type) {
    IndividualGoalType.CLIMB -> "Zielanstieg: Länge und Höhenmeter werden verglichen; ohne Höhenprofil nur grob."
    IndividualGoalType.DISTANCE -> "Zieldistanz: etwa ${String.format(Locale.GERMANY, "%.1f", goal.targetDistanceKm ?: 0.0)} km."
    IndividualGoalType.ENDURANCE -> {
        val targetKm = goal.targetDistanceKm ?: goal.targetDurationMinutes?.div(60.0)?.times(16.0)
        "Zielumfang: etwa ${String.format(Locale.GERMANY, "%.1f", targetKm ?: 0.0)} km. Zeitziele nutzen 16 km/h als Richtwert."
    }
}

private fun relabelWaypoints(points: List<RouteWaypoint>): List<RouteWaypoint> = points.mapIndexed { index, point ->
    point.copy(label = when (index) {
        0 -> "Start"
        points.lastIndex -> "Ziel"
        else -> "Zwischenpunkt $index"
    })
}

@Composable
private fun RouteMetric(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
private fun RouteMapView(
    plannedRoutePoints: List<TrackPoint>,
    recordedRoutePoints: List<TrackPoint>,
    markerPoints: List<RouteWaypoint>,
    focusOn: RouteWaypoint?,
    followLocation: TrackPoint?,
    currentPosition: TrackPoint?,
    onMapTap: (RouteWaypoint) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var mapReady by remember { mutableStateOf(false) }
    var mapError by remember { mutableStateOf<String?>(null) }
    var mapReloadToken by remember { mutableIntStateOf(0) }
    val currentPlanned by rememberUpdatedState(plannedRoutePoints)
    val currentRecorded by rememberUpdatedState(recordedRoutePoints)
    val currentMarkers by rememberUpdatedState(markerPoints)
    val currentPositionState by rememberUpdatedState(currentPosition)
    val tapCallback by rememberUpdatedState(onMapTap)
    val mapRef = remember { mutableStateOf<MapLibreMap?>(null) }
    val styleRef = remember { mutableStateOf<org.maplibre.android.maps.Style?>(null) }
    val disposed = remember(mapReloadToken) { java.util.concurrent.atomic.AtomicBoolean(false) }

    val mapCreation = remember(context.applicationContext, mapReloadToken) {
        runCatching {
            MapLibreRuntime.initialize(context.applicationContext)
            MapView(context).also { view ->
                view.onCreate(null)
                view.isSaveEnabled = false
            }
        }
    }
    val mapView = mapCreation.getOrNull()
    LaunchedEffect(mapView) {
        val view = mapView ?: return@LaunchedEffect
        view.getMapAsync { map ->
            if (disposed.get()) return@getMapAsync
            mapRef.value = map
            runCatching {
                map.uiSettings.isRotateGesturesEnabled = false
                map.setStyle(BERGFORM_MAP_STYLE_URL) { style ->
                    if (disposed.get()) return@setStyle
                    runCatching {
                        styleRef.value = style
                        renderRoute(style, currentPlanned, currentRecorded, currentMarkers, currentPositionState)
                        val lastPosition = lastKnownLocation(context)
                        map.cameraPosition = CameraPosition.Builder()
                            .target(lastPosition?.let { LatLng(it.latitude, it.longitude) } ?: LatLng(51.1657, 10.4515))
                            .zoom(if (lastPosition != null) 12.5 else 5.2)
                            .build()
                        mapReady = true
                        mapError = null
                    }.onFailure { error ->
                        mapError = error.message ?: "Karte konnte nicht dargestellt werden."
                    }
                }
                map.addOnMapClickListener { point ->
                    if (!disposed.get()) tapCallback(RouteWaypoint(point.latitude, point.longitude))
                    true
                }
            }.onFailure { error ->
                mapError = error.message ?: "Karte konnte nicht initialisiert werden."
            }
        }
    }

    LaunchedEffect(mapView) {
        if (mapView != null) {
            kotlinx.coroutines.delay(18_000L)
            if (!mapReady && mapError == null) {
                mapError = "Karte lädt nicht. Prüfe die Internetverbindung und versuche es erneut."
            }
        }
    }

    LaunchedEffect(plannedRoutePoints, recordedRoutePoints, markerPoints, currentPosition, mapReady) {
        if (mapReady) runCatching {
            styleRef.value?.let { renderRoute(it, plannedRoutePoints, recordedRoutePoints, markerPoints, currentPosition) }
        }.onFailure { mapError = it.message ?: "Routenanzeige fehlgeschlagen." }
    }
    LaunchedEffect(focusOn, mapReady, plannedRoutePoints) {
        if (mapReady && plannedRoutePoints.size < 2) focusOn?.let { target ->
            runCatching {
                mapRef.value?.animateCamera(
                    CameraUpdateFactory.newLatLngZoom(LatLng(target.latitude, target.longitude), 13.0),
                    700
                )
            }.onFailure { mapError = it.message ?: "Kartenansicht konnte nicht verschoben werden." }
        }
    }
    LaunchedEffect(plannedRoutePoints, mapReady) {
        if (mapReady && plannedRoutePoints.size >= 2) {
            val bounds = runCatching {
                LatLngBounds.Builder().apply {
                    plannedRoutePoints.forEach { include(LatLng(it.latitude, it.longitude)) }
                }.build()
            }.getOrNull()
            if (bounds != null) {
                withFrameNanos { }
                runCatching { mapRef.value?.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, 56), 700) }
                    .onFailure { mapError = it.message ?: "Route konnte nicht in der Karte angezeigt werden." }
            }
        }
    }
    LaunchedEffect(followLocation?.latitude, followLocation?.longitude, mapReady) {
        if (mapReady) followLocation?.let { target ->
            runCatching {
                mapRef.value?.animateCamera(
                    CameraUpdateFactory.newLatLngZoom(LatLng(target.latitude, target.longitude), 14.5),
                    900
                )
            }.onFailure { mapError = it.message ?: "GPS-Position konnte nicht angezeigt werden." }
        }
    }

    Box(Modifier.fillMaxSize()) {
        if (mapView != null) {
            key(mapReloadToken) {
                AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())
            }
        }
        if (!mapReady || mapError != null || mapCreation.isFailure) {
            Surface(
                modifier = Modifier.fillMaxWidth().padding(12.dp).align(Alignment.TopCenter),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                shape = RoundedCornerShape(12.dp),
                tonalElevation = 4.dp
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        mapError ?: if (mapCreation.isFailure) "Karte konnte nicht initialisiert werden." else "Karte wird geladen …",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (mapError != null || mapCreation.isFailure) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                    )
                    if (mapError != null || mapCreation.isFailure) {
                        TextButton(onClick = {
                            mapReady = false
                            mapError = null
                            mapReloadToken++
                        }) { Text("Karte neu laden") }
                    }
                }
            }
        }
    }

    DisposableEffect(mapView, lifecycleOwner) {
        if (mapView == null) return@DisposableEffect onDispose { disposed.set(true) }
        var started = false
        var resumed = false
        var destroyed = false
        fun startMap() {
            if (!started && !destroyed) {
                runCatching { mapView.onStart() }.onFailure { mapError = it.message ?: "Kartenstart fehlgeschlagen." }
                started = true
            }
        }
        fun resumeMap() {
            startMap()
            if (!resumed && !destroyed) {
                runCatching { mapView.onResume() }.onFailure { mapError = it.message ?: "Kartenfortsetzung fehlgeschlagen." }
                resumed = true
            }
        }
        fun pauseMap() {
            if (resumed && !destroyed) {
                runCatching { mapView.onPause() }
                resumed = false
            }
        }
        fun stopMap() {
            pauseMap()
            if (started && !destroyed) {
                runCatching { mapView.onStop() }
                started = false
            }
        }
        fun destroyMap() {
            if (!destroyed) {
                stopMap()
                destroyed = true
                disposed.set(true)
                runCatching { mapView.onDestroy() }
                mapReady = false
                mapRef.value = null
                styleRef.value = null
            }
        }
        val memoryCallbacks = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            override fun onLowMemory() {
                if (!destroyed) runCatching { mapView.onLowMemory() }
            }
            override fun onTrimMemory(level: Int) {
                if (!destroyed && level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                    runCatching { mapView.onLowMemory() }
                }
            }
        }
        context.applicationContext.registerComponentCallbacks(memoryCallbacks)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> startMap()
                Lifecycle.Event.ON_RESUME -> resumeMap()
                Lifecycle.Event.ON_PAUSE -> pauseMap()
                Lifecycle.Event.ON_STOP -> stopMap()
                Lifecycle.Event.ON_DESTROY -> destroyMap()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        when {
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) -> resumeMap()
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) -> startMap()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            context.applicationContext.unregisterComponentCallbacks(memoryCallbacks)
            destroyMap()
        }
    }
}

private object MapLibreRuntime {
    @Volatile private var initialized = false

    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        configureMapLibreNetworkIdentity()
        MapLibre.getInstance(context.applicationContext)
        initialized = true
    }
}

private fun configureMapLibreNetworkIdentity() {
    org.maplibre.android.module.http.HttpRequestUtil.setOkHttpClient(
        okhttp3.OkHttpClient.Builder().addNetworkInterceptor { chain ->
            val request = chain.request()
            val updated = if (request.url.host.endsWith("openfreemap.org")) {
                request.newBuilder().header("User-Agent", "BERGFORM-Android/2.1.1").build()
            } else request
            chain.proceed(updated)
        }.build()
    )
}

private fun renderRoute(
    style: org.maplibre.android.maps.Style,
    plannedRoutePoints: List<TrackPoint>,
    recordedRoutePoints: List<TrackPoint>,
    markerPoints: List<RouteWaypoint>,
    currentPosition: TrackPoint?
) {
    updateLineLayer(style, "bergform-route", "bergform-route-line", plannedRoutePoints, "#1D594D", 4.5f)
    updateLineLayer(style, "bergform-recorded", "bergform-recorded-line", recordedRoutePoints, "#E18A45", 4.5f)

    val markerFeatures = markerPoints.map { Feature.fromGeometry(Point.fromLngLat(it.longitude, it.latitude)) }.toTypedArray()
    val markerCollection = FeatureCollection.fromFeatures(markerFeatures)
    val markerSource = style.getSourceAs<GeoJsonSource>("bergform-markers")
    if (markerSource == null) {
        style.addSource(GeoJsonSource("bergform-markers", markerCollection))
        style.addLayer(
            CircleLayer("bergform-marker-circles", "bergform-markers").withProperties(
                circleColor("#D4F27A"), circleRadius(6f), circleStrokeColor("#163B35"), circleStrokeWidth(2f)
            )
        )
    } else markerSource.setGeoJson(markerCollection)

    val currentFeature = currentPosition?.let {
        arrayOf(Feature.fromGeometry(Point.fromLngLat(it.longitude, it.latitude)))
    } ?: emptyArray()
    val currentCollection = FeatureCollection.fromFeatures(currentFeature)
    val currentSource = style.getSourceAs<GeoJsonSource>("bergform-current-position")
    if (currentSource == null) {
        style.addSource(GeoJsonSource("bergform-current-position", currentCollection))
        style.addLayer(
            CircleLayer("bergform-current-position-circle", "bergform-current-position").withProperties(
                circleColor("#2685E8"), circleRadius(8f), circleStrokeColor("#FFFFFF"), circleStrokeWidth(3f)
            )
        )
    } else currentSource.setGeoJson(currentCollection)
}

private fun updateLineLayer(
    style: org.maplibre.android.maps.Style,
    sourceId: String,
    layerId: String,
    points: List<TrackPoint>,
    color: String,
    width: Float
) {
    val segments = RouteGeometry.splitTrackSegments(points)
    val features = segments.mapNotNull { segment ->
        if (segment.size < 2) return@mapNotNull null
        val sampled = if (segment.size <= 2_000) segment else {
            val step = ceil((segment.size - 1).toDouble() / 1_999.0).toInt().coerceAtLeast(1)
            (segment.filterIndexed { index, _ -> index % step == 0 } + segment.last()).distinct()
        }
        Feature.fromGeometry(LineString.fromLngLats(sampled.map { Point.fromLngLat(it.longitude, it.latitude) }))
    }.toTypedArray()
    val collection = FeatureCollection.fromFeatures(features)
    val source = style.getSourceAs<GeoJsonSource>(sourceId)
    if (source == null) {
        style.addSource(GeoJsonSource(sourceId, collection))
        style.addLayer(
            LineLayer(layerId, sourceId).withProperties(
                lineColor(color), lineWidth(width), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND)
            )
        )
    } else source.setGeoJson(collection)
}

private fun lastKnownLocation(context: Context): android.location.Location? {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
    ) return null
    val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    val now = System.currentTimeMillis()
    return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
        .filter { location ->
            val ageMs = now - location.time
            // GPS-start is a navigation origin, not a historic last-known position.
            ageMs in 0..(2L * 60L * 1000L) && (!location.hasAccuracy() || location.accuracy <= 50f)
        }
        .maxByOrNull { it.time }
}

private fun Double.formatCoord(): String = String.format(Locale.GERMANY, "%.5f", this)
private fun formatKm(meters: Double): String = String.format(Locale.GERMANY, "%.1f km", meters / 1000.0)
private fun formatDuration(seconds: Double): String {
    val total = seconds.toLong().coerceAtLeast(0L)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    return if (hours > 0) "${hours} h ${minutes} min" else "$minutes min"
}

/** Distance from a live GPS point to the nearest route segment. */
fun distanceToRouteMeters(route: PlannedRoute, current: TrackPoint): Double? =
    RouteGeometry.distanceToRouteMeters(route, current)

/** Returns the next turn with its distance along the route, not a straight-line estimate. */
fun nextRouteInstruction(route: PlannedRoute, current: TrackPoint): Pair<String, Double>? =
    RouteGeometry.nextInstruction(route, current)
