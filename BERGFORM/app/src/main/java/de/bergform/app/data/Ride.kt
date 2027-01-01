package de.bergform.app.data

import java.util.UUID

data class TrackPoint(
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double? = null,
    val secondsFromStart: Double? = null,
    /** True when this point starts a new GPX track segment. */
    val segmentStart: Boolean = false
)

data class RideSample(
    val secondsFromStart: Double,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val altitudeMeters: Double? = null,
    val speedMps: Double? = null,
    val powerWatts: Double? = null,
    val cadenceRpm: Double? = null,
    val heartRateBpm: Double? = null
)

data class Ride(
    val id: String = UUID.randomUUID().toString(),
    val source: String,
    val sourceId: String,
    val startEpochMs: Long,
    val durationSeconds: Double? = null,
    val movingSeconds: Double? = null,
    val distanceMeters: Double? = null,
    /** True when distance was calculated from GPS points rather than read as a summary. */
    val distanceEstimated: Boolean = false,
    val ascentMeters: Double? = null,
    /** True when ascent was derived from GPX altitude points rather than a device summary. */
    val ascentEstimated: Boolean = false,
    /** False when the source file had no recorded activity timestamp. */
    val startTimeKnown: Boolean = true,
    val avgSpeedMps: Double? = null,
    val maxSpeedMps: Double? = null,
    val avgPowerWatts: Double? = null,
    val maxPowerWatts: Double? = null,
    val avgCadenceRpm: Double? = null,
    val maxCadenceRpm: Double? = null,
    val avgHeartRateBpm: Double? = null,
    val maxHeartRateBpm: Double? = null,
    val caloriesKcal: Double? = null,
    val route: List<TrackPoint> = emptyList(),
    val samples: List<RideSample> = emptyList(),
    val withoutMotor: Boolean = true,
    /** User-rated session exertion (1 = very easy, 10 = maximal); optional and editable. */
    val perceivedExertion: Int? = null,
    /** Explicit per-ride opt-in for the local training analyst. Null means a legacy file predating this switch. */
    val includeInTrainingAnalysis: Boolean? = false,
    val isTargetClimbTest: Boolean = false,
    val climbStops: Int? = null,
    val bikeName: String = "Canyon Xyron",
    val importedAtEpochMs: Long = System.currentTimeMillis()
)

data class HealthRideCandidate(
    val recordId: String,
    val name: String,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val durationSeconds: Double
)

/** Rejects impossible elevation values before they can distort ascent and climb analysis. */
fun validElevationMeters(value: Double?): Double? =
    value?.takeIf { it.isFinite() && it in -500.0..9_000.0 }
