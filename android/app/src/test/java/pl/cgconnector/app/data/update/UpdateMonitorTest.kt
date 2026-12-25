package pl.cgconnector.app.data.update

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

@RunWith(AndroidJUnit4::class)
class UpdateMonitorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = MutableClock(Instant.parse("2026-12-25T08:00:00Z"))
    private val checker = FakeChecker()
    private val notifier = FakeNotifier()
    private val monitor by lazy {
        UpdateMonitor(
            checker,
            notifier,
            PreferenceDataStoreFactory.create { File(tmp.newFolder(), "settings.preferences_pb") },
            clock,
        )
    }

    @Test
    fun outdatedAppNotifiesOnceThenRemindsAfterThreeDays() =
        runTest {
            checker.result = available("0.25.0")

            monitor.checkAndNotify()
            clock.advance(Duration.ofHours(12))
            monitor.checkAndNotify()
            assertThat(notifier.shown).containsExactly("0.25.0")

            clock.advance(Duration.ofDays(3))
            monitor.checkAndNotify()
            assertThat(notifier.shown).containsExactly("0.25.0", "0.25.0")
        }

    @Test
    fun evenNewerVersionNotifiesRightAway() =
        runTest {
            checker.result = available("0.25.0")
            monitor.checkAndNotify()
            checker.result = available("0.26.0")
            monitor.checkAndNotify()

            assertThat(notifier.shown).containsExactly("0.25.0", "0.26.0").inOrder()
        }

    @Test
    fun missingPermissionDoesNotUseUpTheNotification() =
        runTest {
            checker.result = available("0.25.0")
            notifier.allowed = false
            monitor.checkAndNotify()
            notifier.allowed = true
            monitor.checkAndNotify()

            assertThat(notifier.shown).containsExactly("0.25.0")
        }

    @Test
    fun currentVersionShowsNothingAndRemovesOldNotification() =
        runTest {
            checker.result = UpdateCheck.UpToDate
            monitor.checkAndNotify()

            assertThat(monitor.update.value).isNull()
            assertThat(notifier.shown).isEmpty()
            assertThat(notifier.cancelled).isEqualTo(1)
        }

    @Test
    fun openingAppChecksAtMostOnceAnHourAndDoesNotNotify() =
        runTest {
            checker.result = available("0.25.0")
            monitor.checkIfStale()
            monitor.checkIfStale()
            assertThat(checker.calls).isEqualTo(1)
            assertThat(monitor.update.value?.version).isEqualTo("0.25.0")
            assertThat(notifier.shown).isEmpty()

            clock.advance(Duration.ofHours(1))
            monitor.checkIfStale()
            assertThat(checker.calls).isEqualTo(2)
        }

    @Test
    fun failedCheckKeepsKnownUpdateAndIsRetriedOnNextOpen() =
        runTest {
            checker.result = available("0.25.0")
            monitor.checkIfStale()
            clock.advance(Duration.ofHours(2))
            checker.result = UpdateCheck.Failed
            monitor.checkIfStale()
            monitor.checkIfStale()

            assertThat(monitor.update.value?.version).isEqualTo("0.25.0")
            assertThat(checker.calls).isEqualTo(3)
        }

    private fun available(version: String) = UpdateCheck.Available(AppUpdate(version, "https://github.com/x.apk"))

    private class FakeChecker : UpdateChecker {
        var result: UpdateCheck = UpdateCheck.Failed
        var calls = 0

        override suspend fun check(): UpdateCheck {
            calls++
            return result
        }
    }

    private class FakeNotifier : UpdateNotifier {
        val shown = mutableListOf<String>()
        var allowed = true
        var cancelled = 0

        override fun show(update: AppUpdate): Boolean {
            if (allowed) shown += update.version
            return allowed
        }

        override fun cancel() {
            cancelled++
        }
    }

    private class MutableClock(
        private var now: Instant,
    ) : Clock() {
        fun advance(by: Duration) {
            now += by
        }

        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }
}
