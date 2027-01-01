package de.bergform.app.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.UUID

/** Persisted equipment settings. The ergometer is intentionally not connected to BERGFORM. */
data class BikeEquipmentProfile(
    val name: String = "Conway Xyron S 2.9",
    val batteryCapacityWh: Int = 625,
    val wheelSizeInches: Int = 29,
    val approximateWeightKg: Double = 26.0,
    val batteryInstalled: Boolean = false
) {
    val hasMotorSupport: Boolean get() = batteryInstalled
}

data class ErgometerEquipmentProfile(
    val name: String = "Sportsline E15.9",
    val connectedToApp: Boolean = false,
    val hasHandlebarPulseSensors: Boolean = true,
    val storesWorkoutHistory: Boolean = false
)

enum class IndividualGoalType { CLIMB, DISTANCE, ENDURANCE }

enum class GoalPace(val label: String, val growthPerBuildWeek: Double) {
    RELAXED("Langsam", 0.03),
    MODERATE("Mittelschnell", 0.045),
    FAST("Schnell", 0.06)
}

data class IndividualTrainingGoal(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val type: IndividualGoalType,
    val targetDistanceKm: Double? = null,
    val targetGradientPercent: Double? = null,
    val targetAscentMeters: Int? = null,
    val targetDurationMinutes: Int? = null,
    /** Preferred training pace; nullable for safe migration of older Gson records. */
    val pace: GoalPace? = GoalPace.MODERATE,
    val sessionsPerWeek: Int = 3,
    /** ISO weekday numbers, Monday=1 and Sunday=7. */
    val trainingDays: List<Int> = listOf(2, 4, 6),
    val createdAtEpochMs: Long = System.currentTimeMillis()
)

enum class SessionModality { BICYCLE, ERGOMETER }
enum class GoalSessionKind { ENDURANCE, TEMPO, CLIMB_INTERVALS, LONG_RIDE, RECOVERY }

data class GoalWorkout(
    val id: String = UUID.randomUUID().toString(),
    val week: Int,
    val weekday: Int,
    val title: String,
    val detail: String,
    val modality: SessionModality,
    val kind: GoalSessionKind,
    val durationMinutes: Int,
    val rounds: Int = 1,
    val workMinutes: Int = 0,
    /** Minutes spent between work intervals; no recovery block follows the final interval. */
    val recoveryMinutes: Int = 0,
    /** Easy steady riding in addition to the interval set, especially on longer sessions. */
    val steadyMinutes: Int = 0,
    val warmupMinutes: Int = 0,
    val cooldownMinutes: Int = 0,
    val targetLowWatts: Int? = null,
    val targetHighWatts: Int? = null,
    val targetCadenceLowRpm: Int? = null,
    val targetCadenceHighRpm: Int? = null,
    val perceivedEffort: Int,
    val manualErgometerNotice: String? = null,
    val targetHint: String? = null
)

data class IndividualGoalPlan(
    val goalId: String,
    val createdAtEpochMs: Long,
    val ftpWatts: Int?,
    val baselineWeeklyMinutes: Int,
    val workouts: List<GoalWorkout>,
    val explanation: String,
    val goalSpecificSummary: String = "",
    val estimatedWeeks: Int = 4,
    val estimatedWeeksMin: Int = 4,
    val estimatedWeeksMax: Int = 5,
    val estimateConfidence: String = "low",
    val completedWorkoutIds: List<String> = emptyList(),
    /** Changes whenever a plan-relevant goal parameter changes. */
    val goalRevisionKey: String = ""
)

data class RouteWaypoint(val latitude: Double, val longitude: Double, val label: String = "")
data class RouteInstruction(
    val latitude: Double,
    val longitude: Double,
    val text: String,
    val distanceFromStartMeters: Double? = null
)

data class RouteDraft(
    val waypoints: List<RouteWaypoint> = emptyList(),
    val selectedRouteId: String? = null,
    val navigationActive: Boolean = false
)

data class PlannedRoute(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val profile: String = "trekking",
    val waypoints: List<RouteWaypoint>,
    val points: List<TrackPoint>,
    val instructions: List<RouteInstruction> = emptyList(),
    val distanceMeters: Double,
    val ascentMeters: Double? = null,
    val estimatedDurationSeconds: Double? = null
)

/** Small local store; data never leaves the device except when routing is explicitly requested. */
class BergformFeatureStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("bergform_features_v2", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun loadBike(): BikeEquipmentProfile = decode(KEY_BIKE, BikeEquipmentProfile::class.java) ?: BikeEquipmentProfile()
    fun saveBike(profile: BikeEquipmentProfile) = preferences.edit().putString(KEY_BIKE, gson.toJson(profile)).apply()

    fun loadErgometer(): ErgometerEquipmentProfile = decode(KEY_ERGOMETER, ErgometerEquipmentProfile::class.java) ?: ErgometerEquipmentProfile()
    fun saveErgometer(profile: ErgometerEquipmentProfile) = preferences.edit().putString(KEY_ERGOMETER, gson.toJson(profile)).apply()

    fun loadGoal(): IndividualTrainingGoal? = decode(KEY_GOAL, IndividualTrainingGoal::class.java)
    fun saveGoal(goal: IndividualTrainingGoal?) {
        preferences.edit().apply {
            if (goal == null) remove(KEY_GOAL) else putString(KEY_GOAL, gson.toJson(goal))
        }.apply()
    }

    fun loadGoalPlan(): IndividualGoalPlan? = decode(KEY_PLAN, IndividualGoalPlan::class.java)
    fun saveGoalPlan(plan: IndividualGoalPlan?) {
        preferences.edit().apply {
            if (plan == null) remove(KEY_PLAN) else putString(KEY_PLAN, gson.toJson(plan))
        }.apply()
    }

    fun loadRouteDraft(): RouteDraft = decode(KEY_ROUTE_DRAFT, RouteDraft::class.java) ?: RouteDraft()

    fun saveRouteDraft(draft: RouteDraft) {
        preferences.edit().putString(KEY_ROUTE_DRAFT, gson.toJson(draft)).apply()
    }

    fun loadSavedRoutes(): List<PlannedRoute> {
        val raw = preferences.getString(KEY_ROUTES, null) ?: return emptyList()
        return runCatching {
            gson.fromJson<List<PlannedRoute>>(raw, object : TypeToken<List<PlannedRoute>>() {}.type).orEmpty()
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveRoute(route: PlannedRoute) {
        val storedRoute = route.copy(
            points = RouteGeometry.downsamplePreservingSegments(route.points, MAX_STORED_ROUTE_POINTS)
        )
        val routes = (loadSavedRoutes().filterNot { it.id == route.id } + storedRoute).takeLast(MAX_SAVED_ROUTES)
        preferences.edit().putString(KEY_ROUTES, gson.toJson(routes)).apply()
    }

    @Synchronized
    fun deleteRoute(routeId: String) {
        preferences.edit().putString(KEY_ROUTES, gson.toJson(loadSavedRoutes().filterNot { it.id == routeId })).apply()
    }

    private fun <T> decode(key: String, clazz: Class<T>): T? =
        preferences.getString(key, null)?.let { runCatching { gson.fromJson(it, clazz) }.getOrNull() }

    private companion object {
        const val KEY_BIKE = "bike_profile"
        const val KEY_ERGOMETER = "ergometer_profile"
        const val KEY_GOAL = "individual_goal"
        const val KEY_PLAN = "individual_goal_plan"
        const val KEY_ROUTES = "saved_planned_routes"
        const val KEY_ROUTE_DRAFT = "route_draft"
        const val MAX_SAVED_ROUTES = 12
        const val MAX_STORED_ROUTE_POINTS = 4_000
    }
}
