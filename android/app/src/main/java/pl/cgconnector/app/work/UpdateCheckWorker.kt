package pl.cgconnector.app.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import pl.cgconnector.app.data.update.UpdateMonitor

/** Cykliczne sprawdzanie, czy zainstalowana aplikacja jest najnowsza; jeśli nie, powiadomienie. */
@HiltWorker
class UpdateCheckWorker
    @AssistedInject
    constructor(
        @Assisted context: Context,
        @Assisted params: WorkerParameters,
        private val monitor: UpdateMonitor,
    ) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            monitor.checkAndNotify()
            return Result.success()
        }

        companion object {
            const val UNIQUE_NAME = "update-check"
        }
    }
