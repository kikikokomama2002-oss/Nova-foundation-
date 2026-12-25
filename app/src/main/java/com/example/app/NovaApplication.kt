package com.example.app

import android.app.Application
import androidx.work.Configuration

class NovaApplication : Application(), Configuration.Provider {
    lateinit var container: NovaAppContainer
        private set

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(android.util.Log.INFO)
            .build()

    override fun onCreate() {
        super.onCreate()
        container = NovaAppContainer(this)
    }
}
