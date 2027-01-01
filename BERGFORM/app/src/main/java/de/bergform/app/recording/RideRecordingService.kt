package de.bergform.app.recording

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import de.bergform.app.MainActivity
import de.bergform.app.data.Ride
import de.bergform.app.data.RideSample
import de.bergform.app.data.TrackPoint
import de.bergform.app.data.GpsSegmentFilter
import de.bergform.app.data.validElevationMeters
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors


data class RideRecordingUiState(
    val isRecording: Boolean = false,
    val distanceMeters: Double = 0.0,
    val elapsedSeconds: Long = 0L,
    val points: List<TrackPoint> = emptyList(),
    val lastAccuracyMeters: Float? = null,
    val error: String? = null,
    val recoveryAvailable: Boolean = false,
    val recoveryDistanceMeters: Double = 0.0,
    val recoveryElapsedSeconds: Long = 0L
)

object RideRecordingRuntime {
    private val _state = MutableStateFlow(RideRecordingUiState())
    val state = _state.asStateFlow()
    private val _completedRide = MutableStateFlow<Ride?>(null)
    val completedRide = _completedRide.asStateFlow()

    internal fun update(state: RideRecordingUiState) { _state.value = state }
    internal fun complete(ride: Ride) {
        _completedRide.value = ride
        _state.value = RideRecordingUiState()
    }
    suspend fun refreshRecovery(context: Context) = withContext(Dispatchers.IO) {
        // A long GPS recording can produce a sizable JSON checkpoint. Never parse it on
        // the Compose/UI thread when the map tab is opened.
        val pending = RideRecordingPersistence.loadPendingRide(context)
        if (pending != null) {
            RideRecordingPersistence.clearCheckpoint(context)
            _completedRide.value = pending
        }
        if (!_state.value.isRecording) {
            val checkpoint = RideRecordingPersistence.loadCheckpoint(context)
            _state.value = _state.value.copy(
                recoveryAvailable = checkpoint != null,
                recoveryDistanceMeters = checkpoint?.distanceMeters ?: 0.0,
                recoveryElapsedSeconds = checkpoint?.elapsedSeconds ?: 0L
            )
        }
    }
    fun clearCompleted(context: Context) {
        RideRecordingPersistence.clearPendingRide(context)
        _completedRide.value = null
    }
    fun discardRecovery(context: Context) {
        RideRecordingPersistence.clearCheckpoint(context)
        _state.value = _state.value.copy(recoveryAvailable = false, recoveryDistanceMeters = 0.0, recoveryElapsedSeconds = 0L)
    }
}

class RideRecordingService : Service(), LocationListener {
    private lateinit var locationManager: LocationManager
    private val points = mutableListOf<TrackPoint>()
    private val samples = mutableListOf<RideSample>()
    private var startEpochMs = 0L
    private var startElapsedMs = 0L
    private var distanceMeters = 0.0
    private var movingSeconds = 0.0
    private var lastLocation: Location? = null
    private var batteryInstalled = false
    private var bikeName = "Conway Xyron S 2.9"
    private var lastNotificationMs = 0L
    private var lastAccuracyMeters: Float? = null
    private var lastCheckpointMs = 0L
    private var startNewSegment = false
    private var startupPending = false
    private var stopRequestedDuringStartup = false
    private var serviceDestroyed = false
    @Volatile private var checkpointWriteError: Throwable? = null
    private val checkpointExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())
    private val uiTicker = object : Runnable {
        override fun run() {
            if (RideRecordingRuntime.state.value.isRecording) {
                publishState()
                uiHandler.postDelayed(this, 1_000L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopRecording()
            ACTION_START -> startRecording(intent)
            else -> if (points.isEmpty()) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startRecording(intent: Intent) {
        if (RideRecordingRuntime.state.value.isRecording || startupPending) return
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            RideRecordingRuntime.update(RideRecordingUiState(error = "Für die Fahrtaufzeichnung ist präziser Standortzugriff erforderlich."))
            stopSelf()
            return
        }
        // Promote the service immediately. Checkpoint IO/JSON parsing happens on the
        // persistence executor so neither Android's foreground-start deadline nor the UI
        // main thread depends on the size of the saved recording.
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification("GPS wird vorbereitet …"),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
            )
        } catch (error: Exception) {
            RideRecordingRuntime.update(RideRecordingUiState(error = error.message ?: "GPS-Aufzeichnung konnte nicht gestartet werden."))
            stopSelf()
            return
        }

        startupPending = true
        stopRequestedDuringStartup = false
        val shouldResume = intent.getBooleanExtra(EXTRA_RESUME_CHECKPOINT, false)
        val batteryExtra = intent.getBooleanExtra(EXTRA_BATTERY_INSTALLED, false)
        val requestedBikeName = intent.getStringExtra(EXTRA_BIKE_NAME)?.takeIf(String::isNotBlank)
        try {
            checkpointExecutor.execute {
                val result = runCatching { if (shouldResume) RideRecordingPersistence.loadCheckpoint(this) else null }
                uiHandler.post {
                    startupPending = false
                    if (serviceDestroyed) return@post
                    if (stopRequestedDuringStartup) {
                        stopRequestedDuringStartup = false
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return@post
                    }
                    if (result.isFailure) {
                        val error = result.exceptionOrNull()
                        RideRecordingRuntime.update(RideRecordingUiState(error = error?.message ?: "GPS-Zwischenstand konnte nicht gelesen werden."))
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return@post
                    }
                    val checkpoint = result.getOrNull()
                    if (shouldResume && checkpoint == null) {
                        RideRecordingRuntime.update(RideRecordingUiState(error = "Der gespeicherte GPS-Zwischenstand ist nicht mehr verfügbar."))
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return@post
                    }
                    beginRecording(checkpoint, batteryExtra, requestedBikeName)
                }
            }
        } catch (error: Exception) {
            startupPending = false
            RideRecordingRuntime.update(RideRecordingUiState(error = error.message ?: "GPS-Zwischenstand konnte nicht geladen werden."))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun beginRecording(
        checkpoint: RideRecordingCheckpoint?,
        batteryExtra: Boolean,
        requestedBikeName: String?
    ) {
        uiHandler.removeCallbacks(uiTicker)
        lastAccuracyMeters = null
        points.clear()
        samples.clear()
        if (checkpoint != null) {
            points.addAll(checkpoint.points)
            samples.addAll(checkpoint.samples)
            distanceMeters = checkpoint.distanceMeters.coerceAtLeast(0.0)
            movingSeconds = checkpoint.movingSeconds.coerceAtLeast(0.0)
            batteryInstalled = checkpoint.batteryInstalled
            bikeName = checkpoint.bikeName
            startEpochMs = checkpoint.startEpochMs
            val elapsedSinceStart = (System.currentTimeMillis() - startEpochMs).coerceAtLeast(checkpoint.elapsedSeconds * 1_000L)
            startElapsedMs = (android.os.SystemClock.elapsedRealtime() - elapsedSinceStart).coerceAtLeast(0L)
            val restoredLocation = checkpoint.lastLocation?.toLocation()
            // A reboot resets elapsedRealtime; never connect points across that gap.
            lastLocation = restoredLocation?.takeIf {
                it.elapsedRealtimeNanos <= android.os.SystemClock.elapsedRealtimeNanos() &&
                    System.currentTimeMillis() - it.time in 0..(5L * 60L * 1000L)
            }
            startNewSegment = lastLocation == null && points.isNotEmpty()
        } else {
            RideRecordingPersistence.clearCheckpoint(this)
            startNewSegment = false
            batteryInstalled = batteryExtra
            bikeName = requestedBikeName ?: bikeName
            distanceMeters = 0.0
            movingSeconds = 0.0
            lastLocation = null
            startEpochMs = System.currentTimeMillis()
            startElapsedMs = android.os.SystemClock.elapsedRealtime()
        }
        lastCheckpointMs = System.currentTimeMillis()
        updateNotification("GPS wird gesucht …")
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 2.5f, this, Looper.getMainLooper())
        } catch (error: SecurityException) {
            RideRecordingRuntime.update(RideRecordingUiState(error = "GPS-Berechtigung wurde entzogen."))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        } catch (error: Exception) {
            RideRecordingRuntime.update(RideRecordingUiState(error = error.message ?: "GPS konnte nicht gestartet werden."))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        publishState()
        if (checkpoint != null) updateNotification("Zwischenstand fortgesetzt · ${String.format(java.util.Locale.GERMANY, "%.2f", distanceMeters / 1000.0)} km")
        uiHandler.postDelayed(uiTicker, 1_000L)
    }

    override fun onLocationChanged(location: Location) {
        if (!location.latitude.isFinite() || !location.longitude.isFinite()) return
        if (location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) return
        if (location.hasAccuracy() && location.accuracy > 50f) {
            publishState(location.accuracy)
            return
        }
        val elapsed = ((android.os.SystemClock.elapsedRealtime() - startElapsedMs).coerceAtLeast(0L)) / 1000.0
        val previous = lastLocation
        val secondsSincePrevious = previous?.let { ((location.elapsedRealtimeNanos - it.elapsedRealtimeNanos).coerceAtLeast(0L)) / 1_000_000_000.0 } ?: 0.0
        val segmentDistance = if (previous != null) previous.distanceTo(location).toDouble() else 0.0
        // Reject stationary GPS jitter and implausible jumps without hiding low-speed climbing.
        // A long GPS outage starts a new segment instead of creating false straight-line distance.
        val previousAccuracy = previous?.accuracy?.takeIf { previous.hasAccuracy() }?.toDouble()
        val currentAccuracy = location.accuracy.takeIf { location.hasAccuracy() }?.toDouble()
        val plausibleSegment = previous != null && GpsSegmentFilter.isPlausibleSegment(
            segmentDistance, secondsSincePrevious, previousAccuracy, currentAccuracy
        )
        val resumedAfterGap = previous != null && secondsSincePrevious > 90.0
        if (previous == null || plausibleSegment || resumedAfterGap) {
            if (previous != null && plausibleSegment) {
                distanceMeters += segmentDistance
                val averageSpeed = segmentDistance / secondsSincePrevious.coerceAtLeast(0.1)
                if (averageSpeed >= 0.8) movingSeconds += secondsSincePrevious
            }
            val point = TrackPoint(
                latitude = location.latitude,
                longitude = location.longitude,
                altitudeMeters = if (location.hasAltitude()) validElevationMeters(location.altitude) else null,
                secondsFromStart = elapsed,
                segmentStart = points.isEmpty() || startNewSegment || resumedAfterGap
            )
            startNewSegment = false
            points += point
            val reportedSpeed = location.speed.toDouble().takeIf {
                location.hasSpeed() && it.isFinite() && it in 0.0..45.0 &&
                    (!location.hasAccuracy() || location.accuracy <= 20f)
            }
            val speed = reportedSpeed ?: GpsSegmentFilter.fallbackSpeedMps(segmentDistance, secondsSincePrevious, plausibleSegment)
            samples += RideSample(
                secondsFromStart = elapsed,
                latitude = location.latitude,
                longitude = location.longitude,
                altitudeMeters = point.altitudeMeters,
                speedMps = speed
            )
            lastLocation = location
        }
        publishState(location.accuracy.takeIf { location.hasAccuracy() })
        val now = System.currentTimeMillis()
        if (points.size == 1 || now - lastCheckpointMs >= 10_000L) persistCheckpointAsync(force = points.size == 1)
        if (now - lastNotificationMs > 5_000L) {
            lastNotificationMs = now
            val km = distanceMeters / 1000.0
            updateNotification("${String.format(java.util.Locale.GERMANY, "%.2f", km)} km aufgezeichnet")
        }
    }

    private fun stopRecording() {
        if (startupPending) {
            stopRequestedDuringStartup = true
            return
        }
        uiHandler.removeCallbacks(uiTicker)
        runCatching { locationManager.removeUpdates(this) }
        if (points.size < 2 || distanceMeters < 10.0) {
            val flushError = runCatching { flushCheckpointWrites() }.exceptionOrNull()
            val syncError = if (flushError != null && points.isNotEmpty()) persistCheckpointNow() else null
            val canRecover = flushError != null && points.isNotEmpty() && syncError == null
            if (!canRecover) RideRecordingPersistence.clearCheckpoint(this)
            checkpointExecutor.shutdown()
            RideRecordingRuntime.update(
                RideRecordingUiState(
                    error = when {
                        flushError == null -> "Zu wenige verlässliche GPS-Punkte oder weniger als 10 m Strecke – die Aufzeichnung wurde nicht als Fahrt gespeichert."
                        syncError == null -> "Der GPS-Zwischenstand wurde zur Wiederaufnahme gesichert."
                        else -> "Der GPS-Zwischenstand konnte nicht zuverlässig gesichert werden: ${syncError.message ?: "Speicherfehler"}."
                    },
                    recoveryAvailable = canRecover,
                    recoveryDistanceMeters = distanceMeters,
                    recoveryElapsedSeconds = if (startEpochMs > 0L) ((System.currentTimeMillis() - startEpochMs) / 1_000L).coerceAtLeast(0L) else 0L
                )
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val elapsed = ((android.os.SystemClock.elapsedRealtime() - startElapsedMs).coerceAtLeast(0L)) / 1000.0
        val duration = elapsed.takeIf { it > 0.0 }
        val avgSpeed = if (movingSeconds > 0.0) distanceMeters / movingSeconds else duration?.let { distanceMeters / it }
        val speeds = samples.mapNotNull { it.speedMps }.filter { it.isFinite() }
        var ascent = 0.0
        var previousAltitude: Double? = null
        points.forEach { point ->
            if (point.segmentStart) previousAltitude = null
            val altitude = point.altitudeMeters
            if (altitude != null) {
                previousAltitude?.let { previous ->
                    if (altitude - previous > 2.0) ascent += altitude - previous
                }
                previousAltitude = altitude
            }
        }
        val ride = Ride(
            source = "GPS-Aufzeichnung",
            sourceId = "gps:${startEpochMs}:$bikeName",
            startEpochMs = startEpochMs,
            durationSeconds = duration,
            movingSeconds = movingSeconds.takeIf { it > 0.0 },
            distanceMeters = distanceMeters.takeIf { it > 0.0 },
            distanceEstimated = true,
            ascentMeters = ascent.takeIf { it > 0.0 },
            ascentEstimated = ascent > 0.0,
            avgSpeedMps = avgSpeed,
            maxSpeedMps = speeds.maxOrNull(),
            route = points.toList(),
            samples = samples.toList(),
            withoutMotor = !batteryInstalled,
            bikeName = bikeName,
            includeInTrainingAnalysis = false
        )
        // Persist the completed ride before clearing the active checkpoint. If the UI or
        // process dies before RideStore confirms the save, the pending ride can be retried.
        val checkpointFlushError = runCatching { flushCheckpointWrites() }.exceptionOrNull()
        if (checkpointFlushError != null) {
            val syncSaveError = runCatching { RideRecordingPersistence.saveCheckpoint(this, checkpointSnapshot()) }.exceptionOrNull()
            checkpointExecutor.shutdown()
            RideRecordingRuntime.update(
                RideRecordingUiState(
                    error = "Die GPS-Punkte konnten vor dem Abschluss nicht vollständig gesichert werden. ${checkpointFlushError.message ?: "Speicherfehler"}" +
                        (syncSaveError?.let { "; zusätzlicher Sicherungsfehler: ${it.message}" } ?: " Der letzte Zwischenstand bleibt erhalten."),
                    recoveryAvailable = points.isNotEmpty(),
                    recoveryDistanceMeters = distanceMeters,
                    recoveryElapsedSeconds = elapsed.toLong()
                )
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        runCatching { RideRecordingPersistence.savePendingRide(this, ride) }
            .onFailure {
                val checkpointError = persistCheckpointNow()
                checkpointExecutor.shutdown()
                RideRecordingRuntime.update(
                    RideRecordingUiState(
                        error = "Fahrt konnte nicht dauerhaft zwischengespeichert werden: ${it.message ?: "Speicherfehler"}." +
                            if (checkpointError == null) " Der GPS-Zwischenstand bleibt zur Wiederaufnahme erhalten."
                            else " Auch der Zwischenstand konnte nicht gesichert werden: ${checkpointError.message}",
                        recoveryAvailable = checkpointError == null && points.isNotEmpty(),
                        recoveryDistanceMeters = distanceMeters,
                        recoveryElapsedSeconds = elapsed.toLong()
                    )
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
        RideRecordingPersistence.clearCheckpoint(this)
        checkpointExecutor.shutdown()
        RideRecordingRuntime.complete(ride)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun checkpointSnapshot(): RideRecordingCheckpoint = RideRecordingCheckpoint(
        startEpochMs = startEpochMs,
        savedAtEpochMs = System.currentTimeMillis(),
        elapsedSeconds = ((android.os.SystemClock.elapsedRealtime() - startElapsedMs).coerceAtLeast(0L)) / 1_000L,
        distanceMeters = distanceMeters,
        movingSeconds = movingSeconds,
        batteryInstalled = batteryInstalled,
        bikeName = bikeName,
        points = points.toList(),
        samples = samples.toList(),
        lastLocation = lastLocation?.let(LocationCheckpoint::from)
    )

    private fun persistCheckpointAsync(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastCheckpointMs < 10_000L) return
        lastCheckpointMs = now
        val snapshot = checkpointSnapshot()
        if (!checkpointExecutor.isShutdown) {
            runCatching {
                checkpointExecutor.execute {
                    try {
                        RideRecordingPersistence.saveCheckpoint(this, snapshot)
                        checkpointWriteError = null
                    } catch (error: Throwable) {
                        checkpointWriteError = error
                    }
                }
            }.onFailure { checkpointWriteError = it }
        }
    }

    private fun persistCheckpointNow(): Throwable? = runCatching {
        RideRecordingPersistence.saveCheckpoint(this, checkpointSnapshot())
    }.exceptionOrNull()

    /** Waits for queued snapshots to finish before a checkpoint is cleared or promoted to a ride. */
    private fun flushCheckpointWrites() {
        if (!checkpointExecutor.isShutdown) checkpointExecutor.submit { }.get()
        checkpointWriteError?.let { throw IllegalStateException("GPS-Zwischenstand konnte nicht gesichert werden.", it) }
    }

    private fun publishState(accuracy: Float? = null) {
        if (accuracy != null) lastAccuracyMeters = accuracy
        val elapsed = TimeUnit.MILLISECONDS.toSeconds((android.os.SystemClock.elapsedRealtime() - startElapsedMs).coerceAtLeast(0L))
        RideRecordingRuntime.update(
            RideRecordingUiState(
                isRecording = true,
                distanceMeters = distanceMeters,
                elapsedSeconds = elapsed,
                points = points.toList(),
                lastAccuracyMeters = accuracy ?: lastAccuracyMeters
            )
        )
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, RideRecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("BERGFORM zeichnet auf")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "Aufzeichnung beenden", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "GPS-Aufzeichnung", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Zeigt an, wenn BERGFORM eine Fahrt per GPS aufzeichnet."
                }
            )
        }
    }

    override fun onProviderDisabled(provider: String) {
        if (provider == LocationManager.GPS_PROVIDER) {
            RideRecordingRuntime.update(RideRecordingRuntime.state.value.copy(error = "GPS wurde ausgeschaltet. Aufzeichnung läuft ohne neue Positionspunkte weiter."))
        }
    }

    override fun onProviderEnabled(provider: String) = Unit
    @Deprecated("Deprecated by Android; the legacy callback remains for API 26 support")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit

    override fun onDestroy() {
        serviceDestroyed = true
        uiHandler.removeCallbacks(uiTicker)
        runCatching { locationManager.removeUpdates(this) }
        // Do not leave the UI in a fake "recording" state if Android destroys the service.
        if (RideRecordingRuntime.state.value.isRecording) {
            runCatching { flushCheckpointWrites() }
            val checkpointError = persistCheckpointNow()
            RideRecordingRuntime.update(
                RideRecordingUiState(
                    error = if (checkpointError == null) "Die GPS-Aufzeichnung wurde unerwartet beendet. Ein gespeicherter Zwischenstand kann fortgesetzt werden."
                    else "Die GPS-Aufzeichnung wurde unerwartet beendet; der letzte Zwischenstand ließ sich nicht sichern: ${checkpointError.message}",
                    recoveryAvailable = points.isNotEmpty() && checkpointError == null,
                    recoveryDistanceMeters = distanceMeters,
                    recoveryElapsedSeconds = if (startEpochMs > 0L) ((System.currentTimeMillis() - startEpochMs) / 1_000L).coerceAtLeast(0L) else 0L
                )
            )
        }
        if (!checkpointExecutor.isShutdown) checkpointExecutor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "de.bergform.app.recording.START"
        const val ACTION_STOP = "de.bergform.app.recording.STOP"
        const val EXTRA_BATTERY_INSTALLED = "battery_installed"
        const val EXTRA_BIKE_NAME = "bike_name"
        const val EXTRA_RESUME_CHECKPOINT = "resume_checkpoint"
        private const val CHANNEL_ID = "bergform_recording"
        private const val NOTIFICATION_ID = 2401

        fun start(context: Context, bike: de.bergform.app.data.BikeEquipmentProfile) {
            val intent = Intent(context, RideRecordingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_BATTERY_INSTALLED, bike.batteryInstalled)
                .putExtra(EXTRA_BIKE_NAME, bike.name)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun resume(context: Context) {
            val intent = Intent(context, RideRecordingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESUME_CHECKPOINT, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RideRecordingService::class.java).setAction(ACTION_STOP))
        }
    }
}
