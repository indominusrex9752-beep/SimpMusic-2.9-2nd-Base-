package com.maxrave.simpmusic.cloudsync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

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

/** V22-compatible launch, playback, realtime, and reconnect sync queue. */
class CloudSyncAutoSync(context: Context) {
    private val workManager = WorkManager.getInstance(context.applicationContext)
    private val network = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    fun scheduleLaunchSync() {
        enqueueSync()
    }

    fun schedulePlaybackSync() {
        enqueueSync()
    }

    fun scheduleRealtimeSync() = enqueueSync()

    private fun enqueueSync() {
        val request = OneTimeWorkRequestBuilder<CloudSyncWorker>()
            .setConstraints(network)
            .build()
        workManager.enqueueUniqueWork(
            SYNC_WORK,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }

    private companion object {
        const val SYNC_WORK = "simpcloud_sync"
    }
}
