package pl.cgconnector.app.data.remote

import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import pl.cgconnector.app.domain.HrZoneSet
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton

/** Strefy jednego sportu (schemat `ZoneSetOut`). */
@Serializable
data class HrZoneSetDto(
    val sport: String,
    val method: String? = null,
    @SerialName("max_hr") val maxHr: Int,
    @SerialName("resting_hr") val restingHr: Int? = null,
    val lthr: Int? = null,
    val floors: List<Int>,
)

/** `GET /api/v1/hr-zones`, `POST …/refresh`, `PUT …/{sport}` (schemat `HrZonesState`). */
@Serializable
data class HrZonesStateDto(
    val zones: List<HrZoneSetDto> = emptyList(),
    @SerialName("fetched_at") val fetchedAt: String? = null,
    val done: Boolean = true,
    /** `no_garmin` | `needs_login` | `rate_limited` | `busy` | `unknown_sport` | `failed` | null. */
    val reason: String? = null,
    @SerialName("retry_at") val retryAt: String? = null,
    val mismatch: Boolean = false,
)

/** Treść `PUT /api/v1/hr-zones/{sport}` (schemat `HrZonesBody`). */
@Serializable
data class HrZonesBodyDto(
    val floors: List<Int>,
    @SerialName("max_hr") val maxHr: Int,
)

fun HrZoneSetDto.toDomain() = HrZoneSet(sport, method, maxHr, restingHr, lthr, floors)

/** Strefy tętna trzyma Garmin; serwer ma kopię z ostatniej synchronizacji i zmienia je w Garmin Connect. */
interface HrZonesRemoteDataSource {
    suspend fun fetch(): HrZonesStateDto

    suspend fun refresh(): HrZonesStateDto

    suspend fun save(
        sport: String,
        body: HrZonesBodyDto,
    ): HrZonesStateDto
}

class ApiHrZonesRemoteDataSource
    @Inject
    constructor(
        private val apiProvider: CgApiProvider,
    ) : HrZonesRemoteDataSource {
        override suspend fun fetch() = api().hrZones()

        override suspend fun refresh() = api().refreshHrZones()

        override suspend fun save(
            sport: String,
            body: HrZonesBodyDto,
        ) = api().setHrZones(sport, body)

        private suspend fun api(): CgApi = apiProvider.get() ?: throw NotConfiguredException()
    }

/** Build z `USE_FAKE_API = true`: przykładowe strefy w pamięci. */
@Singleton
class FakeHrZonesRemoteDataSource
    @Inject
    constructor() : HrZonesRemoteDataSource {
        private var zones =
            listOf(
                HrZoneSetDto("DEFAULT", "HR_MAX", 190, 50, 170, listOf(95, 114, 133, 152, 171)),
                HrZoneSetDto("RUNNING", "HR_MAX", 193, 50, 170, listOf(98, 117, 136, 155, 174)),
            )

        private fun state() = HrZonesStateDto(zones, OffsetDateTime.now().toString())

        override suspend fun fetch(): HrZonesStateDto {
            delay(LATENCY_MS)
            return state()
        }

        override suspend fun refresh() = fetch()

        override suspend fun save(
            sport: String,
            body: HrZonesBodyDto,
        ): HrZonesStateDto {
            delay(LATENCY_MS)
            zones = zones.map { if (it.sport == sport) it.copy(floors = body.floors, maxHr = body.maxHr) else it }
            return state()
        }

        private companion object {
            const val LATENCY_MS = 300L
        }
    }
