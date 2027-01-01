package de.bergform.app.data

import kotlin.math.abs

/** A continuous uphill route segment measured from the router's elevation profile. */
data class ClimbSegmentMatch(
    val distanceMeters: Double,
    val ascentMeters: Double,
    val averageGradientPercent: Double,
    val startIndex: Int,
    val endIndex: Int
)

/** Chooses the BRouter alternative closest to a goal without pretending OSM elevation is exact. */
object RouteGoalMatcher {
    fun score(route: PlannedRoute, goal: IndividualTrainingGoal): Double? {
        return when (goal.type) {
            IndividualGoalType.CLIMB -> {
                val targetDistanceKm = goal.targetDistanceKm ?: return null
                val targetAscent = goal.targetAscentMeters?.toDouble()
                    ?: (targetDistanceKm * 1_000.0 * (goal.targetGradientPercent ?: return null) / 100.0)
                if (!targetAscent.isFinite() || targetAscent <= 0.0) return null
                val segment = bestClimbSegment(route.points, targetDistanceKm * 1_000.0, targetAscent)
                if (segment != null) {
                    val distanceError = abs(segment.distanceMeters - targetDistanceKm * 1_000.0) / (targetDistanceKm * 1_000.0)
                    val ascentError = abs(segment.ascentMeters - targetAscent) / targetAscent.coerceAtLeast(1.0)
                    distanceError * 0.4 + ascentError * 0.6
                } else {
                    // If the router supplied no usable elevation profile, total ascent is only
                    // a weak fallback. The UI explicitly labels this as an approximation.
                    val ascent = route.ascentMeters?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
                    abs(ascent - targetAscent) / targetAscent.coerceAtLeast(1.0)
                }
            }
            IndividualGoalType.DISTANCE -> {
                val target = goal.targetDistanceKm ?: return null
                abs(route.distanceMeters / 1_000.0 - target) / target
            }
            IndividualGoalType.ENDURANCE -> {
                val expectedKmFromTime = goal.targetDurationMinutes?.div(60.0)?.times(16.0)
                val targetDistances = listOfNotNull(goal.targetDistanceKm, expectedKmFromTime)
                if (targetDistances.isEmpty()) return null
                targetDistances.map { target -> abs(route.distanceMeters / 1_000.0 - target) / target }
                    .average()
            }
        }
    }

    /**
     * Finds a continuous segment close to the target length and compares its net elevation gain.
     * Segment boundaries are respected; a route with missing elevation returns null.
     */
    fun bestClimbSegment(
        points: List<TrackPoint>,
        targetDistanceMeters: Double,
        targetAscentMeters: Double = targetDistanceMeters * 0.09
    ): ClimbSegmentMatch? {
        if (points.size < 2 || !targetDistanceMeters.isFinite() || targetDistanceMeters <= 0.0 ||
            !targetAscentMeters.isFinite() || targetAscentMeters <= 0.0
        ) return null
        val cumulative = DoubleArray(points.size)
        for (index in 1 until points.size) {
            cumulative[index] = if (points[index].segmentStart) {
                // Separate GPX/FIT segments are not connected by a real travelled distance.
                cumulative[index - 1]
            } else {
                cumulative[index - 1] + distanceBetweenMeters(
                    points[index - 1].latitude, points[index - 1].longitude,
                    points[index].latitude, points[index].longitude
                )
            }
        }
        if (cumulative.last() < targetDistanceMeters * 0.75) return null

        var best: ClimbSegmentMatch? = null
        var bestScore = Double.POSITIVE_INFINITY
        for (start in 0 until points.lastIndex) {
            val targetPosition = cumulative[start] + targetDistanceMeters
            var low = start + 1
            var high = points.lastIndex
            while (low < high) {
                val middle = (low + high) ushr 1
                if (cumulative[middle] < targetPosition) low = middle + 1 else high = middle
            }
            val endCandidates = listOf(low, (low - 1).coerceAtLeast(start + 1)).distinct()
            for (end in endCandidates) {
                if ((start + 1..end).any { points[it].segmentStart }) continue
                val distance = cumulative[end] - cumulative[start]
                if (distance !in (targetDistanceMeters * 0.75)..(targetDistanceMeters * 1.25)) continue
                val startElevation = points[start].altitudeMeters ?: continue
                val endElevation = points[end].altitudeMeters ?: continue
                val gain = endElevation - startElevation
                if (gain <= 0.0) continue
                val gradient = gain / distance * 100.0
                val score = abs(distance - targetDistanceMeters) / targetDistanceMeters * 0.4 +
                    abs(gain - targetAscentMeters) / targetAscentMeters * 0.6
                if (score < bestScore) {
                    bestScore = score
                    best = ClimbSegmentMatch(distance, gain, gradient, start, end)
                }
            }
        }
        return best
    }

    fun chooseBest(routes: List<PlannedRoute>, goal: IndividualTrainingGoal): PlannedRoute? {
        if (goal.type == IndividualGoalType.CLIMB) {
            val targetDistanceKm = goal.targetDistanceKm
            val targetAscent = goal.targetAscentMeters?.toDouble()
                ?: if (targetDistanceKm != null && goal.targetGradientPercent != null) {
                    targetDistanceKm * 1_000.0 * goal.targetGradientPercent / 100.0
                } else null
            if (targetDistanceKm != null && targetAscent != null && targetAscent > 0.0) {
                val measuredMatches = routes.mapNotNull { route ->
                    val match = bestClimbSegment(route.points, targetDistanceKm * 1_000.0, targetAscent)
                        ?: return@mapNotNull null
                    val distanceError = abs(match.distanceMeters - targetDistanceKm * 1_000.0) / (targetDistanceKm * 1_000.0)
                    val ascentError = abs(match.ascentMeters - targetAscent) / targetAscent.coerceAtLeast(1.0)
                    route to (distanceError * 0.4 + ascentError * 0.6)
                }
                // A route with a real continuous elevation profile is more useful for a climb
                // goal than a profile-less route whose total ascent happens to look similar.
                if (measuredMatches.isNotEmpty()) return measuredMatches.minByOrNull { it.second }?.first
            }
        }
        return routes.mapNotNull { route -> score(route, goal)?.let { route to it } }
            .minByOrNull { it.second }?.first
    }
}
