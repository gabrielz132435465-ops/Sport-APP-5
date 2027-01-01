package de.bergform.app.data

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Transparent goal planner. It derives a rough duration from the target, recent rides and selected pace. */
object IndividualGoalPlanner {
    private const val DAY_MS = 86_400_000L

    /** Keep completion marks only when the generated workout prescription is unchanged. */
    fun preservedCompletionIds(previous: IndividualGoalPlan?, fresh: IndividualGoalPlan): List<String> {
        if (previous == null || previous.goalId != fresh.goalId ||
            previous.goalRevisionKey != fresh.goalRevisionKey
        ) return emptyList()
        val currentIds = fresh.workouts.mapTo(hashSetOf()) { it.id }
        return previous.completedWorkoutIds.filter { it in currentIds }.distinct().sorted()
    }

    /** Stable fingerprint for every input that changes the planned workouts. */
    fun revisionKey(goal: IndividualTrainingGoal): String = listOf(
        goal.type.name,
        goal.targetDistanceKm?.toBits()?.toString() ?: "-",
        goal.targetGradientPercent?.toBits()?.toString() ?: "-",
        goal.targetAscentMeters?.toString() ?: "-",
        goal.targetDurationMinutes?.toString() ?: "-",
        (goal.pace ?: GoalPace.MODERATE).name,
        goal.sessionsPerWeek.toString(),
        goal.trainingDays.sorted().joinToString(",")
    ).joinToString("|")

    fun generate(
        goal: IndividualTrainingGoal,
        rides: List<Ride>,
        ftpWatts: Int?,
        nowMs: Long = System.currentTimeMillis()
    ): IndividualGoalPlan {
        require(goal.title.isNotBlank() && goal.title.length <= 60) { "Bitte gib ein gültiges Ziel mit maximal 60 Zeichen an." }
        require(goal.sessionsPerWeek in 2..5) { "Wähle 2 bis 5 Trainingstage pro Woche." }
        require(goal.trainingDays.distinct().size == goal.sessionsPerWeek) { "Wähle genau so viele unterschiedliche Trainingstage wie Einheiten pro Woche." }
        require(goal.trainingDays.all { it in 1..7 }) { "Trainingstage sind ungültig." }
        when (goal.type) {
            IndividualGoalType.CLIMB -> {
                require(goal.targetDistanceKm != null && goal.targetDistanceKm.isFinite() && goal.targetDistanceKm in 0.1..100.0) { "Die Anstiegslänge muss zwischen 0,1 und 100 km liegen." }
                require(goal.targetGradientPercent != null && goal.targetGradientPercent.isFinite() && goal.targetGradientPercent in 1.0..30.0) { "Die Durchschnittssteigung muss zwischen 1 und 30 % liegen." }
                require(goal.targetAscentMeters == null || goal.targetAscentMeters in 1..10_000) { "Die Höhenmeter müssen zwischen 1 und 10.000 m liegen." }
            }
            IndividualGoalType.DISTANCE -> require(goal.targetDistanceKm != null && goal.targetDistanceKm.isFinite() && goal.targetDistanceKm in 5.0..500.0) { "Die Zieldistanz muss zwischen 5 und 500 km liegen." }
            IndividualGoalType.ENDURANCE -> {
                require(goal.targetDurationMinutes == null || goal.targetDurationMinutes in 30..1_800) { "Die Fahrzeit muss zwischen 30 und 1.800 Minuten liegen." }
                require(goal.targetDistanceKm == null || (goal.targetDistanceKm.isFinite() && goal.targetDistanceKm in 5.0..500.0)) { "Die Zieldistanz muss zwischen 5 und 500 km liegen." }
                require(goal.targetDurationMinutes != null || goal.targetDistanceKm != null) { "Gib eine Fahrzeit oder Zieldistanz an." }
            }
        }

        val eligible = rides.filter { ride ->
            ride.withoutMotor && !ride.isTargetClimbTest &&
                ride.startEpochMs in (nowMs - 28L * DAY_MS)..nowMs &&
                ride.includeInTrainingAnalysis == true
        }
        val recordedMinutes = eligible.sumOf { (it.movingSeconds ?: it.durationSeconds ?: 0.0).coerceAtLeast(0.0) / 60.0 }
        // No approved history is not evidence that the athlete already tolerates 90 min/week.
        // Start from a deliberately small, explicit baseline instead of guessing fitness.
        val minimumWeeklyMinutes = max(45, goal.sessionsPerWeek * 15)
        val baselineWeekly = if (recordedMinutes >= 30.0) {
            (recordedMinutes / 4.0).roundToInt().coerceIn(minimumWeeklyMinutes, 600)
        } else minimumWeeklyMinutes
        val longestRideKm = eligible.mapNotNull { it.distanceMeters?.takeIf { value -> value > 0.0 }?.div(1000.0) }.maxOrNull() ?: 0.0
        val longestRideMinutes = eligible.mapNotNull { (it.movingSeconds ?: it.durationSeconds)?.takeIf { value -> value > 0.0 }?.div(60.0) }.maxOrNull() ?: 0.0
        val longestAscentMeters = eligible.mapNotNull { it.ascentMeters?.takeIf { value -> value > 0.0 } }.maxOrNull() ?: 0.0

        val pace = goal.pace ?: GoalPace.MODERATE
        val estimate = estimateWeeks(goal, longestRideKm, longestRideMinutes, longestAscentMeters, pace)
        val weeks = estimate.weeks
        val days = goal.trainingDays.distinct().sorted().take(goal.sessionsPerWeek)
        val workouts = mutableListOf<GoalWorkout>()
        val startWeekMinutes = baselineWeekly

        for (week in 1..weeks) {
            val recoveryWeek = week % 4 == 0
            val completedBuildWeeks = buildWeeks(week)
            // Progress is gradual and bounded. Every fourth week reduces volume for recovery.
            // The chosen pace changes the rate, not the intensity ceiling of individual sessions.
            val progressFactor = 1.0 + min(1.0, completedBuildWeeks * pace.growthPerBuildWeek)
            val weeklyMinutes = (startWeekMinutes * progressFactor * if (recoveryWeek) 0.75 else 1.0)
                .roundToInt()
                .coerceIn(goal.sessionsPerWeek * minimumWeeklySessionMinutes(recoveryWeek), goal.sessionsPerWeek * 180)
            val minimumSessionMinutes = if (recoveryWeek) 10 else 15
            val allocation = allocateMinutes(weeklyMinutes, days.size, minimumSessionMinutes)
            days.forEachIndexed { index, weekday ->
                val selected = chooseSession(goal, index, days.size, week, recoveryWeek)
                val duration = allocation[index].coerceIn(minimumSessionMinutes, 180)
                // Do not schedule threshold-style work in a slot too short for a proper warm-up.
                val session = if (duration < 30 && selected.kind in setOf(GoalSessionKind.CLIMB_INTERVALS, GoalSessionKind.TEMPO)) {
                    selected.copy(
                        kind = GoalSessionKind.ENDURANCE,
                        intensity = 3,
                        title = "Kurze lockere Einheit",
                        detail = "Sehr locker und gleichmäßig fahren. Für Intervalle ist diese Einheit zu kurz; die Belastung wird deshalb bewusst reduziert."
                    )
                } else selected
                val (kind, modality, intensity, title, detail) = session
                val interval = intervalStructure(duration, kind)
                val rounds = interval.rounds
                val workMinutes = interval.workMinutes
                val recovery = interval.recoveryMinutes
                val steady = interval.steadyMinutes
                val useErgometer = modality == SessionModality.ERGOMETER
                val cadenceRange = if (useErgometer) when (kind) {
                    GoalSessionKind.CLIMB_INTERVALS -> 70..80
                    GoalSessionKind.TEMPO -> 85..95
                    GoalSessionKind.ENDURANCE, GoalSessionKind.LONG_RIDE -> 80..90
                    GoalSessionKind.RECOVERY -> 75..85
                } else null
                val lowPercent = when (kind) {
                    GoalSessionKind.RECOVERY -> 45
                    GoalSessionKind.ENDURANCE, GoalSessionKind.LONG_RIDE -> 60
                    GoalSessionKind.TEMPO -> 78
                    GoalSessionKind.CLIMB_INTERVALS -> 88
                }
                val highPercent = when (kind) {
                    GoalSessionKind.RECOVERY -> 55
                    GoalSessionKind.ENDURANCE, GoalSessionKind.LONG_RIDE -> 72
                    GoalSessionKind.TEMPO -> 88
                    GoalSessionKind.CLIMB_INTERVALS -> 98
                }
                workouts += GoalWorkout(
                    id = "${goal.id}-${goal.type.name}-$week-$weekday",
                    week = week,
                    weekday = weekday,
                    title = title,
                    detail = detail,
                    modality = modality,
                    kind = kind,
                    durationMinutes = duration,
                    rounds = rounds,
                    workMinutes = workMinutes,
                    recoveryMinutes = recovery,
                    steadyMinutes = steady,
                    warmupMinutes = interval.warmupMinutes,
                    cooldownMinutes = interval.cooldownMinutes,
                    targetLowWatts = ftpWatts?.takeIf { it > 0 }?.let { (it * lowPercent / 100.0 / 5.0).roundToInt() * 5 },
                    targetHighWatts = ftpWatts?.takeIf { it > 0 }?.let { (it * highPercent / 100.0 / 5.0).roundToInt() * 5 },
                    targetCadenceLowRpm = cadenceRange?.first,
                    targetCadenceHighRpm = cadenceRange?.last,
                    perceivedEffort = intensity,
                    manualErgometerNotice = if (useErgometer) "Sportsline E15.9: Watt- und Trittfrequenzziele am Display selbst einstellen und beobachten. BERGFORM ist nicht verbunden und zeichnet keine Ergometer-Istwerte auf." else null,
                    targetHint = targetHint(
                        goal = goal,
                        kind = kind,
                        week = week,
                        longestRideKm = longestRideKm,
                        longestRideMinutes = longestRideMinutes,
                        longestAscentMeters = longestAscentMeters
                    )
                )
            }
        }

        val explanation = buildString {
            if (eligible.isEmpty()) {
                append("Konservativer Startumfang: ").append(baselineWeekly)
                    .append(" min/Woche, da noch keine freigegebenen Referenzfahrten vorliegen")
            } else {
                append("Ausgangsbasis: ").append(baselineWeekly).append(" min/Woche aus den letzten 28 Tagen")
            }
            append(". Tempo: ").append(pace.label.lowercase()).append(". Jede vierte Woche ist leichter.")
            append(" Die Prognose ist eine Schätzung und wird anhand neuer freigegebener Fahrten angepasst.")
        }
        val goalSummary = goalSummary(goal, longestRideKm, longestRideMinutes, longestAscentMeters, weeks)
        val relevantReferenceCount = when (goal.type) {
            IndividualGoalType.CLIMB -> eligible.count { (it.ascentMeters ?: 0.0) > 0.0 }
            IndividualGoalType.DISTANCE -> eligible.count { (it.distanceMeters ?: 0.0) > 0.0 }
            IndividualGoalType.ENDURANCE -> listOfNotNull(
                goal.targetDurationMinutes?.let { eligible.count { ride -> (ride.movingSeconds ?: ride.durationSeconds ?: 0.0) > 0.0 } },
                goal.targetDistanceKm?.let { eligible.count { ride -> (ride.distanceMeters ?: 0.0) > 0.0 } }
            ).minOrNull() ?: 0
        }
        return IndividualGoalPlan(
            goalId = goal.id,
            createdAtEpochMs = nowMs,
            ftpWatts = ftpWatts?.takeIf { it > 0 },
            baselineWeeklyMinutes = baselineWeekly,
            workouts = workouts,
            explanation = explanation,
            goalSpecificSummary = goalSummary,
            estimatedWeeks = weeks,
            estimatedWeeksMin = estimate.lowerWeeks,
            estimatedWeeksMax = estimate.upperWeeks,
            estimateConfidence = when { relevantReferenceCount == 0 -> "low"; relevantReferenceCount < 3 -> "medium"; else -> "normal" },
            goalRevisionKey = planRevisionKey(goal, ftpWatts, baselineWeekly, workouts)
        )
    }

    private data class GoalEstimate(val weeks: Int, val lowerWeeks: Int, val upperWeeks: Int)

    /**
     * Estimates the number of progressive training weeks from the best approved reference
     * performance. Without reference data, conservative defaults are used and confidence is low.
     */
    private fun estimateWeeks(
        goal: IndividualTrainingGoal,
        longestRideKm: Double,
        longestRideMinutes: Double,
        longestAscentMeters: Double,
        pace: GoalPace
    ): GoalEstimate {
        val ratios = when (goal.type) {
            IndividualGoalType.CLIMB -> {
                val target = goal.targetAscentMeters?.toDouble()
                    ?: ((goal.targetDistanceKm ?: 0.0) * 1_000.0 * (goal.targetGradientPercent ?: 0.0) / 100.0)
                listOf(target / (longestAscentMeters.takeIf { it > 0.0 } ?: 80.0))
            }
            IndividualGoalType.DISTANCE -> listOf(
                (goal.targetDistanceKm ?: 5.0) / (longestRideKm.takeIf { it > 0.0 } ?: 12.0)
            )
            IndividualGoalType.ENDURANCE -> listOfNotNull(
                goal.targetDurationMinutes?.div((longestRideMinutes.takeIf { it > 0.0 } ?: 30.0)),
                goal.targetDistanceKm?.div((longestRideKm.takeIf { it > 0.0 } ?: 12.0))
            )
        }
        val difficultyRatio = ratios.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
        val growth = 1.0 + pace.growthPerBuildWeek
        val requiredBuildWeeks = ceil(kotlin.math.ln(difficultyRatio) / kotlin.math.ln(growth)).toInt().coerceAtLeast(0)
        val estimatedWeeks = ceil(requiredBuildWeeks / 3.0).toInt().coerceAtLeast(1).times(4).coerceIn(4, 104)
        val low = (estimatedWeeks * 0.8).roundToInt().coerceAtLeast(4)
        val high = ceil(estimatedWeeks * 1.25).toInt().coerceAtMost(104).coerceAtLeast(low)
        return GoalEstimate(estimatedWeeks, low, high)
    }

    private fun buildWeeks(totalWeeks: Int): Int =
        (totalWeeks - 1 - (totalWeeks - 1) / 4).coerceAtLeast(0)

    private fun goalSummary(
        goal: IndividualTrainingGoal,
        longestRideKm: Double,
        longestRideMinutes: Double,
        longestAscentMeters: Double,
        totalWeeks: Int
    ): String = when (goal.type) {
        IndividualGoalType.CLIMB -> {
            val estimatedAscent = if (goal.targetDistanceKm != null && goal.targetGradientPercent != null) {
                goal.targetDistanceKm * 1000.0 * goal.targetGradientPercent / 100.0
            } else null
            buildString {
                append("Zielorientierung: ")
                append(String.format(java.util.Locale.GERMANY, "%.1f km bei %.1f %%", goal.targetDistanceKm ?: 0.0, goal.targetGradientPercent ?: 0.0))
                (goal.targetAscentMeters?.toDouble() ?: estimatedAscent)?.let { append(" ≈ ").append(it.roundToInt()).append(" Höhenmeter") }
                if (goal.targetAscentMeters != null) append(" (vorgegebener Höhenmeterwert)")
                else append(". Die Höhenmeter sind aus Länge × Durchschnittssteigung abgeleitet und nur ein Näherungswert.")
                if (longestAscentMeters > 0.0) {
                    val buildSteps = buildWeeks(totalWeeks)
                    val growth = 1.0 + (goal.pace ?: GoalPace.MODERATE).growthPerBuildWeek
                    val conservativeCeiling = min((goal.targetAscentMeters?.toDouble() ?: estimatedAscent ?: 0.0) * 0.8, longestAscentMeters * growth.pow(buildSteps.toDouble()))
                    append(" Bisher längster freigegebener Anstieg: ca. ").append(longestAscentMeters.roundToInt()).append(" m.")
                    append(" Bei vorsichtiger Steigerung liegt der rechnerische Trainingsumfang am Ende höchstens bei etwa ").append(conservativeCeiling.roundToInt()).append(" m; das ist keine Zusage, dass das Ziel bis dahin erreichbar ist.")
                } else append(" Noch keine freigegebene Referenzfahrt mit Höhenprofil: konkrete Höhenmeter-Steigerungen und die Erreichbarkeit des Ziels lassen sich derzeit nicht belastbar einschätzen.")
            }
        }
        IndividualGoalType.DISTANCE -> {
            val target = goal.targetDistanceKm ?: 0.0
            buildString {
                append("Zieldistanz: ").append(String.format(java.util.Locale.GERMANY, "%.1f km", target)).append(". ")
                if (longestRideKm > 0.0) {
                    val buildSteps = buildWeeks(totalWeeks)
                    val growth = 1.0 + (goal.pace ?: GoalPace.MODERATE).growthPerBuildWeek
                    val conservativeCeiling = min(target * 0.8, longestRideKm * growth.pow(buildSteps.toDouble()))
                    append("Längste freigegebene Referenzfahrt: ").append(String.format(java.util.Locale.GERMANY, "%.1f km", longestRideKm)).append(". Bei vorsichtiger Steigerung läge der rechnerische Trainingsumfang am Ende höchstens bei etwa ").append(String.format(java.util.Locale.GERMANY, "%.1f km", conservativeCeiling)).append("; das ist keine Zusage, dass das Ziel bis dahin erreichbar ist.")
                } else append("Noch keine freigegebene Referenzfahrt: konkrete Distanzsteigerungen und Erreichbarkeit sind nicht belastbar einschätzbar. Zuerst eine entspannte Ausgangsfahrt aufzeichnen.")
            }
        }
        IndividualGoalType.ENDURANCE -> {
            buildString {
                goal.targetDurationMinutes?.let { append("Ziel-Fahrzeit: ").append(it).append(" min. ") }
                goal.targetDistanceKm?.let { append("Zieldistanz: ").append(String.format(java.util.Locale.GERMANY, "%.1f km", it)).append(". ") }
                if (goal.targetDurationMinutes != null && longestRideMinutes > 0.0) {
                    val buildSteps = buildWeeks(totalWeeks)
                    val growth = 1.0 + (goal.pace ?: GoalPace.MODERATE).growthPerBuildWeek
                    val ceiling = min(goal.targetDurationMinutes * 0.8, longestRideMinutes * growth.pow(buildSteps.toDouble()))
                    append("Längste freigegebene Referenzeinheit: ").append(longestRideMinutes.roundToInt())
                        .append(" min; vorsichtiger rechnerischer Orientierungswert am Ende höchstens ")
                        .append(ceiling.roundToInt()).append(" min. Keine Erreichbarkeitszusage.")
                } else if (goal.targetDurationMinutes != null) {
                    append("Noch keine freigegebene Referenzeinheit: konkrete Zeitsteigerungen und Erreichbarkeit sind nicht belastbar einschätzbar.")
                }
                goal.targetDistanceKm?.let { targetKm ->
                    if (longestRideKm > 0.0) {
                        val buildSteps = buildWeeks(totalWeeks)
                        val growth = 1.0 + (goal.pace ?: GoalPace.MODERATE).growthPerBuildWeek
                        val ceiling = min(targetKm * 0.8, longestRideKm * growth.pow(buildSteps.toDouble()))
                        append(" Längste freigegebene Referenzfahrt: ").append(String.format(java.util.Locale.GERMANY, "%.1f km", longestRideKm))
                            .append("; vorsichtiger rechnerischer Orientierungswert am Ende höchstens ")
                            .append(String.format(java.util.Locale.GERMANY, "%.1f km", ceiling)).append(". Keine Erreichbarkeitszusage.")
                    } else append(" Noch keine freigegebene Referenzfahrt: konkrete Distanzsteigerungen und Erreichbarkeit sind nicht belastbar einschätzbar.")
                }
                if (goal.targetDurationMinutes == null && goal.targetDistanceKm == null) {
                    append("Es wurde noch kein messbares Ausdauerziel festgelegt.")
                }
            }
        }
    }

    private fun targetHint(
        goal: IndividualTrainingGoal,
        kind: GoalSessionKind,
        week: Int,
        longestRideKm: Double,
        longestRideMinutes: Double,
        longestAscentMeters: Double
    ): String? {
        val progressionSteps = buildWeeks(week)
        val progressionFactor = (1.0 + (goal.pace ?: GoalPace.MODERATE).growthPerBuildWeek).pow(progressionSteps.toDouble())
        return when (goal.type) {
            IndividualGoalType.CLIMB -> {
                val distanceKm = goal.targetDistanceKm ?: return null
                val gradient = goal.targetGradientPercent ?: return null
                val targetAscent = goal.targetAscentMeters?.toDouble()
                    ?: distanceKm * 1000.0 * gradient / 100.0
                when (kind) {
                    GoalSessionKind.CLIMB_INTERVALS -> "Zielsteigung: ${String.format(java.util.Locale.GERMANY, "%.1f", gradient)} %. Belastung gleichmäßig halten; keine Intervalle bis zum völligen Limit."
                    GoalSessionKind.LONG_RIDE -> {
                        if (longestAscentMeters <= 0.0) {
                            "Noch keine freigegebene Referenz mit Höhenprofil. Erst einen gut messbaren, moderaten Anstieg fahren; noch kein numerisches Höhenmeterziel vorgeben."
                        } else {
                            val ceiling = min(targetAscent * 0.8, longestAscentMeters * progressionFactor)
                            "Orientierungswert für längere Ausfahrten: bis etwa ${ceiling.roundToInt()} Höhenmeter, ausgehend vom bisher längsten freigegebenen Anstieg. Bei Überforderung reduzieren."
                        }
                    }
                    else -> null
                }
            }
            IndividualGoalType.DISTANCE -> if (kind == GoalSessionKind.LONG_RIDE) {
                val targetKm = goal.targetDistanceKm ?: return null
                if (longestRideKm <= 0.0) {
                    "Noch keine freigegebene Referenzfahrt. Zuerst eine entspannte Ausgangsfahrt aufzeichnen; konkrete Kilometerziele erst danach ableiten."
                } else {
                    val ceiling = min(targetKm * 0.8, longestRideKm * progressionFactor)
                    "Orientierungswert für diese lange Ausfahrt: bis etwa ${String.format(java.util.Locale.GERMANY, "%.1f", ceiling)} km, ausgehend von deiner längsten freigegebenen Fahrt. Bei deutlicher Überforderung Umfang reduzieren."
                }
            } else null
            IndividualGoalType.ENDURANCE -> if (kind == GoalSessionKind.LONG_RIDE) {
                val hints = mutableListOf<String>()
                goal.targetDurationMinutes?.let { targetMinutes ->
                    if (longestRideMinutes <= 0.0) hints += "Noch keine freigegebene Referenzeinheit; zuerst eine entspannte Ausgangseinheit aufzeichnen."
                    else {
                        val ceiling = min(targetMinutes * 0.8, longestRideMinutes * progressionFactor)
                        hints += "Zeit-Orientierung: bis etwa ${ceiling.roundToInt()} min."
                    }
                }
                goal.targetDistanceKm?.let { targetKm ->
                    if (longestRideKm <= 0.0) hints += "Noch keine freigegebene Referenzfahrt; zuerst eine entspannte Ausgangsfahrt aufzeichnen."
                    else {
                        val ceiling = min(targetKm * 0.8, longestRideKm * progressionFactor)
                        hints += "Distanz-Orientierung: bis etwa ${String.format(java.util.Locale.GERMANY, "%.1f", ceiling)} km."
                    }
                }
                hints.takeIf { it.isNotEmpty() }?.joinToString(" ") + " Bei deutlicher Überforderung Dauer oder Distanz reduzieren."
            } else null
        }
    }

    private fun planRevisionKey(
        goal: IndividualTrainingGoal,
        ftpWatts: Int?,
        baselineWeeklyMinutes: Int,
        workouts: List<GoalWorkout>
    ): String = buildString {
        append(revisionKey(goal))
        append("|ftp=").append(ftpWatts?.takeIf { it > 0 } ?: "-")
        append("|baseline=").append(baselineWeeklyMinutes)
        workouts.forEach { workout ->
            append('|').append(workout.week).append(':').append(workout.weekday)
            append(':').append(workout.kind.name).append(':').append(workout.modality.name)
            append(':').append(workout.durationMinutes).append(':').append(workout.perceivedEffort)
            append(':').append(workout.rounds).append(':').append(workout.workMinutes)
            append(':').append(workout.recoveryMinutes).append(':').append(workout.steadyMinutes)
            append(':').append(workout.warmupMinutes).append(':').append(workout.cooldownMinutes)
            append(':').append(workout.targetLowWatts ?: "-").append(':').append(workout.targetHighWatts ?: "-")
            append(':').append(workout.targetCadenceLowRpm ?: "-").append(':').append(workout.targetCadenceHighRpm ?: "-")
        }
    }

    private fun minimumWeeklySessionMinutes(recoveryWeek: Boolean): Int = if (recoveryWeek) 10 else 15

    private fun allocateMinutes(total: Int, sessions: Int, minimumSessionMinutes: Int): List<Int> {
        if (sessions <= 0) return emptyList()
        val weights = when (sessions) {
            2 -> listOf(0.42, 0.58)
            3 -> listOf(0.25, 0.30, 0.45)
            4 -> listOf(0.18, 0.22, 0.25, 0.35)
            else -> listOf(0.16, 0.18, 0.19, 0.21, 0.26)
        }
        // Cap individual sessions at three hours without silently losing weekly minutes.
        val effectiveTotal = total.coerceIn(sessions * minimumSessionMinutes, sessions * 180)
        val result = MutableList(sessions) { minimumSessionMinutes }
        var remaining = effectiveTotal - sessions * minimumSessionMinutes
        while (remaining > 0) {
            val active = result.indices.filter { result[it] < 180 }
            if (active.isEmpty()) break
            val activeWeight = active.sumOf { weights[it] }
            val before = remaining
            var distributed = 0
            active.forEach { index ->
                val share = (before * weights[index] / activeWeight).toInt()
                val add = min(180 - result[index], min(share, remaining - distributed))
                if (add > 0) {
                    result[index] += add
                    distributed += add
                }
            }
            remaining -= distributed
            if (distributed == 0) {
                // Rounding can leave fewer minutes than active slots; allocate those exactly.
                active.sortedByDescending { weights[it] }.forEach { index ->
                    if (remaining > 0 && result[index] < 180) {
                        result[index]++
                        remaining--
                    }
                }
            }
        }
        return result
    }

    private data class IntervalStructure(
        val rounds: Int = 1,
        val workMinutes: Int,
        val recoveryMinutes: Int = 0,
        val warmupMinutes: Int = 0,
        val cooldownMinutes: Int = 0,
        val steadyMinutes: Int = 0
    )

    /** Keeps hard interval time proportionate and accounts for the remaining easy ride time. */
    private fun intervalStructure(duration: Int, kind: GoalSessionKind): IntervalStructure = when (kind) {
        GoalSessionKind.CLIMB_INTERVALS -> {
            val warmup = 10
            val cooldown = 10
            val recovery = 3
            val rounds = when {
                duration < 40 -> 2
                duration < 60 -> 3
                duration < 90 -> 4
                duration < 120 -> 5
                else -> 6
            }
            val desiredWork = when {
                duration < 40 -> 4
                duration < 60 -> 5
                duration < 90 -> 6
                duration < 120 -> 7
                else -> 8
            }
            val availableWork = (duration - warmup - cooldown - recovery * (rounds - 1)).coerceAtLeast(0)
            val work = min(desiredWork, (availableWork / rounds).coerceAtLeast(3))
            val steady = (duration - warmup - cooldown - work * rounds - recovery * (rounds - 1)).coerceAtLeast(0)
            IntervalStructure(rounds, work, recovery, warmup, cooldown, steady)
        }
        GoalSessionKind.TEMPO -> {
            val warmup = 10
            val cooldown = 10
            val recovery = 3
            val rounds = when {
                duration < 45 -> 2
                duration < 75 -> 3
                else -> 4
            }
            val desiredWork = when {
                duration < 45 -> 5
                duration < 75 -> 7
                else -> 8
            }
            val availableWork = (duration - warmup - cooldown - recovery * (rounds - 1)).coerceAtLeast(0)
            val work = min(desiredWork, (availableWork / rounds).coerceAtLeast(3))
            val steady = (duration - warmup - cooldown - work * rounds - recovery * (rounds - 1)).coerceAtLeast(0)
            IntervalStructure(rounds, work, recovery, warmup, cooldown, steady)
        }
        else -> IntervalStructure(workMinutes = duration)
    }

    private data class SessionChoice(
        val kind: GoalSessionKind,
        val modality: SessionModality,
        val intensity: Int,
        val title: String,
        val detail: String
    )

    private fun chooseSession(
        goal: IndividualTrainingGoal,
        index: Int,
        count: Int,
        week: Int,
        recoveryWeek: Boolean
    ): SessionChoice {
        if (recoveryWeek) {
            return SessionChoice(
                GoalSessionKind.RECOVERY,
                if (index % 2 == 0) SessionModality.ERGOMETER else SessionModality.BICYCLE,
                2,
                "Entlastung & locker bewegen",
                "Sehr locker bleiben; keine harten Intervalle und keine Belastung bis ans Limit."
            )
        }
        val selected = when (goal.type) {
            IndividualGoalType.CLIMB -> when {
                index == 0 -> SessionChoice(GoalSessionKind.CLIMB_INTERVALS, SessionModality.ERGOMETER, 7, "Bergkraft am Ergometer", "Kontrollierte längere Belastungen mit lockeren Pausen; gleichmäßig treten.")
                index == count - 1 -> SessionChoice(GoalSessionKind.LONG_RIDE, SessionModality.BICYCLE, 4, "Ruhige Ausfahrt", "Draußen gleichmäßig fahren; Anstiege ohne Überziehen absolvieren.")
                else -> SessionChoice(GoalSessionKind.ENDURANCE, SessionModality.BICYCLE, 4, "Grundlagenausdauer", "Lockere bis moderate Fahrt auf gut fahrbaren Straßen und Radwegen.")
            }
            IndividualGoalType.DISTANCE -> when {
                index == count - 1 -> SessionChoice(GoalSessionKind.LONG_RIDE, SessionModality.BICYCLE, 4, "Lange Ausfahrt", "Die Distanz schrittweise ausbauen; Verpflegung und gleichmäßiges Tempo üben.")
                index == 0 -> SessionChoice(GoalSessionKind.TEMPO, SessionModality.ERGOMETER, 6, "Tempointervalle am Ergometer", "Mehrere kontrollierte Abschnitte im zügigen, aber nicht maximalen Bereich.")
                else -> SessionChoice(GoalSessionKind.ENDURANCE, SessionModality.BICYCLE, 4, "Ruhige Ausdauerfahrt", "Gesprächstempo; keine Jagd auf Durchschnittsgeschwindigkeit.")
            }
            IndividualGoalType.ENDURANCE -> when {
                index == 0 -> SessionChoice(GoalSessionKind.ENDURANCE, SessionModality.ERGOMETER, 4, "Gleichmäßige Ergometereinheit", "Konstante Belastung; Displaywerte selbst beobachten und einstellen.")
                index == count - 1 -> SessionChoice(GoalSessionKind.LONG_RIDE, SessionModality.BICYCLE, 4, "Längere Ausfahrt", "Entspannt und ohne harte Spitzen fahren.")
                else -> SessionChoice(GoalSessionKind.TEMPO, SessionModality.BICYCLE, 5, "Kontrollierte Tempofahrt", "Kurze zügige Abschnitte, dazwischen vollständig locker fahren.")
            }
        }
        // Every third build week is intentionally easier even outside formal recovery weeks.
        if (week % 3 == 0 && selected.kind == GoalSessionKind.CLIMB_INTERVALS) {
            return selected.copy(intensity = 6, title = "Bergintervalle – kontrolliert", detail = "Belastung etwas kürzer halten und technisch sauber fahren.")
        }
        return selected
    }
}

/** Geodesic distance shared by route planning, GPS recording and route matching. */
fun distanceBetweenMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val earthRadius = 6_371_000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = kotlin.math.sin(dLat / 2) * kotlin.math.sin(dLat / 2) +
        kotlin.math.cos(Math.toRadians(lat1)) * kotlin.math.cos(Math.toRadians(lat2)) *
        kotlin.math.sin(dLon / 2) * kotlin.math.sin(dLon / 2)
    return 2.0 * earthRadius * kotlin.math.asin(kotlin.math.sqrt(a.coerceIn(0.0, 1.0)))
}
