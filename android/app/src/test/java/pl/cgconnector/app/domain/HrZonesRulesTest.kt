package pl.cgconnector.app.domain

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class HrZonesRulesTest {
    @Test
    fun `ranges end one below the next zone and zone 5 at max`() {
        assertThat(HrZonesRules.ranges(listOf(100, 120, 140, 160, 175), 195))
            .containsExactly(100..119, 120..139, 140..159, 160..174, 175..195)
            .inOrder()
    }

    @Test
    fun `valid zones pass`() {
        assertThat(HrZonesRules.validate(listOf(100, 120, 140, 160, 175), 195)).isNull()
    }

    @Test
    fun `problems match the server rules`() {
        assertThat(HrZonesRules.validate(listOf(100, null, 140, 160, 175), 195)).isEqualTo(HrZonesProblem.EMPTY)
        assertThat(HrZonesRules.validate(listOf(100, 120, 140, 160), 195)).isEqualTo(HrZonesProblem.EMPTY)
        assertThat(HrZonesRules.validate(listOf(100, 120, 140, 160, 175), null)).isEqualTo(HrZonesProblem.EMPTY)
        assertThat(HrZonesRules.validate(listOf(20, 120, 140, 160, 175), 195)).isEqualTo(HrZonesProblem.OUT_OF_RANGE)
        assertThat(HrZonesRules.validate(listOf(100, 120, 140, 160, 175), 260)).isEqualTo(HrZonesProblem.OUT_OF_RANGE)
        assertThat(HrZonesRules.validate(listOf(100, 120, 120, 160, 175), 195)).isEqualTo(HrZonesProblem.NOT_RISING)
        assertThat(HrZonesRules.validate(listOf(100, 120, 140, 160, 175), 170)).isEqualTo(HrZonesProblem.NOT_RISING)
    }
}
