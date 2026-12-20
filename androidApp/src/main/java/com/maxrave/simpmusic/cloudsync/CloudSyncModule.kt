package com.maxrave.simpmusic.cloudsync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.maxrave.data.db.SyncDao
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

val cloudSyncModule = module {
    single { CloudSyncAuth() }
    single { CloudSyncPlaybackSync(androidContext(), get(), get<SyncDao>()) }
    single { CloudSyncSettingsSync(androidContext(), get(), get<DataStore<Preferences>>()) }
}
