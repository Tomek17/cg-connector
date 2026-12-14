package pl.cgconnector.app.domain

import java.time.OffsetDateTime

/**
 * Strefy tętna jednego sportu z Garmin Connect. [sport]: klucz Garmina, np. `DEFAULT` (wszystkie sporty),
 * `RUNNING`, `CYCLING`. [floors]: dolna granica stref 1–5 (bpm); strefa 5 kończy się na [maxHr].
 * [method]: `HR_MAX` | `HR_RESERVE` | `LACTATE_THRESHOLD` (jak Garmin liczy procenty).
 */
data class HrZoneSet(
    val sport: String,
    val method: String?,
    val maxHr: Int,
    val restingHr: Int?,
    val lthr: Int?,
    val floors: List<Int>,
) {
    /** Zakresy stref 1–5: od dolnej granicy do (następna granica − 1), strefa 5 do tętna maks. */
    val ranges: List<IntRange>
        get() = HrZonesRules.ranges(floors, maxHr)
}

/** Strefy wszystkich sportów i to, co serwer zgłosił przy ostatniej operacji. */
data class HrZonesSnapshot(
    val zones: List<HrZoneSet>,
    val fetchedAt: OffsetDateTime?,
    /** `null` = operacja się udała. */
    val refusal: HrZonesRefusal? = null,
    val retryAt: OffsetDateTime? = null,
    /** Garmin zapisał inne wartości niż wysłane; [zones] pokazuje stan z Garmina. */
    val mismatch: Boolean = false,
)

enum class HrZonesRefusal { NO_GARMIN, NEEDS_LOGIN, RATE_LIMITED, BUSY, UNKNOWN_SPORT, FAILED }

enum class HrZonesProblem { EMPTY, OUT_OF_RANGE, NOT_RISING }

object HrZonesRules {
    const val ZONES = 5
    const val MIN_BPM = 30
    const val MAX_BPM = 250

    fun ranges(
        floors: List<Int>,
        maxHr: Int,
    ): List<IntRange> = floors.mapIndexed { i, floor -> floor..(floors.getOrNull(i + 1)?.minus(1) ?: maxHr) }

    /** Te same zasady co na serwerze: liczby 30–250 bpm, każda strefa wyżej od poprzedniej, maks. powyżej strefy 5. */
    fun validate(
        floors: List<Int?>,
        maxHr: Int?,
    ): HrZonesProblem? {
        val values = floors + maxHr
        if (floors.size != ZONES || values.any { it == null }) return HrZonesProblem.EMPTY
        val numbers = values.filterNotNull()
        if (numbers.any { it !in MIN_BPM..MAX_BPM }) return HrZonesProblem.OUT_OF_RANGE
        if (numbers.zipWithNext().any { (a, b) -> a >= b }) return HrZonesProblem.NOT_RISING
        return null
    }
}
