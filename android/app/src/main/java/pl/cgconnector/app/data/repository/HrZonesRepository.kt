package pl.cgconnector.app.data.repository

import kotlinx.coroutines.CancellationException
import pl.cgconnector.app.data.remote.HrZonesBodyDto
import pl.cgconnector.app.data.remote.HrZonesRemoteDataSource
import pl.cgconnector.app.data.remote.HrZonesStateDto
import pl.cgconnector.app.data.remote.toDomain
import pl.cgconnector.app.domain.HrZonesRefusal
import pl.cgconnector.app.domain.HrZonesSnapshot
import java.time.OffsetDateTime
import javax.inject.Inject

/** Strefy tętna z Garmin Connect (przez serwer). Bez kopii w telefonie: ekran działa tylko online. */
interface HrZonesRepository {
    /** Kopia z ostatniej synchronizacji serwera. */
    suspend fun load(): Loaded<HrZonesSnapshot>

    /** Pobiera strefy z Garmina teraz. */
    suspend fun refresh(): Loaded<HrZonesSnapshot>

    /** Zmienia strefy jednego sportu w Garmin Connect. */
    suspend fun save(
        sport: String,
        floors: List<Int>,
        maxHr: Int,
    ): Loaded<HrZonesSnapshot>
}

class ServerHrZonesRepository
    @Inject
    constructor(
        private val remote: HrZonesRemoteDataSource,
    ) : HrZonesRepository {
        override suspend fun load() = call { remote.fetch() }

        override suspend fun refresh() = call { remote.refresh() }

        override suspend fun save(
            sport: String,
            floors: List<Int>,
            maxHr: Int,
        ) = call { remote.save(sport, HrZonesBodyDto(floors, maxHr)) }

        private suspend fun call(request: suspend () -> HrZonesStateDto): Loaded<HrZonesSnapshot> =
            try {
                Loaded.Ok(request().toSnapshot())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Loaded.Failed(OfflineFirstActivityRepository.classify(e).toLoadError())
            }

        companion object {
            fun HrZonesStateDto.toSnapshot() =
                HrZonesSnapshot(
                    zones = zones.filter { it.floors.size == ZONES }.map { it.toDomain() },
                    fetchedAt = fetchedAt?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() },
                    refusal = if (done) null else refusal(reason),
                    retryAt = retryAt?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() },
                    mismatch = mismatch,
                )

            private const val ZONES = 5

            private fun refusal(reason: String?) =
                when (reason) {
                    "no_garmin" -> HrZonesRefusal.NO_GARMIN
                    "needs_login" -> HrZonesRefusal.NEEDS_LOGIN
                    "rate_limited" -> HrZonesRefusal.RATE_LIMITED
                    "busy" -> HrZonesRefusal.BUSY
                    "unknown_sport" -> HrZonesRefusal.UNKNOWN_SPORT
                    else -> HrZonesRefusal.FAILED
                }
        }
    }
