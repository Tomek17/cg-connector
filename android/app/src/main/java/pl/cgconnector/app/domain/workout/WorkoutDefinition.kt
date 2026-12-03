package pl.cgconnector.app.domain.workout

import java.util.Locale

/**
 * Definicja treningu tworzona w kreatorze. Odpowiada „definicji w wersji 1” serwera
 * (`server/src/cg_server/workout_definition.py`, schematy `RunningDefinition` i `StrengthDefinition`
 * w `docs/api/openapi.json`). Do JSON zamienia ją [WorkoutJson], sprawdza [WorkoutValidator].
 */
sealed interface WorkoutDefinition {
    val name: String
    val sport: WorkoutSport
}

enum class WorkoutSport(
    val apiValue: String,
) {
    RUNNING("running"),
    STRENGTH("strength"),
    OTHER("other"),
    BOULDERING("bouldering"),
    CYCLING("cycling"),
    SWIMMING("swimming"),
    ;

    /** Trening z krokami (rozgrzewka, interwały, powtórzenia): bieg, rower, pływanie. */
    val hasSteps: Boolean get() = this == RUNNING || this == CYCLING || this == SWIMMING

    companion object {
        fun fromApi(value: String): WorkoutSport? = entries.firstOrNull { it.apiValue == value }
    }
}

/**
 * Trening z krokami: bieg, rower albo pływanie ([sport]). Dystans kroku zawsze w km (pływanie: 100 m =
 * 0,1 km; do JSON idzie jako `distance_m`). [poolM]: długość basenu (tylko pływanie, 25 albo 50 m).
 */
data class RunningWorkout(
    override val name: String,
    val items: List<RunItem>,
    override val sport: WorkoutSport = WorkoutSport.RUNNING,
    val poolM: Int = DEFAULT_POOL_M,
) : WorkoutDefinition {
    init {
        require(sport.hasSteps)
    }

    companion object {
        const val DEFAULT_POOL_M = 25
        val POOLS = listOf(25, 50)
    }
}

data class StrengthWorkout(
    override val name: String,
    val exercises: List<StrengthExercise>,
) : WorkoutDefinition {
    override val sport = WorkoutSport.STRENGTH
}

/**
 * Trening opisany tylko słowami: „Inne” albo bouldering. Garmin nie ma typu treningu dla wspinaczki,
 * więc oba trafiają do kalendarza jako trening „Inne” z jednym krokiem (do przycisku okrążenia albo na
 * [minutes]); [description] widać w treningu na zegarku.
 */
data class FreeformWorkout(
    override val name: String,
    override val sport: WorkoutSport,
    val description: String,
    val minutes: Int? = null,
) : WorkoutDefinition {
    init {
        require(sport == WorkoutSport.OTHER || sport == WorkoutSport.BOULDERING)
    }
}

/** Element treningu biegowego: pojedynczy krok albo blok powtórzeń (bez zagnieżdżania). */
sealed interface RunItem

enum class RunStepKind(
    val apiValue: String,
) {
    WARMUP("warmup"),
    INTERVAL("interval"),
    RECOVERY("recovery"),
    REST("rest"),
    COOLDOWN("cooldown"),
}

data class RunStep(
    val kind: RunStepKind,
    val end: StepEnd,
    val target: StepTarget? = null,
    /** Styl pływania (tylko pływanie); `null` = dowolny. */
    val stroke: Stroke? = null,
) : RunItem

/** Styl pływania; [apiValue] jak `stroke` w definicji serwera. */
enum class Stroke(
    val apiValue: String,
) {
    ANY("any"),
    FREE("free"),
    BACK("back"),
    BREAST("breast"),
    FLY("fly"),
}

data class RepeatBlock(
    val times: Int,
    val steps: List<RunStep>,
) : RunItem

/** Kiedy kończy się krok: dokładnie jeden warunek, jak na serwerze. */
sealed interface StepEnd {
    data class Time(
        val seconds: Int,
    ) : StepEnd

    data class Distance(
        val km: Double,
    ) : StepEnd

    /** Do naciśnięcia przycisku okrążenia na zegarku. */
    data object LapButton : StepEnd
}

sealed interface StepTarget {
    /** Zakres tempa w sekundach na km; kolejność końców nie ma znaczenia. */
    data class Pace(
        val fromSecPerKm: Int,
        val toSecPerKm: Int,
    ) : StepTarget

    /** Strefa tętna ustawiona na zegarku (1–5). */
    data class HrZone(
        val zone: Int,
    ) : StepTarget

    data class HrRange(
        val fromBpm: Int,
        val toBpm: Int,
    ) : StepTarget

    /** Moc w watach (rower). */
    data class Power(
        val fromW: Int,
        val toW: Int,
    ) : StepTarget

    /** Strefa mocy z Garmin Connect (1–7, wymaga ustawionego FTP). */
    data class PowerZone(
        val zone: Int,
    ) : StepTarget

    /** Kadencja w obr./min (rower). */
    data class Cadence(
        val fromRpm: Int,
        val toRpm: Int,
    ) : StepTarget
}

/**
 * Ćwiczenie siłowe. [name] musi być nazwą z katalogu ćwiczeń Garmina (serwer odrzuca nieznane
 * i podpowiada podobne). Dokładnie jedno z [reps] i [seconds].
 */
data class StrengthExercise(
    val name: String,
    val sets: Int,
    val reps: Int? = null,
    val seconds: Int? = null,
    val weightKg: Double? = null,
    val restSeconds: Int = DEFAULT_REST_SECONDS,
) {
    companion object {
        const val DEFAULT_REST_SECONDS = 60
    }
}

/** Tempo w formacie serwera `m:ss` (min/km). */
object Pace {
    private val PATTERN = Regex("""(\d{1,2}):([0-5]\d)""")

    /** `"4:30"` → 270; `null`, gdy format jest zły. Zakresu nie sprawdza (robi to [WorkoutValidator]). */
    fun parse(text: String): Int? {
        val match = PATTERN.matchEntire(text.trim()) ?: return null
        return match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
    }

    fun format(secondsPerKm: Int): String = String.format(Locale.ROOT, "%d:%02d", secondsPerKm / 60, secondsPerKm % 60)
}
