package de.bergform.app.data

import android.content.ContentResolver
import android.net.Uri
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.time.Instant
import kotlin.math.*

/** Imports standard GPX track points. GPX normally has no power, cadence or heart-rate data. */
object GpxImporter {
    private data class RawPoint(
        val latitude: Double,
        val longitude: Double,
        val elevationMeters: Double?,
        val timeEpochMs: Long?,
        val segmentIndex: Int
    )

    fun parse(resolver: ContentResolver, uri: Uri, displayName: String): Ride {
        val input: InputStream = resolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Die ausgewählte Datei konnte nicht geöffnet werden.")
        val trackPoints = mutableListOf<RawPoint>()
        val routePoints = mutableListOf<RawPoint>()
        input.use { stream ->
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(stream, null)
            var event = parser.eventType
            var currentLat: Double? = null
            var currentLon: Double? = null
            var currentElevation: Double? = null
            var currentTime: Long? = null
            var currentSegment = 0
            var inTrackPoint = false
            var currentIsTrackPoint = false

            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.substringAfter(':').lowercase()
                        if (tag == "trkseg" || tag == "rte") currentSegment++
                        if (tag == "trkpt" || tag == "rtept") {
                            inTrackPoint = true
                            currentIsTrackPoint = tag == "trkpt"
                            currentLat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull()
                            currentLon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull()
                            currentElevation = null
                            currentTime = null
                        } else if (inTrackPoint) {
                            if (tag == "ele") {
                                val value = parser.nextText().trim().toDoubleOrNull()
                                currentElevation = validElevationMeters(value)
                            } else if (tag == "time") {
                                val value = parser.nextText().trim()
                                currentTime = runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val tag = parser.name.substringAfter(':').lowercase()
                        if (inTrackPoint && (tag == "trkpt" || tag == "rtept")) {
                            val lat = currentLat
                            val lon = currentLon
                            if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                                val point = RawPoint(lat, lon, currentElevation, currentTime, currentSegment)
                                if (currentIsTrackPoint) trackPoints += point else routePoints += point
                            }
                            inTrackPoint = false
                        }
                    }
                }
                event = parser.next()
            }
        }

        // Some GPX exports contain both a <trk> and a matching <rte>. They are two
        // representations of the same path, not two consecutive rides. Prefer the actual
        // recorded track and use route points only when no track exists.
        val points = trackPoints.ifEmpty { routePoints }
        if (points.size < 2) throw IllegalArgumentException("Die GPX-Datei enthält weniger als zwei gültige Streckenpunkte.")
        val firstTime = points.mapNotNull { it.timeEpochMs }.minOrNull()
        val lastTime = points.mapNotNull { it.timeEpochMs }.maxOrNull()
        val route = points.mapIndexed { index, point ->
            val previous = points.getOrNull(index - 1)
            val elapsedBetweenPoints = if (previous?.timeEpochMs != null && point.timeEpochMs != null) {
                (point.timeEpochMs - previous.timeEpochMs) / 1000.0
            } else null
            val gapDistance = if (previous != null) {
                haversineMeters(previous.latitude, previous.longitude, point.latitude, point.longitude)
            } else 0.0
            val suspiciousGap = elapsedBetweenPoints?.let {
                GpsSegmentFilter.shouldStartNewRecordedSegment(gapDistance, it)
            } ?: false
            TrackPoint(
                latitude = point.latitude,
                longitude = point.longitude,
                altitudeMeters = point.elevationMeters,
                secondsFromStart = point.timeEpochMs?.let { timestamp ->
                    firstTime?.let { (timestamp - it).coerceAtLeast(0L) / 1000.0 }
                },
                segmentStart = index == 0 || point.segmentIndex != points[index - 1].segmentIndex || suspiciousGap
            )
        }
        // Never invent a straight connecting line between separate GPX track segments.
        val distance = route.zipWithNext().sumOf { (a, b) ->
            if (b.segmentStart) 0.0 else haversineMeters(a.latitude, a.longitude, b.latitude, b.longitude)
        }
        // Accumulate positive altitude changes while carrying the last valid altitude
        // across points with missing elevation. Reset at segment boundaries so separate
        // track parts are never connected. Small changes are ignored as GPS/barometer noise.
        var previousAltitude: Double? = null
        var ascent = 0.0
        route.forEach { point ->
            if (point.segmentStart) previousAltitude = null
            val currentAltitude = point.altitudeMeters
            if (currentAltitude != null) {
                val previous = previousAltitude
                if (previous != null && currentAltitude - previous > 1.0) {
                    ascent += currentAltitude - previous
                }
                previousAltitude = currentAltitude
            }
        }
        val duration = if (firstTime != null && lastTime != null && lastTime > firstTime) (lastTime - firstTime) / 1000.0 else null
        val samples = route.mapNotNull { point ->
            val seconds = point.secondsFromStart ?: return@mapNotNull null
            RideSample(secondsFromStart = seconds, latitude = point.latitude, longitude = point.longitude, altitudeMeters = point.altitudeMeters)
        }
        val avgSpeed = if (duration != null && duration > 0.0) distance / duration else null

        return Ride(
            source = "GPX · $displayName",
            sourceId = "gpx:$uri",
            startEpochMs = firstTime ?: System.currentTimeMillis(),
            durationSeconds = duration,
            movingSeconds = null,
            distanceMeters = distance.takeIf { it > 0.0 },
            distanceEstimated = distance > 0.0,
            ascentMeters = ascent.takeIf { it > 0.0 },
            ascentEstimated = ascent > 0.0,
            startTimeKnown = firstTime != null,
            avgSpeedMps = avgSpeed,
            route = route,
            samples = samples
        )
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val earthRadius = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2 * earthRadius * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }
}
