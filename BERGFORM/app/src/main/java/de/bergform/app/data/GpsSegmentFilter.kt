package de.bergform.app.data

import kotlin.math.min

/** Pure, testable filtering for consecutive GPS fixes while recording a bicycle ride. */
object GpsSegmentFilter {
    fun movementThresholdMeters(previousAccuracyMeters: Double?, currentAccuracyMeters: Double?): Double {
        val accuracies = listOfNotNull(previousAccuracyMeters, currentAccuracyMeters)
            .filter { it.isFinite() && it >= 0.0 }
        val uncertainty = if (accuracies.isEmpty()) 5.0 else accuracies.average()
        return maxOf(2.5, min(15.0, uncertainty))
    }

    fun isPlausibleSegment(
        distanceMeters: Double,
        elapsedSeconds: Double,
        previousAccuracyMeters: Double? = null,
        currentAccuracyMeters: Double? = null
    ): Boolean {
        if (!distanceMeters.isFinite() || !elapsedSeconds.isFinite() || distanceMeters < 0.0 || elapsedSeconds <= 0.0) return false
        val threshold = movementThresholdMeters(previousAccuracyMeters, currentAccuracyMeters)
        return distanceMeters >= threshold && distanceMeters / elapsedSeconds < 45.0
    }

    /** Whether two recorded fixes must be shown as separate route segments. */
    fun shouldStartNewRecordedSegment(distanceMeters: Double, elapsedSeconds: Double): Boolean =
        !distanceMeters.isFinite() || !elapsedSeconds.isFinite() || distanceMeters < 0.0 ||
            elapsedSeconds <= 0.0 || elapsedSeconds > 90.0 || distanceMeters / elapsedSeconds >= 45.0

    fun fallbackSpeedMps(distanceMeters: Double, elapsedSeconds: Double, plausibleSegment: Boolean): Double? {
        if (!plausibleSegment || !distanceMeters.isFinite() || !elapsedSeconds.isFinite() || elapsedSeconds <= 0.0) return null
        return (distanceMeters / elapsedSeconds).takeIf { it.isFinite() && it in 0.0..45.0 }
    }
}
