package com.example.scrcpyviewer

import android.app.Application
import android.content.Context
import com.example.scrcpyviewer.util.Logger

class ScrcpyApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        appContext = applicationContext
        Logger.init(this)
        Logger.d("ScrcpyApplication", "Application created")
    }

    companion object {
        @Volatile
        private var instance: ScrcpyApplication? = null

        @Volatile
        private var appContext: Context? = null

        fun getContext(): Context = appContext ?: throw IllegalStateException("Application not initialized")

        fun getApp(): ScrcpyApplication = instance ?: throw IllegalStateException("Application not initialized")
    }
}