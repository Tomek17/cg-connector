package pl.cgconnector.app.domain.workout

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Test

/** Oczekiwany JSON to przykłady z docstringu `server/src/cg_server/workout_definition.py`. */
class WorkoutJsonTest {
    private fun parse(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun running_matchesServerFormat() {
        val workout =
            RunningWorkout(
                name = " 5x1km ",
                items =
                    listOf(
                        RunStep(RunStepKind.WARMUP, StepEnd.Time(600)),
                        RepeatBlock(
                            times = 5,
                            steps =
                                listOf(
                                    RunStep(RunStepKind.INTERVAL, StepEnd.Distance(1.0), StepTarget.Pace(270, 255)),
                                    RunStep(RunStepKind.RECOVERY, StepEnd.Time(90), StepTarget.HrZone(2)),
                                ),
                        ),
                        RunStep(RunStepKind.COOLDOWN, StepEnd.LapButton, StepTarget.HrRange(120, 140)),
                    ),
            )

        assertThat(WorkoutJson.encode(workout)).isEqualTo(
            parse(
                """
                {"version": 1, "sport": "running", "name": "5x1km", "steps": [
                  {"type": "warmup", "seconds": 600},
                  {"type": "repeat", "times": 5, "steps": [
                    {"type": "interval", "distance_km": 1.0, "target": {"type": "pace", "from": "4:30", "to": "4:15"}},
                    {"type": "recovery", "seconds": 90, "target": {"type": "hr_zone", "zone": 2}}]},
                  {"type": "cooldown", "lap_button": true, "target": {"type": "hr_range", "from": 120, "to": 140}}]}
                """,
            ),
        )
    }

    @Test
    fun strength_matchesServerFormat() {
        val workout =
            StrengthWorkout(
                name = "Siła A",
                exercises =
                    listOf(
                        StrengthExercise("Barbell Back Squat", sets = 3, reps = 5, weightKg = 80.0, restSeconds = 120),
                        StrengthExercise("Plank", sets = 3, seconds = 45),
                    ),
            )

        assertThat(WorkoutJson.encode(workout)).isEqualTo(
            parse(
                """
                {"version": 1, "sport": "strength", "name": "Siła A", "exercises": [
                  {"exercise": "Barbell Back Squat", "sets": 3, "reps": 5, "weight_kg": 80.0, "rest_seconds": 120},
                  {"exercise": "Plank", "sets": 3, "seconds": 45, "rest_seconds": 60}]}
                """,
            ),
        )
    }

    @Test
    fun pace_parseAndFormat() {
        assertThat(Pace.parse("4:30")).isEqualTo(270)
        assertThat(Pace.parse(" 12:05 ")).isEqualTo(725)
        assertThat(Pace.parse("4:60")).isNull()
        assertThat(Pace.parse("430")).isNull()
        assertThat(Pace.format(305)).isEqualTo("5:05")
    }

    @Test
    fun swimming_matchesServerFormat_andRoundTrips() {
        val workout =
            RunningWorkout(
                name = "10x100",
                items =
                    listOf(
                        RunStep(RunStepKind.WARMUP, StepEnd.Distance(0.4), stroke = Stroke.ANY),
                        RepeatBlock(
                            10,
                            listOf(
                                RunStep(RunStepKind.INTERVAL, StepEnd.Distance(0.1), stroke = Stroke.FREE),
                                RunStep(RunStepKind.REST, StepEnd.Time(20), stroke = Stroke.FREE),
                            ),
                        ),
                        RunStep(RunStepKind.COOLDOWN, StepEnd.LapButton),
                    ),
                sport = WorkoutSport.SWIMMING,
                poolM = 50,
            )

        val json = WorkoutJson.encode(workout)
        assertThat(json).isEqualTo(
            parse(
                """
                {"version": 1, "sport": "swimming", "name": "10x100", "pool_m": 50, "steps": [
                  {"type": "warmup", "distance_m": 400, "stroke": "any"},
                  {"type": "repeat", "times": 10, "steps": [
                    {"type": "interval", "distance_m": 100, "stroke": "free"},
                    {"type": "rest", "seconds": 20}]},
                  {"type": "cooldown", "lap_button": true}]}
                """,
            ),
        )
        val decoded = WorkoutJson.decode(json) as RunningWorkout
        assertThat(decoded.sport).isEqualTo(WorkoutSport.SWIMMING)
        assertThat(decoded.poolM).isEqualTo(50)
        assertThat(WorkoutJson.encode(decoded)).isEqualTo(json)
    }

    @Test
    fun cycling_matchesServerFormat_andRoundTrips() {
        val workout =
            RunningWorkout(
                name = "3x10",
                items =
                    listOf(
                        RunStep(RunStepKind.WARMUP, StepEnd.Time(900), StepTarget.PowerZone(2)),
                        RepeatBlock(
                            3,
                            listOf(
                                RunStep(RunStepKind.INTERVAL, StepEnd.Time(600), StepTarget.Power(220, 250)),
                                RunStep(RunStepKind.RECOVERY, StepEnd.Distance(2.5), StepTarget.Cadence(85, 95)),
                            ),
                        ),
                    ),
                sport = WorkoutSport.CYCLING,
            )

        val json = WorkoutJson.encode(workout)
        assertThat(json).isEqualTo(
            parse(
                """
                {"version": 1, "sport": "cycling", "name": "3x10", "steps": [
                  {"type": "warmup", "seconds": 900, "target": {"type": "power_zone", "zone": 2}},
                  {"type": "repeat", "times": 3, "steps": [
                    {"type": "interval", "seconds": 600, "target": {"type": "power", "from": 220, "to": 250}},
                    {"type": "recovery", "distance_km": 2.5, "target": {"type": "cadence", "from": 85, "to": 95}}]}]}
                """,
            ),
        )
        assertThat(WorkoutJson.decode(json)).isEqualTo(workout)
    }
}
