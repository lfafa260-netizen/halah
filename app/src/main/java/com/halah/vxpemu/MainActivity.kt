package com.halah.vxpemu

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.halah.vxpemu.core.VxpLoader
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var gameList: LinearLayout
    private lateinit var emptyText: TextView

    private val pickGame =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    val file = copyUriToLibrary(uri)
                    Toast.makeText(this, "Ditambahkan: ${file.name}", Toast.LENGTH_SHORT).show()
                    refreshGames()
                } catch (e: Exception) {
                    Toast.makeText(this, "Gagal menambahkan game: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        gameList = findViewById(R.id.gameList)
        emptyText = findViewById(R.id.emptyText)

        findViewById<MaterialButton>(R.id.btnPick).setOnClickListener {
            pickGame.launch(arrayOf("*/*"))
        }
        findViewById<MaterialButton>(R.id.btnDemo).setOnClickListener {
            val intent = Intent(this, EmulatorActivity::class.java)
            intent.putExtra(EmulatorActivity.EXTRA_DEMO, true)
            startActivity(intent)
        }
        findViewById<MaterialButton>(R.id.btnAbout).setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }

        handleViewIntent(intent)
        refreshGames()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleViewIntent(intent)
        refreshGames()
    }

    override fun onResume() {
        super.onResume()
        refreshGames()
    }

    private fun handleViewIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW && intent.data != null) {
            try {
                val file = copyUriToLibrary(intent.data!!)
                Toast.makeText(this, "Game ditambahkan: ${file.name}", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Tidak bisa membuka file: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun gamesDir(): File {
        val dir = File(filesDir, "games")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun copyUriToLibrary(uri: Uri): File {
        var displayName = queryDisplayName(uri) ?: uri.lastPathSegment ?: "game.vxp"
        displayName = displayName.substringAfterLast('/').substringAfterLast('\\')
        displayName = Regex("[^A-Za-z0-9._-]+").replace(displayName, "_").trim('_', '.', '-')
        if (displayName.isEmpty()) displayName = "game.vxp"
        val lower = displayName.lowercase()
        if (!lower.endsWith(".vxp") && !lower.endsWith(".axf")) {
            displayName += ".vxp"
        }
        val dir = gamesDir()
        var target = File(dir, displayName)
        var counter = 1
        while (target.exists()) {
            val dot = displayName.lastIndexOf('.')
            val base = if (dot > 0) displayName.substring(0, dot) else displayName
            val ext = if (dot > 0) displayName.substring(dot) else ""
            target = File(dir, "${base}_$counter$ext")
            counter++
        }
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Stream kosong")
        input.use { ins ->
            FileOutputStream(target).use { out ->
                ins.copyTo(out)
            }
        }
        if (target.length() == 0L) {
            target.delete()
            throw IllegalStateException("File kosong")
        }
        return target
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun refreshGames() {
        if (!::gameList.isInitialized) return
        gameList.removeAllViews()
        val files = gamesDir().listFiles()
            ?.filter { it.isFile && (it.name.endsWith(".vxp", true) || it.name.endsWith(".axf", true)) }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()
        emptyText.visibility = if (files.isEmpty()) TextView.VISIBLE else TextView.GONE

        val inflater = LayoutInflater.from(this)
        for (file in files) {
            val card = inflater.inflate(R.layout.item_game, gameList, false)
            card.findViewById<TextView>(R.id.gameName).text = file.name
            val hint = VxpLoader.screenHint(file.name)
            card.findViewById<TextView>(R.id.gameMeta).text =
                "${VxpLoader.formatSize(file.length().toInt())}" +
                    if (hint != null) " • ${hint.first}x${hint.second}" else ""
            card.setOnClickListener {
                val intent = Intent(this, EmulatorActivity::class.java)
                intent.putExtra(EmulatorActivity.EXTRA_PATH, file.absolutePath)
                startActivity(intent)
            }
            card.findViewById<MaterialButton>(R.id.btnInfo).setOnClickListener {
                showInfo(file)
            }
            card.findViewById<MaterialButton>(R.id.btnDelete).setOnClickListener {
                AlertDialog.Builder(this, com.google.android.material.R.style.ThemeOverlay_Material3_Dialog)
                    .setTitle("Hapus game?")
                    .setMessage(file.name)
                    .setPositiveButton("Hapus") { _, _ ->
                        if (file.delete()) {
                            Toast.makeText(this, "Dihapus", Toast.LENGTH_SHORT).show()
                            refreshGames()
                        }
                    }
                    .setNegativeButton("Batal", null)
                    .show()
            }
            gameList.addView(card)
        }
    }

    private fun showInfo(file: File) {
        Thread {
            val info = try {
                VxpLoader.inspect(file.readBytes(), file.name)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val text = if (info == null) {
                    "Tidak bisa membaca file."
                } else {
                    buildString {
                        appendLine("File: ${info.fileName}")
                        appendLine("Ukuran: ${VxpLoader.formatSize(info.size)}")
                        appendLine("Format: ${info.format}")
                        if (info.isElf) {
                            appendLine("Arsitektur: " + if (info.machine == 40) "ARM" else "machine=${info.machine}")
                            appendLine("Entry: 0x${info.entry.toString(16)}")
                            appendLine("Segmen PT_LOAD: ${info.segments.count { it.type == 1 }}")
                            info.symbols["vm_main"]?.let { appendLine("vm_main: 0x${it.toString(16)}") }
                        }
                        info.appName?.let { appendLine("Nama aplikasi (tag): $it") }
                        info.flat?.let {
                            appendLine("Layout flat terkompresi:")
                            appendLine("• RO=${it.roSize} RW=${it.rwSize} BSS=${it.bssSize}")
                        }
                        info.ramKb?.let { appendLine("RAM minimum (tag): $it kB") }
                        info.screenHint?.let { appendLine("Layar (dari nama file): ${it.first}x${it.second}") }
                        info.tagResolution?.let { appendLine("Layar (tag 0x10): ${it.first}x${it.second}") }
                        if (info.tagIds.isNotEmpty()) {
                            appendLine("Tag VDE10: " + info.tagIds.joinToString(", ") { "0x" + it.toString(16) })
                        }
                        info.error?.let { appendLine("Error: $it") }
                        if (info.strings.isNotEmpty()) {
                            appendLine()
                            appendLine("Teks di dalam file:")
                            for (s in info.strings.take(12)) appendLine("• $s")
                        }
                    }.trim()
                }
                AlertDialog.Builder(this, com.google.android.material.R.style.ThemeOverlay_Material3_Dialog)
                    .setTitle("Info .vxp")
                    .setMessage(text)
                    .setPositiveButton("Tutup", null)
                    .show()
            }
        }.start()
    }
}
