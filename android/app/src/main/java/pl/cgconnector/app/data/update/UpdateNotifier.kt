package pl.cgconnector.app.data.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import dagger.hilt.android.qualifiers.ApplicationContext
import pl.cgconnector.app.BuildConfig
import pl.cgconnector.app.MainActivity
import pl.cgconnector.app.R
import pl.cgconnector.app.alerts.canPostNotifications
import javax.inject.Inject

interface UpdateNotifier {
    /** `false`, gdy powiadomienia nie dało się pokazać (brak zgody). */
    fun show(update: AppUpdate): Boolean

    fun cancel()
}

/** Osobny kanał, żeby dało się wyciszyć nowe wersje bez wyciszania spraw treningowych. */
class AndroidUpdateNotifier
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
    ) : UpdateNotifier {
        override fun show(update: AppUpdate): Boolean {
            if (!context.canPostNotifications()) return false
            context
                .getSystemService(NotificationManager::class.java)
                .createNotificationChannel(
                    NotificationChannel(CHANNEL, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT),
                )
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val openApp =
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val download = Intent(Intent.ACTION_VIEW, update.downloadUrl.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val text = context.getString(R.string.update_hint, BuildConfig.VERSION_NAME)
            val notification =
                NotificationCompat
                    .Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_nav_today)
                    .setContentTitle(context.getString(R.string.update_available, update.version))
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(PendingIntent.getActivity(context, 0, openApp, flags))
                    .addAction(0, context.getString(R.string.update_download), PendingIntent.getActivity(context, 0, download, flags))
                    .setAutoCancel(true)
                    .build()
            return try {
                NotificationManagerCompat.from(context).notify(ID, notification)
                true
            } catch (_: SecurityException) {
                // Uprawnienie cofnięte w międzyczasie.
                false
            }
        }

        override fun cancel() = NotificationManagerCompat.from(context).cancel(ID)

        private companion object {
            const val CHANNEL = "updates"

            // 1, 2 i 1000+ zajmuje AlertNotifier.
            const val ID = 3
        }
    }
