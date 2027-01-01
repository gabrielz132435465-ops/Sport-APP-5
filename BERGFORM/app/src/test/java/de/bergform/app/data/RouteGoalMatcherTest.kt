package de.bergform.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class RouteGoalMatcherTest {
    @Test
    fun selectsRouteClosestToDistanceGoal() {
        val goal = IndividualTrainingGoal(
            id = "distance", title = "80 km", type = IndividualGoalType.DISTANCE,
            targetDistanceKm = 80.0,
        )
        val short = route("short", 50_000.0, 300.0)
        val close = route("close", 78_000.0, 500.0)
        val long = route("long", 110_000.0, 700.0)
        assertEquals("close", RouteGoalMatcher.chooseBest(listOf(short, close, long), goal)?.name)
    }

    @Test
    fun selectsRouteClosestToClimbAscentGoal() {
        val goal = IndividualTrainingGoal(
            id = "climb", title = "4 km at 9%", type = IndividualGoalType.CLIMB,
            targetDistanceKm = 4.0, targetGradientPercent = 9.0, targetAscentMeters = 360,
        )
        val low = route("low", 25_000.0, 180.0)
        val close = route("close", 30_000.0, 350.0)
        val high = route("high", 35_000.0, 600.0)
        assertEquals("close", RouteGoalMatcher.chooseBest(listOf(low, close, high), goal)?.name)
        assertNotNull(RouteGoalMatcher.score(close, goal))
        assertNotEquals(RouteGoalMatcher.score(low, goal), RouteGoalMatcher.score(high, goal))
    }


    @Test
    fun climbGoalPrefersOneContinuousMatchingClimbNotJustTotalAscent() {
        val goal = IndividualTrainingGoal(
            id = "continuous-climb", title = "4 km at 9%", type = IndividualGoalType.CLIMB,
            targetDistanceKm = 4.0, targetGradientPercent = 9.0, targetAscentMeters = 360,
        )
        val matching = routeWithProfile("matching", listOf(0.0, 90.0, 180.0, 270.0, 360.0, 360.0, 360.0, 360.0, 360.0))
        val spreadOut = routeWithProfile("spread-out", listOf(0.0, 45.0, 90.0, 135.0, 180.0, 225.0, 270.0, 315.0, 360.0))

        assertEquals("matching", RouteGoalMatcher.chooseBest(listOf(spreadOut, matching), goal)?.name)
        val segment = RouteGoalMatcher.bestClimbSegment(matching.points, 4_000.0)
        assertNotNull(segment)
        assertEquals(360.0, segment!!.ascentMeters, 5.0)
        assertEquals(9.0, segment.averageGradientPercent, 0.2)
    }

    private fun routeWithProfile(name: String, elevations: List<Double>) = PlannedRoute(
        name = name, waypoints = emptyList(),
        points = elevations.mapIndexed { index, elevation ->
            TrackPoint(51.0 + index * 0.008993, 7.0, altitudeMeters = elevation)
        },
        distanceMeters = 8_000.0, ascentMeters = 360.0
    )

    private fun route(name: String, distance: Double, ascent: Double) = PlannedRoute(
        name = name, waypoints = emptyList(), points = listOf(TrackPoint(51.0, 7.0), TrackPoint(51.1, 7.1)),
        distanceMeters = distance, ascentMeters = ascent
    )
}
