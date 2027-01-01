package de.bergform.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteGeometryTest {
    @Test
    fun measuresDistanceToSegmentNotOnlyRouteVertices() {
        val route = PlannedRoute(
            name = "test",
            waypoints = emptyList(),
            points = listOf(TrackPoint(51.0, 7.0), TrackPoint(51.0, 7.01)),
            distanceMeters = 700.0
        )
        val current = TrackPoint(51.001, 7.005)
        val distance = RouteGeometry.distanceToRouteMeters(route, current)
        assertNotNull(distance)
        assertTrue("Distance should be about 111 m, was $distance", distance!! in 100.0..125.0)
    }

    @Test
    fun nextInstructionUsesDistanceAlongRouteAndSkipsPassedTurns() {
        val route = PlannedRoute(
            name = "test",
            waypoints = emptyList(),
            points = listOf(TrackPoint(0.0, 0.0), TrackPoint(0.0, 0.01)),
            instructions = listOf(
                RouteInstruction(0.0, 0.003, "Links abbiegen"),
                RouteInstruction(0.0, 0.008, "Rechts abbiegen")
            ),
            distanceMeters = 1_111.0
        )
        val next = RouteGeometry.nextInstruction(route, TrackPoint(0.0, 0.005))
        assertNotNull(next)
        assertEquals("Rechts abbiegen", next!!.first)
        assertTrue(next.second in 300.0..400.0)
    }

    @Test
    fun ignoresArtificialLineBetweenSeparatedGpsSegments() {
        val route = PlannedRoute(
            name = "gap",
            waypoints = emptyList(),
            points = listOf(
                TrackPoint(0.0, 0.0, segmentStart = true),
                TrackPoint(0.0, 0.01),
                TrackPoint(1.0, 1.0, segmentStart = true),
                TrackPoint(1.0, 1.01)
            ),
            distanceMeters = 2_222.0
        )
        val nearPhantomBridge = TrackPoint(0.5, 0.5)
        val distance = RouteGeometry.distanceToRouteMeters(route, nearPhantomBridge)
        assertNotNull(distance)
        assertTrue("The gap must not be treated as a travelled line: $distance", distance!! > 50_000.0)
    }

    @Test
    fun trackSegmentsNeverJoinAcrossGpsGaps() {
        val points = listOf(
            TrackPoint(51.0, 7.0, segmentStart = true),
            TrackPoint(51.0, 7.001),
            TrackPoint(51.5, 7.5, segmentStart = true),
            TrackPoint(51.501, 7.501)
        )
        val segments = RouteGeometry.splitTrackSegments(points)
        assertEquals(2, segments.size)
        assertEquals(2, segments[0].size)
        assertEquals(2, segments[1].size)
    }

    @Test
    fun downsamplingPreservesSegmentBoundariesAndPointLimit() {
        val points = (0 until 10_000).map { index ->
            TrackPoint(
                latitude = 51.0 + index * 0.00001,
                longitude = 7.0 + index * 0.00001,
                segmentStart = index == 0 || index == 5_000
            )
        }
        val reduced = RouteGeometry.downsamplePreservingSegments(points, 4_000)
        assertEquals(4_000, reduced.size)
        assertTrue(reduced.first().segmentStart)
        assertTrue(reduced.any { it.segmentStart && it.latitude >= points[5_000].latitude })
        assertEquals(2, RouteGeometry.splitTrackSegments(reduced).size)
    }

}
