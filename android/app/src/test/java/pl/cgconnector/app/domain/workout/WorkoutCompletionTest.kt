package pl.cgconnector.app.domain.workout

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.time.LocalDate

class WorkoutCompletionTest {
    @Test
    fun `reads the server answer`() {
        val completion =
            CompletionJson.decode(
                """
                {"status":"changed","activity_id":25225074373,"activity_date":"2026-11-28","duration_s":3221,
                "planned_duration_s":3600,"distance_m":8070.5,"pace_s_per_km":399,"avg_hr":151,"sets_done":null,
                "sets_planned":null,"nowe_pole":1,"targets":[
                {"kind":"pace","from":370,"to":410,"actual":362,"verdict":"faster","steps_planned":6,"steps_done":5,"pace_s_per_km":null},
                {"kind":"hr","from":136,"to":null,"actual":140,"verdict":"ok","steps_planned":1,"steps_done":1,"pace_s_per_km":400}]}
                """.trimIndent(),
            )!!

        assertThat(completion.status).isEqualTo(CompletionStatus.CHANGED)
        assertThat(completion.isDone).isTrue()
        assertThat(completion.activityId).isEqualTo(25225074373)
        assertThat(completion.activityDate).isEqualTo(LocalDate.of(2026, 11, 28))
        val (pace, hr) = completion.targets
        assertThat(pace.isPace).isTrue()
        assertThat(pace.difference).isEqualTo(-8)
        assertThat(hr.high).isNull()
        assertThat(hr.difference).isEqualTo(0)
    }

    @Test
    fun `missing, broken or unknown data is no completion`() {
        assertThat(CompletionJson.decode(null)).isNull()
        assertThat(CompletionJson.decode("{")).isNull()
        assertThat(CompletionJson.decode("""{"status":"cos_nowego"}""")).isNull()
        assertThat(CompletionJson.decode("""{"status":"missed"}""")?.isDone).isFalse()
    }
}
