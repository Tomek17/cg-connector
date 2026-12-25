package pl.cgconnector.app.data.update

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class AndroidUpdateNotifierTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val update = AppUpdate("0.25.0", "https://github.com/Tomek17/cg-connector/releases/download/v0.25.0/a.apk")

    @Test
    fun showsVersionWithDownloadActionAndCancels() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifier = AndroidUpdateNotifier(app)

        assertThat(notifier.show(update)).isTrue()

        val notification = notifications.allNotifications.single()
        assertThat(shadowOf(notification).contentTitle.toString()).contains("0.25.0")
        val download = shadowOf(notification.actions.single().actionIntent).savedIntent
        assertThat(download.action).isEqualTo(Intent.ACTION_VIEW)
        assertThat(download.dataString).isEqualTo(update.downloadUrl)

        notifier.cancel()
        assertThat(notifications.allNotifications).isEmpty()
    }

    @Test
    fun withoutPermissionShowsNothing() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        assertThat(AndroidUpdateNotifier(app).show(update)).isFalse()
        assertThat(notifications.allNotifications).isEmpty()
    }
}
