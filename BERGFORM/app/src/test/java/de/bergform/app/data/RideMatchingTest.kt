package de.bergform.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RideMatchingTest {
    private fun ride(
        source: String,
        startMs: Long = 1_800_000_000_000L,
        distance: Double? = 20_000.0,
        duration: Double? = 3_600.0,
        isTargetClimbTest: Boolean = false,
        startTimeKnown: Boolean = true
    ) = Ride(
        source = source,
        sourceId = "$source:$startMs",
        startEpochMs = startMs,
        distanceMeters = distance,
        durationSeconds = duration,
        isTargetClimbTest = isTargetClimbTest,
        startTimeKnown = startTimeKnown
    )

    @Test
    fun sameActivityFromDifferentSourcesIsMatched() {
        assertTrue(RideMatching.isSameRide(ride("FIT"), ride("Samsung Health", startMs = 1_800_000_120_000L, distance = 20_500.0)))
    }

    @Test
    fun ridesFarApartAreNotMatched() {
        assertFalse(RideMatching.isSameRide(ride("FIT"), ride("Samsung Health", startMs = 1_800_000_600_000L)))
    }

    @Test
    fun targetClimbAttemptsAreNeverMergedByHeuristic() {
        assertFalse(RideMatching.isSameRide(ride("Zielanstieg", isTargetClimbTest = true), ride("Zielanstieg", startMs = 1_800_000_120_000L, isTargetClimbTest = true)))
    }

    @Test
    fun similarDistanceButVeryDifferentDurationIsNotMerged() {
        assertFalse(
            RideMatching.isSameRide(
                ride("FIT", duration = 1_800.0),
                ride("Samsung Health", startMs = 1_800_000_120_000L, duration = 3_600.0)
            )
        )
    }

    @Test
    fun gpxWithoutTimestampIsNeverHeuristicallyMerged() {
        assertFalse(
            RideMatching.isSameRide(
                ride("GPX", startTimeKnown = false),
                ride("FIT", startMs = 1_800_000_000_000L + 60_000L)
            )
        )
    }

    @Test
    fun missingDistanceFallsBackToDuration() {
        assertTrue(RideMatching.isSameRide(ride("FIT", distance = null), ride("Samsung Health", distance = 19_500.0, duration = 3_650.0)))
        assertFalse(RideMatching.isSameRide(ride("FIT", distance = null), ride("Samsung Health", distance = 19_500.0, duration = 4_000.0)))
    }
}
