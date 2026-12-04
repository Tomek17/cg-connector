package pl.cgconnector.app.domain.workout

import java.time.LocalDate

/** Problem w definicji; [position] to numer kroku/ćwiczenia od 1 (dla kroków w powtórzeniu: numer bloku). */
data class WorkoutProblem(
    val code: Code,
    val position: Int? = null,
) {
    enum class Code {
        NAME_EMPTY,
        NAME_TOO_LONG,
        NO_STEPS,
        TOO_MANY_STEPS,
        DURATION_OUT_OF_RANGE,
        DISTANCE_OUT_OF_RANGE,
        PACE_OUT_OF_RANGE,
        HR_ZONE_OUT_OF_RANGE,
        HR_RANGE_INVALID,
        POWER_RANGE_INVALID,
        POWER_ZONE_OUT_OF_RANGE,
        CADENCE_RANGE_INVALID,
        TARGET_NOT_FOR_SPORT,
        SWIM_DISTANCE_INVALID,
        POOL_INVALID,
        REPEAT_TIMES_OUT_OF_RANGE,
        REPEAT_EMPTY,
        NO_EXERCISES,
        TOO_MANY_EXERCISES,
        EXERCISE_NAME_INVALID,
        SETS_OUT_OF_RANGE,
        REPS_OR_SECONDS,
        REPS_OUT_OF_RANGE,
        SECONDS_OUT_OF_RANGE,
        WEIGHT_OUT_OF_RANGE,
        REST_OUT_OF_RANGE,
        DESCRIPTION_EMPTY,
        DESCRIPTION_TOO_LONG,
        MINUTES_OUT_OF_RANGE,
        DATE_IN_PAST,
        DATE_TOO_FAR,
    }
}

/**
 * Te same limity co walidacja serwera (`workout_definition.py`, `workouts.py`), żeby błąd było widać
 * w kreatorze, a nie dopiero po wysyłce. Jedyne, czego aplikacja nie sprawdza, to obecność nazwy
 * ćwiczenia w katalogu Garmina: to robi serwer (błąd 422 trafia do kolejki jako „błąd”).
 */
object WorkoutValidator {
    const val MAX_NAME_LENGTH = 60
    const val MAX_STEPS = 50
    const val MAX_EXERCISES = 30
    const val MAX_DAYS_AHEAD = 365L
    const val MAX_DESCRIPTION = 500
    val MINUTES = 1..600
    private const val MAX_STEP_SECONDS = 6 * 3600
    private const val MAX_BIKE_STEP_SECONDS = 12 * 3600
    private const val MAX_SWIM_STEP_SECONDS = 4 * 3600
    private const val MAX_DISTANCE_KM = 100.0
    private const val MAX_BIKE_DISTANCE_KM = 500.0
    private const val MAX_SWIM_DISTANCE_M = 10_000
    private val WATTS = 1..2000
    private val POWER_ZONES = 1..7
    private val RPM = 20..200
    private val PACE_RANGE = 2 * 60..20 * 60
    private val HR_ZONES = 1..5
    private val BPM_RANGE = 30..250
    private val REPEAT_TIMES = 1..50
    private val SETS = 1..20
    private val REPS = 1..100
    private val EXERCISE_SECONDS = 1..3600
    private const val MAX_WEIGHT_KG = 500.0
    private val REST_SECONDS = 0..900
    private const val MAX_EXERCISE_NAME = 100

    fun validate(definition: WorkoutDefinition): List<WorkoutProblem> {
        val problems = mutableListOf<WorkoutProblem>()
        val name = definition.name.trim()
        if (name.isEmpty()) problems += WorkoutProblem(WorkoutProblem.Code.NAME_EMPTY)
        if (name.length > MAX_NAME_LENGTH) problems += WorkoutProblem(WorkoutProblem.Code.NAME_TOO_LONG)
        when (definition) {
            is RunningWorkout -> validateRunning(definition, problems)
            is StrengthWorkout -> validateStrength(definition, problems)
            is FreeformWorkout -> validateFreeform(definition, problems)
        }
        return problems
    }

    private fun validateFreeform(
        workout: FreeformWorkout,
        problems: MutableList<WorkoutProblem>,
    ) {
        val description = workout.description.trim()
        if (workout.sport == WorkoutSport.OTHER && description.isEmpty()) {
            problems += WorkoutProblem(WorkoutProblem.Code.DESCRIPTION_EMPTY)
        }
        if (description.length > MAX_DESCRIPTION) problems += WorkoutProblem(WorkoutProblem.Code.DESCRIPTION_TOO_LONG)
        if (workout.minutes != null && workout.minutes !in MINUTES) {
            problems += WorkoutProblem(WorkoutProblem.Code.MINUTES_OUT_OF_RANGE)
        }
    }

    /** Serwer przyjmuje daty od dziś do [MAX_DAYS_AHEAD] dni naprzód. */
    fun validateDate(
        date: LocalDate,
        today: LocalDate,
    ): WorkoutProblem? =
        when {
            date.isBefore(today) -> WorkoutProblem(WorkoutProblem.Code.DATE_IN_PAST)
            date.isAfter(today.plusDays(MAX_DAYS_AHEAD)) -> WorkoutProblem(WorkoutProblem.Code.DATE_TOO_FAR)
            else -> null
        }

    /** Kroki wykonywalne i bloki powtórzeń razem, jak `count_steps` na serwerze. */
    fun countSteps(items: List<RunItem>): Int = items.sumOf { if (it is RepeatBlock) 1 + it.steps.size else 1 }

    private fun validateRunning(
        workout: RunningWorkout,
        problems: MutableList<WorkoutProblem>,
    ) {
        if (workout.sport == WorkoutSport.SWIMMING && workout.poolM !in RunningWorkout.POOLS) {
            problems += WorkoutProblem(WorkoutProblem.Code.POOL_INVALID)
        }
        if (workout.items.isEmpty()) problems += WorkoutProblem(WorkoutProblem.Code.NO_STEPS)
        if (countSteps(workout.items) > MAX_STEPS) problems += WorkoutProblem(WorkoutProblem.Code.TOO_MANY_STEPS)
        workout.items.forEachIndexed { index, item ->
            val position = index + 1
            when (item) {
                is RunStep -> validateStep(workout, item, position, problems)
                is RepeatBlock -> {
                    if (item.times !in REPEAT_TIMES) {
                        problems += WorkoutProblem(WorkoutProblem.Code.REPEAT_TIMES_OUT_OF_RANGE, position)
                    }
                    if (item.steps.isEmpty()) problems += WorkoutProblem(WorkoutProblem.Code.REPEAT_EMPTY, position)
                    item.steps.forEach { validateStep(workout, it, position, problems) }
                }
            }
        }
    }

    private fun validateStep(
        workout: RunningWorkout,
        step: RunStep,
        position: Int,
        problems: MutableList<WorkoutProblem>,
    ) {
        val maxSeconds =
            when (workout.sport) {
                WorkoutSport.CYCLING -> MAX_BIKE_STEP_SECONDS
                WorkoutSport.SWIMMING -> MAX_SWIM_STEP_SECONDS
                else -> MAX_STEP_SECONDS
            }
        val endProblem =
            when (val end = step.end) {
                is StepEnd.Time -> WorkoutProblem.Code.DURATION_OUT_OF_RANGE.takeIf { end.seconds !in 1..maxSeconds }
                is StepEnd.Distance ->
                    when (workout.sport) {
                        WorkoutSport.SWIMMING -> {
                            val metres = Math.round(end.km * 1000).toInt()
                            WorkoutProblem.Code.SWIM_DISTANCE_INVALID.takeIf {
                                metres !in 1..MAX_SWIM_DISTANCE_M || metres % workout.poolM != 0
                            }
                        }
                        WorkoutSport.CYCLING ->
                            WorkoutProblem.Code.DISTANCE_OUT_OF_RANGE.takeIf { !(end.km > 0.0 && end.km <= MAX_BIKE_DISTANCE_KM) }
                        else -> WorkoutProblem.Code.DISTANCE_OUT_OF_RANGE.takeIf { !(end.km > 0.0 && end.km <= MAX_DISTANCE_KM) }
                    }
                StepEnd.LapButton -> null
            }
        val target = step.target
        val allowed =
            when (workout.sport) {
                WorkoutSport.SWIMMING -> target == null
                WorkoutSport.CYCLING -> target !is StepTarget.Pace
                else -> target == null || target is StepTarget.Pace || target is StepTarget.HrZone || target is StepTarget.HrRange
            }
        val targetProblem =
            when {
                !allowed -> WorkoutProblem.Code.TARGET_NOT_FOR_SPORT
                target == null -> null
                target is StepTarget.Pace ->
                    WorkoutProblem.Code.PACE_OUT_OF_RANGE.takeIf {
                        target.fromSecPerKm !in PACE_RANGE || target.toSecPerKm !in PACE_RANGE
                    }
                target is StepTarget.HrZone -> WorkoutProblem.Code.HR_ZONE_OUT_OF_RANGE.takeIf { target.zone !in HR_ZONES }
                target is StepTarget.HrRange ->
                    WorkoutProblem.Code.HR_RANGE_INVALID.takeIf {
                        target.fromBpm !in BPM_RANGE || target.toBpm !in BPM_RANGE || target.fromBpm >= target.toBpm
                    }
                target is StepTarget.Power ->
                    WorkoutProblem.Code.POWER_RANGE_INVALID.takeIf {
                        target.fromW !in WATTS || target.toW !in WATTS || target.fromW >= target.toW
                    }
                target is StepTarget.PowerZone ->
                    WorkoutProblem.Code.POWER_ZONE_OUT_OF_RANGE.takeIf { target.zone !in POWER_ZONES }
                target is StepTarget.Cadence ->
                    WorkoutProblem.Code.CADENCE_RANGE_INVALID.takeIf {
                        target.fromRpm !in RPM || target.toRpm !in RPM || target.fromRpm >= target.toRpm
                    }
                else -> null
            }
        listOfNotNull(endProblem, targetProblem).forEach { problems += WorkoutProblem(it, position) }
    }

    private fun validateStrength(
        workout: StrengthWorkout,
        problems: MutableList<WorkoutProblem>,
    ) {
        if (workout.exercises.isEmpty()) problems += WorkoutProblem(WorkoutProblem.Code.NO_EXERCISES)
        if (workout.exercises.size > MAX_EXERCISES) problems += WorkoutProblem(WorkoutProblem.Code.TOO_MANY_EXERCISES)
        workout.exercises.forEachIndexed { index, exercise ->
            val codes = mutableListOf<WorkoutProblem.Code>()
            if (exercise.name.isBlank() || exercise.name.length > MAX_EXERCISE_NAME) {
                codes += WorkoutProblem.Code.EXERCISE_NAME_INVALID
            }
            if (exercise.sets !in SETS) codes += WorkoutProblem.Code.SETS_OUT_OF_RANGE
            if ((exercise.reps == null) == (exercise.seconds == null)) codes += WorkoutProblem.Code.REPS_OR_SECONDS
            if (exercise.reps != null && exercise.reps !in REPS) codes += WorkoutProblem.Code.REPS_OUT_OF_RANGE
            if (exercise.seconds != null && exercise.seconds !in EXERCISE_SECONDS) {
                codes += WorkoutProblem.Code.SECONDS_OUT_OF_RANGE
            }
            if (exercise.weightKg != null && !(exercise.weightKg >= 0.0 && exercise.weightKg <= MAX_WEIGHT_KG)) {
                codes += WorkoutProblem.Code.WEIGHT_OUT_OF_RANGE
            }
            if (exercise.restSeconds !in REST_SECONDS) codes += WorkoutProblem.Code.REST_OUT_OF_RANGE
            codes.forEach { problems += WorkoutProblem(it, index + 1) }
        }
    }
}
