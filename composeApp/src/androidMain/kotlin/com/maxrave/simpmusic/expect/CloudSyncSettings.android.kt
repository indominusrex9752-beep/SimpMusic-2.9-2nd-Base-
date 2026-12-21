package com.maxrave.simpmusic.expect

import android.content.Context
import android.content.Intent
import org.koin.mp.KoinPlatform.getKoin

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
    context.sendBroadcast(
        Intent().setClassName(
            context,
            "com.maxrave.simpmusic.cloudsync.CloudSyncActionReceiver",
        ),
    )
}
