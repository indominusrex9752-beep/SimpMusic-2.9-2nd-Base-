package com.maxrave.simpmusic.expect

import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.maxrave.simpmusic.cloudsync.CloudSyncAuth
import com.maxrave.simpmusic.cloudsync.CloudSyncPlaybackSync
import com.maxrave.simpmusic.cloudsync.CloudSyncSettingsSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.mp.KoinPlatform.getKoin

private val cloudSyncActionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
private var cloudSyncInProgress = false

actual fun openCloudSyncSettings() {
    val context: Context = getKoin().get()
    val intent = Intent().setClassName(
        context,
        "com.maxrave.simpmusic.cloudsync.CloudSyncActivity",
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}

actual fun startCloudSync() {
    val context: Context = getKoin().get()
    if (cloudSyncInProgress) {
        Toast.makeText(context, "SimpCloud sync is already running", Toast.LENGTH_SHORT).show()
        return
    }
    val auth: CloudSyncAuth = getKoin().get()
    if (!auth.isConfigured || auth.authenticatedEmail().isNullOrBlank()) {
        openCloudSyncSettings()
        return
    }

    cloudSyncInProgress = true
    cloudSyncActionScope.launch {
        Toast.makeText(context, "SimpCloud sync started", Toast.LENGTH_SHORT).show()
        try {
            val playback: CloudSyncPlaybackSync = getKoin().get()
            val settings: CloudSyncSettingsSync = getKoin().get()
            val playbackResult = withContext(Dispatchers.IO) {
                playback.syncNow()
            }
            val settingsResult = withContext(Dispatchers.IO) {
                settings.syncNow()
            }
            Toast.makeText(
                context,
                "Sync complete: ${playbackResult.uploaded} uploaded, ${playbackResult.downloaded} downloaded; ${settingsResult.uploadedCategories} settings uploaded, ${settingsResult.downloadedCategories} applied",
                Toast.LENGTH_LONG,
            ).show()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            Toast.makeText(
                context,
                failure.message ?: "SimpCloud sync failed",
                Toast.LENGTH_LONG,
            ).show()
        } finally {
            cloudSyncInProgress = false
        }
    }
}
