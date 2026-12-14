package pl.cgconnector.app.ui.hrzones

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.cgconnector.app.R
import pl.cgconnector.app.domain.HrZonesProblem
import pl.cgconnector.app.domain.HrZonesRefusal
import pl.cgconnector.app.domain.HrZonesRules
import pl.cgconnector.app.ui.components.BackIconButton
import pl.cgconnector.app.ui.format.Formatters
import pl.cgconnector.app.ui.progress.messageRes
import pl.cgconnector.app.ui.progress.readyOrStatus
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun HrZonesRoute(
    onBack: () -> Unit,
    viewModel: HrZonesViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    HrZonesScreen(
        state = state,
        onBack = onBack,
        onRetry = viewModel::load,
        onRefresh = viewModel::refresh,
        onSport = viewModel::selectSport,
        onFloor = viewModel::setFloor,
        onMaxHr = viewModel::setMaxHr,
        onReset = viewModel::reset,
        onSave = viewModel::save,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun HrZonesScreen(
    state: HrZonesUiState,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onRefresh: () -> Unit,
    onSport: (String) -> Unit,
    onFloor: (Int, String) -> Unit,
    onMaxHr: (String) -> Unit,
    onReset: () -> Unit,
    onSave: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.hr_zones_title)) },
                navigationIcon = { BackIconButton(onBack) },
            )
        },
    ) { padding ->
        if (!readyOrStatus(state.isLoading, state.error, onRetry, Modifier.padding(padding))) return@Scaffold
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.isBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.zones.isEmpty()) {
                Text(
                    stringResource(if (state.isRefreshing) R.string.hr_zones_loading else R.string.hr_zones_empty),
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                if (state.zones.size > 1) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.zones.forEach { set ->
                            FilterChip(
                                selected = set.sport == state.sport,
                                onClick = { onSport(set.sport) },
                                label = { Text(sportLabel(set.sport)) },
                            )
                        }
                    }
                }
                state.selected?.let { set ->
                    Text(
                        stringResource(R.string.hr_zones_for, sportLabel(set.sport)),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    methodRes(set.method)?.let {
                        Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                ZonesForm(state, onFloor, onMaxHr)
                problemRes(state.problem)?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                Button(
                    onClick = onSave,
                    enabled = state.isChanged && !state.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(if (state.isSaving) R.string.hr_zones_saving else R.string.hr_zones_save)) }
                if (state.isChanged && !state.isBusy) {
                    TextButton(onClick = onReset, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.hr_zones_reset))
                    }
                }
            }
            state.message?.let { Message(it) }
            OutlinedButton(onClick = onRefresh, enabled = !state.isBusy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.hr_zones_refresh))
            }
            state.fetchedAt?.let {
                Text(
                    stringResource(R.string.hr_zones_fetched_at, Formatters.dateTime(it.toInstant())),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(stringResource(R.string.hr_zones_note), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Pięć wierszy „Strefa N: od [pole] do X” i tętno maksymalne (koniec strefy 5). */
@Composable
private fun ZonesForm(
    state: HrZonesUiState,
    onFloor: (Int, String) -> Unit,
    onMaxHr: (String) -> Unit,
) {
    val error = state.problem != null
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (index in HrZonesRules.ZONES - 1 downTo 0) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(R.string.hr_zones_zone, index + 1),
                        style = MaterialTheme.typography.titleSmall,
                        color = ZONE_COLORS[index],
                        modifier = Modifier.width(72.dp),
                    )
                    BpmField(state.floors[index], { onFloor(index, it) }, R.string.hr_zones_from, error, Modifier.weight(1f))
                    Text(
                        state.upperBound(index)?.let { stringResource(R.string.hr_zones_to, it) } ?: stringResource(R.string.hr_zones_to_unknown),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.width(88.dp),
                    )
                }
            }
            BpmField(state.maxHr, onMaxHr, R.string.hr_zones_max, error, Modifier.fillMaxWidth())
            state.selected?.restingHr?.let {
                Text(
                    stringResource(R.string.hr_zones_resting, it),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun BpmField(
    value: String,
    onChange: (String) -> Unit,
    label: Int,
    isError: Boolean,
    modifier: Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        isError = isError,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
        modifier = modifier,
    )
}

@Composable
private fun Message(message: HrZonesMessage) {
    val (text, color) =
        when (message) {
            HrZonesMessage.Saved -> stringResource(R.string.hr_zones_saved) to MaterialTheme.colorScheme.primary
            HrZonesMessage.Mismatch -> stringResource(R.string.hr_zones_mismatch) to MaterialTheme.colorScheme.error
            is HrZonesMessage.Failed -> stringResource(message.error.messageRes()) to MaterialTheme.colorScheme.error
            is HrZonesMessage.Refused -> {
                val retry = message.retryAt?.let { TIME.format(it.atZoneSameInstant(ZoneId.systemDefault())) }
                val text =
                    if (message.refusal == HrZonesRefusal.RATE_LIMITED && retry != null) {
                        stringResource(R.string.hr_zones_refused_rate_limited_until, retry)
                    } else {
                        stringResource(refusalRes(message.refusal))
                    }
                text to MaterialTheme.colorScheme.error
            }
        }
    Text(text, color = color, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun sportLabel(sport: String): String =
    when (sport) {
        "DEFAULT" -> stringResource(R.string.hr_zones_sport_default)
        "RUNNING" -> stringResource(R.string.hr_zones_sport_running)
        "CYCLING" -> stringResource(R.string.hr_zones_sport_cycling)
        "SWIMMING" -> stringResource(R.string.hr_zones_sport_swimming)
        else -> sport.lowercase().replace('_', ' ').replaceFirstChar { it.titlecase(Formatters.POLISH) }
    }

private fun methodRes(method: String?): Int? =
    when (method) {
        "HR_MAX" -> R.string.hr_zones_method_max
        "HR_RESERVE" -> R.string.hr_zones_method_reserve
        "LACTATE_THRESHOLD" -> R.string.hr_zones_method_lthr
        else -> null
    }

private fun problemRes(problem: HrZonesProblem?): Int? =
    when (problem) {
        HrZonesProblem.EMPTY -> R.string.hr_zones_problem_empty
        HrZonesProblem.OUT_OF_RANGE -> R.string.hr_zones_problem_range
        HrZonesProblem.NOT_RISING -> R.string.hr_zones_problem_rising
        null -> null
    }

private fun refusalRes(refusal: HrZonesRefusal): Int =
    when (refusal) {
        HrZonesRefusal.NO_GARMIN -> R.string.hr_zones_refused_no_garmin
        HrZonesRefusal.NEEDS_LOGIN -> R.string.hr_zones_refused_needs_login
        HrZonesRefusal.RATE_LIMITED -> R.string.hr_zones_refused_rate_limited
        HrZonesRefusal.BUSY -> R.string.hr_zones_refused_busy
        HrZonesRefusal.UNKNOWN_SPORT -> R.string.hr_zones_refused_unknown_sport
        HrZonesRefusal.FAILED -> R.string.hr_zones_refused_failed
    }

/** Kolory stref jak w Garmin Connect: szary, niebieski, zielony, pomarańczowy, czerwony. */
private val ZONE_COLORS =
    listOf(Color(0xFF8E8E93), Color(0xFF2F80ED), Color(0xFF27AE60), Color(0xFFF2994A), Color(0xFFEB5757))

private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM, HH:mm", Formatters.POLISH)
