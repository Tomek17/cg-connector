package pl.cgconnector.app.ui.plan

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import pl.cgconnector.app.R
import pl.cgconnector.app.domain.workout.CompletionStatus
import pl.cgconnector.app.domain.workout.Pace
import pl.cgconnector.app.domain.workout.TargetResult
import pl.cgconnector.app.domain.workout.WorkoutCompletion
import pl.cgconnector.app.ui.components.LabelValue
import pl.cgconnector.app.ui.format.Formatters
import pl.cgconnector.app.ui.theme.StatusTone
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.abs

@StringRes
internal fun CompletionStatus.labelRes(): Int =
    when (this) {
        CompletionStatus.DONE -> R.string.completion_done
        CompletionStatus.CHANGED -> R.string.completion_changed
        CompletionStatus.MOVED -> R.string.completion_moved
        CompletionStatus.MISSED -> R.string.completion_missed
        CompletionStatus.WAITING -> R.string.completion_waiting
    }

internal fun CompletionStatus.tone(): StatusTone =
    when (this) {
        CompletionStatus.DONE -> StatusTone.SUCCESS
        CompletionStatus.MISSED -> StatusTone.ERROR
        CompletionStatus.CHANGED, CompletionStatus.MOVED, CompletionStatus.WAITING -> StatusTone.NEUTRAL
    }

/** Jedna linia na liście Planu: kiedy (jeśli innego dnia), ile z ilu, dystans. */
@Composable
internal fun completionSummary(
    completion: WorkoutCompletion,
    planned: LocalDate,
): String? {
    if (!completion.isDone) return null
    return listOfNotNull(
        otherDay(completion, planned)?.let { stringResource(R.string.completion_done_on, it) },
        durationText(completion),
        completion.distanceM?.takeIf { it > 0 }?.let { stringResource(R.string.plan_detail_total_km, Formatters.km(it)) },
        setsText(completion)?.let { stringResource(R.string.completion_sets_line, it) },
    ).joinToString(" · ").takeIf { it.isNotEmpty() }
}

/** „Tempo 6:17 /km (plan 6:10–6:50): zgodnie z planem”. */
@Composable
internal fun targetSummary(target: TargetResult): String =
    stringResource(
        if (target.isPace) R.string.completion_target_pace_line else R.string.completion_target_hr_line,
        target.value(target.actual),
        targetRange(target),
        verdictText(target),
    )

/** Karta „Plan i wykonanie” w szczegółach wpisu. */
@Composable
internal fun CompletionCard(
    completion: WorkoutCompletion,
    planned: LocalDate,
    onOpenActivity: (Long) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.completion_title), style = MaterialTheme.typography.titleMedium)
            when (completion.status) {
                CompletionStatus.MOVED -> Text(stringResource(R.string.completion_moved_text))
                CompletionStatus.MISSED -> Text(stringResource(R.string.completion_missed_text))
                CompletionStatus.WAITING -> Text(stringResource(R.string.completion_waiting_text))
                CompletionStatus.CHANGED -> Text(stringResource(R.string.completion_changed_text))
                CompletionStatus.DONE -> Unit
            }
            otherDay(completion, planned)?.let { LabelValue(stringResource(R.string.completion_day), it) }
            durationText(completion)?.let { LabelValue(stringResource(R.string.completion_time), it) }
            completion.distanceM?.takeIf { it > 0 }?.let {
                LabelValue(stringResource(R.string.completion_distance), stringResource(R.string.plan_detail_total_km, Formatters.km(it)))
            }
            setsText(completion)?.let { LabelValue(stringResource(R.string.completion_sets), it) }
            completion.targets.forEach { target -> TargetRow(target) }
            completion.activityId?.let { id ->
                TextButton(onClick = { onOpenActivity(id) }) { Text(stringResource(R.string.completion_open_activity)) }
            }
        }
    }
}

@Composable
private fun TargetRow(target: TargetResult) {
    Column {
        Text(targetSummary(target), style = MaterialTheme.typography.bodyMedium)
        val details =
            listOfNotNull(
                stringResource(R.string.completion_steps, target.stepsDone, target.stepsPlanned).takeIf { target.stepsPlanned > 1 },
                target.paceSecPerKm?.let { stringResource(R.string.completion_pace_at_hr, Pace.format(it)) },
            )
        if (details.isNotEmpty()) {
            Text(
                details.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun otherDay(
    completion: WorkoutCompletion,
    planned: LocalDate,
): String? = completion.activityDate?.takeIf { it != planned }?.let(DAY::format)

@Composable
private fun durationText(completion: WorkoutCompletion): String? {
    val done = completion.durationSec?.let { Formatters.duration(it) } ?: return null
    val planned = completion.plannedDurationSec?.let { Formatters.duration(it) } ?: return done
    return stringResource(R.string.completion_of, done, planned)
}

@Composable
private fun setsText(completion: WorkoutCompletion): String? {
    val done = completion.setsDone ?: return null
    val planned = completion.setsPlanned ?: return null
    return stringResource(R.string.completion_of, done.toString(), planned.toString())
}

private fun TargetResult.value(number: Int): String = if (isPace) Pace.format(number) else number.toString()

private fun targetRange(target: TargetResult): String =
    when {
        target.low != null && target.high != null -> "${target.value(target.low)}–${target.value(target.high)}"
        target.low != null -> "≥ ${target.value(target.low)}"
        else -> "≤ ${target.high?.let(target::value).orEmpty()}"
    }

@Composable
private fun verdictText(target: TargetResult): String {
    val by = abs(target.difference)
    return when {
        target.difference == 0 -> stringResource(R.string.completion_on_target)
        target.isPace && target.difference < 0 -> stringResource(R.string.completion_faster, by)
        target.isPace -> stringResource(R.string.completion_slower, by)
        target.difference < 0 -> stringResource(R.string.completion_hr_lower, by)
        else -> stringResource(R.string.completion_hr_higher, by)
    }
}

private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE, d MMM", Formatters.POLISH)
