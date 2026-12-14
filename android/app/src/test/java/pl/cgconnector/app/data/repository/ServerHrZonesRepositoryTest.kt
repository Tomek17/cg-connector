package pl.cgconnector.app.data.repository

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Test
import pl.cgconnector.app.data.remote.HrZonesBodyDto
import pl.cgconnector.app.data.remote.HrZonesRemoteDataSource
import pl.cgconnector.app.data.remote.HrZonesStateDto
import pl.cgconnector.app.domain.HrZonesRefusal
import pl.cgconnector.app.domain.LoadError
import java.io.IOException

class ServerHrZonesRepositoryTest {
    private val json =
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

    /** Odpowiedź serwera jak w `docs/api/README.md` (strefy tętna). */
    private val answer =
        """
        {"zones":[{"sport":"DEFAULT","method":"HR_MAX","max_hr":190,"resting_hr":50,"lthr":null,
        "floors":[95,114,133,152,171]},{"sport":"BAD","method":null,"max_hr":190,"resting_hr":null,
        "lthr":null,"floors":[95]}],"fetched_at":"2026-12-14T17:00:05+01:00","done":false,
        "reason":"rate_limited","retry_at":"2026-12-15T17:00:00+01:00","mismatch":false}
        """.trimIndent()

    private class Remote(
        val state: HrZonesStateDto,
        val error: Exception? = null,
    ) : HrZonesRemoteDataSource {
        var saved: Pair<String, HrZonesBodyDto>? = null

        override suspend fun fetch(): HrZonesStateDto = error?.let { throw it } ?: state

        override suspend fun refresh() = fetch()

        override suspend fun save(
            sport: String,
            body: HrZonesBodyDto,
        ): HrZonesStateDto {
            saved = sport to body
            return fetch()
        }
    }

    @Test
    fun `maps the server answer and skips incomplete sets`() =
        runTest {
            val remote = Remote(json.decodeFromString(HrZonesStateDto.serializer(), answer))
            val result = ServerHrZonesRepository(remote).save("DEFAULT", listOf(1, 2, 3, 4, 5), 190)
            val snapshot = (result as Loaded.Ok).value
            assertThat(snapshot.zones.map { it.sport }).containsExactly("DEFAULT")
            assertThat(snapshot.zones.first().ranges.last()).isEqualTo(171..190)
            assertThat(snapshot.refusal).isEqualTo(HrZonesRefusal.RATE_LIMITED)
            assertThat(snapshot.retryAt?.hour).isEqualTo(17)
            assertThat(snapshot.fetchedAt).isNotNull()
            assertThat(remote.saved?.second?.maxHr).isEqualTo(190)
        }

    @Test
    fun `network error is a load error`() =
        runTest {
            val result = ServerHrZonesRepository(Remote(HrZonesStateDto(), IOException("offline"))).load()
            assertThat((result as Loaded.Failed).error).isEqualTo(LoadError.OFFLINE)
        }
}
