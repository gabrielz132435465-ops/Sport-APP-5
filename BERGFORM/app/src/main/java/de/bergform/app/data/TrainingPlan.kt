package de.bergform.app.data

import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.roundToInt

/** Power zones are percentages of a current FTP estimate, not fixed watt guesses. */
enum class PowerZone(val lowPercent: Int, val highPercent: Int, val cue: String) {
    RECOVERY(45, 55, "Sehr locker · RPE 2/10"),
    EASY(55, 65, "Locker · RPE 3/10"),
    ENDURANCE(65, 75, "Ruhig und gleichmäßig · RPE 4–5/10"),
    TEMPO(80, 88, "Zügig, kontrolliert · RPE 6/10"),
    THRESHOLD(90, 98, "Hart, aber gleichmäßig · RPE 7/10"),
    HILL(100, 110, "Sehr fordernd, nicht sprinten · RPE 8/10")
}

data class WorkoutPhase(
    val label: String,
    val seconds: Int,
    val zone: PowerZone
) {
    fun wattTarget(ftpWatts: Int?): String {
        if (ftpWatts == null || ftpWatts <= 0) return "FTP fehlt"
        fun rounded(value: Double) = (value / 5.0).roundToInt() * 5
        val low = rounded(ftpWatts * zone.lowPercent / 100.0)
        val high = rounded(ftpWatts * zone.highPercent / 100.0)
        return if (low == high) "$low W" else "$low–$high W"
    }
}

/** Only the manually entered FTP remains in the legacy preference file. */
data class TrainingPlanData(val manualFtpWatts: Int? = null)

data class TrainingAnalysis(
    val ftpWatts: Int?,
    val ftpEstimated: Boolean,
    val ftpSource: String,
    val recentRideCount: Int,
    val recentMinutes: Int,
    val previousWeeklyAverageMinutes: Int?,
    val recentLoadPoints: Int,
    val previousWeeklyLoadPoints: Int?,
    val acuteChronicRatio: Double?,
    val hardRideCount: Int,
    val powerDataRideCount: Int,
    val heartRateDataRideCount: Int,
    val heartRateConcern: Boolean,
    val heartRateSignal: String,
    val performanceTrend: String,
    val dataQuality: String,
    val highLoad: Boolean,
    val lowLoad: Boolean,
    val message: String
)

/**
 * Transparent, local training analysis. It never uploads activity data and does not
 * pretend that average heart rate alone can determine personal heart-rate zones.
 */
object TrainingAnalyst {
    private const val TWENTY_MINUTES_SECONDS = 20.0 * 60.0
    private const val MAX_POWER_SAMPLE_GAP_SECONDS = 5.0
    private const val DAY_MS = 24L * 60L * 60L * 1000L

    fun analyze(
        rides: List<Ride>,
        manualFtpWatts: Int?,
        nowMs: Long = System.currentTimeMillis()
    ): TrainingAnalysis {
        val validTrainingRides = rides.filter { ride ->
            ride.withoutMotor && ride.includeInTrainingAnalysis == true && !ride.isTargetClimbTest &&
                ride.startEpochMs in (nowMs - 120L * DAY_MS)..nowMs &&
                ride.durationForAnalysisMinutes() > 0.0
        }

        val ftpEstimates = validTrainingRides
            .sortedByDescending { it.startEpochMs }
            .mapNotNull { ride -> estimateFtp(ride)?.let { ride.startEpochMs to it } }
            .take(6)
            .map { it.second }

        val estimatedFtp = ftpEstimates.take(3).takeIf { it.isNotEmpty() }
            ?.sorted()?.let { values -> values[values.size / 2].roundToInt() }
        val manualFtp = manualFtpWatts?.takeIf { it in 50..600 }
        val ftp = manualFtp ?: estimatedFtp
        val ftpIsEstimated = manualFtp == null && estimatedFtp != null

        val recentStart = nowMs - 7L * DAY_MS
        val baselineStart = nowMs - 28L * DAY_MS
        val recent = validTrainingRides.filter { it.startEpochMs in recentStart..nowMs }
        val baseline = validTrainingRides.filter { it.startEpochMs in baselineStart until recentStart }
        val recentMinutes = recent.sumOf { it.durationForAnalysisMinutes() }.roundToInt()
        val previousWeeklyMinutes = baseline.takeIf { it.isNotEmpty() }
            ?.let { ridesInWindow -> (ridesInWindow.sumOf { ride -> ride.durationForAnalysisMinutes() } / 3.0).roundToInt() }

        val recentLoad = recent.sumOf { loadPoints(it, ftp) }
        val previousWeeklyLoad = baseline.takeIf { it.isNotEmpty() }
            ?.let { (it.sumOf { ride -> loadPoints(ride, ftp) } / 3.0).roundToInt() }
        val ratio = if (previousWeeklyLoad != null && previousWeeklyLoad >= 300) {
            recentLoad.toDouble() / previousWeeklyLoad
        } else null

        val hardRides = recent.count { ride ->
            val rpeHard = (ride.perceivedExertion ?: 0) >= 7
            val averagePower = ride.analysisAveragePower()
            val powerHard = ftp != null && averagePower != null && averagePower / ftp.toDouble() >= 0.85
            rpeHard || powerHard
        }
        val highLoad = ratio != null && ratio >= 1.50 && recentLoad >= 750
        val lowLoad = ratio != null && ratio < 0.55 && previousWeeklyLoad != null
        val poweredRides = validTrainingRides.count { ride ->
            ride.avgPowerWatts?.let { it in 0.0..2000.0 } == true ||
                ride.samples.any { sample -> sample.powerWatts?.let { it in 0.0..2000.0 } == true }
        }
        val heartRides = validTrainingRides.count { ride ->
            ride.avgHeartRateBpm?.let { it in 40.0..220.0 } == true ||
                ride.samples.any { sample -> sample.heartRateBpm?.let { it in 40.0..220.0 } == true }
        }

        val heartSignal = compareHeartRateAtSimilarPower(validTrainingRides, nowMs)
        val powerTrend = ftpTrend(validTrainingRides)
        val dataQuality = when {
            manualFtp != null -> "FTP manuell gesetzt · Belastung aus Leistung/RPE und Dauer"
            estimatedFtp != null -> "FTP aus Leistungskurve geschätzt · weitere Daten verbessern die Sicherheit"
            poweredRides > 0 -> "Wattdaten vorhanden, aber keine auswertbare 20-Minuten-Kurve"
            validTrainingRides.isNotEmpty() -> "Begrenzte Datenlage · Dauer und optionale RPE-Bewertung werden genutzt"
            else -> "Noch keine geeigneten Trainingsfahrten"
        }

        val message = when {
            validTrainingRides.isEmpty() -> "Noch keine freigegebenen Fahrten ohne Motorunterstützung."
            highLoad && heartSignal.first -> "Hohe Belastung und höherer Puls bei ähnlicher Leistung. Intensität vorsichtig halten."
            highLoad -> "Deine kurzfristige Trainingslast ist hoch. Intensität vorerst reduzieren."
            heartSignal.first -> "Dein Puls lag bei ähnlicher Leistung höher. Prüfe Erholung, Wärme und Flüssigkeit."
            lowLoad -> "Dein aktueller Umfang ist niedrig. Steigere ihn schrittweise."
            ftp == null -> "Noch keine belastbare FTP. Nutze RPE oder trage deine FTP ein."
            else -> "Keine deutliche Überlastung erkannt. Wattbereiche richten sich nach deiner FTP."
        }

        return TrainingAnalysis(
            ftpWatts = ftp,
            ftpEstimated = ftpIsEstimated,
            ftpSource = when {
                manualFtp != null -> "Manuell hinterlegt"
                estimatedFtp != null -> "Aus 20-Minuten-Leistung geschätzt (95 %)"
                else -> "Noch nicht bestimmt"
            },
            recentRideCount = recent.size,
            recentMinutes = recentMinutes,
            previousWeeklyAverageMinutes = previousWeeklyMinutes,
            recentLoadPoints = recentLoad.roundToInt(),
            previousWeeklyLoadPoints = previousWeeklyLoad,
            acuteChronicRatio = ratio,
            hardRideCount = hardRides,
            powerDataRideCount = poweredRides,
            heartRateDataRideCount = heartRides,
            heartRateConcern = heartSignal.first,
            heartRateSignal = heartSignal.second,
            performanceTrend = powerTrend,
            dataQuality = dataQuality,
            highLoad = highLoad,
            lowLoad = lowLoad,
            message = message
        )
    }

    /**
     * Uses session RPE when supplied, otherwise power relative to FTP, otherwise a
     * conservative duration-only estimate. Heart rate is informational unless the
     * athlete has established personal zones; no generic HRmax formula is invented.
     */
    private fun loadPoints(ride: Ride, ftp: Int?): Double {
        val minutes = ride.durationForAnalysisMinutes()
        if (minutes <= 0.0) return 0.0
        val averagePower = ride.analysisAveragePower()
        val factor = when {
            ride.perceivedExertion != null && ride.perceivedExertion in 1..10 -> ride.perceivedExertion.toDouble()
            ftp != null && averagePower != null && averagePower > 0.0 -> {
                val intensity = (averagePower / ftp).coerceIn(0.35, 1.50)
                3.0 + intensity * 4.0
            }
            else -> 5.0 // duration-only fallback; confidence is reported separately
        }
        return minutes * factor
    }

    private fun Ride.durationForAnalysisMinutes(): Double =
        (movingSeconds?.takeIf { it > 0.0 } ?: durationSeconds ?: 0.0)
            .takeIf { it.isFinite() && it > 0.0 }?.div(60.0) ?: 0.0

    private fun Ride.analysisAveragePower(): Double? {
        val summary = avgPowerWatts?.takeIf { it in 1.0..2000.0 }
        if (summary != null) return summary
        // Zero watts are real coasting data and must not be dropped from the mean.
        val samples = samples.mapNotNull { it.powerWatts?.takeIf { watts -> watts.isFinite() && watts in 0.0..2000.0 } }
        return samples.takeIf { it.size >= 10 }?.average()?.takeIf { it > 0.0 }
    }

    /**
     * Uses heart rate only as a cautious trend signal: two recent rides are compared
     * with two earlier rides at roughly the same mean power. It never creates HR zones.
     */
    private fun Ride.analysisAverageHeartRate(): Double? {
        val summary = avgHeartRateBpm?.takeIf { it in 40.0..220.0 }
        if (summary != null) return summary
        val samples = samples.mapNotNull { it.heartRateBpm?.takeIf { bpm -> bpm.isFinite() && bpm in 40.0..220.0 } }
        return samples.takeIf { it.size >= 10 }?.average()
    }

    private fun compareHeartRateAtSimilarPower(
        rides: List<Ride>,
        nowMs: Long
    ): Pair<Boolean, String> {
        // Old comparisons become misleading when fitness, equipment or conditions
        // have changed. Use a recent 21-day window and a preceding 39-day baseline.
        val recentBoundary = nowMs - 21L * DAY_MS
        val baselineBoundary = nowMs - 60L * DAY_MS
        val candidates = rides.filter { ride ->
            ride.startEpochMs in baselineBoundary..nowMs &&
                ride.durationForAnalysisMinutes() >= 20.0 &&
                ride.analysisAveragePower() != null &&
                ride.analysisAverageHeartRate() != null
        }
        val recentCandidates = candidates.filter { it.startEpochMs >= recentBoundary }
        val baselineCandidates = candidates.filter { it.startEpochMs < recentBoundary }
        if (recentCandidates.size < 2 || baselineCandidates.size < 2) {
            return false to "Pulsvergleich: zwei aktuelle und zwei ältere Vergleichsfahrten benötigt"
        }

        val all = candidates.mapNotNull { ride ->
            val power = ride.analysisAveragePower() ?: return@mapNotNull null
            val duration = ride.durationForAnalysisMinutes()
            Triple(ride, power, duration)
        }
        val medianPower = all.map { it.second }.sorted().let { it[it.size / 2] }
        val medianDuration = all.map { it.third }.sorted().let { it[it.size / 2] }
        val comparable = all.filter { (_, power, duration) ->
            power in (medianPower * 0.90)..(medianPower * 1.10) &&
                duration in (medianDuration * 0.75)..(medianDuration * 1.25)
        }.map { it.first }

        val recent = comparable.filter { it.startEpochMs >= recentBoundary }
            .sortedByDescending { it.startEpochMs }.take(2)
            .mapNotNull { it.analysisAverageHeartRate() }
        val earlier = comparable.filter { it.startEpochMs < recentBoundary }
            .sortedByDescending { it.startEpochMs }.take(2)
            .mapNotNull { it.analysisAverageHeartRate() }
        if (recent.size < 2 || earlier.size < 2) {
            return false to "Pulsvergleich: zu wenige Fahrten mit ähnlicher Leistung und Dauer"
        }

        val difference = recent.average() - earlier.average()
        return when {
            difference >= 5.0 -> true to "Puls bei ähnlicher Leistung und Dauer zuletzt ${difference.roundToInt()} bpm höher"
            difference <= -5.0 -> false to "Puls bei ähnlicher Leistung und Dauer zuletzt ${-difference.roundToInt()} bpm niedriger"
            else -> false to "Puls bei ähnlicher Leistung und Dauer ungefähr stabil"
        }
    }

    /**
     * Estimate FTP as 95 % of the best complete 20-minute average in a power trace.
     * Windows with sample gaps above five seconds are rejected. The calculation is
     * linear in the number of samples and does not allocate a huge intermediate string.
     */
    fun estimateFtp(ride: Ride): Double? {
        val sortedSamples = ride.samples.mapNotNull { sample ->
            val watts = sample.powerWatts
            val time = sample.secondsFromStart
            if (watts != null && watts.isFinite() && watts in 0.0..2000.0 && time.isFinite() && time >= 0.0) {
                time to watts
            } else null
        }.sortedBy { it.first }
        // Health Connect and some FIT exports can contain multiple samples with the
        // same timestamp. Combine them; zero-length intervals must not invalidate FTP.
        val samples = sortedSamples.groupBy { it.first }.map { (time, sameTime) ->
            time to sameTime.map { it.second }.average()
        }

        if (samples.size < 12 || samples.last().first - samples.first().first < TWENTY_MINUTES_SECONDS) {
            return null
        }

        var bestAverage = 0.0

        fun evaluateSegment(from: Int, until: Int) {
            val count = until - from
            if (count < 12 || samples[until - 1].first - samples[from].first < TWENTY_MINUTES_SECONDS) return

            // Prefix integral of the piecewise-linear power curve (watt-seconds).
            val prefixArea = DoubleArray(count)
            for (localIndex in 1 until count) {
                val previous = samples[from + localIndex - 1]
                val current = samples[from + localIndex]
                val delta = current.first - previous.first
                if (delta < 0.0 || delta > MAX_POWER_SAMPLE_GAP_SECONDS) return
                prefixArea[localIndex] = prefixArea[localIndex - 1] +
                    (previous.second + current.second) * 0.5 * delta
            }

            // The window end only moves forward as the start moves forward, so this
            // pointer makes the sliding-window search O(n), not O(n × 20 minutes).
            var endIndex = 1
            for (startIndex in 0 until count) {
                val startTime = samples[from + startIndex].first
                val endTime = startTime + TWENTY_MINUTES_SECONDS
                if (endTime > samples[until - 1].first) break
                endIndex = maxOf(endIndex, startIndex + 1)
                while (endIndex < count && samples[from + endIndex].first < endTime) {
                    endIndex++
                }

                val endArea = when {
                    endIndex < count && kotlin.math.abs(samples[from + endIndex].first - endTime) < 1e-6 ->
                        prefixArea[endIndex]
                    endIndex in 1 until count -> {
                        val left = samples[from + endIndex - 1]
                        val right = samples[from + endIndex]
                        val span = right.first - left.first
                        if (span <= 0.0 || span > MAX_POWER_SAMPLE_GAP_SECONDS) continue
                        val fraction = ((endTime - left.first) / span).coerceIn(0.0, 1.0)
                        val endPower = left.second + (right.second - left.second) * fraction
                        prefixArea[endIndex - 1] + (left.second + endPower) * 0.5 * (endTime - left.first)
                    }
                    else -> continue
                }

                val average = (endArea - prefixArea[startIndex]) / TWENTY_MINUTES_SECONDS
                if (average.isFinite()) bestAverage = maxOf(bestAverage, average)
            }
        }

        // Split on long gaps. A missing section must not be bridged or treated as zero power.
        var segmentStart = 0
        for (index in 1 until samples.size) {
            if (samples[index].first - samples[index - 1].first > MAX_POWER_SAMPLE_GAP_SECONDS) {
                evaluateSegment(segmentStart, index)
                segmentStart = index
            }
        }
        evaluateSegment(segmentStart, samples.size)

        return (bestAverage * 0.95).takeIf { it in 50.0..600.0 }
    }

    private fun ftpTrend(rides: List<Ride>): String {
        val estimates = rides.sortedByDescending { it.startEpochMs }
            .mapNotNull { estimateFtp(it) }
        if (estimates.size < 4) return "Noch zu wenige Leistungstests für einen Trend"
        val recent = estimates.take(2).average()
        val previous = estimates.drop(2).take(2).average()
        if (previous <= 0.0) return "Noch kein FTP-Trend"
        val change = (recent / previous - 1.0) * 100.0
        return when {
            change >= 3.0 -> "FTP-Schätzung steigt (${change.roundToInt()} %); durch weitere Tests bestätigen"
            change <= -3.0 -> "FTP-Schätzung sinkt (${change.roundToInt()} %); Ermüdung oder Tagesform prüfen"
            else -> "FTP-Schätzung stabil (±3 %)"
        }
    }


}

class TrainingPlanStore(context: android.content.Context) {
    private val file = File(context.applicationContext.filesDir, "training_plan.json")
    private val gson = Gson()
    private val mutex = Mutex()

    /**
     * Reads older JSON safely: Gson ignores retired scheduled-plan fields and keeps
     * manualFtpWatts. The fixed plan itself is deliberately not restored.
     */
    suspend fun load(): TrainingPlanData = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!file.exists()) {
                TrainingPlanData().also(::write)
            } else {
                val parsed = runCatching { gson.fromJson(file.readText(), TrainingPlanData::class.java) }.getOrNull()
                if (parsed == null) {
                    val backup = File(file.parentFile, "${file.nameWithoutExtension}.corrupt-${System.currentTimeMillis()}")
                    val backupCreated = runCatching { file.copyTo(backup, overwrite = false); true }.getOrDefault(false)
                    TrainingPlanData().also { if (backupCreated) write(it) }
                } else {
                    val normalized = TrainingPlanData(manualFtpWatts = parsed.manualFtpWatts?.takeIf { it in 50..600 })
                    if (normalized != parsed) write(normalized)
                    normalized
                }
            }
        }
    }

    suspend fun save(data: TrainingPlanData) = withContext(Dispatchers.IO) {
        mutex.withLock {
            write(TrainingPlanData(manualFtpWatts = data.manualFtpWatts?.takeIf { it in 50..600 }))
        }
    }

    private fun write(data: TrainingPlanData) {
        val parent = file.parentFile ?: throw IllegalStateException("Trainingsdaten-Speicherort ist ungültig.")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("Trainingsdaten-Speicherordner konnte nicht angelegt werden.")
        }
        val temporary = File(parent, "${file.name}.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(gson.toJson(data).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            try {
                Files.move(
                    temporary.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }
}
