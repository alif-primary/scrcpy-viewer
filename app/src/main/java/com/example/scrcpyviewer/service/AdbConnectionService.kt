package com.example.scrcpyviewer.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.example.scrcpyviewer.util.Logger

class AdbConnectionService : Service() {

    private companion object {
        const val TAG = "AdbConnectionService"
    }

    override fun onCreate() {
        super.onCreate()
        Logger.i(TAG, "AdbConnectionService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Logger.i(TAG, "AdbConnectionService start command")
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        Logger.i(TAG, "AdbConnectionService destroyed")
    }
}

class ScrcpyServerService : Service() {

    private companion object {
        const val TAG = "ScrcpyServerService"
    }

    override fun onCreate() {
        super.onCreate()
        Logger.i(TAG, "ScrcpyServerService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Logger.i(TAG, "ScrcpyServerService start command")
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        Logger.i(TAG, "ScrcpyServerService destroyed")
    }
}