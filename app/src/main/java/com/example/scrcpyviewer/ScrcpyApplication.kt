package com.example.scrcpyviewer

import android.app.Application
import android.content.Context
import com.example.scrcpyviewer.adb.AdbCommandManager
import com.example.scrcpyviewer.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class ScrcpyApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        appContext = applicationContext
        Logger.init(this)
        Logger.d("ScrcpyApplication", "Application created")

        // Initialize ADB - try bundled binary first, then system ADB
        val adbManager = AdbCommandManager(this)
        runBlocking(Dispatchers.IO) {
            val result = adbManager.initialize()
            if (result) {
                Logger.i("ScrcpyApplication", "ADB initialized")
            } else {
                Logger.w("ScrcpyApplication", "ADB not available - some features will be disabled")
            }
        }
    }

    companion object {
        @Volatile
        private var instance: ScrcpyApplication? = null

        @Volatile
        private var appContext: Context? = null

        /** Returns the Application instance; must be called after onCreate(). */
        fun getContext(): Context = appContext ?: throw IllegalStateException("Application not initialized")

        fun getApp(): ScrcpyApplication = instance ?: throw IllegalStateException("Application not initialized")
    }
}