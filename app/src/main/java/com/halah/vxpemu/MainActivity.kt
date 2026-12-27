package com.halah.vxpemu

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.halah.vxpemu.core.VxpLoader
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var gameList: LinearLayout
    private lateinit var emptyText: TextView
    private lateinit var library: GameLibrary

    @Volatile private var scanning = false

    // Folder import (J2ME-Loader style): pick a folder once; every game
    // inside it (recursive) is listed with its package name and icon.
    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (t: Throwable) {
                    Toast.makeText(this, "Tidak bisa menyimpan izin folder: ${t.message}", Toast.LENGTH_LONG).show()
                    return@registerForActivityResult
                }
                library.addFolder(uri.toString())
                Toast.makeText(this, "Memindai folder…", Toast.LENGTH_SHORT).show()
                refreshGames()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        library = GameLibrary(this)

        gameList = findViewById(R.id.gameList)
        emptyText = findViewById(R.id.emptyText)

        findViewById<MaterialButton>(R.id.btnPick).setOnClickListener {
            try {
                pickFolder.launch(null)
            } catch (t: Throwable) {
                Toast.makeText(this, "Pemilih folder tidak tersedia: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<MaterialButton>(R.id.btnFolders).setOnClickListener {
            showFoldersDialog()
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
        Diag.mark("main:shown")
        showCrashLogIfAny()
        refreshGames()
    }

    override fun onDestroy() {
        Diag.end()
        super.onDestroy()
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

    private fun copyUriToLibrary(uri: Uri): File {
        var displayName = queryDisplayName(uri) ?: uri.lastPathSegment ?: "game.vxp"
        displayName = displayName.substringAfterLast('/').substringAfterLast('\\')
        displayName = Regex("[^A-Za-z0-9._-]+").replace(displayName, "_").trim('_', '.', '-')
        if (displayName.isEmpty()) displayName = "game.vxp"
        val lower = displayName.lowercase()
        if (!lower.endsWith(".vxp") && !lower.endsWith(".axf")) {
            displayName += ".vxp"
        }
        val dir = library.gamesDir()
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

    // ---------------- library UI ----------------

    private fun refreshGames() {
        if (!::gameList.isInitialized || scanning) return
        scanning = true
        Thread {
            val entries = try {
                library.refreshEntries()
            } catch (t: Throwable) {
                emptyList()
            }
            scanning = false
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    renderGames(entries)
                    // Icons decode after the list is already visible, in
                    // the background, with per-file attempt persistence.
                    if (entries.any { it.iconFile == null && !it.iconTried }) {
                        library.refreshIcons(entries) {
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    renderGames(library.loadEntries())
                                }
                            }
                        }
                    }
                }
            }
        }.start()
    }

    private fun renderGames(entries: List<GameEntry>) {
        gameList.removeAllViews()
        emptyText.visibility = if (entries.isEmpty()) TextView.VISIBLE else TextView.GONE

        val inflater = LayoutInflater.from(this)
        val tileTint = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.icon_tile_fg)
        )
        for (entry in entries) {
          try {
            val card = inflater.inflate(R.layout.item_game, gameList, false)
            card.findViewById<TextView>(R.id.gameName).text = entry.displayName
            val hint = VxpLoader.screenHint(entry.fileName)
            card.findViewById<TextView>(R.id.gameMeta).text =
                "${VxpLoader.formatSize(entry.size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())}" +
                    if (hint != null) " • ${hint.first}x${hint.second}" else ""

            val iconView = card.findViewById<ImageView>(R.id.gameIcon)
            val iconPath = library.iconPath(entry)
            val iconBmp = if (iconPath != null) {
                try {
                    BitmapFactory.decodeFile(iconPath)
                } catch (e: Exception) {
                    null
                }
            } else {
                null
            }
            if (iconBmp != null) {
                iconView.setImageBitmap(iconBmp)
                iconView.imageTintList = null
                iconView.colorFilter = null
            } else {
                iconView.setImageResource(R.drawable.ic_play_arrow)
                iconView.imageTintList = tileTint
            }

            card.setOnClickListener {
                launchGame(entry)
            }
            card.findViewById<MaterialButton>(R.id.btnInfo).setOnClickListener {
                showInfo(entry)
            }
            card.findViewById<MaterialButton>(R.id.btnDelete).setOnClickListener {
                AlertDialog.Builder(this, com.google.android.material.R.style.ThemeOverlay_Material3_Dialog)
                    .setTitle("Hapus game?")
                    .setMessage(entry.displayName)
                    .setPositiveButton("Hapus") { _, _ ->
                        Thread {
                            try {
                                library.removeEntry(entry)
                            } catch (e: Exception) {
                                // best effort; refresh below reflects reality
                            }
                            runOnUiThread {
                                Toast.makeText(this, "Dihapus", Toast.LENGTH_SHORT).show()
                                refreshGames()
                            }
                        }.start()
                    }
                    .setNegativeButton("Batal", null)
                    .show()
            }
            gameList.addView(card)
          } catch (t: Throwable) {
            // Skip a single broken entry instead of crashing the library.
          }
        }
    }

    private fun launchGame(entry: GameEntry) {
        Thread {
            val file = try {
                library.ensureLocalCopy(entry)
            } catch (t: Throwable) {
                runOnUiThread {
                    Toast.makeText(this, "Tidak bisa membuka game: ${t.message}", Toast.LENGTH_LONG).show()
                }
                return@Thread
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val intent = Intent(this, EmulatorActivity::class.java)
                intent.putExtra(EmulatorActivity.EXTRA_PATH, file.absolutePath)
                startActivity(intent)
            }
        }.start()
    }

    private fun showFoldersDialog() {
        val folders = library.folderUris().sorted()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        if (folders.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "Belum ada folder yang diimpor. Ketuk “Import Folder Game” untuk memilih folder berisi game .vxp/.axf."
                textSize = 14f
            })
        }
        val dialog = AlertDialog.Builder(this, com.google.android.material.R.style.ThemeOverlay_Material3_Dialog)
            .setTitle("Folder Game")
            .setView(box)
            .setPositiveButton("Tutup", null)
            .create()
        for (uriStr in folders) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, 12, 0, 12)
            }
            val label = TextView(this).apply {
                text = library.folderDisplayName(uriStr)
                textSize = 15f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val removeBtn = MaterialButton(this).apply {
                text = "Hapus"
                setOnClickListener {
                    library.removeFolder(uriStr)
                    dialog.dismiss()
                    Toast.makeText(this@MainActivity, "Folder dihapus dari library", Toast.LENGTH_SHORT).show()
                    refreshGames()
                }
            }
            row.addView(label)
            row.addView(removeBtn)
            box.addView(row)
        }
        dialog.show()
    }

    private fun showCrashLogIfAny() {
        val crashFile = File(filesDir, "crash.log")
        val crashText = try {
            if (crashFile.exists() && crashFile.length() > 0) crashFile.readText() else null
        } catch (t: Throwable) {
            null
        }
        try {
            crashFile.delete()
        } catch (t: Throwable) {
        }
        val diagText = Diag.previousTail()
        val text = buildString {
            if (!crashText.isNullOrBlank()) {
                append(crashText.take(3000))
                append("\n\n")
            }
            if (!diagText.isNullOrBlank()) {
                append("Tahap terakhir sebelum app tertutup:\n")
                append(diagText.takeLast(2500))
            }
        }.trim()
        if (text.isEmpty()) return
        val title = if (!crashText.isNullOrBlank()) "Crash sebelumnya" else "Sesi sebelumnya berakhir tidak normal"
        gameList.post {
            try {
                AlertDialog.Builder(this, com.google.android.material.R.style.ThemeOverlay_Material3_Dialog)
                    .setTitle(title)
                    .setMessage(text)
                    .setPositiveButton("Tutup", null)
                    .show()
            } catch (t: Throwable) {
            }
        }
    }

    private fun showInfo(entry: GameEntry) {
        Thread {
            val file = try {
                library.ensureLocalCopy(entry)
            } catch (t: Throwable) {
                null
            }
            val info = try {
                if (file != null) VxpLoader.inspect(file.readBytes(), entry.fileName) else null
            } catch (t: Throwable) {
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
