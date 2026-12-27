package com.halah.vxpemu

import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.halah.vxpemu.core.MreMachine
import java.io.File

class EmulatorActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "vxp_path"
        const val EXTRA_DEMO = "vxp_demo"
    }

    private lateinit var machine: MreMachine
    private lateinit var screenView: ImageView
    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var btnPause: MaterialButton
    private lateinit var logCard: View
    private lateinit var logLabel: View

    @Volatile private var running = true
    @Volatile private var paused = false
    @Volatile private var resetRequested = false

    private val logLock = Any()
    private val pendingLog = StringBuilder()
    private val uiLog = StringBuilder()
    private var emuThread: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_emulator)
        Diag.mark("emu:onCreate")

        screenView = findViewById(R.id.screenView)
        statusText = findViewById(R.id.statusText)
        logText = findViewById(R.id.logText)
        logScroll = findViewById(R.id.logScroll)
        btnPause = findViewById(R.id.btnPause)
        logCard = findViewById(R.id.logCard)
        logLabel = findViewById(R.id.logLabel)

        val demo = intent.getBooleanExtra(EXTRA_DEMO, false)
        val path = intent.getStringExtra(EXTRA_PATH)
        val file: File? = if (path != null) File(path) else null

        findViewById<TextView>(R.id.gameTitle).text =
            if (demo) "Demo Keypad" else (file?.name ?: "Emulator")

        machine = try {
            MreMachine(this, file, demo) { msg ->
                synchronized(logLock) {
                    pendingLog.append(msg).append('\n')
                    if (pendingLog.length > 16000) {
                        pendingLog.delete(0, pendingLog.length - 16000)
                    }
                }
            }
        } catch (t: Throwable) {
            // Never force-close here: if the native engine cannot start
            // (library load failure etc.), tell the user and go back.
            Toast.makeText(
                this,
                "Gagal memulai emulator: ${t.message}",
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }
        Diag.mark("emu:machine-ok")
        screenView.setImageBitmap(machine.frameBitmap)

        bindKey(R.id.btnLsk, MreMachine.KEY_LSK)
        bindKey(R.id.btnRsk, MreMachine.KEY_RSK)
        bindKey(R.id.btnUp, MreMachine.KEY_UP)
        bindKey(R.id.btnDown, MreMachine.KEY_DOWN)
        bindKey(R.id.btnLeft, MreMachine.KEY_LEFT)
        bindKey(R.id.btnRight, MreMachine.KEY_RIGHT)
        bindKey(R.id.btnOk, MreMachine.KEY_OK)
        bindKey(R.id.btnStar, MreMachine.KEY_STAR)
        bindKey(R.id.btnHash, MreMachine.KEY_HASH)
        bindKey(R.id.btn1, MreMachine.KEY_1)
        bindKey(R.id.btn2, MreMachine.KEY_2)
        bindKey(R.id.btn3, MreMachine.KEY_3)
        bindKey(R.id.btn4, MreMachine.KEY_4)
        bindKey(R.id.btn5, MreMachine.KEY_5)
        bindKey(R.id.btn6, MreMachine.KEY_6)
        bindKey(R.id.btn7, MreMachine.KEY_7)
        bindKey(R.id.btn8, MreMachine.KEY_8)
        bindKey(R.id.btn9, MreMachine.KEY_9)
        bindKey(R.id.btn0, MreMachine.KEY_0)
        bindKey(R.id.btnCall, MreMachine.KEY_CALL)
        bindKey(R.id.btnEnd, MreMachine.KEY_END)

        btnPause.setOnClickListener {
            paused = !paused
            btnPause.text = if (paused) "Lanjut" else "Jeda"
            btnPause.setIconResource(if (paused) R.drawable.ic_play_arrow else R.drawable.ic_pause)
            // The log stays hidden during gameplay (clear, uncropped screen);
            // it only appears while paused for inspection.
            setLogVisible(paused)
        }
        findViewById<MaterialButton>(R.id.btnReset).setOnClickListener {
            resetRequested = true
            paused = false
            btnPause.text = "Jeda"
            btnPause.setIconResource(R.drawable.ic_pause)
            setLogVisible(false)
            appendUiLog("— restart —\n")
        }
        findViewById<MaterialButton>(R.id.btnExit).setOnClickListener {
            finish()
        }

        startGuestThread(demo)
    }

    private fun setLogVisible(show: Boolean) {
        val vis = if (show) View.VISIBLE else View.GONE
        logCard.visibility = vis
        logLabel.visibility = vis
    }

    private fun bindKey(viewId: Int, code: Int) {
        val btn = findViewById<View>(viewId) ?: return
        // Observe touches only: returning false lets the MaterialButton keep
        // its own ripple/pressed-state handling, so keys look and feel like
        // real keypad keys instead of dead grey boxes.
        btn.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> machine.pressKey(code, true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> machine.pressKey(code, false)
            }
            false
        }
    }

    private fun startGuestThread(demo: Boolean) {
        val thread = Thread({
            try {
                Diag.mark("emu:guest-start")
                machine.start()
                Diag.mark("emu:guest-started")
                var lastUiAt = 0L
                var shownFrameVersion = -1
                while (running) {
                    if (resetRequested) {
                        resetRequested = false
                        machine.resetMachine()
                    }
                    if (!paused) {
                        machine.tick()
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastUiAt >= 33) {
                        lastUiAt = now
                        val bmp = machine.frameBitmap
                        val version = machine.frameVersion
                        val status = buildStatus(demo)
                        val chunk = synchronized(logLock) {
                            val s = pendingLog.toString()
                            pendingLog.setLength(0)
                            s
                        }
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            // Only rebind the bitmap when the guest actually
                            // presented a new frame; this keeps static
                            // screens (and the whole UI) free of redraw churn.
                            if (version != shownFrameVersion) {
                                screenView.setImageBitmap(bmp)
                                shownFrameVersion = version
                            }
                            statusText.text = status
                            if (chunk.isNotEmpty()) {
                                appendUiLog(chunk)
                            }
                        }
                    }
                    try {
                        Thread.sleep(5)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
            } catch (e: Exception) {
                synchronized(logLock) {
                    pendingLog.append("FATAL: ").append(e.message).append('\n')
                }
            }
        }, "vxp-guest")
        thread.isDaemon = true
        emuThread = thread
        thread.start()
    }

    private fun buildStatus(demo: Boolean): String {
        if (demo) return "Demo • layar ${machine.screenW}x${machine.screenH} • coba tombol keypad di bawah"
        val base = "Berjalan • ${machine.instructionCount} instruksi • layar ${machine.screenW}x${machine.screenH}"
        val reason = machine.haltReasonText
        return if (machine.isHalted && reason.isNotEmpty() && reason != "guest returned") {
            "$base • berhenti: $reason"
        } else {
            base
        }
    }

    private fun appendUiLog(chunk: String) {
        uiLog.append(chunk)
        if (uiLog.length > 16000) {
            uiLog.delete(0, uiLog.length - 16000)
        }
        logText.text = uiLog.toString()
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        Diag.end()
        running = false
        try {
            machine.releaseAudio()
        } catch (e: Exception) {
            // teardown must not fail
        }
        emuThread?.interrupt()
        super.onDestroy()
    }
}
