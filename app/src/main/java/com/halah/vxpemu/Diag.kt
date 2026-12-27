package com.halah.vxpemu

import android.content.Context
import java.io.File

/**
 * Stage-by-stage diagnostic log (v1.7.2).
 *
 * Every milestone is appended to diag.log immediately (open/append/close
 * per mark), so the last completed stage survives even a native crash
 * (SIGSEGV), which the Java uncaught-exception handler cannot see.
 * A cleanly finished session truncates the log; if the previous process
 * died abnormally, the tail is kept and shown on the next launch.
 */
object Diag {

    private var file: File? = null
    private var previousTail: String? = null
    private var lastStage: String? = null

    @Synchronized
    fun begin(context: Context) {
        try {
            val log = File(context.filesDir, "diag.log")
            if (log.exists() && log.length() > 0) {
                val text = log.readText()
                previousTail = text.takeLast(6000)
                lastStage = text.trimEnd().lines().lastOrNull()
                // Mirror into crash.log so the startup dialog shows it
                // even if this object state is lost.
                try {
                    File(context.filesDir, "crash.log").appendText(
                        "\n--- sesi sebelumnya terhenti pada tahap: $lastStage ---\n" +
                            text.takeLast(3000)
                    )
                } catch (t: Throwable) {
                }
            }
            log.writeText("SESSION-START ${System.currentTimeMillis()}\n")
            file = log
        } catch (t: Throwable) {
            // Diagnostics must never break the app.
        }
    }

    @Synchronized
    fun mark(stage: String) {
        val f = file ?: return
        try {
            f.appendText(stage + "\n")
        } catch (t: Throwable) {
        }
    }

    /** Called when a session screen exits cleanly: nothing to report. */
    @Synchronized
    fun end() {
        val f = file ?: return
        try {
            f.writeText("")
        } catch (t: Throwable) {
        }
    }

    fun previousTail(): String? = previousTail

    fun lastStage(): String? = lastStage
}
