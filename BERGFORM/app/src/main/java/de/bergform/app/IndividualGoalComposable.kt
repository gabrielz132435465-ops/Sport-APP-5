package de.bergform.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import de.bergform.app.data.*
import java.util.Locale

@Composable
fun IndividualGoalCard(
    goal: IndividualTrainingGoal?,
    plan: IndividualGoalPlan?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onOpenMap: () -> Unit,
    onStartWorkout: (GoalWorkout) -> Unit,
    onWorkoutCompletionChanged: (String, Boolean) -> Unit
) {
    var showAllWeeks by remember(goal?.id) { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Flag, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text("Mein Trainingsziel", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                if (goal != null) IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = "Ziel bearbeiten")
                }
            }
            if (goal == null) {
                Text("Lege dein persönliches Ziel fest.", style = MaterialTheme.typography.bodyMedium)
                Button(onClick = onEdit, modifier = Modifier.fillMaxWidth()) { Text("Ziel festlegen") }
            } else {
                Text(goal.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(goalDescription(goal), style = MaterialTheme.typography.bodyMedium)
                Text("${effectivePace(goal).label}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (plan == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Berechne deinen Plan …", style = MaterialTheme.typography.labelSmall)
                } else {
                    val range = if (plan.estimatedWeeksMin == plan.estimatedWeeksMax) {
                        "${plan.estimatedWeeksMin} Wochen"
                    } else "${plan.estimatedWeeksMin}–${plan.estimatedWeeksMax} Wochen"
                    Text("Dauer (geschätzt): $range", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    when (plan.estimateConfidence) {
                        "low" -> Text("Noch keine passenden Referenzdaten.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        "medium" -> Text("Wenige Referenzfahrten – Schätzung kann abweichen.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val completed = plan.completedWorkoutIds.size
                    Text("$completed / ${plan.workouts.size} Einheiten erledigt", style = MaterialTheme.typography.labelSmall)
                    LinearProgressIndicator(
                        progress = { if (plan.workouts.isEmpty()) 0f else completed.toFloat() / plan.workouts.size.toFloat() },
                        modifier = Modifier.fillMaxWidth()
                    )
                    val grouped = plan.workouts.groupBy { it.week }.toSortedMap()
                    val visible = if (showAllWeeks) grouped.entries else grouped.entries.take(2)
                    visible.forEach { (week, workouts) ->
                        Text("Woche $week", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        workouts.forEach { workout ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = workout.id in plan.completedWorkoutIds,
                                    onCheckedChange = { onWorkoutCompletionChanged(workout.id, it) }
                                )
                                Column(Modifier.weight(1f)) {
                                    Text("${weekdayLabel(workout.weekday)} · ${workout.title}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        buildString {
                                            append(if (workout.modality == SessionModality.ERGOMETER) "Ergometer" else "Draußen")
                                            append(" · ${workout.durationMinutes} min")
                                            workout.targetLowWatts?.let { append(" · $it–${workout.targetHighWatts ?: it} W") }
                                                ?: append(" · RPE ${workout.perceivedEffort}/10")
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = { onStartWorkout(workout) }) {
                                    Icon(Icons.Default.PlayCircle, contentDescription = "Training starten", tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                    if (grouped.size > 2) {
                        TextButton(onClick = { showAllWeeks = !showAllWeeks }, modifier = Modifier.fillMaxWidth()) {
                            Icon(if (showAllWeeks) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
                            Text(if (showAllWeeks) "Weniger anzeigen" else "Gesamten Plan anzeigen")
                        }
                    }
                    TextButton(onClick = onOpenMap, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Map, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Route passend zum Ziel planen")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onEdit, modifier = Modifier.weight(1f)) { Text("Ziel ändern") }
                    TextButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, null)
                        Text("Löschen")
                    }
                }
            }
        }
    }
}

@Composable
fun IndividualGoalEditorDialog(
    initial: IndividualTrainingGoal?,
    onDismiss: () -> Unit,
    onSave: (IndividualTrainingGoal) -> Unit
) {
    var title by remember(initial?.id) { mutableStateOf(initial?.title ?: "") }
    var type by remember(initial?.id) { mutableStateOf(initial?.type ?: IndividualGoalType.CLIMB) }
    var distance by remember(initial?.id) { mutableStateOf(initial?.targetDistanceKm?.let { decimalText(it) } ?: "") }
    var gradient by remember(initial?.id) { mutableStateOf(initial?.targetGradientPercent?.let { decimalText(it) } ?: "") }
    var ascent by remember(initial?.id) { mutableStateOf(initial?.targetAscentMeters?.toString() ?: "") }
    var duration by remember(initial?.id) { mutableStateOf(initial?.targetDurationMinutes?.toString() ?: "") }
    var pace by remember(initial?.id) { mutableStateOf(effectivePace(initial ?: defaultGoalForUi())) }
    var sessions by remember(initial?.id) { mutableIntStateOf(initial?.sessionsPerWeek ?: 3) }
    var trainingDays by remember(initial?.id) { mutableStateOf((initial?.trainingDays ?: listOf(2, 4, 6)).toSet()) }
    var typeExpanded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Trainingsziel" else "Ziel bearbeiten") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 570.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it.take(60) },
                    label = { Text("Name (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Box {
                    OutlinedButton(onClick = { typeExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(goalTypeLabel(type), Modifier.weight(1f))
                        Text("⌄")
                    }
                    DropdownMenu(expanded = typeExpanded, onDismissRequest = { typeExpanded = false }) {
                        IndividualGoalType.entries.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(goalTypeLabel(option)) },
                                onClick = { type = option; typeExpanded = false; error = null }
                            )
                        }
                    }
                }
                when (type) {
                    IndividualGoalType.CLIMB -> {
                        OutlinedTextField(value = distance, onValueChange = { distance = it.numericInput() }, label = { Text("Anstiegslänge (km)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = gradient, onValueChange = { gradient = it.numericInput() }, label = { Text("Durchschnittssteigung (%)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = ascent, onValueChange = { ascent = it.filter(Char::isDigit).take(5) }, label = { Text("Höhenmeter (optional)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    IndividualGoalType.DISTANCE -> OutlinedTextField(value = distance, onValueChange = { distance = it.numericInput() }, label = { Text("Zieldistanz (km)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth())
                    IndividualGoalType.ENDURANCE -> {
                        OutlinedTextField(value = duration, onValueChange = { duration = it.filter(Char::isDigit).take(4) }, label = { Text("Ziel-Fahrzeit (Minuten)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = distance, onValueChange = { distance = it.numericInput() }, label = { Text("Zieldistanz (optional, km)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                }
                Text("Zieltempo", fontWeight = FontWeight.SemiBold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GoalPace.entries.forEach { option ->
                        FilterChip(
                            selected = pace == option,
                            onClick = { pace = option },
                            label = { Text(option.label) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Trainingseinheiten pro Woche", Modifier.weight(1f))
                    Text("$sessions", fontWeight = FontWeight.Bold)
                }
                Slider(
                    value = sessions.toFloat(),
                    onValueChange = { raw ->
                        val next = raw.toInt().coerceIn(2, 5)
                        if (next != sessions) {
                            val adjusted = trainingDays.toMutableSet()
                            if (next > adjusted.size) {
                                (1..7).filterNot { it in adjusted }.take(next - adjusted.size).forEach(adjusted::add)
                            } else adjusted.sortedDescending().take(adjusted.size - next).forEach(adjusted::remove)
                            trainingDays = adjusted
                            sessions = next
                        }
                    },
                    valueRange = 2f..5f,
                    steps = 2
                )
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("Mo", "Di", "Mi", "Do", "Fr", "Sa", "So").forEachIndexed { index, label ->
                        val day = index + 1
                        FilterChip(
                            selected = day in trainingDays,
                            onClick = {
                                if (day in trainingDays && trainingDays.size > 2) trainingDays = trainingDays - day
                                else if (day !in trainingDays && trainingDays.size < 5) trainingDays = trainingDays + day
                            },
                            label = { Text(label) }
                        )
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val distanceValue = distance.replace(',', '.').toDoubleOrNull()
                val gradientValue = gradient.replace(',', '.').toDoubleOrNull()
                val durationValue = duration.toIntOrNull()
                val validation = when {
                    sessions !in 2..5 || trainingDays.size != sessions -> "Wähle passende Trainingstage."
                    type == IndividualGoalType.CLIMB && (distanceValue == null || distanceValue !in 0.1..100.0) -> "Anstiegslänge muss 0,1–100 km sein."
                    type == IndividualGoalType.CLIMB && (gradientValue == null || gradientValue !in 1.0..30.0) -> "Steigung muss 1–30 % sein."
                    type == IndividualGoalType.CLIMB && ascent.isNotBlank() && (ascent.toIntOrNull() == null || ascent.toIntOrNull() !in 1..10_000) -> "Höhenmeter müssen 1–10.000 m sein."
                    type == IndividualGoalType.DISTANCE && (distanceValue == null || distanceValue !in 5.0..500.0) -> "Zieldistanz muss 5–500 km sein."
                    type == IndividualGoalType.ENDURANCE && duration.isNotBlank() && (durationValue == null || durationValue !in 30..1_800) -> "Fahrzeit muss 30–1.800 Minuten sein."
                    type == IndividualGoalType.ENDURANCE && distance.isNotBlank() && (distanceValue == null || distanceValue !in 5.0..500.0) -> "Zieldistanz muss 5–500 km sein."
                    type == IndividualGoalType.ENDURANCE && duration.isBlank() && distance.isBlank() -> "Gib Fahrzeit oder Zieldistanz an."
                    else -> null
                }
                if (validation != null) {
                    error = validation
                } else {
                    val defaultTitle = when (type) {
                        IndividualGoalType.CLIMB -> "Bergziel"
                        IndividualGoalType.DISTANCE -> "Distanzziel"
                        IndividualGoalType.ENDURANCE -> "Ausdauerziel"
                    }
                    onSave(
                        IndividualTrainingGoal(
                            id = initial?.id ?: java.util.UUID.randomUUID().toString(),
                            title = title.trim().ifBlank { defaultTitle },
                            type = type,
                            targetDistanceKm = distanceValue,
                            targetGradientPercent = gradientValue.takeIf { type == IndividualGoalType.CLIMB },
                            targetAscentMeters = ascent.toIntOrNull()?.takeIf { type == IndividualGoalType.CLIMB },
                            targetDurationMinutes = durationValue.takeIf { type == IndividualGoalType.ENDURANCE },
                            pace = pace,
                            sessionsPerWeek = sessions,
                            trainingDays = trainingDays.sorted()
                        )
                    )
                }
            }) { Text("Plan berechnen") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } }
    )
}

private fun effectivePace(goal: IndividualTrainingGoal): GoalPace = goal.pace ?: GoalPace.MODERATE

private fun defaultGoalForUi() = IndividualTrainingGoal(
    title = "", type = IndividualGoalType.CLIMB
)

private fun goalTypeLabel(type: IndividualGoalType): String = when (type) {
    IndividualGoalType.CLIMB -> "Bergziel"
    IndividualGoalType.DISTANCE -> "Distanzziel"
    IndividualGoalType.ENDURANCE -> "Ausdauerziel"
}

private fun goalDescription(goal: IndividualTrainingGoal): String = when (goal.type) {
    IndividualGoalType.CLIMB -> "${goal.targetDistanceKm ?: "—"} km · ${goal.targetGradientPercent ?: "—"} %${goal.targetAscentMeters?.let { " · $it hm" } ?: ""}"
    IndividualGoalType.DISTANCE -> "${goal.targetDistanceKm ?: "—"} km"
    IndividualGoalType.ENDURANCE -> listOfNotNull(
        goal.targetDurationMinutes?.let { "$it min" },
        goal.targetDistanceKm?.let { "${decimalText(it)} km" }
    ).joinToString(" · ")
}

private fun weekdayLabel(day: Int): String = listOf("Mo", "Di", "Mi", "Do", "Fr", "Sa", "So").getOrElse(day - 1) { "—" }
private fun String.numericInput(): String = filter { it.isDigit() || it == '.' || it == ',' }.take(8)
private fun decimalText(value: Double): String = String.format(Locale.US, "%.1f", value).trimEnd('0').trimEnd('.')
