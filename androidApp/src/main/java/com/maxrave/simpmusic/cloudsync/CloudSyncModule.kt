package com.maxrave.simpmusic.cloudsync

import org.koin.dsl.module

val cloudSyncModule = module {
    single { CloudSyncAuth() }
}
