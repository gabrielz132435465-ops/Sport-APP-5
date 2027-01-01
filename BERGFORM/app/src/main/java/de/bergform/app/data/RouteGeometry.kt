package de.bergform.app.data

import kotlin.math.cos
import kotlin.math.sqrt

/** Geometry helpers for route distance and progress. Uses a local metric projection per segment. */
object RouteGeometry {
    private const val EARTH_RADIUS_METERS = 6_371_000.0

    fun splitTrackSegments(points: List<TrackPoint>): List<List<TrackPoint>> {
        val segments = mutableListOf<MutableList<TrackPoint>>()
        points.forEachIndexed { index, point ->
            if (index == 0 || point.segmentStart || segments.isEmpty()) segments.add(mutableListOf())
            segments.last() += point
        }
        return segments
    }

    /** Reduces large routes without ever joining points across an original segment boundary. */
    fun downsamplePreservingSegments(points: List<TrackPoint>, maxPoints: Int): List<TrackPoint> {
        require(maxPoints >= 2) { "Mindestens zwei Streckenpunkte müssen erhalten bleiben." }
        if (points.size <= maxPoints) return points

        val mandatory = (points.indices.filter { it == 0 || it == points.lastIndex || points[it].segmentStart }).distinct().sorted()
        val selected = sortedSetOf<Int>()
        if (mandatory.size >= maxPoints) {
            for (slot in 0 until maxPoints) {
                val position = if (maxPoints == 1) 0 else (slot.toDouble() * (mandatory.lastIndex) / (maxPoints - 1)).toInt()
                selected += mandatory[position]
            }
        } else {
            selected.addAll(mandatory)
            val remainingSlots = maxPoints - selected.size
            if (remainingSlots > 0) {
                val candidates = (1 until points.lastIndex).filterNot { it in selected }
                for (slot in 1..remainingSlots) {
                    val position = (slot.toDouble() * (points.lastIndex) / (remainingSlots + 1)).toInt()
                    val candidate = candidates.firstOrNull { it >= position && it !in selected }
                        ?: candidates.firstOrNull { it !in selected }
                    if (candidate != null) selected += candidate
                }
            }
            if (selected.size < maxPoints) {
                points.indices.firstOrNull { it !in selected }?.let(selected::add)
                while (selected.size < maxPoints) {
                    val next = points.indices.firstOrNull { it !in selected } ?: break
                    selected += next
                }
            }
        }

        val indices = selected.take(maxPoints).toList()
        return indices.mapIndexed { selectedIndex, originalIndex ->
            val previousIndex = indices.getOrNull(selectedIndex - 1)
            val crossedBoundary = previousIndex != null &&
                (previousIndex + 1..originalIndex).any { points[it].segmentStart }
            points[originalIndex].copy(
                segmentStart = selectedIndex == 0 || points[originalIndex].segmentStart || crossedBoundary
            )
        }
    }

    data class Projection(
        val distanceMeters: Double,
        val segmentIndex: Int,
        val segmentFraction: Double,
        val distanceAlongRouteMeters: Double
    )

    fun nearestProjection(points: List<TrackPoint>, location: TrackPoint): Projection? {
        if (points.isEmpty()) return null
        if (points.size == 1) {
            return Projection(
                haversine(location.latitude, location.longitude, points[0].latitude, points[0].longitude),
                0,
                0.0,
                0.0
            )
        }

        val referenceLatitude = Math.toRadians(location.latitude)
        val metersPerLongitudeRadian = EARTH_RADIUS_METERS * cos(referenceLatitude).coerceAtLeast(0.01)
        val pointX = 0.0
        val pointY = 0.0
        var cumulativeMeters = 0.0
        var best: Projection? = null

        for (index in 0 until points.lastIndex) {
            val a = points[index]
            val b = points[index + 1]
            // Never project an artificial line across a recorded GPS outage.
            if (b.segmentStart) continue
            // Project this short route segment into a tangent plane centred on the GPS point.
            val ax = Math.toRadians(a.longitude - location.longitude) * metersPerLongitudeRadian
            val ay = Math.toRadians(a.latitude - location.latitude) * EARTH_RADIUS_METERS
            val bx = Math.toRadians(b.longitude - location.longitude) * metersPerLongitudeRadian
            val by = Math.toRadians(b.latitude - location.latitude) * EARTH_RADIUS_METERS
            val dx = bx - ax
            val dy = by - ay
            val lengthSquared = dx * dx + dy * dy
            val fraction = if (lengthSquared > 0.0001) {
                (((pointX - ax) * dx + (pointY - ay) * dy) / lengthSquared).coerceIn(0.0, 1.0)
            } else 0.0
            val nearestX = ax + fraction * dx
            val nearestY = ay + fraction * dy
            val distance = sqrt(nearestX * nearestX + nearestY * nearestY)
            val segmentLength = haversine(a.latitude, a.longitude, b.latitude, b.longitude)
            val candidate = Projection(distance, index, fraction, cumulativeMeters + segmentLength * fraction)
            if (best == null || candidate.distanceMeters < best.distanceMeters) best = candidate
            cumulativeMeters += segmentLength
        }
        return best
    }

    fun distanceToRouteMeters(route: PlannedRoute, current: TrackPoint): Double? =
        nearestProjection(route.points, current)?.distanceMeters

    /** Returns the next turn and its along-route distance, rather than straight-line distance. */
    fun nextInstruction(route: PlannedRoute, current: TrackPoint): Pair<String, Double>? {
        if (route.instructions.isEmpty()) return null
        val currentProgress = nearestProjection(route.points, current)?.distanceAlongRouteMeters ?: return null
        val next = route.instructions.mapNotNull { instruction ->
            val projection = nearestProjection(
                route.points,
                TrackPoint(instruction.latitude, instruction.longitude)
            ) ?: return@mapNotNull null
            val remaining = projection.distanceAlongRouteMeters - currentProgress
            if (remaining > 15.0) instruction.text to remaining else null
        }.minByOrNull { it.second }
        return next
    }

    private fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val deltaPhi = Math.toRadians(lat2 - lat1)
        val deltaLambda = Math.toRadians(lon2 - lon1)
        val a = kotlin.math.sin(deltaPhi / 2.0) * kotlin.math.sin(deltaPhi / 2.0) +
            cos(phi1) * cos(phi2) * kotlin.math.sin(deltaLambda / 2.0) * kotlin.math.sin(deltaLambda / 2.0)
        return EARTH_RADIUS_METERS * 2.0 * kotlin.math.atan2(sqrt(a.coerceIn(0.0, 1.0)), sqrt((1.0 - a).coerceAtLeast(0.0)))
    }
}
