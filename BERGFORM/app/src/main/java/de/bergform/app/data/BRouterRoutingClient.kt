package de.bergform.app.data

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Bicycle routing through BRouter. A network connection is required to calculate a new route. */
class BRouterRoutingClient(
    private val endpoint: String = "https://brouter.de/brouter"
) {
    private companion object {
        const val LOOP_GEOMETRY_FACTOR = 6.1
    }
    suspend fun route(
        waypoints: List<RouteWaypoint>,
        name: String = "BERGFORM-Route",
        alternativeIndex: Int = 0
    ): PlannedRoute {
        require(waypoints.size in 2..12) { "Eine Route benötigt 2 bis 12 Wegpunkte." }
        require(alternativeIndex in 0..3) { "Ungültige BRouter-Routenvariante." }
        waypoints.forEach {
            require(it.latitude.isFinite() && it.latitude in -90.0..90.0 && it.longitude.isFinite() && it.longitude in -180.0..180.0) {
                "Ein Routenpunkt liegt außerhalb gültiger GPS-Koordinaten."
            }
        }
        val coordinates = waypoints.joinToString("|") { "${it.longitude},${it.latitude}" }
        val query = listOf(
            "lonlats" to coordinates,
            "profile" to "trekking",
            "profile:allow_steps" to "false",
            "profile:avoid_unsafe" to "true",
            "profile:allow_ferries" to "false",
            "profile:stick_to_cycleroutes" to "true",
            "alternativeidx" to alternativeIndex.toString(),
            "format" to "gpx",
            "trackname" to name,
            "exportWaypoints" to "1",
            "timode" to "3"
        ).joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, "UTF-8")}" }
        val connection = (URL("$endpoint?$query").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 45_000
            setRequestProperty("User-Agent", "BERGFORM-Android/2.1.1 (cycling route planning)")
            setRequestProperty("Accept", "application/gpx+xml, application/xml, text/xml")
        }
        val gpx = try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("BRouter meldet HTTP $code: ${body.take(240)}")
            if (!body.contains("<gpx", ignoreCase = true)) {
                throw IllegalStateException("BRouter hat keine GPX-Strecke geliefert: ${body.take(240)}")
            }
            body
        } finally {
            connection.disconnect()
        }
        return parseGpx(gpx, name, waypoints)
    }

    /** Tries BRouter's available alternatives and selects the one closest to the active training goal. */
    suspend fun routeForGoal(
        waypoints: List<RouteWaypoint>,
        goal: IndividualTrainingGoal,
        name: String = "BERGFORM-Zielroute"
    ): PlannedRoute {
        val results = coroutineScope {
            (0..3).map { index ->
                async(Dispatchers.IO) { runCatching { route(waypoints, name, index) } }
            }.awaitAll()
        }
        val alternatives = results.mapNotNull { it.getOrNull() }
        if (alternatives.isEmpty()) {
            results.firstOrNull()?.exceptionOrNull()?.let { throw it }
            throw IllegalStateException("BRouter hat keine brauchbare Routenvariante geliefert.")
        }
        return RouteGoalMatcher.chooseBest(alternatives, goal) ?: alternatives.first()
    }

    /** Creates three via-points around a start point; BRouter connects them on its cycling network. */
    fun loopWaypoints(start: RouteWaypoint, targetDistanceKm: Double): List<RouteWaypoint> {
        require(targetDistanceKm in 5.0..250.0) { "Rundtouren müssen zwischen 5 und 250 km liegen." }
        // A broad first estimate. Route length is road-dependent and is shown after calculation.
        // These four legs are about 6.1 radii in total before road detours.
        // The returned route length is measured from the actual GPX geometry and shown to the user.
        val radiusKm = (targetDistanceKm / LOOP_GEOMETRY_FACTOR).coerceIn(0.25, 50.0)
        val bearings = listOf(35.0, 145.0, 250.0)
        val via = bearings.mapIndexed { index, bearing ->
            val point = destinationPoint(start.latitude, start.longitude, bearing, radiusKm * 1000.0)
            RouteWaypoint(point.first, point.second, "Zwischenpunkt ${index + 1}")
        }
        return listOf(start.copy(label = "Start")) + via + start.copy(label = "Ziel")
    }

    private fun destinationPoint(lat: Double, lon: Double, bearingDegrees: Double, distanceMeters: Double): Pair<Double, Double> {
        val radius = 6_371_000.0
        val bearing = Math.toRadians(bearingDegrees)
        val lat1 = Math.toRadians(lat)
        val lon1 = Math.toRadians(lon)
        val angular = distanceMeters / radius
        val lat2 = kotlin.math.asin(
            sin(lat1) * kotlin.math.cos(angular) + cos(lat1) * sin(angular) * cos(bearing)
        )
        val lon2 = lon1 + kotlin.math.atan2(
            sin(bearing) * sin(angular) * cos(lat1),
            cos(angular) - sin(lat1) * sin(lat2)
        )
        return Math.toDegrees(lat2) to ((Math.toDegrees(lon2) + 540.0) % 360.0 - 180.0)
    }

    private fun parseGpx(xml: String, name: String, waypoints: List<RouteWaypoint>): PlannedRoute {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(StringReader(xml))
        val points = mutableListOf<TrackPoint>()
        val instructions = mutableListOf<RouteInstruction>()
        var event = parser.eventType
        var currentLat: Double? = null
        var currentLon: Double? = null
        var currentEle: Double? = null
        var currentTag: String? = null
        var currentIsTrack = false
        var instructionName: String? = null
        var instructionDescription: String? = null
        var segmentIndex = 0
        var previousTrackSegmentIndex = -1

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name.substringAfter(':').lowercase(Locale.ROOT)
                    if (tag == "trkseg") segmentIndex++
                    if (tag == "trkpt" || tag == "rtept" || tag == "wpt") {
                        currentLat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull()
                        currentLon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull()
                        currentEle = null
                        currentIsTrack = tag == "trkpt"
                        instructionName = null
                        instructionDescription = null
                        currentTag = tag
                    } else if (currentTag != null && (tag == "ele" || tag == "name" || tag == "desc" || tag == "cmt")) {
                        val value = parser.nextText().trim()
                        when (tag) {
                            "ele" -> currentEle = validElevationMeters(value.toDoubleOrNull())
                            "name" -> instructionName = value
                            "desc", "cmt" -> instructionDescription = value
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name.substringAfter(':').lowercase(Locale.ROOT)
                    if ((tag == "trkpt" || tag == "rtept" || tag == "wpt") && currentTag == tag) {
                        val lat = currentLat
                        val lon = currentLon
                        if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                            if (currentIsTrack) {
                                // BRouter trackpoints do not necessarily contain timestamps. Never
                                // invent a time series for a planned route.
                                val startsSegment = points.isEmpty() || segmentIndex != previousTrackSegmentIndex
                                points += TrackPoint(lat, lon, currentEle, null, startsSegment)
                                previousTrackSegmentIndex = segmentIndex
                            } else {
                                val label = listOfNotNull(instructionName, instructionDescription)
                                    .filter(String::isNotBlank).joinToString(" · ")
                                if (label.isNotBlank()) instructions += RouteInstruction(lat, lon, label)
                            }
                        }
                        currentTag = null
                        currentLat = null
                        currentLon = null
                    }
                }
            }
            event = parser.next()
        }

        require(points.size >= 2) { "Die berechnete Route enthält zu wenige Streckenpunkte." }
        val distance = points.zipWithNext().sumOf { (a, b) ->
            if (b.segmentStart) 0.0 else distanceBetweenMeters(a.latitude, a.longitude, b.latitude, b.longitude)
        }
        require(distance > 100.0) { "Die berechnete Route ist ungewöhnlich kurz. Bitte andere Wegpunkte wählen." }
        var previousAltitude: Double? = null
        var ascent = 0.0
        points.forEach { point ->
            if (point.segmentStart) previousAltitude = null
            val altitude = point.altitudeMeters
            if (altitude != null) {
                previousAltitude?.let { previous ->
                    if (altitude - previous > 2.0) ascent += altitude - previous
                }
                previousAltitude = altitude
            }
        }
        val duration = (distance / 16_000.0) * 3600.0 // modest touring estimate; not a navigation promise
        return PlannedRoute(
            name = name,
            profile = "trekking",
            waypoints = waypoints,
            points = points,
            instructions = instructions,
            distanceMeters = distance,
            ascentMeters = ascent.takeIf { it > 0.0 },
            estimatedDurationSeconds = duration
        )
    }
}

fun PlannedRoute.toGpx(): String = buildString {
    append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
    append("<gpx version=\"1.1\" creator=\"BERGFORM\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
    append("<trk><name>").append(xmlEscape(name)).append("</name>\n")
    RouteGeometry.splitTrackSegments(points).forEach { segment ->
        if (segment.isNotEmpty()) {
            append("<trkseg>\n")
            segment.forEach { point ->
                append("<trkpt lat=\"").append(point.latitude).append("\" lon=\"").append(point.longitude).append("\">")
                validElevationMeters(point.altitudeMeters)?.let { append("<ele>").append(it).append("</ele>") }
                append("</trkpt>\n")
            }
            append("</trkseg>\n")
        }
    }
    append("</trk></gpx>")
}

private fun xmlEscape(value: String): String = value
    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;").replace("'", "&apos;")
