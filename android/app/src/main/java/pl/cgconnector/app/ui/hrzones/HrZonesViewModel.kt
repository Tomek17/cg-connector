package pl.cgconnector.app.ui.hrzones

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import pl.cgconnector.app.data.repository.HrZonesRepository
import pl.cgconnector.app.data.repository.Loaded
import pl.cgconnector.app.domain.HrZoneSet
import pl.cgconnector.app.domain.HrZonesProblem
import pl.cgconnector.app.domain.HrZonesRefusal
import pl.cgconnector.app.domain.HrZonesRules
import pl.cgconnector.app.domain.HrZonesSnapshot
import pl.cgconnector.app.domain.LoadError
import java.time.OffsetDateTime
import javax.inject.Inject

/** Komunikat pod formularzem po zapisie albo odświeżeniu. */
sealed interface HrZonesMessage {
    data object Saved : HrZonesMessage

    data object Mismatch : HrZonesMessage

    data class Refused(val refusal: HrZonesRefusal, val retryAt: OffsetDateTime? = null) : HrZonesMessage

    data class Failed(val error: LoadError) : HrZonesMessage
}

data class HrZonesUiState(
    val isLoading: Boolean = true,
    /** Błąd pierwszego wczytania (wtedy ekran pokazuje tylko „Spróbuj ponownie”). */
    val error: LoadError? = null,
    val zones: List<HrZoneSet> = emptyList(),
    val fetchedAt: OffsetDateTime? = null,
    val sport: String? = null,
    /** Dolne granice stref 1–5 i tętno maks. jako tekst z pól formularza. */
    val floors: List<String> = List(HrZonesRules.ZONES) { "" },
    val maxHr: String = "",
    val problem: HrZonesProblem? = null,
    val isSaving: Boolean = false,
    val isRefreshing: Boolean = false,
    val message: HrZonesMessage? = null,
) {
    val selected: HrZoneSet?
        get() = zones.firstOrNull { it.sport == sport }

    val floorValues: List<Int?>
        get() = floors.map { it.trim().toIntOrNull() }

    val maxHrValue: Int?
        get() = maxHr.trim().toIntOrNull()

    /** Czy formularz różni się od stref w Garminie. */
    val isChanged: Boolean
        get() = selected?.let { it.floors != floorValues || it.maxHr != maxHrValue } ?: false

    val isBusy: Boolean
        get() = isSaving || isRefreshing

    /** Górna granica strefy `index` (0–4) z wpisanych wartości; `null`, gdy nie da się policzyć. */
    fun upperBound(index: Int): Int? =
        if (index == HrZonesRules.ZONES - 1) maxHrValue else floorValues.getOrNull(index + 1)?.minus(1)
}

/** Podgląd i edycja stref tętna; zmiana idzie przez serwer do Garmin Connect, a stamtąd na zegarek. */
@HiltViewModel
class HrZonesViewModel
    @Inject
    constructor(
        private val repository: HrZonesRepository,
    ) : ViewModel() {
        private val state = MutableStateFlow(HrZonesUiState())
        val uiState: StateFlow<HrZonesUiState> = state.asStateFlow()

        init {
            load()
        }

        fun load() {
            state.update { it.copy(isLoading = true, error = null) }
            viewModelScope.launch {
                when (val result = repository.load()) {
                    is Loaded.Ok -> {
                        apply(result.value, keepForm = false)
                        state.update { it.copy(isLoading = false) }
                        // Serwer jeszcze nie pobrał stref (np. przed pierwszą synchronizacją po aktualizacji).
                        if (result.value.zones.isEmpty()) refresh()
                    }
                    is Loaded.Failed -> state.update { it.copy(isLoading = false, error = result.error) }
                }
            }
        }

        fun refresh() {
            if (state.value.isBusy) return
            state.update { it.copy(isRefreshing = true, message = null) }
            viewModelScope.launch {
                val result = repository.refresh()
                state.update { it.copy(isRefreshing = false) }
                when (result) {
                    is Loaded.Ok -> {
                        apply(result.value, keepForm = false)
                        result.value.refusal?.let { r ->
                            state.update { it.copy(message = HrZonesMessage.Refused(r, result.value.retryAt)) }
                        }
                    }
                    is Loaded.Failed -> state.update { it.copy(message = HrZonesMessage.Failed(result.error)) }
                }
            }
        }

        fun selectSport(sport: String) {
            val set = state.value.zones.firstOrNull { it.sport == sport } ?: return
            state.update { it.copy(sport = sport, problem = null, message = null).withForm(set) }
        }

        fun setFloor(
            index: Int,
            value: String,
        ) = state.update { s ->
            s.copy(floors = s.floors.mapIndexed { i, old -> if (i == index) digits(value) else old }, problem = null, message = null)
        }

        fun setMaxHr(value: String) = state.update { it.copy(maxHr = digits(value), problem = null, message = null) }

        /** Przywraca w formularzu wartości z Garmina. */
        fun reset() {
            val set = state.value.selected ?: return
            state.update { it.copy(problem = null, message = null).withForm(set) }
        }

        fun save() {
            val s = state.value
            val sport = s.sport ?: return
            if (s.isBusy) return
            val problem = HrZonesRules.validate(s.floorValues, s.maxHrValue)
            if (problem != null) {
                state.update { it.copy(problem = problem) }
                return
            }
            state.update { it.copy(isSaving = true, message = null) }
            viewModelScope.launch {
                val result = repository.save(sport, s.floorValues.filterNotNull(), checkNotNull(s.maxHrValue))
                state.update { it.copy(isSaving = false) }
                when (result) {
                    is Loaded.Ok -> {
                        val snapshot = result.value
                        val refusal = snapshot.refusal
                        // Po odmowie formularz zostaje, żeby można było spróbować ponownie.
                        apply(snapshot, keepForm = refusal != null)
                        val message =
                            when {
                                refusal != null -> HrZonesMessage.Refused(refusal, snapshot.retryAt)
                                snapshot.mismatch -> HrZonesMessage.Mismatch
                                else -> HrZonesMessage.Saved
                            }
                        state.update { it.copy(message = message) }
                    }
                    is Loaded.Failed -> state.update { it.copy(message = HrZonesMessage.Failed(result.error)) }
                }
            }
        }

        private fun apply(
            snapshot: HrZonesSnapshot,
            keepForm: Boolean,
        ) = state.update { s ->
            val sport = s.sport?.takeIf { old -> snapshot.zones.any { it.sport == old } } ?: snapshot.zones.firstOrNull()?.sport
            val next = s.copy(zones = snapshot.zones, fetchedAt = snapshot.fetchedAt ?: s.fetchedAt, sport = sport)
            val set = next.selected
            if (keepForm && sport == s.sport || set == null) next else next.withForm(set)
        }

        private fun HrZonesUiState.withForm(set: HrZoneSet) = copy(floors = set.floors.map(Int::toString), maxHr = set.maxHr.toString())

        private companion object {
            const val MAX_DIGITS = 3

            fun digits(value: String) = value.filter(Char::isDigit).take(MAX_DIGITS)
        }
    }
