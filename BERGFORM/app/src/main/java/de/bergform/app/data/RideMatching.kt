package de.bergform.app.data

import kotlin.math.abs

/** Conservative cross-source matching to avoid counting the same activity twice. */
internal object RideMatching {
    fun isSameRide(a: Ride, b: Ride): Boolean {
        // Repeated target-climb attempts are separate test results, even if they
        // happen close together and have the same fixed distance.
        if (a.isTargetClimbTest || b.isTargetClimbTest) return false
        // A GPX without timestamps gets an import-time placeholder. It must never be
        // heuristically matched to a real activity just because it was imported nearby.
        if (!a.startTimeKnown || !b.startTimeKnown) return false
        if (abs(a.startEpochMs - b.startEpochMs) > 5 * 60 * 1000L) return false

        val distanceA = a.distanceMeters
        val distanceB = b.distanceMeters
        if (distanceA != null && distanceB != null && distanceA > 0.0 && distanceB > 0.0) {
            val distanceMatches = abs(distanceA - distanceB) / maxOf(distanceA, distanceB) <= 0.08
            if (!distanceMatches) return false
            val durationA = a.durationSeconds
            val durationB = b.durationSeconds
            if (durationA != null && durationB != null && durationA > 0.0 && durationB > 0.0) {
                val durationTolerance = maxOf(90.0, maxOf(durationA, durationB) * 0.10)
                if (abs(durationA - durationB) > durationTolerance) return false
            }
            return true
        }

        // If one source lacks distance, require close duration as a second signal.
        val durationA = a.durationSeconds
        val durationB = b.durationSeconds
        return durationA != null && durationB != null && abs(durationA - durationB) <= 90.0
    }
}
