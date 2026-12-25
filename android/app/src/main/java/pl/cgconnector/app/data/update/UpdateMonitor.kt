package pl.cgconnector.app.data.update

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import pl.cgconnector.app.domain.UpdateReminder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pilnuje, czy zainstalowana wersja jest najnowsza: po otwarciu aplikacji (karta na ekranie Dziś)
 * i cyklicznie w tle (powiadomienie, [UpdateCheckWorker][pl.cgconnector.app.work.UpdateCheckWorker]).
 */
@Singleton
class UpdateMonitor
    @Inject
    constructor(
        private val checker: UpdateChecker,
        private val notifier: UpdateNotifier,
        private val dataStore: DataStore<Preferences>,
        private val clock: Clock,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val mutex = Mutex()
        private var lastCheckAt: Instant? = null

        private val _update = MutableStateFlow<AppUpdate?>(null)

        /** Nowsza wersja do pobrania; `null` = zainstalowana jest najnowsza albo jeszcze nie wiadomo. */
        val update: StateFlow<AppUpdate?> = _update.asStateFlow()

        fun onForeground() {
            scope.launch { checkIfStale() }
        }

        /** Najwyżej raz na [FOREGROUND_CHECK_EVERY]: GitHub ogranicza liczbę zapytań bez logowania. */
        internal suspend fun checkIfStale(): Unit =
            mutex.withLock {
                val last = lastCheckAt
                if (last == null || Duration.between(last, clock.instant()).abs() >= FOREGROUND_CHECK_EVERY) check()
            }

        /** Z zadania w tle: sprawdza i, gdy trzeba, pokazuje powiadomienie. */
        suspend fun checkAndNotify(): Unit =
            mutex.withLock {
                val available = check() as? UpdateCheck.Available ?: return@withLock
                val version = available.update.version
                val now = clock.instant()
                val prefs = dataStore.data.first()
                val notifiedAt = prefs[KEY_NOTIFIED_AT]?.let(Instant::ofEpochMilli)
                if (!UpdateReminder.isDue(version, prefs[KEY_NOTIFIED_VERSION], notifiedAt, now)) return@withLock
                // Bez zgody na powiadomienia nic nie zapisujemy: po jej włączeniu powiadomienie przyjdzie od razu.
                if (!notifier.show(available.update)) return@withLock
                dataStore.edit {
                    it[KEY_NOTIFIED_VERSION] = version
                    it[KEY_NOTIFIED_AT] = now.toEpochMilli()
                }
            }

        private suspend fun check(): UpdateCheck {
            val result = checker.check()
            when (result) {
                is UpdateCheck.Available -> _update.value = result.update
                UpdateCheck.UpToDate -> {
                    _update.value = null
                    // Powiadomienie sprzed instalacji nowej wersji jest już nieaktualne.
                    notifier.cancel()
                }
                // Nie zapisujemy pory: następne otwarcie aplikacji spróbuje ponownie.
                UpdateCheck.Failed -> return result
            }
            lastCheckAt = clock.instant()
            return result
        }

        internal companion object {
            val FOREGROUND_CHECK_EVERY: Duration = Duration.ofHours(1)
            private val KEY_NOTIFIED_VERSION = stringPreferencesKey("update_notified_version")
            private val KEY_NOTIFIED_AT = longPreferencesKey("update_notified_at")
        }
    }
