package de.bergform.app.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.readRecord
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import de.bergform.app.data.HealthRideCandidate
import de.bergform.app.data.Ride
import de.bergform.app.data.RideSample
import de.bergform.app.data.TrackPoint
import de.bergform.app.data.GpsSegmentFilter
import de.bergform.app.data.validElevationMeters
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass

/** Read-only Health Connect bridge. No data is read until the user opens the import flow. */
class HealthConnectGateway(context: Context) {
    private val appContext = context.applicationContext
    // Do not initialize the Health Connect client until the user opens its import flow.
    private val client: HealthConnectClient? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        runCatching { HealthConnectClient.getOrCreate(appContext) }.getOrNull()
    }
    private val sessions = ConcurrentHashMap<String, ExerciseSessionRecord>()

    companion object {
        private const val SAMSUNG_HEALTH_PACKAGE = "com.sec.android.app.shealth"

        fun isAvailable(context: Context): Boolean =
            HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

        val sessionPermission: String = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
        val metricPermissions: Set<String> = setOf(
            HealthPermission.getReadPermission(DistanceRecord::class),
            HealthPermission.getReadPermission(SpeedRecord::class),
            HealthPermission.getReadPermission(PowerRecord::class),
            HealthPermission.getReadPermission(HeartRateRecord::class),
            HealthPermission.getReadPermission(CyclingPedalingCadenceRecord::class),
            HealthPermission.getReadPermission(ElevationGainedRecord::class),
            HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class)
        )
    }

    suspend fun grantedPermissions(): Set<String> =
        client?.permissionController?.getGrantedPermissions() ?: emptySet()

    suspend fun listBikeSessions(): List<HealthRideCandidate> {
        val hc = client ?: throw IllegalStateException("Health Connect ist auf diesem Gerät nicht verfügbar.")
        val now = Instant.now()
        val range = TimeRangeFilter.between(now.minus(30, ChronoUnit.DAYS), now)
        val records = readAll(hc, ExerciseSessionRecord::class, range)
            .filter {
                it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_BIKING &&
                    it.metadata.dataOrigin.packageName == SAMSUNG_HEALTH_PACKAGE
            }
            .sortedByDescending { it.startTime }

        sessions.clear()
        records.forEach { sessions[it.metadata.id] = it }
        return records.map { record ->
            HealthRideCandidate(
                recordId = record.metadata.id,
                name = record.title?.takeIf(String::isNotBlank) ?: "Radtour",
                startEpochMs = record.startTime.toEpochMilli(),
                endEpochMs = record.endTime.toEpochMilli(),
                durationSeconds = (record.endTime.toEpochMilli() - record.startTime.toEpochMilli()) / 1000.0
            )
        }
    }

    suspend fun importSelected(
        candidate: HealthRideCandidate,
        route: ExerciseRoute? = null,
        withoutMotor: Boolean = false
    ): Ride {
        val hc = client ?: throw IllegalStateException("Health Connect ist nicht verfügbar.")
        val session = sessionFor(candidate)
            ?: throw IllegalStateException("Die ausgewählte Tour ist nicht mehr verfügbar. Bitte lade die Liste erneut.")
        val range = TimeRangeFilter.between(session.startTime, session.endTime)

        // Health Connect may return overlapping records from several apps. Keep only
        // measurements that were written by the same Samsung Health source as the session.
        val sourcePackage = session.metadata.dataOrigin.packageName
        val sessionStart = session.startTime
        val sessionEnd = session.endTime
        fun isInsideSession(time: Instant): Boolean = !time.isBefore(sessionStart) && !time.isAfter(sessionEnd)
        fun overlapsSession(start: Instant, end: Instant): Boolean = start < sessionEnd && end > sessionStart

        // Health Connect queries return records overlapping the requested time range.
        // Keep interval summaries wholly inside the selected workout and sample values
        // only at timestamps belonging to that workout, preventing adjacent sessions
        // from leaking into this one when a source emits coarse time buckets.
        val distances = readAuthorized(hc, DistanceRecord::class, range).filter {
            it.metadata.dataOrigin.packageName == sourcePackage && it.startTime >= sessionStart && it.endTime <= sessionEnd
        }
        val speedRecords = readAuthorized(hc, SpeedRecord::class, range).filter {
            it.metadata.dataOrigin.packageName == sourcePackage && overlapsSession(it.startTime, it.endTime)
        }
        val powerRecords = readAuthorized(hc, PowerRecord::class, range).filter {
            it.metadata.dataOrigin.packageName == sourcePackage && overlapsSession(it.startTime, it.endTime)
        }
        val cadenceRecords = readAuthorized(hc, CyclingPedalingCadenceRecord::class, range).filter {
            it.metadata.dataOrigin.packageName == sourcePackage && overlapsSession(it.startTime, it.endTime)
        }
        val heartRecords = readAuthorized(hc, HeartRateRecord::class, range).filter {
            it.metadata.dataOrigin.packageName == sourcePackage && overlapsSession(it.startTime, it.endTime)
        }
        val elevationRecords = readAuthorized(hc, ElevationGainedRecord::class, range).filter {
            it.metadata.dataOrigin.packageName == sourcePackage && it.startTime >= sessionStart && it.endTime <= sessionEnd
        }
        val calorieRecords = readAuthorized(hc, TotalCaloriesBurnedRecord::class, range).filter {
            it.metadata.dataOrigin.packageName == sourcePackage && it.startTime >= sessionStart && it.endTime <= sessionEnd
        }

        val distance = distances.sumOf { it.distance.inMeters.takeIf { value -> value.isFinite() && value in 0.0..1_000_000.0 } ?: 0.0 }
            .takeIf { it.isFinite() && it in 0.0..1_000_000.0 } ?: 0.0
        val speeds = speedRecords.flatMap { it.samples.filter { sample -> isInsideSession(sample.time) }.map { sample -> sample.speed.inMetersPerSecond } }.filter { it.isFinite() && it in 0.0..45.0 }
        val powers = powerRecords.flatMap { it.samples.filter { sample -> isInsideSession(sample.time) }.map { sample -> sample.power.inWatts } }.filter { it.isFinite() && it in 0.0..2_000.0 }
        val cadences = cadenceRecords.flatMap { it.samples.filter { sample -> isInsideSession(sample.time) }.map { sample -> sample.revolutionsPerMinute } }.filter { it.isFinite() && it in 0.0..250.0 }
        val heartRates = heartRecords.flatMap { it.samples.filter { sample -> isInsideSession(sample.time) }.map { sample -> sample.beatsPerMinute.toDouble() } }.filter { it.isFinite() && it in 25.0..240.0 }
        val reportedAscent = elevationRecords.sumOf { it.elevation.inMeters.takeIf { value -> value.isFinite() && value in 0.0..100_000.0 } ?: 0.0 }
            .takeIf { it.isFinite() && it in 0.0..100_000.0 && it > 0.0 }
        val calories = calorieRecords.sumOf { it.energy.inKilocalories.takeIf { value -> value.isFinite() && value in 0.0..10_000.0 } ?: 0.0 }
            .takeIf { it.isFinite() && it in 0.0..10_000.0 && it > 0.0 }

        // Preserve sub-second timing where Health Connect provides it. A one-second
        // bucket would collapse otherwise distinct power/heart-rate samples.
        val samplesByTime = sortedMapOf<Long, RideSample>()
        fun updateSample(time: Instant, update: (RideSample) -> RideSample) {
            if (!isInsideSession(time)) return
            val elapsedMs = (time.toEpochMilli() - candidate.startEpochMs).coerceAtLeast(0L)
            val bucket = (elapsedMs / 250.0).toLong()
            val current = samplesByTime[bucket] ?: RideSample(secondsFromStart = elapsedMs / 1000.0)
            samplesByTime[bucket] = update(current)
        }
        speedRecords.forEach { record -> record.samples.forEach { sample ->
            val speed = sample.speed.inMetersPerSecond
            if (speed in 0.0..45.0) updateSample(sample.time) { it.copy(speedMps = speed) }
        } }
        powerRecords.forEach { record -> record.samples.forEach { sample ->
            val power = sample.power.inWatts
            if (power in 0.0..2_000.0) updateSample(sample.time) { it.copy(powerWatts = power) }
        } }
        cadenceRecords.forEach { record -> record.samples.forEach { sample ->
            val cadence = sample.revolutionsPerMinute
            if (cadence in 0.0..250.0) updateSample(sample.time) { it.copy(cadenceRpm = cadence) }
        } }
        heartRecords.forEach { record -> record.samples.forEach { sample ->
            val heartRate = sample.beatsPerMinute.toDouble()
            if (heartRate in 25.0..240.0) updateSample(sample.time) { it.copy(heartRateBpm = heartRate) }
        } }

        val sortedLocations = route?.route?.sortedBy { it.time }.orEmpty()
        val routePoints = mutableListOf<TrackPoint>()
        var previousRouteTime: Instant? = null
        var previousLatitude: Double? = null
        var previousLongitude: Double? = null
        sortedLocations.forEach { location ->
            if (!isInsideSession(location.time) || !location.latitude.isFinite() || !location.longitude.isFinite() ||
                location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0
            ) return@forEach

            val previousTime = previousRouteTime
            val deltaSeconds = previousTime?.let { (location.time.toEpochMilli() - it.toEpochMilli()) / 1000.0 } ?: 0.0
            val segmentDistance = if (previousLatitude != null && previousLongitude != null) {
                haversineMeters(previousLatitude!!, previousLongitude!!, location.latitude, location.longitude)
            } else 0.0
            // Health Connect routes can contain sparse samples. Never draw or count
            // a straight line across a long recording gap or an impossible GPS jump.
            val startsNewSegment = previousTime == null ||
                GpsSegmentFilter.shouldStartNewRecordedSegment(segmentDistance, deltaSeconds)
            val elapsedMs = (location.time.toEpochMilli() - candidate.startEpochMs).coerceAtLeast(0L)
            routePoints += TrackPoint(
                latitude = location.latitude,
                longitude = location.longitude,
                altitudeMeters = validElevationMeters(location.altitude?.inMeters),
                secondsFromStart = elapsedMs / 1000.0,
                segmentStart = startsNewSegment
            )
            previousRouteTime = location.time
            previousLatitude = location.latitude
            previousLongitude = location.longitude

            val bucket = (elapsedMs / 250.0).toLong()
            samplesByTime[bucket] = (samplesByTime[bucket] ?: RideSample(secondsFromStart = elapsedMs / 1000.0)).copy(
                latitude = location.latitude,
                longitude = location.longitude,
                altitudeMeters = validElevationMeters(location.altitude?.inMeters)
            )
        }

        val routeDistance = routePoints.zipWithNext().sumOf { (a, b) ->
            if (b.segmentStart) 0.0 else haversineMeters(a.latitude, a.longitude, b.latitude, b.longitude)
        }.takeIf { it > 0.0 }
        val selectedDistance = distance.takeIf { it > 0.0 } ?: routeDistance

        var previousAltitude: Double? = null
        var estimatedAscent = 0.0
        routePoints.forEach { point ->
            if (point.segmentStart) previousAltitude = null
            val altitude = point.altitudeMeters
            if (altitude != null) {
                previousAltitude?.let { previous ->
                    if (altitude - previous > 1.0) estimatedAscent += altitude - previous
                }
                previousAltitude = altitude
            }
        }
        val ascent = reportedAscent ?: estimatedAscent.takeIf { it > 0.0 }
        val duration = candidate.durationSeconds.takeIf { it.isFinite() && it in 1.0..172_800.0 }
        val avgSpeed = (speeds.takeIf { it.isNotEmpty() }?.average()
            ?: if (selectedDistance != null && duration != null && duration > 0.0) selectedDistance / duration else null)
            ?.takeIf { it.isFinite() && it in 0.0..45.0 }

        return Ride(
            source = "Samsung Health",
            sourceId = "health-connect:${candidate.recordId}",
            startEpochMs = candidate.startEpochMs,
            durationSeconds = duration,
            movingSeconds = null,
            distanceMeters = selectedDistance,
            distanceEstimated = distance <= 0.0 && routeDistance != null,
            ascentMeters = ascent,
            ascentEstimated = reportedAscent == null && ascent != null,
            avgSpeedMps = avgSpeed,
            maxSpeedMps = speeds.maxOrNull(),
            avgPowerWatts = powers.takeIf { it.isNotEmpty() }?.average(),
            maxPowerWatts = powers.maxOrNull(),
            avgCadenceRpm = cadences.takeIf { it.isNotEmpty() }?.average(),
            maxCadenceRpm = cadences.maxOrNull(),
            avgHeartRateBpm = heartRates.takeIf { it.isNotEmpty() }?.average(),
            maxHeartRateBpm = heartRates.maxOrNull(),
            caloriesKcal = calories,
            route = routePoints,
            samples = samplesByTime.values.toList(),
            withoutMotor = withoutMotor
        )
    }

    /** Called only after the user taps one specific activity in the import list. */
    suspend fun getRouteResult(candidate: HealthRideCandidate): ExerciseRouteResult? {
        val hc = client ?: return null
        val session = sessionFor(candidate) ?: return null
        return hc.readRecord<ExerciseSessionRecord>(session.metadata.id)
            .record
            .exerciseRouteResult
    }

    /** Re-resolve a selected session if Android recreated the activity after a permission dialog. */
    private suspend fun sessionFor(candidate: HealthRideCandidate): ExerciseSessionRecord? {
        sessions[candidate.recordId]?.let { return it }
        val hc = client ?: return null
        val start = Instant.ofEpochMilli(candidate.startEpochMs).minusSeconds(2)
        val end = Instant.ofEpochMilli(candidate.endEpochMs).plusSeconds(2)
        val session = readAll(hc, ExerciseSessionRecord::class, TimeRangeFilter.between(start, end))
            .firstOrNull {
                it.metadata.id == candidate.recordId &&
                    it.metadata.dataOrigin.packageName == SAMSUNG_HEALTH_PACKAGE
            }
        if (session != null) sessions[candidate.recordId] = session
        return session
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val earthRadius = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = kotlin.math.sin(dLat / 2.0) * kotlin.math.sin(dLat / 2.0) +
            kotlin.math.cos(Math.toRadians(lat1)) * kotlin.math.cos(Math.toRadians(lat2)) *
            kotlin.math.sin(dLon / 2.0) * kotlin.math.sin(dLon / 2.0)
        return 2.0 * earthRadius * kotlin.math.asin(kotlin.math.sqrt(a.coerceIn(0.0, 1.0)))
    }

    private suspend fun <T : Record> readAuthorized(
        hc: HealthConnectClient,
        type: KClass<T>,
        range: TimeRangeFilter
    ): List<T> = try {
        readAll(hc, type, range)
    } catch (_: SecurityException) {
        // Optional data types may have been denied. Keep the import usable without them.
        emptyList()
    }

    private suspend fun <T : Record> readAll(
        hc: HealthConnectClient,
        type: KClass<T>,
        range: TimeRangeFilter
    ): List<T> {
        val all = mutableListOf<T>()
        var pageToken: String? = null
        do {
            val response = hc.readRecords(
                ReadRecordsRequest(
                    recordType = type,
                    timeRangeFilter = range,
                    pageSize = 500,
                    pageToken = pageToken
                )
            )
            all += response.records
            pageToken = response.pageToken?.takeIf { it.isNotBlank() }
        } while (pageToken != null)
        return all
    }
}
