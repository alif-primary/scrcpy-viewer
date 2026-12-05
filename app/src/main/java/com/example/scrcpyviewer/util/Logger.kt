package com.example.scrcpyviewer.util

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

object Logger {
    private const val TAG = "ScrcpyViewer"
    private var context: Context? = null
    private var logFile: File? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(ctx: Context) {
        context = ctx.applicationContext
        val filesDir = context?.filesDir
        if (filesDir != null) {
            logFile = File(filesDir, "scrcpy_viewer.log")
        }
    }

    private fun log(level: Int, tag: String, message: String, throwable: Throwable? = null) {
        val timestamp = dateFormat.format(Date())
        val threadName = Thread.currentThread().name
        val fullMessage = "[$timestamp] [$threadName] [$tag] $message"
        
        when (level) {
            Log.VERBOSE -> Log.v(tag, fullMessage, throwable)
            Log.DEBUG -> Log.d(tag, fullMessage, throwable)
            Log.INFO -> Log.i(tag, fullMessage, throwable)
            Log.WARN -> Log.w(tag, fullMessage, throwable)
            Log.ERROR -> Log.e(tag, fullMessage, throwable)
        }

        // Write to file
        logFile?.let { file ->
            executor.execute {
                try {
                    FileWriter(file, true).use { writer ->
                        writer.write(fullMessage + "\n")
                        throwable?.let { writer.write(it.stackTraceToString()) }
                    }
                } catch (e: Exception) {
                    // Ignore file write errors
                }
            }
        }
    }

    fun v(tag: String, message: String, throwable: Throwable? = null) = log(Log.VERBOSE, tag, message, throwable)
    fun d(tag: String, message: String, throwable: Throwable? = null) = log(Log.DEBUG, tag, message, throwable)
    fun i(tag: String, message: String, throwable: Throwable? = null) = log(Log.INFO, tag, message, throwable)
    fun w(tag: String, message: String, throwable: Throwable? = null) = log(Log.WARN, tag, message, throwable)
    fun e(tag: String, message: String, throwable: Throwable? = null) = log(Log.ERROR, tag, message, throwable)

    fun getLogFile(): File? = logFile
}