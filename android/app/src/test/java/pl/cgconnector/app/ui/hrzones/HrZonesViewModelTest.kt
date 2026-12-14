package pl.cgconnector.app.ui.hrzones

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import pl.cgconnector.app.data.repository.HrZonesRepository
import pl.cgconnector.app.data.repository.Loaded
import pl.cgconnector.app.domain.HrZoneSet
import pl.cgconnector.app.domain.HrZonesProblem
import pl.cgconnector.app.domain.HrZonesRefusal
import pl.cgconnector.app.domain.HrZonesSnapshot
import pl.cgconnector.app.domain.LoadError
import pl.cgconnector.app.testing.MainDispatcherRule

private val DEFAULT = HrZoneSet("DEFAULT", "HR_MAX", 190, 50, 170, listOf(95, 114, 133, 152, 171))
private val RUNNING = HrZoneSet("RUNNING", "HR_MAX", 193, 50, 170, listOf(98, 117, 136, 155, 174))

private class FakeHrZonesRepository(
    var zones: List<HrZoneSet> = listOf(DEFAULT, RUNNING),
    var cached: Boolean = true,
) : HrZonesRepository {
    var loadResult: Loaded<HrZonesSnapshot>? = null
    var refusal: HrZonesRefusal? = null
    var mismatch = false
    var refreshCalls = 0
    val saved = mutableListOf<Triple<String, List<Int>, Int>>()

    private fun snapshot(list: List<HrZoneSet>) = Loaded.Ok(HrZonesSnapshot(list, null, refusal, mismatch = mismatch))

    override suspend fun load() = loadResult ?: snapshot(if (cached) zones else emptyList())

    override suspend fun refresh(): Loaded<HrZonesSnapshot> {
        refreshCalls++
        return snapshot(zones)
    }

    override suspend fun save(
        sport: String,
        floors: List<Int>,
        maxHr: Int,
    ): Loaded<HrZonesSnapshot> {
        saved += Triple(sport, floors, maxHr)
        if (refusal == null && !mismatch) {
            zones = zones.map { if (it.sport == sport) it.copy(floors = floors, maxHr = maxHr) else it }
        }
        return snapshot(zones)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class HrZonesViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `loads zones and fills the form with the first sport`() =
        runTest {
            val vm = HrZonesViewModel(FakeHrZonesRepository())
            val s = vm.uiState.value
            assertThat(s.isLoading).isFalse()
            assertThat(s.sport).isEqualTo("DEFAULT")
            assertThat(s.floors).containsExactly("95", "114", "133", "152", "171").inOrder()
            assertThat(s.maxHr).isEqualTo("190")
            assertThat(s.isChanged).isFalse()
            assertThat(s.upperBound(0)).isEqualTo(113)
            assertThat(s.upperBound(4)).isEqualTo(190)
        }

    @Test
    fun `empty copy fetches zones from Garmin`() =
        runTest {
            val repo = FakeHrZonesRepository(cached = false)
            val vm = HrZonesViewModel(repo)
            assertThat(repo.refreshCalls).isEqualTo(1)
            assertThat(vm.uiState.value.zones).hasSize(2)
        }

    @Test
    fun `edits and saves one sport`() =
        runTest {
            val repo = FakeHrZonesRepository()
            val vm = HrZonesViewModel(repo)
            vm.selectSport("RUNNING")
            vm.setFloor(2, "140")
            vm.setMaxHr("19a5")
            assertThat(vm.uiState.value.isChanged).isTrue()
            vm.save()
            assertThat(repo.saved).containsExactly(Triple("RUNNING", listOf(98, 117, 140, 155, 174), 195))
            val s = vm.uiState.value
            assertThat(s.message).isEqualTo(HrZonesMessage.Saved)
            assertThat(s.isChanged).isFalse()
            assertThat(s.selected?.floors?.get(2)).isEqualTo(140)
        }

    @Test
    fun `invalid values are not sent`() =
        runTest {
            val repo = FakeHrZonesRepository()
            val vm = HrZonesViewModel(repo)
            vm.setFloor(1, "90")
            vm.save()
            assertThat(vm.uiState.value.problem).isEqualTo(HrZonesProblem.NOT_RISING)
            vm.setFloor(1, "")
            vm.save()
            assertThat(vm.uiState.value.problem).isEqualTo(HrZonesProblem.EMPTY)
            assertThat(repo.saved).isEmpty()
        }

    @Test
    fun `refusal keeps the form for another try`() =
        runTest {
            val repo = FakeHrZonesRepository().apply { refusal = HrZonesRefusal.BUSY }
            val vm = HrZonesViewModel(repo)
            vm.setFloor(0, "100")
            vm.save()
            val s = vm.uiState.value
            assertThat(s.message).isEqualTo(HrZonesMessage.Refused(HrZonesRefusal.BUSY))
            assertThat(s.floors[0]).isEqualTo("100")
            assertThat(s.isChanged).isTrue()
        }

    @Test
    fun `mismatch shows what Garmin kept`() =
        runTest {
            val repo = FakeHrZonesRepository().apply { mismatch = true }
            val vm = HrZonesViewModel(repo)
            vm.setFloor(0, "100")
            vm.save()
            val s = vm.uiState.value
            assertThat(s.message).isEqualTo(HrZonesMessage.Mismatch)
            assertThat(s.floors[0]).isEqualTo("95")
        }

    @Test
    fun `reset restores Garmin values and load error offers retry`() =
        runTest {
            val repo = FakeHrZonesRepository()
            val vm = HrZonesViewModel(repo)
            vm.setFloor(0, "100")
            vm.reset()
            assertThat(vm.uiState.value.floors[0]).isEqualTo("95")

            repo.loadResult = Loaded.Failed(LoadError.OFFLINE)
            vm.load()
            assertThat(vm.uiState.value.error).isEqualTo(LoadError.OFFLINE)
        }
}
