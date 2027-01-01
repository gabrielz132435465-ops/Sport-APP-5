package de.bergform.app.data

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Local, deliberately conservative summaries built only from rides the user approved. */
data class PowerBestEffort(val seconds: Int, val watts: Int)
data class WeeklyTrainingLoad(val weekOffset: Int, val minutes: Int, val loadPoints: Int)
data class ClimbInsight(
    val rideId: String,
    val dateEpochMs: Long,
    val distanceKm: Double,
    val ascentMeters: Int,
    val averageGradientPercent: Double
)
data class RideReport(val headline: String, val observations: List<String>, val nextStep: String)

object TrainingInsights {
    private const val DAY_MS = 86_400_000L
    private const val MAX_POWER_GAP_SECONDS = 5.0
    private val powerDurations = listOf(5, 60, 300, 1200)

    /** Best continuous efforts from the last 28 days; incomplete windows are never extrapolated. */
    fun powerProfile(
        rides: List<Ride>,
        nowMs: Long = System.currentTimeMillis(),
        lookbackDays: Int = 28
    ): List<PowerBestEffort> {
        val from = nowMs - lookbackDays.coerceAtLeast(1) * DAY_MS
        val eligible = rides.filter {
            it.withoutMotor && it.includeInTrainingAnalysis == true && !it.isTargetClimbTest &&
                it.startEpochMs in from..nowMs
        }
        val bestByDuration = powerDurations.associateWith { 0.0 }.toMutableMap()
        eligible.forEach { ride ->
            val bestForRide = bestContinuousAverages(ride.samples, powerDurations)
            powerDurations.forEach { duration ->
                val value = bestForRide[duration] ?: 0.0
                if (value > (bestByDuration[duration] ?: 0.0)) bestByDuration[duration] = value
            }
        }
        return powerDurations.mapNotNull { duration ->
            bestByDuration[duration]?.takeIf { it > 0.0 }?.let { PowerBestEffort(duration, it.roundToInt()) }
        }
    }

    /**
     * Time-weighted means over several complete intervals. Samples are sorted and
     * de-duplicated once per ride; long gaps split the trace and are never interpolated.
     */
    private fun bestContinuousAverages(
        samples: List<RideSample>,
        durationsSeconds: List<Int>
    ): Map<Int, Double> {
        val sorted = samples.mapNotNull { sample ->
            val time = sample.secondsFromStart
            val watts = sample.powerWatts
            if (time.isFinite() && time >= 0.0 && watts != null && watts.isFinite() && watts in 0.0..2000.0) {
                time to watts
            } else null
        }.sortedBy { it.first }
        if (sorted.size < 2) return emptyMap()

        val points = sorted.groupBy { it.first }.map { (time, sameTime) ->
            time to sameTime.map { it.second }.average()
        }
        if (points.size < 2) return emptyMap()
        val best = durationsSeconds.associateWith { 0.0 }.toMutableMap()

        fun evaluate(from: Int, until: Int) {
            val count = until - from
            if (count < 2) return
            val prefixArea = DoubleArray(count)
            for (i in 1 until count) {
                val left = points[from + i - 1]
                val right = points[from + i]
                val gap = right.first - left.first
                if (gap <= 0.0 || gap > MAX_POWER_GAP_SECONDS) return
                prefixArea[i] = prefixArea[i - 1] + (left.second + right.second) * 0.5 * gap
            }

            durationsSeconds.forEach { durationSeconds ->
                val duration = durationSeconds.toDouble()
                if (points[until - 1].first - points[from].first < duration) return@forEach
                var endIndex = 1
                for (startIndex in 0 until count - 1) {
                    val endTime = points[from + startIndex].first + duration
                    if (endTime > points[until - 1].first) break
                    endIndex = maxOf(endIndex, startIndex + 1)
                    while (endIndex < count && points[from + endIndex].first < endTime) endIndex++
                    val endArea = when {
                        endIndex < count && kotlin.math.abs(points[from + endIndex].first - endTime) < 1e-7 ->
                            prefixArea[endIndex]
                        endIndex in 1 until count -> {
                            val left = points[from + endIndex - 1]
                            val right = points[from + endIndex]
                            val gap = right.first - left.first
                            if (gap <= 0.0 || gap > MAX_POWER_GAP_SECONDS) continue
                            val part = (endTime - left.first) / gap
                            val endWatts = left.second + (right.second - left.second) * part
                            prefixArea[endIndex - 1] + (left.second + endWatts) * 0.5 * (endTime - left.first)
                        }
                        else -> continue
                    }
                    val average = (endArea - prefixArea[startIndex]) / duration
                    if (average.isFinite() && average > (best[durationSeconds] ?: 0.0)) best[durationSeconds] = average
                }
            }
        }

        var segmentStart = 0
        for (index in 1 until points.size) {
            if (points[index].first - points[index - 1].first > MAX_POWER_GAP_SECONDS) {
                evaluate(segmentStart, index)
                segmentStart = index
            }
        }
        evaluate(segmentStart, points.size)
        return best
    }

    /** Four rolling seven-day windows. Values are estimates, not CTL/ATL/TSB. */
    fun weeklyLoad(rides: List<Ride>, nowMs: Long, ftpWatts: Int?): List<WeeklyTrainingLoad> {
        return (3 downTo 0).map { offset ->
            val end = nowMs - offset * 7L * DAY_MS
            val start = end - 7L * DAY_MS
            val weekRides = rides.filter {
                it.withoutMotor && it.includeInTrainingAnalysis == true && !it.isTargetClimbTest &&
                    it.startEpochMs in start until end
            }
            var minutes = 0.0
            var load = 0.0
            weekRides.forEach { ride ->
                val duration = (ride.movingSeconds?.takeIf { it > 0.0 } ?: ride.durationSeconds ?: 0.0) / 60.0
                if (duration.isFinite() && duration > 0.0) {
                    minutes += duration
                    val rpe = ride.perceivedExertion
                    val power = ride.avgPowerWatts?.takeIf { it in 0.0..2000.0 }
                        ?: ride.samples.mapNotNull { it.powerWatts?.takeIf { watts -> watts in 0.0..2000.0 } }
                            .takeIf { it.size >= 10 }?.average()
                    val factor = when {
                        rpe != null && rpe in 1..10 -> rpe.toDouble()
                        ftpWatts != null && ftpWatts > 0 && power != null && power > 0.0 ->
                            3.0 + (power / ftpWatts).coerceIn(0.35, 1.5) * 4.0
                        else -> 5.0
                    }
                    load += duration * factor
                }
            }
            WeeklyTrainingLoad(3 - offset, minutes.roundToInt(), load.roundToInt())
        }
    }

    /** Detects individual uphill sections from GPS/elevation tracks, not whole-ride averages. */
    fun climbInsights(
        rides: List<Ride>,
        nowMs: Long = System.currentTimeMillis(),
        lookbackDays: Int = 90
    ): List<ClimbInsight> {
        val from = nowMs - lookbackDays.coerceAtLeast(1) * DAY_MS
        return rides.asSequence()
            .filter {
                it.withoutMotor && it.includeInTrainingAnalysis == true && !it.isTargetClimbTest &&
                    it.startEpochMs in from..nowMs
            }
            .flatMap { ride -> detectClimbs(ride).asSequence() }
            .sortedWith(compareByDescending<ClimbInsight> { it.averageGradientPercent }.thenByDescending { it.ascentMeters })
            .take(3)
            .toList()
    }

    private data class ElevationPoint(
        val latitude: Double,
        val longitude: Double,
        val altitude: Double,
        val seconds: Double?,
        val segmentStart: Boolean
    )

    private data class DistanceElevation(val distance: Double, val altitude: Double)

    private fun detectClimbs(ride: Ride): List<ClimbInsight> {
        val source = if (ride.route.size >= 2) {
            ride.route.map {
                ElevationPoint(it.latitude, it.longitude, it.altitudeMeters ?: Double.NaN, it.secondsFromStart, it.segmentStart)
            }
        } else {
            ride.samples.mapNotNull { sample ->
                val lat = sample.latitude ?: return@mapNotNull null
                val lon = sample.longitude ?: return@mapNotNull null
                ElevationPoint(lat, lon, sample.altitudeMeters ?: Double.NaN, sample.secondsFromStart, false)
            }
        }
        if (source.size < 3) return emptyList()

        val groups = mutableListOf<MutableList<ElevationPoint>>()
        var current = mutableListOf<ElevationPoint>()
        source.forEach { point ->
            val valid = point.latitude in -90.0..90.0 && point.longitude in -180.0..180.0 &&
                point.altitude.isFinite() && point.altitude in -500.0..9000.0
            if (!valid) {
                if (current.size >= 3) groups += current
                current = mutableListOf()
                return@forEach
            }
            val previous = current.lastOrNull()
            val gapSeconds = if (previous?.seconds != null && point.seconds != null) point.seconds - previous.seconds else 0.0
            val jumpMeters = previous?.let { haversineMeters(it.latitude, it.longitude, point.latitude, point.longitude) } ?: 0.0
            val newSegment = point.segmentStart || (previous != null && (gapSeconds > 60.0 || gapSeconds < 0.0 || jumpMeters > 800.0))
            if (newSegment) {
                if (current.size >= 3) groups += current
                current = mutableListOf()
            }
            current += point
        }
        if (current.size >= 3) groups += current

        val found = mutableListOf<ClimbInsight>()
        groups.forEach { group ->
            val distancePoints = mutableListOf<DistanceElevation>()
            var distance = 0.0
            group.forEachIndexed { index, point ->
                if (index > 0) {
                    val previous = group[index - 1]
                    distance += haversineMeters(previous.latitude, previous.longitude, point.latitude, point.longitude)
                }
                distancePoints += DistanceElevation(distance, point.altitude)
            }
            if (distancePoints.size < 3 || distance < 400.0) return@forEach

            // A three-point median suppresses isolated GPS altitude spikes without smoothing away long climbs.
            val smoothed = distancePoints.indices.map { index ->
                val fromIndex = (index - 1).coerceAtLeast(0)
                val untilIndex = (index + 1).coerceAtMost(distancePoints.lastIndex)
                distancePoints.subList(fromIndex, untilIndex + 1).map { it.altitude }.sorted()[((untilIndex - fromIndex) / 2)]
            }
            var lowIndex = 0
            var peakIndex = 0

            fun saveCandidate() {
                val start = distancePoints[lowIndex]
                val peak = distancePoints[peakIndex]
                val climbDistance = peak.distance - start.distance
                val gain = smoothed[peakIndex] - smoothed[lowIndex]
                val gradient = if (climbDistance > 0.0) gain / climbDistance * 100.0 else 0.0
                if (climbDistance >= 400.0 && gain >= 20.0 && gradient >= 2.0) {
                    found += ClimbInsight(
                        rideId = ride.id,
                        dateEpochMs = ride.startEpochMs,
                        distanceKm = climbDistance / 1000.0,
                        ascentMeters = gain.roundToInt(),
                        averageGradientPercent = gradient
                    )
                }
            }

            for (index in 1 until distancePoints.size) {
                val altitude = smoothed[index]
                if (index > peakIndex && smoothed[peakIndex] - altitude >= 8.0 && smoothed[peakIndex] - smoothed[lowIndex] >= 20.0) {
                    saveCandidate()
                    lowIndex = index
                    peakIndex = index
                } else if (altitude < smoothed[lowIndex] - 4.0) {
                    lowIndex = index
                    peakIndex = index
                } else if (altitude > smoothed[peakIndex]) {
                    peakIndex = index
                }
            }
            saveCandidate()
        }
        return found
    }

    /** A short, transparent post-ride summary; it does not invent performance or recovery scores. */
    fun rideReport(ride: Ride): RideReport {
        val observations = mutableListOf<String>()
        val distance = ride.distanceMeters?.takeIf { it.isFinite() && it in 1.0..1_000_000.0 }
        val ascent = ride.ascentMeters?.takeIf { it.isFinite() && it in 0.0..30_000.0 }
        val duration = (ride.movingSeconds?.takeIf { it.isFinite() && it > 0.0 }
            ?: ride.durationSeconds?.takeIf { it.isFinite() && it > 0.0 })
        val averagePower = ride.avgPowerWatts?.takeIf { it.isFinite() && it in 0.0..2_000.0 }
        val averageHeartRate = ride.avgHeartRateBpm?.takeIf { it.isFinite() && it in 40.0..220.0 }
        val hasPowerSamples = ride.samples.any { it.powerWatts?.let { watts -> watts.isFinite() && watts in 0.0..2_000.0 } == true }

        distance?.let {
            observations += "Strecke: ${String.format(java.util.Locale.GERMANY, "%.2f", it / 1000.0)} km"
        }
        duration?.let { observations += "Fahrzeit: ${formatReportDuration(it)}" }
        ascent?.let {
            observations += "Höhenmeter: ${it.roundToInt()} m${if (ride.ascentEstimated) " (geschätzt)" else ""}"
        }
        val averageSpeed = ride.avgSpeedMps?.takeIf { it.isFinite() && it > 0.0 }
            ?: distance?.let { value -> duration?.takeIf { it > 0.0 }?.let { value / it } }
        averageSpeed?.let {
            observations += "Durchschnitt: ${String.format(java.util.Locale.GERMANY, "%.1f", it * 3.6)} km/h"
        }
        averagePower?.let { observations += "Ø Leistung: ${it.roundToInt()} W" }
        averageHeartRate?.let { observations += "Ø Puls: ${it.roundToInt()} bpm" }
        val effort = when (ride.perceivedExertion) {
            in 1..3 -> "Leichte subjektive Belastung (${ride.perceivedExertion}/10)."
            in 4..6 -> "Mittlere subjektive Belastung (${ride.perceivedExertion}/10)."
            in 7..8 -> "Hohe subjektive Belastung (${ride.perceivedExertion}/10); plane ausreichend Erholung ein."
            in 9..10 -> "Sehr hohe subjektive Belastung (${ride.perceivedExertion}/10); vermeide direkt danach eine weitere harte Einheit."
            else -> null
        }
        val headline = when {
            ride.isTargetClimbTest -> "Bergtest gespeichert – vergleiche Zeit und Stopps mit deinen vorherigen Versuchen."
            averagePower != null && averageHeartRate != null -> "Leistungs- und Pulsdaten sind vorhanden und können für spätere Vergleiche genutzt werden."
            distance != null && duration != null -> "Fahrt erfasst. Mit weiteren Fahrten wird dein persönlicher Verlauf aussagekräftiger."
            else -> "Fahrt gespeichert. Der Bericht ist auf die tatsächlich erfassten Werte begrenzt."
        }
        val nextStep = effort ?: if (ride.perceivedExertion == null) {
            "Bewerte unten deine Anstrengung von 1 bis 10, damit BERGFORM den Belastungsverlauf besser einordnen kann."
        } else if (averagePower == null && !hasPowerSamples) {
            "Für eine Leistungsanalyse benötigst du eine Aufzeichnung mit Wattmessdaten; GPS allein reicht dafür nicht."
        } else {
            "Vergleiche diese Fahrt mit ähnlichen Einheiten, statt einen einzelnen Messwert isoliert zu bewerten."
        }
        return RideReport(headline, observations, nextStep)
    }

    private fun formatReportDuration(seconds: Double): String {
        val total = seconds.roundToInt().coerceAtLeast(0)
        val hours = total / 3600
        val minutes = total % 3600 / 60
        return if (hours > 0) "${hours} h ${minutes} min" else "$minutes min"
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val earthRadius = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2.0) * sin(dLat / 2.0) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2.0) * sin(dLon / 2.0)
        return 2.0 * earthRadius * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }
}
