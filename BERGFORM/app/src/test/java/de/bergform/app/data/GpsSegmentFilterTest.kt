package de.bergform.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpsSegmentFilterTest {
    @Test
    fun rejectsMovementWithinGpsUncertainty() {
        assertFalse(GpsSegmentFilter.isPlausibleSegment(3.0, 1.0, 8.0, 8.0))
    }

    @Test
    fun acceptsRealisticMovementAboveAccuracyThreshold() {
        assertTrue(GpsSegmentFilter.isPlausibleSegment(12.0, 2.0, 4.0, 4.0))
        assertEquals(6.0, GpsSegmentFilter.fallbackSpeedMps(12.0, 2.0, true)!!, 0.001)
    }

    @Test
    fun rejectsImpossibleJumpsAndInvalidIntervals() {
        assertFalse(GpsSegmentFilter.isPlausibleSegment(200.0, 1.0, 2.0, 2.0))
        assertFalse(GpsSegmentFilter.isPlausibleSegment(20.0, 0.0, 2.0, 2.0))
        assertNull(GpsSegmentFilter.fallbackSpeedMps(200.0, 1.0, false))
    }

    @Test
    fun recordedRoutesSplitAtLongGapsAndImpossibleJumps() {
        assertFalse(GpsSegmentFilter.shouldStartNewRecordedSegment(250.0, 20.0))
        assertTrue(GpsSegmentFilter.shouldStartNewRecordedSegment(2_000.0, 20.0))
        assertTrue(GpsSegmentFilter.shouldStartNewRecordedSegment(20.0, 91.0))
        assertTrue(GpsSegmentFilter.shouldStartNewRecordedSegment(20.0, 0.0))
    }

    @Test
    fun movementThresholdHasFloorAndCeiling() {
        assertEquals(2.5, GpsSegmentFilter.movementThresholdMeters(0.5, 0.5), 0.001)
        assertEquals(15.0, GpsSegmentFilter.movementThresholdMeters(30.0, 30.0), 0.001)
    }

    @Test
    fun rejectsUnrealisticElevationValues() {
        assertEquals(-500.0, validElevationMeters(-500.0)!!, 0.001)
        assertEquals(9_000.0, validElevationMeters(9_000.0)!!, 0.001)
        assertNull(validElevationMeters(-501.0))
        assertNull(validElevationMeters(9_001.0))
        assertNull(validElevationMeters(Double.NaN))
        assertNull(validElevationMeters(Double.POSITIVE_INFINITY))
    }
}
