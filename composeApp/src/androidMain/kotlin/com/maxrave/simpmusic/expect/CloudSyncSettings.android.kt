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
    if (!auth.isConfigured) {
        Toast.makeText(context, "SimpCloud is not configured in this build", Toast.LENGTH_LONG).show()
        return
    }

    cloudSyncInProgress = true
    cloudSyncActionScope.launch {
        try {
            // Restore/refresh the Supabase session before deciding that the user needs to
            // visit the sign-in screen. A cold Home launch can briefly report no current user.
            val credentials = withContext(Dispatchers.IO) { auth.cloudCredentials() }
            if (credentials == null) {
                openCloudSyncSettings()
                return@launch
            }

            Toast.makeText(context, "SimpCloud: Syncing now…", Toast.LENGTH_SHORT).show()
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
                "SimpCloud sync complete\nUploaded: ${playbackResult.uploaded}\nDownloaded: ${playbackResult.downloaded}",
                Toast.LENGTH_LONG,
            ).show()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            Toast.makeText(
                context,
                "SimpCloud sync failed: ${failure.message ?: "Unknown error"}",
                Toast.LENGTH_LONG,
            ).show()
        } finally {
            cloudSyncInProgress = false
        }
    }
}
