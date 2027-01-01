package de.bergform.app.recording

import android.content.Context
import android.location.Location
import com.google.gson.Gson
import de.bergform.app.data.Ride
import de.bergform.app.data.RideSample
import de.bergform.app.data.TrackPoint
import de.bergform.app.data.validElevationMeters
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Durable, local-only safety net for active and just-finished GPS recordings. */
data class LocationCheckpoint(
    val provider: String = "gps",
    val latitude: Double,
    val longitude: Double,
    val timeMs: Long,
    val elapsedRealtimeNanos: Long,
    val accuracyMeters: Float? = null,
    val speedMps: Float? = null,
    val altitudeMeters: Double? = null,
    val bearingDegrees: Float? = null
) {
    fun toLocation(): Location = Location(provider).apply {
        latitude = this@LocationCheckpoint.latitude
        longitude = this@LocationCheckpoint.longitude
        time = timeMs
        elapsedRealtimeNanos = this@LocationCheckpoint.elapsedRealtimeNanos
        accuracyMeters?.let { accuracy = it }
        speedMps?.let { speed = it }
        validElevationMeters(altitudeMeters)?.let { altitude = it }
        bearingDegrees?.let { bearing = it }
    }

    companion object {
        fun from(location: Location): LocationCheckpoint = LocationCheckpoint(
            provider = location.provider ?: "gps",
            latitude = location.latitude,
            longitude = location.longitude,
            timeMs = location.time,
            elapsedRealtimeNanos = location.elapsedRealtimeNanos,
            accuracyMeters = location.accuracy.takeIf { location.hasAccuracy() },
            speedMps = location.speed.takeIf { location.hasSpeed() },
            altitudeMeters = if (location.hasAltitude()) validElevationMeters(location.altitude) else null,
            bearingDegrees = location.bearing.takeIf { location.hasBearing() }
        )
    }
}

data class RideRecordingCheckpoint(
    val startEpochMs: Long,
    val savedAtEpochMs: Long,
    val elapsedSeconds: Long,
    val distanceMeters: Double,
    val movingSeconds: Double,
    val batteryInstalled: Boolean,
    val bikeName: String,
    val points: List<TrackPoint>,
    val samples: List<RideSample>,
    val lastLocation: LocationCheckpoint?
)

object RideRecordingPersistence {
    private val gson = Gson()
    private const val CHECKPOINT_FILE = "ride-recording-checkpoint.json"
    private const val PENDING_RIDE_FILE = "ride-recording-pending-ride.json"
    private const val MAX_RECORDING_FILE_BYTES = 25_000_000L

    fun saveCheckpoint(context: Context, checkpoint: RideRecordingCheckpoint) {
        require(checkpoint.startEpochMs > 0L && checkpoint.points.isNotEmpty()) { "GPS-Zwischenstand ist unvollständig." }
        writeAtomically(File(context.applicationContext.filesDir, CHECKPOINT_FILE), gson.toJson(checkpoint))
    }

    fun loadCheckpoint(context: Context): RideRecordingCheckpoint? {
        val file = File(context.applicationContext.filesDir, CHECKPOINT_FILE)
        val checkpoint = read(file, RideRecordingCheckpoint::class.java) ?: return null
        val valid = runCatching {
            checkpoint.startEpochMs > 0L && checkpoint.savedAtEpochMs > 0L &&
                checkpoint.elapsedSeconds >= 0L && checkpoint.distanceMeters.isFinite() && checkpoint.distanceMeters >= 0.0 &&
                checkpoint.movingSeconds.isFinite() && checkpoint.movingSeconds >= 0.0 &&
                checkpoint.points.isNotEmpty() && checkpoint.points.all { point ->
                    point.latitude.isFinite() && point.longitude.isFinite() &&
                        point.latitude in -90.0..90.0 && point.longitude in -180.0..180.0
                } && checkpoint.lastLocation?.let {
                    it.latitude.isFinite() && it.longitude.isFinite() &&
                        it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0
                } != false
        }.getOrDefault(false)
        if (!valid) quarantine(file)
        return checkpoint.takeIf { valid }
    }

    fun clearCheckpoint(context: Context) {
        File(context.applicationContext.filesDir, CHECKPOINT_FILE).delete()
    }

    fun savePendingRide(context: Context, ride: Ride) {
        require(ride.id.isNotBlank() && ride.source.isNotBlank() && ride.sourceId.isNotBlank() && ride.startEpochMs > 0L) {
            "Die fertige GPS-Fahrt ist unvollständig und wurde nicht zwischengespeichert."
        }
        writeAtomically(File(context.applicationContext.filesDir, PENDING_RIDE_FILE), gson.toJson(ride))
    }

    fun loadPendingRide(context: Context): Ride? {
        val file = File(context.applicationContext.filesDir, PENDING_RIDE_FILE)
        val ride = read(file, Ride::class.java) ?: return null
        val valid = runCatching {
            ride.id.isNotBlank() && ride.source.isNotBlank() && ride.sourceId.isNotBlank() && ride.startEpochMs > 0L &&
                ride.route.all { it.latitude.isFinite() && it.longitude.isFinite() && it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0 }
        }.getOrDefault(false)
        if (!valid) quarantine(file)
        return ride.takeIf { valid }?.copy(route = ride.route.orEmpty(), samples = ride.samples.orEmpty())
    }

    fun clearPendingRide(context: Context) {
        File(context.applicationContext.filesDir, PENDING_RIDE_FILE).delete()
    }

    private fun <T> read(file: File, type: Class<T>): T? {
        if (!file.exists()) return null
        if (!file.isFile || file.length() !in 1..MAX_RECORDING_FILE_BYTES) {
            quarantine(file)
            return null
        }
        return runCatching { gson.fromJson(file.readText(Charsets.UTF_8), type) }
            .getOrElse {
                quarantine(file)
                null
            }
    }

    private fun quarantine(file: File) {
        if (!file.exists()) return
        val backup = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
        runCatching { Files.move(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }

    private fun writeAtomically(file: File, content: String) {
        check(file.parentFile?.let { it.exists() || it.mkdirs() } == true) { "App-Speicherordner konnte nicht angelegt werden." }
        val temporary = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(temporary).use { output ->
            output.write(content.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        try {
            Files.move(
                temporary.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }
}
