package com.maxrave.simpmusic.cloudsync

import com.maxrave.data.db.SyncDao
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

val cloudSyncModule = module {
    single { CloudSyncAuth() }
    single { CloudSyncPlaybackSync(androidContext(), get(), get<SyncDao>()) }
}
