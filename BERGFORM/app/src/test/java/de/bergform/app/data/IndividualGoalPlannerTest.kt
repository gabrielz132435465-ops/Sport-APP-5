package de.bergform.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IndividualGoalPlannerTest {
    private val now = 1_700_000_000_000L

    private fun climbGoal(
        days: List<Int> = listOf(1, 3, 6),
        sessions: Int = 3,
        pace: GoalPace = GoalPace.MODERATE
    ) = IndividualTrainingGoal(
        id = "test-climb",
        title = "4 km bei 9 % ohne Pause",
        type = IndividualGoalType.CLIMB,
        targetDistanceKm = 4.0,
        targetGradientPercent = 9.0,
        pace = pace,
        sessionsPerWeek = sessions,
        trainingDays = days
    )

    @Test
    fun createsSeparateGoalPlanWithExpectedWeeksAndDays() {
        val plan = IndividualGoalPlanner.generate(climbGoal(), emptyList(), null, now)
        assertEquals(plan.estimatedWeeks * 3, plan.workouts.size)
        assertEquals(45, plan.baselineWeeklyMinutes)
        assertEquals(setOf(1, 3, 6), plan.workouts.map { it.weekday }.toSet())
        assertEquals(plan.estimatedWeeks, plan.workouts.map { it.week }.distinct().size)
        assertTrue(plan.estimatedWeeks in 4..104)
        assertTrue(plan.estimatedWeeksMin <= plan.estimatedWeeksMax)
        assertTrue(plan.goalSpecificSummary.contains("360 Höhenmeter"))
    }

    @Test
    fun recoveryWeekActuallyReducesPlannedMinutes() {
        val plan = IndividualGoalPlanner.generate(climbGoal(), emptyList(), null, now)
        val buildMinutes = plan.workouts.filter { it.week == 1 }.sumOf { it.durationMinutes }
        val recoveryMinutes = plan.workouts.filter { it.week == 4 }.sumOf { it.durationMinutes }
        assertTrue("Recovery week should be lighter", recoveryMinutes < buildMinutes)
        assertTrue(plan.workouts.filter { it.week == 4 }.all { it.kind == GoalSessionKind.RECOVERY })
    }

    @Test
    fun ignoresMotorAssistedUnapprovedAndClimbTestRidesForBaseline() {
        val excluded = listOf(
            Ride(
                source = "FIT", sourceId = "motor", startEpochMs = now - 2 * 86_400_000L,
                durationSeconds = 4_800.0, withoutMotor = false, includeInTrainingAnalysis = true
            ),
            Ride(
                source = "FIT", sourceId = "unapproved", startEpochMs = now - 3 * 86_400_000L,
                durationSeconds = 5_400.0, withoutMotor = true, includeInTrainingAnalysis = false
            ),
            Ride(
                source = "Bergtest", sourceId = "test", startEpochMs = now - 4 * 86_400_000L,
                durationSeconds = 5_400.0, withoutMotor = true, includeInTrainingAnalysis = true,
                isTargetClimbTest = true
            )
        )
        val plan = IndividualGoalPlanner.generate(climbGoal(), excluded, null, now)
        assertEquals(45, plan.baselineWeeklyMinutes)
    }

    @Test
    fun usesApprovedNonMotorTrainingHistoryAndFtpTargets() {
        val rides = (0..3).map { index -> Ride(
            source = "FIT", sourceId = "approved-$index", startEpochMs = now - (index + 2) * 86_400_000L,
            durationSeconds = 9_900.0, movingSeconds = 9_900.0,
            distanceMeters = 32_000.0, ascentMeters = 550.0,
            withoutMotor = true, includeInTrainingAnalysis = true
        ) }
        val plan = IndividualGoalPlanner.generate(climbGoal(), rides, 220, now)
        assertEquals(165, plan.baselineWeeklyMinutes)
        val intervals = plan.workouts.first { it.kind == GoalSessionKind.CLIMB_INTERVALS }
        assertNotNull(intervals.targetLowWatts)
        assertNotNull(intervals.targetHighWatts)
        assertEquals(0, intervals.targetLowWatts!! % 5)
        assertEquals(0, intervals.targetHighWatts!! % 5)
        assertNotNull(intervals.manualErgometerNotice)
        assertTrue(intervals.manualErgometerNotice!!.contains("nicht verbunden"))
    }


    @Test
    fun doesNotInventLongRideDistanceWhenThereIsNoApprovedReference() {
        val goal = IndividualTrainingGoal(
            id = "test-distance", title = "100 km", type = IndividualGoalType.DISTANCE,
            targetDistanceKm = 100.0,
            sessionsPerWeek = 3, trainingDays = listOf(2, 4, 6)
        )
        val plan = IndividualGoalPlanner.generate(goal, emptyList(), null, now)
        val longRide = plan.workouts.first { it.kind == GoalSessionKind.LONG_RIDE }
        val targetHint = requireNotNull(longRide.targetHint)
        assertTrue(targetHint.contains("Noch keine freigegebene Referenzfahrt"))
        assertTrue(plan.goalSpecificSummary.contains("Erreichbarkeit sind nicht belastbar einschätzbar"))
        assertFalse(targetHint.contains("80,0 km"))
    }


    @Test
    fun showsErgometerCadenceAndCompleteIntervalTiming() {
        val referenceRides = (0..3).map { index -> Ride(
            source = "FIT", sourceId = "cadence-$index", startEpochMs = now - (index + 2) * 86_400_000L,
            durationSeconds = 9_900.0, movingSeconds = 9_900.0,
            distanceMeters = 32_000.0, ascentMeters = 550.0,
            withoutMotor = true, includeInTrainingAnalysis = true
        ) }
        val plan = IndividualGoalPlanner.generate(climbGoal(), referenceRides, 220, now)
        val intervals = plan.workouts.first { it.kind == GoalSessionKind.CLIMB_INTERVALS }
        assertEquals(70, intervals.targetCadenceLowRpm)
        assertEquals(80, intervals.targetCadenceHighRpm)
        val fullDuration = intervals.warmupMinutes + intervals.workMinutes * intervals.rounds +
            intervals.recoveryMinutes * (intervals.rounds - 1).coerceAtLeast(0) +
            intervals.steadyMinutes + intervals.cooldownMinutes
        assertEquals(intervals.durationMinutes, fullDuration)
        assertTrue(intervals.warmupMinutes >= 8)
        assertTrue(intervals.cooldownMinutes >= 5)
    }


    @Test
    fun longIntervalSessionsIncludeEasyTimeAndNeverExceedTheirDuration() {
        val goal = climbGoal(days = listOf(1, 6), sessions = 2)
        val heavyHistory = (0..3).map { index -> Ride(
            source = "FIT", sourceId = "long-$index", startEpochMs = now - (index + 2) * 86_400_000L,
            durationSeconds = 21_600.0, movingSeconds = 21_600.0,
            distanceMeters = 100_000.0, ascentMeters = 1_000.0,
            withoutMotor = true, includeInTrainingAnalysis = true
        ) }
        val plan = IndividualGoalPlanner.generate(goal, heavyHistory, 240, now)
        val firstWeek = plan.workouts.filter { it.week == 1 }
        assertEquals(360, firstWeek.sumOf { it.durationMinutes })
        assertEquals(listOf(180, 180), firstWeek.map { it.durationMinutes })
        plan.workouts.forEach { assertTrue("No session may exceed 180 minutes", it.durationMinutes <= 180) }
        val interval = plan.workouts.first { it.kind == GoalSessionKind.CLIMB_INTERVALS }
        val total = interval.warmupMinutes + interval.rounds * interval.workMinutes +
            (interval.rounds - 1) * interval.recoveryMinutes + interval.steadyMinutes + interval.cooldownMinutes
        assertEquals(interval.durationMinutes, total)
        if (interval.durationMinutes >= 60) assertTrue("Long workouts should show the remaining easy riding", interval.steadyMinutes > 0)
    }

    @Test
    fun avoidsHardIntervalsWhenFiveSessionsLeaveOnlyShortTimeSlots() {
        val goal = climbGoal(days = listOf(1, 2, 3, 5, 6), sessions = 5)
        val plan = IndividualGoalPlanner.generate(goal, emptyList(), null, now)
        assertTrue(plan.workouts.filter { it.week == 1 }.all { it.durationMinutes >= 15 })
        assertTrue(plan.workouts.none { it.week == 1 && it.kind == GoalSessionKind.CLIMB_INTERVALS })
        assertTrue(plan.workouts.filter { it.week == 1 }.all { it.durationMinutes < 30 || it.kind != GoalSessionKind.TEMPO })
    }

    @Test
    fun explicitAscentOverridesGradientEstimate() {
        val goal = climbGoal().copy(targetAscentMeters = 420)
        val plan = IndividualGoalPlanner.generate(goal, emptyList(), null, now)
        assertTrue(plan.goalSpecificSummary.contains("420 Höhenmeter"))
        assertTrue(plan.goalSpecificSummary.contains("vorgegebener Höhenmeterwert"))
    }

    @Test
    fun rejectsDuplicateOrInvalidTrainingDays() {
        val invalid = climbGoal(days = listOf(2, 2, 6))
        val error = runCatching { IndividualGoalPlanner.generate(invalid, emptyList(), null, now) }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message!!.contains("unterschiedliche Trainingstage"))
    }

    @Test
    fun goalRevisionChangesWhenTrainingParametersChangeButNotWhenTitleChanges() {
        val original = climbGoal()
        val sameTraining = original.copy(title = "Anderer Anzeigename")
        val changedTarget = original.copy(targetDistanceKm = 5.0)
        val changedDays = original.copy(trainingDays = listOf(2, 4, 7))
        val changedPace = original.copy(pace = GoalPace.FAST)

        assertEquals(IndividualGoalPlanner.revisionKey(original), IndividualGoalPlanner.revisionKey(sameTraining))
        assertFalse(IndividualGoalPlanner.revisionKey(original) == IndividualGoalPlanner.revisionKey(changedTarget))
        assertFalse(IndividualGoalPlanner.revisionKey(original) == IndividualGoalPlanner.revisionKey(changedDays))
        assertFalse(IndividualGoalPlanner.revisionKey(original) == IndividualGoalPlanner.revisionKey(changedPace))
        val plan = IndividualGoalPlanner.generate(original, emptyList(), null, now)
        assertTrue(plan.goalRevisionKey.startsWith(IndividualGoalPlanner.revisionKey(original)))
        val changedFtp = IndividualGoalPlanner.generate(original, emptyList(), 220, now)
        assertFalse("FTP changes modify prescribed intervals and reset stale completions", plan.goalRevisionKey == changedFtp.goalRevisionKey)
    }

    @Test
    fun selectedPaceChangesEstimatedDurationAndGeneratedPlan() {
        val slow = IndividualGoalPlanner.generate(climbGoal(pace = GoalPace.RELAXED), emptyList(), null, now)
        val fast = IndividualGoalPlanner.generate(climbGoal(pace = GoalPace.FAST), emptyList(), null, now)
        assertTrue(fast.estimatedWeeks <= slow.estimatedWeeks)
        assertTrue(fast.workouts.isNotEmpty())
        assertTrue(slow.workouts.isNotEmpty())
    }


    @Test
    fun completedWorkoutsArePreservedOnlyWhenThePrescriptionIsUnchanged() {
        val goal = climbGoal()
        val base = IndividualGoalPlanner.generate(goal, emptyList(), null, now)
        val completed = base.copy(completedWorkoutIds = listOf(base.workouts.first().id))

        assertEquals(
            listOf(base.workouts.first().id),
            IndividualGoalPlanner.preservedCompletionIds(completed, base)
        )
        val revised = base.copy(goalRevisionKey = base.goalRevisionKey + "|changed")
        assertTrue(IndividualGoalPlanner.preservedCompletionIds(completed, revised).isEmpty())
    }

    @Test
    fun paceOptionsUseTheRequestedLabels() {
        assertEquals("Langsam", GoalPace.RELAXED.label)
        assertEquals("Mittelschnell", GoalPace.MODERATE.label)
        assertEquals("Schnell", GoalPace.FAST.label)
    }

    @Test
    fun confidenceUsesGoalRelevantReferenceData() {
        val climbWithoutElevation = Ride(
            source = "GPX", sourceId = "no-elevation", startEpochMs = now - 86_400_000L,
            durationSeconds = 3_600.0, distanceMeters = 20_000.0,
            withoutMotor = true, includeInTrainingAnalysis = true
        )
        val plan = IndividualGoalPlanner.generate(climbGoal(), listOf(climbWithoutElevation), null, now)
        assertEquals("low", plan.estimateConfidence)
    }

    @Test
    fun calculatesGeographicDistanceInMeters() {
        val distance = distanceBetweenMeters(0.0, 0.0, 0.0, 1.0)
        assertTrue(distance in 111_000.0..111_300.0)
        assertEquals(0.0, distanceBetweenMeters(51.0, 7.0, 51.0, 7.0), 0.001)
    }
}
