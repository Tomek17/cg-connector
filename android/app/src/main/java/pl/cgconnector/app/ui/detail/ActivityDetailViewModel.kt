package pl.cgconnector.app.ui.detail

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import pl.cgconnector.app.data.repository.ActivityRepository
import pl.cgconnector.app.data.repository.Loaded
import pl.cgconnector.app.data.repository.ProgressRepository
import pl.cgconnector.app.data.repository.RefreshResult
import pl.cgconnector.app.domain.ActivityDetail
import pl.cgconnector.app.domain.ActivityTag
import pl.cgconnector.app.domain.LoadError
import java.time.Clock
import java.time.Duration
import java.time.Instant
import javax.inject.Inject

/** Dlaczego nie udało się pobrać szczegółów. Dane z Room (jeśli są) zostają na ekranie. */
enum class DetailError { OFFLINE, UNAUTHORIZED, NOT_CONFIGURED, INVALID_RESPONSE }

data class ActivityDetailUiState(
    val isLoading: Boolean = true,
    val detail: ActivityDetail? = null,
    val isFetching: Boolean = false,
    val error: DetailError? = null,
    val isSavingTag: Boolean = false,
    /** Ostatnia nieudana zmiana tagu; znika przy następnej próbie. */
    val tagError: LoadError? = null,
)

@HiltViewModel
class ActivityDetailViewModel
    @Inject
    constructor(
        savedStateHandle: SavedStateHandle,
        private val repository: ActivityRepository,
        private val progressRepository: ProgressRepository,
        private val clock: Clock,
    ) : ViewModel() {
        /** Argument trasy `ActivityDetailDestination.activityId`. */
        private val activityId: Long = checkNotNull(savedStateHandle[ARG_ACTIVITY_ID])

        private val isFetching = MutableStateFlow(false)
        private val error = MutableStateFlow<DetailError?>(null)
        private val tagSave = MutableStateFlow(TagSave())

        val uiState: StateFlow<ActivityDetailUiState> =
            combine(repository.observeActivityDetail(activityId), isFetching, error, tagSave) { detail, fetching, err, tag ->
                ActivityDetailUiState(
                    isLoading = false,
                    detail = detail,
                    isFetching = fetching,
                    error = err,
                    isSavingTag = tag.isSaving,
                    tagError = tag.error,
                )
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ActivityDetailUiState())

        init {
            viewModelScope.launch {
                if (shouldAutoFetch(repository.observeActivityDetail(activityId).first(), clock.instant())) fetch()
            }
        }

        /** Zapis na serwerze, potem w Room; ekran odświeża się z bazy. `null` usuwa tag. */
        fun setTag(tag: ActivityTag?) {
            if (tagSave.value.isSaving) return
            tagSave.value = TagSave(isSaving = true)
            viewModelScope.launch {
                val result = progressRepository.setTag(activityId, tag)
                tagSave.value = TagSave(error = (result as? Loaded.Failed)?.error)
            }
        }

        private data class TagSave(
            val isSaving: Boolean = false,
            val error: LoadError? = null,
        )

        fun refresh() {
            viewModelScope.launch { fetch() }
        }

        @VisibleForTesting
        internal suspend fun fetch() {
            if (isFetching.value) return
            isFetching.value = true
            try {
                error.value =
                    when (repository.refreshActivityDetail(activityId)) {
                        is RefreshResult.Success -> null
                        RefreshResult.Unavailable -> DetailError.OFFLINE
                        RefreshResult.Unauthorized -> DetailError.UNAUTHORIZED
                        RefreshResult.NotConfigured -> DetailError.NOT_CONFIGURED
                        RefreshResult.InvalidResponse -> DetailError.INVALID_RESPONSE
                    }
            } finally {
                // Także przy anulowaniu (zamknięcie ekranu) albo nieoczekiwanym wyjątku.
                isFetching.value = false
            }
        }

        companion object {
            const val ARG_ACTIVITY_ID = "activityId"

            /** Po tylu godzinach ponawiamy pobranie, jeśli serwer wcześniej nie miał szczegółów z Garmina. */
            val UNAVAILABLE_RETRY_AFTER: Duration = Duration.ofHours(24)

            /** Świeży trening bywa poprawiany w Garminie (serie, dystans): pobieramy go ponownie co najwyżej raz na godzinę. */
            val RECENT_ACTIVITY: Duration = Duration.ofDays(5)
            val RECENT_REFETCH_AFTER: Duration = Duration.ofHours(1)

            /**
             * Pobieranie na żądanie: gdy w Room nie ma jeszcze szczegółów albo serwer poprzednio ich nie miał
             * (`details_available = false`) i od tamtej próby minęło ponad [UNAVAILABLE_RETRY_AFTER].
             * Szczegóły świeżego treningu ([RECENT_ACTIVITY]) odświeżamy po [RECENT_REFETCH_AFTER].
             * Brak treningu w bazie też próbujemy pobrać (np. otwarty z powiadomienia przed odświeżeniem listy).
             */
            fun shouldAutoFetch(
                detail: ActivityDetail?,
                now: Instant,
            ): Boolean {
                val fetchedAt = detail?.detailsFetchedAt ?: return true
                val age = Duration.between(fetchedAt, now)
                if (Duration.between(detail.activity.startTime, now) < RECENT_ACTIVITY) return age > RECENT_REFETCH_AFTER
                return !detail.detailsAvailable && age > UNAVAILABLE_RETRY_AFTER
            }

            private const val STOP_TIMEOUT_MS = 5_000L
        }
    }
