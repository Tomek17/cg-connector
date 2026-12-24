package pl.cgconnector.app.domain.workout

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.LocalDate

/** Co wyszło z zaplanowanego treningu (`CompletionOut.status`); ocenia to serwer. */
enum class CompletionStatus(
    val apiValue: String,
) {
    DONE("done"),

    /** Zrobiony, ale wyraźnie krótszy albo dłuższy niż plan. */
    CHANGED("changed"),

    /** Niezrobiony; ten sam trening zaplanowano ponownie kilka dni później. */
    MOVED("moved"),
    MISSED("missed"),

    /** Dzień minął, ale serwer nie pobrał jeszcze późniejszych danych z Garmina. */
    WAITING("waiting"),
}

/** Etapy z tym samym celem. Tempo w s/km ([low] = najszybsze), tętno w bpm. */
data class TargetResult(
    val isPace: Boolean,
    val low: Int?,
    val high: Int?,
    val actual: Int,
    /** `false`: poza celem mimo tolerancji serwera. */
    val onTarget: Boolean,
    val stepsPlanned: Int,
    val stepsDone: Int,
    /** Tempo tych samych etapów, gdy celem było tętno. */
    val paceSecPerKm: Int?,
) {
    /** O ile poniżej (ujemne: szybciej / niższe tętno) albo powyżej celu; 0 = zgodnie z planem. */
    val difference: Int
        get() =
            when {
                onTarget -> 0
                low != null && actual < low -> actual - low
                high != null && actual > high -> actual - high
                else -> 0
            }
}

/** Plan kontra wykonanie jednego wpisu Planu. */
data class WorkoutCompletion(
    val status: CompletionStatus,
    val activityId: Long? = null,
    val activityDate: LocalDate? = null,
    val durationSec: Long? = null,
    val plannedDurationSec: Long? = null,
    val distanceM: Double? = null,
    val paceSecPerKm: Int? = null,
    val avgHr: Int? = null,
    val setsDone: Int? = null,
    val setsPlanned: Int? = null,
    val targets: List<TargetResult> = emptyList(),
) {
    /** Trening się odbył (zgodnie z planem albo zmieniony). */
    val isDone: Boolean get() = status == CompletionStatus.DONE || status == CompletionStatus.CHANGED
}

/** Odczyt pola `completion` z `GET /scheduled` (zapisanego w Room bez zmian). */
object CompletionJson {
    private val json = Json { ignoreUnknownKeys = true }

    /** `null`, gdy brak danych, są uszkodzone albo mają status z nowszego serwera. */
    fun decode(text: String?): WorkoutCompletion? {
        if (text == null) return null
        return runCatching { json.decodeFromString<CompletionDto>(text).toDomain() }.getOrNull()
    }

    private fun CompletionDto.toDomain(): WorkoutCompletion? {
        val known = CompletionStatus.entries.firstOrNull { it.apiValue == status } ?: return null
        return WorkoutCompletion(
            status = known,
            activityId = activityId,
            activityDate = activityDate?.let(LocalDate::parse),
            durationSec = durationSec,
            plannedDurationSec = plannedDurationSec,
            distanceM = distanceM,
            paceSecPerKm = paceSecPerKm,
            avgHr = avgHr,
            setsDone = setsDone,
            setsPlanned = setsPlanned,
            targets =
                targets.map {
                    TargetResult(
                        isPace = it.kind == "pace",
                        low = it.from,
                        high = it.to,
                        actual = it.actual,
                        onTarget = it.verdict == "ok",
                        stepsPlanned = it.stepsPlanned,
                        stepsDone = it.stepsDone,
                        paceSecPerKm = it.paceSecPerKm,
                    )
                },
        )
    }

    @Serializable
    private data class CompletionDto(
        val status: String,
        @SerialName("activity_id") val activityId: Long? = null,
        @SerialName("activity_date") val activityDate: String? = null,
        @SerialName("duration_s") val durationSec: Long? = null,
        @SerialName("planned_duration_s") val plannedDurationSec: Long? = null,
        @SerialName("distance_m") val distanceM: Double? = null,
        @SerialName("pace_s_per_km") val paceSecPerKm: Int? = null,
        @SerialName("avg_hr") val avgHr: Int? = null,
        @SerialName("sets_done") val setsDone: Int? = null,
        @SerialName("sets_planned") val setsPlanned: Int? = null,
        val targets: List<TargetDto> = emptyList(),
    )

    @Serializable
    private data class TargetDto(
        val kind: String,
        val from: Int? = null,
        val to: Int? = null,
        val actual: Int,
        val verdict: String,
        @SerialName("steps_planned") val stepsPlanned: Int = 1,
        @SerialName("steps_done") val stepsDone: Int = 1,
        @SerialName("pace_s_per_km") val paceSecPerKm: Int? = null,
    )
}
