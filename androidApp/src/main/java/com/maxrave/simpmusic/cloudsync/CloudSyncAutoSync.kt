package com.maxrave.simpmusic.cloudsync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.concurrent.TimeUnit

class CloudSyncWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters), KoinComponent {
    private val auth: CloudSyncAuth by inject()
    private val playbackSync: CloudSyncPlaybackSync by inject()
    private val settingsSync: CloudSyncSettingsSync by inject()

    override suspend fun doWork(): Result {
        if (!auth.isConfigured || auth.authenticatedEmail().isNullOrBlank()) return Result.success()
        return try {
            playbackSync.syncNow()
            settingsSync.syncNow()
            Result.success()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    private companion object {
        const val MAX_RETRIES = 5
    }
}

/**
 * Launch + periodic background sync. Manual sync uses the same singleton service,
 * whose mutex prevents overlapping transfers with this worker.
 */
class CloudSyncAutoSync(context: Context) {
    private val workManager = WorkManager.getInstance(context.applicationContext)
    private val network = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    fun scheduleLaunchSync() {
        val request = OneTimeWorkRequestBuilder<CloudSyncWorker>()
            .setConstraints(network)
            .build()
        workManager.enqueueUniqueWork(
            LAUNCH_WORK,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    fun schedulePlaybackSync() {
        val request = OneTimeWorkRequestBuilder<CloudSyncWorker>()
            .setConstraints(network)
            .build()
        workManager.enqueueUniqueWork(
            PLAYBACK_WORK,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }

    fun schedulePeriodicSync() {
        val request = PeriodicWorkRequestBuilder<CloudSyncWorker>(
            PERIOD_MINUTES,
            TimeUnit.MINUTES,
        ).setConstraints(network).build()
        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    private companion object {
        const val LAUNCH_WORK = "simpcloud_launch_sync_v23"
        const val PERIODIC_WORK = "simpcloud_periodic_sync_v23"
        const val PLAYBACK_WORK = "simpcloud_playback_sync_v23"
        const val PERIOD_MINUTES = 15L
    }
}
