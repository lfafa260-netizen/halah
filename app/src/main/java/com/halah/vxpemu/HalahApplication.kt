package com.halah.vxpemu

import android.app.Application
import java.io.File

/**
 * Process entry point. Installs the crash capture as early as possible
 * (before any activity), and starts the stage diagnostic log.
 */
class HalahApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        Diag.begin(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val text = buildString {
                    append("Crash thread: ${thread.name}\n")
                    append(throwable.toString()).append('\n')
                    append(throwable.stackTraceToString())
                }
                File(filesDir, "crash.log").writeText(text.take(12000))
            } catch (ignored: Throwable) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                kotlin.system.exitProcess(1)
            }
        }
        Diag.mark("app:onCreate")
    }
}
