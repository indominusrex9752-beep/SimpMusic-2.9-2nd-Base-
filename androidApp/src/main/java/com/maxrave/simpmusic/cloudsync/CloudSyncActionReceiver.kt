package com.maxrave.simpmusic.cloudsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.mp.KoinPlatform.getKoin
import java.util.concurrent.atomic.AtomicBoolean

class CloudSyncActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!syncInProgress.compareAndSet(false, true)) {
            Toast.makeText(context, "A SimpCloud sync is already running.", Toast.LENGTH_LONG).show()
            return
        }
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val auth: CloudSyncAuth = getKoin().get()
                if (!auth.isConfigured) {
                    showToast(context, "SimpCloud is not configured in this build", Toast.LENGTH_LONG)
                    return@launch
                }
                val credentials = auth.cloudCredentials()
                if (credentials == null) {
                    withContext(Dispatchers.Main) {
                        context.startActivity(Intent().setClassName(context, "com.maxrave.simpmusic.cloudsync.CloudSyncActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    return@launch
                }
                showToast(context, "SimpCloud: Syncing now…", Toast.LENGTH_SHORT)
                val playback: CloudSyncPlaybackSync = getKoin().get()
                val settings: CloudSyncSettingsSync = getKoin().get()
                val playbackResult = playback.syncNow()
                settings.syncNow()
                showToast(
                    context,
                    "SimpCloud sync complete: ${playbackResult.uploaded} uploaded, ${playbackResult.downloaded} downloaded.",
                    Toast.LENGTH_LONG,
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                val message = failure.message?.take(150) ?: "Please try again."
                showToast(context, "SimpCloud sync failed: $message", Toast.LENGTH_LONG)
            } finally {
                syncInProgress.set(false)
                pendingResult.finish()
            }
        }
    }

    private suspend fun showToast(context: Context, message: String, duration: Int) {
        withContext(Dispatchers.Main) {
            Toast.makeText(context.applicationContext, message, duration).show()
        }
    }

    private companion object {
        val syncInProgress = AtomicBoolean(false)
    }
}
