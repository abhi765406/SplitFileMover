package com.bigfile.mover

import android.app.Application
import android.util.Log
import java.io.File

/** Saves crash details so the next launch can display them. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { File(filesDir, "crash.txt").writeText(Log.getStackTraceString(e)) } catch (x: Exception) { }
            prev?.uncaughtException(t, e)
        }
    }
}
