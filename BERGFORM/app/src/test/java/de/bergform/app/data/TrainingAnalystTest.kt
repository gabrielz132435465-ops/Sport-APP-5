package de.bergform.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class TrainingAnalystTest {
    @Test
    fun powerPhaseUsesFtpBasedWattBands() {
        val threshold = WorkoutPhase("Schwelle", 180, PowerZone.THRESHOLD)
        assertEquals("180–195 W", threshold.wattTarget(200))
        assertEquals("FTP fehlt", threshold.wattTarget(null))
    }

    @Test
    fun estimatesFtpOnlyFromContinuousTwentyMinutePowerTrace() {
        val samples = (0..1200).map { second ->
            RideSample(secondsFromStart = second.toDouble(), powerWatts = 200.0)
        }
        val ride = Ride(
            source = "FIT",
            sourceId = "test",
            startEpochMs = 1_000_000L,
            durationSeconds = 1200.0,
            samples = samples
        )

        assertEquals(190.0, TrainingAnalyst.estimateFtp(ride)!!, 0.01)
    }

    @Test
    fun zeroWattCoastingSamplesAreIncludedInTwentyMinuteAverage() {
        val samples = (0..1200).map { second ->
            RideSample(
                secondsFromStart = second.toDouble(),
                powerWatts = when (second) { in 0..599 -> 200.0; 600 -> 100.0; else -> 0.0 }
            )
        }
        val ride = Ride(
            source = "FIT",
            sourceId = "coasting-power-curve",
            startEpochMs = 1_000_000L,
            durationSeconds = 1200.0,
            samples = samples
        )

        // Only the full 20-minute window exists; its mean is 100 W, so FTP is 95 W.
        assertEquals(95.0, TrainingAnalyst.estimateFtp(ride)!!, 0.01)
    }

    @Test
    fun duplicateTimestampsDoNotInvalidateOtherwiseContinuousFtpTrace() {
        val samples = (0..1200).map { second ->
            RideSample(secondsFromStart = second.toDouble(), powerWatts = 200.0)
        }.toMutableList().apply {
            add(RideSample(secondsFromStart = 600.0, powerWatts = 200.0))
        }
        val ride = Ride(
            source = "FIT",
            sourceId = "duplicate-timestamp",
            startEpochMs = 1_000_000L,
            durationSeconds = 1200.0,
            samples = samples
        )
        assertEquals(190.0, TrainingAnalyst.estimateFtp(ride)!!, 0.01)
    }

    @Test
    fun approvedFitPowerCurveIsUsedForAutomaticFtpEstimate() {
        val now = System.currentTimeMillis()
        val samples = (0..1200).map { second ->
            RideSample(secondsFromStart = second.toDouble(), powerWatts = 200.0)
        }
        val ride = Ride(
            source = "FIT",
            sourceId = "approved-power-curve",
            startEpochMs = now - 60L * 60L * 1000L,
            durationSeconds = 1200.0,
            samples = samples,
            includeInTrainingAnalysis = true
        )

        val analysis = TrainingAnalyst.analyze(listOf(ride), null, now)

        assertEquals(190, analysis.ftpWatts)
        assertTrue(analysis.ftpEstimated)
    }

    @Test
    fun unapprovedFitPowerCurveIsNotUsedForAutomaticFtpEstimate() {
        val now = System.currentTimeMillis()
        val samples = (0..1200).map { second ->
            RideSample(secondsFromStart = second.toDouble(), powerWatts = 200.0)
        }
        val ride = Ride(
            source = "FIT",
            sourceId = "unapproved-power-curve",
            startEpochMs = now - 60L * 60L * 1000L,
            durationSeconds = 1200.0,
            samples = samples,
            includeInTrainingAnalysis = false
        )

        val analysis = TrainingAnalyst.analyze(listOf(ride), null, now)

        assertNull(analysis.ftpWatts)
    }

    @Test
    fun doesNotEstimateFtpAcrossLongPowerSampleGap() {
        val samples = (0..1200).mapNotNull { second ->
            if (second in 500..525) null
            else RideSample(secondsFromStart = second.toDouble(), powerWatts = 200.0)
        }
        val ride = Ride(
            source = "FIT",
            sourceId = "gap-in-power-curve",
            startEpochMs = 1_000_000L,
            durationSeconds = 1200.0,
            samples = samples
        )

        assertNull(TrainingAnalyst.estimateFtp(ride))
    }


    @Test
    fun doesNotEstimateFtpWhenPowerSamplesHaveAGapLongerThanFiveSeconds() {
        val samples = (0..1200).mapNotNull { second ->
            if (second in 500..504) null
            else RideSample(secondsFromStart = second.toDouble(), powerWatts = 200.0)
        }
        val ride = Ride(
            source = "FIT",
            sourceId = "short-but-invalid-gap",
            startEpochMs = 1_000_000L,
            durationSeconds = 1200.0,
            samples = samples
        )

        assertNull(TrainingAnalyst.estimateFtp(ride))
    }

    @Test
    fun estimatorAcceptsDuplicateTimestampsWithoutInventingExtraDuration() {
        val samples = (0..1200).flatMap { second ->
            listOf(
                RideSample(secondsFromStart = second.toDouble(), powerWatts = 200.0),
                RideSample(secondsFromStart = second.toDouble(), powerWatts = 200.0)
            )
        }
        val ride = Ride(
            source = "FIT",
            sourceId = "duplicate-timestamps",
            startEpochMs = 1_000_000L,
            durationSeconds = 1200.0,
            samples = samples
        )

        assertEquals(190.0, TrainingAnalyst.estimateFtp(ride)!!, 0.01)
    }

    @Test
    fun doesNotGuessFtpFromSummaryAveragePowerAlone() {
        val ride = Ride(
            source = "GPX",
            sourceId = "test",
            startEpochMs = 1_000_000L,
            durationSeconds = 3600.0,
            avgPowerWatts = 220.0
        )

        assertNull(TrainingAnalyst.estimateFtp(ride))
    }

    @Test
    fun heartRateComparisonDoesNotUseStaleRidesOlderThanSixtyDays() {
        val now = LocalDate.of(2026, 12, 28).atTime(12, 0)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val rides = listOf(
            Ride(source = "FIT", sourceId = "old-a", startEpochMs = now - 100L * DAY, durationSeconds = 2400.0, avgPowerWatts = 200.0, avgHeartRateBpm = 140.0, includeInTrainingAnalysis = true),
            Ride(source = "FIT", sourceId = "old-b", startEpochMs = now - 90L * DAY, durationSeconds = 2400.0, avgPowerWatts = 205.0, avgHeartRateBpm = 142.0, includeInTrainingAnalysis = true),
            Ride(source = "FIT", sourceId = "new-a", startEpochMs = now - 2L * DAY, durationSeconds = 2400.0, avgPowerWatts = 202.0, avgHeartRateBpm = 160.0, includeInTrainingAnalysis = true),
            Ride(source = "FIT", sourceId = "new-b", startEpochMs = now - DAY, durationSeconds = 2400.0, avgPowerWatts = 198.0, avgHeartRateBpm = 161.0, includeInTrainingAnalysis = true)
        )
        val analysis = TrainingAnalyst.analyze(rides, null, now)
        assertFalse(analysis.heartRateConcern)
        assertTrue(analysis.heartRateSignal.contains("Vergleichsfahrten benötigt"))
    }

    @Test
    fun motorAssistedRidesAreExcludedFromTrainingAnalysis() {
        val now = System.currentTimeMillis()
        val motorRide = ride("motor", now - DAY, 120.0, 10).copy(withoutMotor = false)
        val analysis = TrainingAnalyst.analyze(listOf(motorRide), null, now)
        assertEquals(0, analysis.recentRideCount)
        assertFalse(analysis.highLoad)
        assertTrue(analysis.message.contains("Noch keine freigegebenen Fahrten"))
    }

    @Test
    fun rideWithoutExplicitAnalysisConsentIsExcluded() {
        val now = System.currentTimeMillis()
        val excluded = ride("not-consented", now - DAY, 90.0, 7)
            .copy(includeInTrainingAnalysis = false)
        val analysis = TrainingAnalyst.analyze(listOf(excluded), null, now)
        assertEquals(0, analysis.recentRideCount)
        assertTrue(analysis.message.contains("Noch keine freigegebenen Fahrten"))
    }

    @Test
    fun legacyRideWithoutAnalysisFlagIsExcludedUntilUserOptsIn() {
        val now = System.currentTimeMillis()
        val legacyRide = ride("legacy", now - DAY, 60.0, 5)
            .copy(includeInTrainingAnalysis = null)
        val analysis = TrainingAnalyst.analyze(listOf(legacyRide), null, now)
        assertEquals(0, analysis.recentRideCount)
        assertTrue(analysis.message.contains("Noch keine freigegebenen Fahrten"))
    }

    @Test
    fun explicitlyApprovedRideIsIncluded() {
        val now = System.currentTimeMillis()
        val approved = ride("approved", now - DAY, 60.0, 5)
            .copy(includeInTrainingAnalysis = true)
        val analysis = TrainingAnalyst.analyze(listOf(approved), null, now)
        assertEquals(1, analysis.recentRideCount)
    }

    @Test
    fun manualFtpTakesPriorityOverEstimate() {
        val analysis = TrainingAnalyst.analyze(emptyList(), manualFtpWatts = 210)
        assertEquals(210, analysis.ftpWatts)
        assertFalse(analysis.ftpEstimated)
        assertNotNull(analysis.message)
    }

    private fun ride(id: String, start: Long, minutes: Double, rpe: Int) = Ride(
        source = "FIT",
        sourceId = id,
        startEpochMs = start,
        durationSeconds = minutes * 60.0,
        perceivedExertion = rpe,
        includeInTrainingAnalysis = true
    )

    private companion object {
        const val DAY = 24L * 60L * 60L * 1000L
    }
}
