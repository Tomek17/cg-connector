package pl.cgconnector.app.ui.workout

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import pl.cgconnector.app.domain.workout.RepeatBlock
import pl.cgconnector.app.domain.workout.RunStep
import pl.cgconnector.app.domain.workout.RunStepKind
import pl.cgconnector.app.domain.workout.StepEnd
import pl.cgconnector.app.domain.workout.StepTarget
import pl.cgconnector.app.domain.workout.Stroke
import pl.cgconnector.app.domain.workout.WorkoutJson
import pl.cgconnector.app.domain.workout.WorkoutSport
import pl.cgconnector.app.domain.workout.WorkoutProblem
import pl.cgconnector.app.domain.workout.WorkoutValidator

class RunningFormTest {
    private var key = 0L
    private val nextKey = { ++key }

    @Test
    fun template_isValidWorkout() {
        val definition = RunningForm.toDefinition("Interwały", RunningForm.template(nextKey))

        assertThat(WorkoutValidator.validate(definition)).isEmpty()
        assertThat(definition.items).hasSize(3)
        val repeat = definition.items[1] as RepeatBlock
        assertThat(repeat.times).isEqualTo(5)
        assertThat(repeat.steps[0].end).isEqualTo(StepEnd.Distance(1.0))
        assertThat(repeat.steps[1].end).isEqualTo(StepEnd.Time(120))
    }

    @Test
    fun fieldsAreParsedIncludingPolishDecimalComma() {
        val step =
            StepForm(
                key = 1,
                kind = RunStepKind.INTERVAL,
                endType = EndType.DISTANCE,
                distanceKm = "1,5",
                targetType = TargetType.PACE,
                paceFrom = "4:30",
                paceTo = "4:15",
            )
        val definition = RunningForm.toDefinition("Bieg", listOf(BlockForm(2, listOf(step))))

        assertThat(definition.items.single())
            .isEqualTo(RunStep(RunStepKind.INTERVAL, StepEnd.Distance(1.5), StepTarget.Pace(270, 255)))
        assertThat(RunningForm.parseDuration("45")).isEqualTo(2700)
        assertThat(RunningForm.parseDuration("1:30")).isEqualTo(90)
        assertThat(RunningForm.parseDuration("1:3")).isNull()
    }

    @Test
    fun invalidTextBecomesValidatorProblemWithStepNumber() {
        val blocks =
            listOf(
                BlockForm(1, listOf(StepForm(2, RunStepKind.WARMUP, duration = "10:00"))),
                BlockForm(3, listOf(StepForm(4, RunStepKind.INTERVAL, duration = "abc", targetType = TargetType.HR_RANGE))),
            )

        val problems = WorkoutValidator.validate(RunningForm.toDefinition("Bieg", blocks))

        assertThat(problems)
            .containsExactly(
                WorkoutProblem(WorkoutProblem.Code.DURATION_OUT_OF_RANGE, 2),
                WorkoutProblem(WorkoutProblem.Code.HR_RANGE_INVALID, 2),
            )
    }

    @Test
    fun swimAndBikeTemplates_areValid_andSurviveFormRoundTrip() {
        for (sport in listOf(WorkoutSport.SWIMMING, WorkoutSport.CYCLING)) {
            val definition = RunningForm.toDefinition("Trening", RunningForm.template(nextKey, sport), sport, 50)
            assertThat(WorkoutValidator.validate(definition)).isEmpty()
            assertThat(definition.sport).isEqualTo(sport)
            val again = RunningForm.toDefinition("Trening", RunningForm.fromDefinition(definition, nextKey), sport, 50)
            assertThat(again).isEqualTo(definition)
        }
    }

    @Test
    fun swimStep_usesMetresAndStroke_ignoresTargetsAndRestStroke() {
        val blocks =
            listOf(
                BlockForm(
                    1,
                    listOf(
                        StepForm(2, RunStepKind.INTERVAL, endType = EndType.DISTANCE, distanceM = "100", stroke = Stroke.BREAST),
                        StepForm(3, RunStepKind.REST, duration = "0:20", stroke = Stroke.FLY, targetType = TargetType.HR_ZONE),
                    ),
                    repeatTimes = "4",
                ),
            )

        val definition = RunningForm.toDefinition("Basen", blocks, WorkoutSport.SWIMMING)
        val json = WorkoutJson.encode(definition)

        val repeat = definition.items.single() as RepeatBlock
        assertThat(repeat.steps[0]).isEqualTo(RunStep(RunStepKind.INTERVAL, StepEnd.Distance(0.1), stroke = Stroke.BREAST))
        assertThat(repeat.steps[1]).isEqualTo(RunStep(RunStepKind.REST, StepEnd.Time(20)))
        assertThat(json.toString()).contains("\"distance_m\":100")
        assertThat(json.toString()).contains("\"pool_m\":25")
    }

    @Test
    fun bikeStep_powerTarget() {
        val step = StepForm(1, RunStepKind.INTERVAL, duration = "10:00", targetType = TargetType.POWER, powerFrom = "220", powerTo = "250")
        val definition = RunningForm.toDefinition("Rower", listOf(BlockForm(2, listOf(step))), WorkoutSport.CYCLING)

        assertThat(definition.items.single()).isEqualTo(RunStep(RunStepKind.INTERVAL, StepEnd.Time(600), StepTarget.Power(220, 250)))
        assertThat(targetTypesFor(WorkoutSport.CYCLING)).doesNotContain(TargetType.PACE)
        assertThat(targetTypesFor(WorkoutSport.SWIMMING)).containsExactly(TargetType.NONE)
    }
}
