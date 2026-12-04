package pl.cgconnector.app.ui.workout

import pl.cgconnector.app.domain.workout.Pace
import pl.cgconnector.app.domain.workout.RepeatBlock
import pl.cgconnector.app.domain.workout.RunItem
import pl.cgconnector.app.domain.workout.RunStep
import pl.cgconnector.app.domain.workout.RunStepKind
import pl.cgconnector.app.domain.workout.RunningWorkout
import pl.cgconnector.app.domain.workout.StepEnd
import pl.cgconnector.app.domain.workout.StepTarget
import pl.cgconnector.app.domain.workout.Stroke
import pl.cgconnector.app.domain.workout.WorkoutSport
import java.util.Locale

enum class EndType { TIME, DISTANCE, LAP }

enum class TargetType { NONE, PACE, HR_ZONE, HR_RANGE, POWER, POWER_ZONE, CADENCE }

/** Cele do wyboru w kreatorze dla dyscypliny (pływanie: bez celów, tylko styl). */
fun targetTypesFor(sport: WorkoutSport): List<TargetType> =
    when (sport) {
        WorkoutSport.CYCLING ->
            listOf(TargetType.NONE, TargetType.POWER, TargetType.POWER_ZONE, TargetType.HR_ZONE, TargetType.HR_RANGE, TargetType.CADENCE)
        WorkoutSport.SWIMMING -> listOf(TargetType.NONE)
        else -> listOf(TargetType.NONE, TargetType.PACE, TargetType.HR_ZONE, TargetType.HR_RANGE)
    }

/** Krok w edycji: pola tekstowe tak, jak wpisał je użytkownik; zamiana na model w [toDefinition]. */
data class StepForm(
    val key: Long,
    val kind: RunStepKind,
    val endType: EndType = EndType.TIME,
    /** `mm:ss` albo same minuty. */
    val duration: String = "",
    val distanceKm: String = "",
    /** Dystans w metrach (tylko pływanie). */
    val distanceM: String = "",
    /** Styl pływania (tylko pływanie). */
    val stroke: Stroke = Stroke.ANY,
    val targetType: TargetType = TargetType.NONE,
    val paceFrom: String = "",
    val paceTo: String = "",
    val hrZone: Int = 2,
    val hrFrom: String = "",
    val hrTo: String = "",
    val powerFrom: String = "",
    val powerTo: String = "",
    val powerZone: Int = 2,
    val cadenceFrom: String = "",
    val cadenceTo: String = "",
)

/** Pojedynczy krok ([repeatTimes] == null) albo blok powtórzeń. */
data class BlockForm(
    val key: Long,
    val steps: List<StepForm>,
    val repeatTimes: String? = null,
)

object RunningForm {
    private val DURATION = Regex("""(\d{1,3})(?::([0-5]\d))?""")

    /**
     * Szablon na start. Bieg: rozgrzewka, 5× (1 km + 2 min truchtu), schłodzenie. Rower: 15 min,
     * 3× (10 min + 5 min), 10 min. Pływanie: 200 m, 8× (100 m + 20 s przerwy), 100 m.
     */
    fun template(
        nextKey: () -> Long,
        sport: WorkoutSport = WorkoutSport.RUNNING,
    ): List<BlockForm> =
        when (sport) {
            WorkoutSport.SWIMMING ->
                listOf(
                    BlockForm(nextKey(), listOf(swimStep(nextKey(), RunStepKind.WARMUP, "200"))),
                    interval(nextKey, sport),
                    BlockForm(nextKey(), listOf(swimStep(nextKey(), RunStepKind.COOLDOWN, "100"))),
                )
            WorkoutSport.CYCLING ->
                listOf(
                    BlockForm(nextKey(), listOf(StepForm(nextKey(), RunStepKind.WARMUP, duration = "15:00"))),
                    interval(nextKey, sport),
                    BlockForm(nextKey(), listOf(StepForm(nextKey(), RunStepKind.COOLDOWN, duration = "10:00"))),
                )
            else ->
                listOf(
                    BlockForm(nextKey(), listOf(StepForm(nextKey(), RunStepKind.WARMUP, duration = "10:00"))),
                    interval(nextKey, sport),
                    BlockForm(nextKey(), listOf(StepForm(nextKey(), RunStepKind.COOLDOWN, duration = "10:00"))),
                )
        }

    /** Nowy pojedynczy krok w kreatorze: pływanie na dystans (100 m), reszta na czas (5 min). */
    fun step(
        key: Long,
        kind: RunStepKind,
        sport: WorkoutSport,
    ): StepForm =
        when {
            sport == WorkoutSport.SWIMMING && kind == RunStepKind.REST -> StepForm(key, kind, duration = "0:30")
            sport == WorkoutSport.SWIMMING -> swimStep(key, kind, "100")
            else -> StepForm(key, kind, duration = "5:00")
        }

    private fun swimStep(
        key: Long,
        kind: RunStepKind,
        metres: String,
    ) = StepForm(key, kind, endType = EndType.DISTANCE, distanceM = metres)

    fun interval(
        nextKey: () -> Long,
        sport: WorkoutSport = WorkoutSport.RUNNING,
    ): BlockForm =
        when (sport) {
            WorkoutSport.SWIMMING ->
                BlockForm(
                    key = nextKey(),
                    repeatTimes = "8",
                    steps =
                        listOf(
                            StepForm(nextKey(), RunStepKind.INTERVAL, endType = EndType.DISTANCE, distanceM = "100", stroke = Stroke.FREE),
                            StepForm(nextKey(), RunStepKind.REST, duration = "0:20"),
                        ),
                )
            WorkoutSport.CYCLING ->
                BlockForm(
                    key = nextKey(),
                    repeatTimes = "3",
                    steps =
                        listOf(
                            StepForm(nextKey(), RunStepKind.INTERVAL, duration = "10:00"),
                            StepForm(nextKey(), RunStepKind.RECOVERY, duration = "5:00"),
                        ),
                )
            else ->
                BlockForm(
                    key = nextKey(),
                    repeatTimes = "5",
                    steps =
                        listOf(
                            StepForm(nextKey(), RunStepKind.INTERVAL, endType = EndType.DISTANCE, distanceKm = "1"),
                            StepForm(nextKey(), RunStepKind.RECOVERY, duration = "2:00"),
                        ),
                )
        }

    /**
     * Niepoprawny tekst daje wartość spoza zakresu (0), więc błąd zgłasza `WorkoutValidator`
     * z numerem kroku, a nie osobna ścieżka walidacji.
     */
    fun toDefinition(
        name: String,
        blocks: List<BlockForm>,
        sport: WorkoutSport = WorkoutSport.RUNNING,
        poolM: Int = RunningWorkout.DEFAULT_POOL_M,
    ): RunningWorkout =
        RunningWorkout(
            name = name,
            items =
                blocks.map<BlockForm, RunItem> { block ->
                    val times = block.repeatTimes
                    if (times == null) {
                        toStep(block.steps.first(), sport)
                    } else {
                        RepeatBlock(times.trim().toIntOrNull() ?: 0, block.steps.map { toStep(it, sport) })
                    }
                },
            sport = sport,
            poolM = poolM,
        )

    /** Definicja (szablon albo kopia z Planu) → bloki formularza do dalszej edycji. */
    fun fromDefinition(
        workout: RunningWorkout,
        nextKey: () -> Long,
    ): List<BlockForm> =
        workout.items.map { item ->
            when (item) {
                is RunStep -> BlockForm(nextKey(), listOf(stepForm(item, workout.sport, nextKey)))
                is RepeatBlock ->
                    BlockForm(nextKey(), item.steps.map { stepForm(it, workout.sport, nextKey) }, repeatTimes = item.times.toString())
            }
        }

    private fun stepForm(
        step: RunStep,
        sport: WorkoutSport,
        nextKey: () -> Long,
    ): StepForm {
        val base = StepForm(nextKey(), step.kind, stroke = step.stroke ?: Stroke.ANY)
        val withEnd =
            when (val end = step.end) {
                is StepEnd.Time -> base.copy(endType = EndType.TIME, duration = formatDuration(end.seconds))
                is StepEnd.Distance ->
                    if (sport == WorkoutSport.SWIMMING) {
                        base.copy(endType = EndType.DISTANCE, distanceM = Math.round(end.km * 1000).toString())
                    } else {
                        base.copy(endType = EndType.DISTANCE, distanceKm = formatKm(end.km))
                    }
                StepEnd.LapButton -> base.copy(endType = EndType.LAP)
            }
        return when (val target = step.target) {
            null -> withEnd
            is StepTarget.Pace ->
                withEnd.copy(targetType = TargetType.PACE, paceFrom = Pace.format(target.fromSecPerKm), paceTo = Pace.format(target.toSecPerKm))
            is StepTarget.HrZone -> withEnd.copy(targetType = TargetType.HR_ZONE, hrZone = target.zone)
            is StepTarget.HrRange ->
                withEnd.copy(targetType = TargetType.HR_RANGE, hrFrom = target.fromBpm.toString(), hrTo = target.toBpm.toString())
            is StepTarget.Power ->
                withEnd.copy(targetType = TargetType.POWER, powerFrom = target.fromW.toString(), powerTo = target.toW.toString())
            is StepTarget.PowerZone -> withEnd.copy(targetType = TargetType.POWER_ZONE, powerZone = target.zone)
            is StepTarget.Cadence ->
                withEnd.copy(targetType = TargetType.CADENCE, cadenceFrom = target.fromRpm.toString(), cadenceTo = target.toRpm.toString())
        }
    }

    /** 330 → `5:30`, jak wpisuje użytkownik (minuty:sekundy). */
    fun formatDuration(seconds: Int): String = String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)

    /** 0.4 → `0,4`, 15.0 → `15`. */
    fun formatKm(km: Double): String =
        if (km % 1.0 == 0.0) km.toLong().toString() else km.toString().trimEnd('0').replace('.', ',')

    fun parseDuration(text: String): Int? {
        val match = DURATION.matchEntire(text.trim()) ?: return null
        return match.groupValues[1].toInt() * 60 + (match.groupValues[2].toIntOrNull() ?: 0)
    }

    fun parseDecimal(text: String): Double? = text.trim().replace(',', '.').toDoubleOrNull()

    private fun toStep(
        form: StepForm,
        sport: WorkoutSport,
    ): RunStep {
        val swim = sport == WorkoutSport.SWIMMING
        return RunStep(
            kind = form.kind,
            end =
                when (form.endType) {
                    EndType.TIME -> StepEnd.Time(parseDuration(form.duration) ?: 0)
                    EndType.DISTANCE ->
                        if (swim) {
                            StepEnd.Distance((form.distanceM.trim().toIntOrNull() ?: 0) / 1000.0)
                        } else {
                            StepEnd.Distance(parseDecimal(form.distanceKm) ?: 0.0)
                        }
                    EndType.LAP -> StepEnd.LapButton
                },
            stroke = form.stroke.takeIf { swim && form.kind != RunStepKind.REST },
            target =
                when (form.targetType.takeIf { !swim && it in targetTypesFor(sport) } ?: TargetType.NONE) {
                    TargetType.NONE -> null
                    TargetType.PACE -> StepTarget.Pace(Pace.parse(form.paceFrom) ?: 0, Pace.parse(form.paceTo) ?: 0)
                    TargetType.HR_ZONE -> StepTarget.HrZone(form.hrZone)
                    TargetType.HR_RANGE ->
                        StepTarget.HrRange(form.hrFrom.trim().toIntOrNull() ?: 0, form.hrTo.trim().toIntOrNull() ?: 0)
                    TargetType.POWER ->
                        StepTarget.Power(form.powerFrom.trim().toIntOrNull() ?: 0, form.powerTo.trim().toIntOrNull() ?: 0)
                    TargetType.POWER_ZONE -> StepTarget.PowerZone(form.powerZone)
                    TargetType.CADENCE ->
                        StepTarget.Cadence(form.cadenceFrom.trim().toIntOrNull() ?: 0, form.cadenceTo.trim().toIntOrNull() ?: 0)
                },
        )
    }
}
