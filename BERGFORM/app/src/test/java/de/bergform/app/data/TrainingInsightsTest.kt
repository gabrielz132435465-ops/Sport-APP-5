package de.bergform.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrainingInsightsTest {
    @Test
    fun powerProfileFindsOnlyCompleteEffortsFromApprovedRecentRide() {
        val now = 1_000_000_000L
        val ride = Ride(
            source = "FIT", sourceId = "power-profile", startEpochMs = now - 60_000L,
            withoutMotor = true, includeInTrainingAnalysis = true,
            samples = (0..1200).map { second ->
                RideSample(secondsFromStart = second.toDouble(), powerWatts = 200.0)
            }
        )
        val profile = TrainingInsights.powerProfile(listOf(ride), now, 28)
        assertEquals(listOf(5, 60, 300, 1200), profile.map { it.seconds })
        assertTrue(profile.all { it.watts == 200 })
    }

    @Test
    fun eighteenMinuteEffortIsNotPresentedAsTwentyMinuteBest() {
        val now = 1_000_000_000L
        val ride = Ride(
            source = "FIT", sourceId = "too-short", startEpochMs = now - 1_000L,
            withoutMotor = true, includeInTrainingAnalysis = true,
            samples = (0..1080).map { second ->
                RideSample(secondsFromStart = second.toDouble(), powerWatts = 250.0)
            }
        )
        val profile = TrainingInsights.powerProfile(listOf(ride), now)
        assertFalse(profile.any { it.seconds == 1200 })
    }

    @Test
    fun oldRideIsNotIncludedInFourWeekPowerProfile() {
        val now = 1_000_000_000L
        val ride = Ride(
            source = "FIT", sourceId = "old", startEpochMs = now - 29L * 86_400_000L,
            withoutMotor = true, includeInTrainingAnalysis = true,
            samples = (0..1200).map { second -> RideSample(second.toDouble(), powerWatts = 300.0) }
        )
        assertTrue(TrainingInsights.powerProfile(listOf(ride), now).isEmpty())
    }

    @Test
    fun excludesUnapprovedAndMotorAssistedRides() {
        val samples = (0..1200).map { second ->
            RideSample(secondsFromStart = second.toDouble(), powerWatts = 300.0)
        }
        val ride = Ride(source = "FIT", sourceId = "private", startEpochMs = 1_000L, samples = samples, includeInTrainingAnalysis = false)
        val motorRide = ride.copy(sourceId = "motor", includeInTrainingAnalysis = true, withoutMotor = false)
        assertTrue(TrainingInsights.powerProfile(listOf(ride, motorRide), 2_000L).isEmpty())
    }

    @Test
    fun gapsLongerThanFiveSecondsAreNotBridged() {
        val now = 1_000_000_000L
        val samples = (0..600).map { second -> RideSample(second.toDouble(), powerWatts = 200.0) } +
            (611..1211).map { second -> RideSample(second.toDouble(), powerWatts = 200.0) }
        val ride = Ride(
            source = "FIT", sourceId = "gap", startEpochMs = now - 1L,
            withoutMotor = true, includeInTrainingAnalysis = true, samples = samples
        )
        assertFalse(TrainingInsights.powerProfile(listOf(ride), now).any { it.seconds == 1200 })
    }

    @Test
    fun climbInsightsFindsAnIndividualHillFromGpsElevation() {
        val now = 1_000_000_000L
        val route = (0..20).map { index ->
            val elevation = if (index <= 10) index * 10.0 else (20 - index) * 10.0
            TrackPoint(
                latitude = 51.0 + index * 0.001,
                longitude = 7.0,
                altitudeMeters = elevation,
                secondsFromStart = index * 30.0,
                segmentStart = index == 0
            )
        }
        val ride = Ride(
            source = "FIT", sourceId = "hill", startEpochMs = now - 1_000L,
            withoutMotor = true, includeInTrainingAnalysis = true,
            route = route, ascentMeters = 200.0, distanceMeters = 2_200.0
        )
        val climbs = TrainingInsights.climbInsights(listOf(ride), now)
        assertEquals(1, climbs.size)
        assertTrue(climbs.single().ascentMeters >= 80)
        assertTrue(climbs.single().averageGradientPercent >= 5.0)
    }

    @Test
    fun summaryAscentWithoutRouteDoesNotPretendToKnowClimbSegments() {
        val now = 1_000_000_000L
        val ride = Ride(
            source = "FIT", sourceId = "no-route", startEpochMs = now - 1_000L,
            withoutMotor = true, includeInTrainingAnalysis = true,
            distanceMeters = 10_000.0, ascentMeters = 300.0
        )
        assertTrue(TrainingInsights.climbInsights(listOf(ride), now).isEmpty())
    }

    @Test
    fun climbInsightsOnlyUseApprovedNonMotorRides() {
        val now = 1_000_000_000L
        val route = (0..20).map { index ->
            TrackPoint(51.0 + index * 0.001, 7.0, if (index <= 10) index * 10.0 else (20 - index) * 10.0, index * 30.0, index == 0)
        }
        val approved = Ride(source = "FIT", sourceId = "climb", startEpochMs = now - 1L, route = route, includeInTrainingAnalysis = true)
        val excluded = approved.copy(sourceId = "excluded", includeInTrainingAnalysis = false)
        val motor = approved.copy(sourceId = "motor", withoutMotor = false)
        assertEquals(1, TrainingInsights.climbInsights(listOf(approved, excluded, motor), now).size)
    }

    @Test
    fun reportDoesNotInventValuesThatAreNotPresent() {
        val ride = Ride(source = "GPX", sourceId = "report", startEpochMs = 1_000L)
        val report = TrainingInsights.rideReport(ride)
        assertTrue(report.observations.isEmpty())
        assertTrue(report.nextStep.contains("Bewerte unten"))
    }
    @Test
    fun reportIgnoresNonFiniteAndImplausibleSummaryMetrics() {
        val ride = Ride(
            source = "FIT", sourceId = "bad-metrics", startEpochMs = 1_000L,
            distanceMeters = Double.POSITIVE_INFINITY,
            durationSeconds = Double.NaN,
            ascentMeters = Double.POSITIVE_INFINITY,
            avgSpeedMps = Double.NaN,
            avgPowerWatts = Double.POSITIVE_INFINITY,
            avgHeartRateBpm = 999.0
        )
        val report = TrainingInsights.rideReport(ride)
        assertTrue(report.observations.isEmpty())
        assertTrue(report.headline.startsWith("Fahrt gespeichert"))
    }

    @Test
    fun weeklyLoadSeparatesFourWeeksAndExcludesUnapprovedRides() {
        val now = 1_000_000_000L
        val current = Ride(
            source = "FIT", sourceId = "current", startEpochMs = now - 60_000L,
            durationSeconds = 3_600.0, withoutMotor = true, includeInTrainingAnalysis = true,
            perceivedExertion = 6
        )
        val older = Ride(
            source = "FIT", sourceId = "older", startEpochMs = now - 20L * 86_400_000L,
            durationSeconds = 7_200.0, withoutMotor = true, includeInTrainingAnalysis = true,
            perceivedExertion = 4
        )
        val unapproved = current.copy(sourceId = "unapproved", includeInTrainingAnalysis = false)
        val motor = current.copy(sourceId = "motor", withoutMotor = false)
        val loads = TrainingInsights.weeklyLoad(listOf(current, older, unapproved, motor), now, null)
        assertEquals(4, loads.size)
        assertEquals(60, loads.last().minutes)
        assertEquals(120, loads[1].minutes)
        assertEquals(0, loads[0].minutes)
        assertTrue(loads.last().loadPoints > 0)
    }

}
