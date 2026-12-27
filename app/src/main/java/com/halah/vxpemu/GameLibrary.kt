package com.halah.vxpemu

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import com.halah.vxpemu.core.LoadResult
import com.halah.vxpemu.core.LoadedPackage
import com.halah.vxpemu.core.ResEntry
import com.halah.vxpemu.core.VxpLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** One game in the library: a local file or a document inside an imported folder. */
data class GameEntry(
    val id: String,
    val kind: String, // "file" | "uri"
    val source: String, // absolute path (file) or content:// document uri (uri)
    val fileName: String,
    var displayName: String,
    var size: Long,
    var modified: Long,
    var iconFile: String?,
    var folderUri: String? = null,
    var metaParsed: Boolean = false,
    var iconTried: Boolean = false
)

/**
 * Folder-based game library (J2ME-Loader style): the user picks a folder
 * once (Storage Access Framework tree, persisted permission), and every
 * .vxp/.axf inside it — including subfolders — shows up here with the
 * game's own name (package tag) and icon (image resource inside the
 * package). Games imported the old single-file way (filesDir/games) keep
 * working and are merged into the same list.
 */
class GameLibrary(private val context: Context) {

    private val prefs = context.getSharedPreferences("halah_library", Context.MODE_PRIVATE)

    fun gamesDir(): File {
        val dir = File(context.filesDir, "games")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun iconsDir(): File {
        val dir = File(context.filesDir, "icons")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun cacheDir(): File {
        val dir = File(context.filesDir, "games_cache")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun libraryFile() = File(context.filesDir, "library.json")

    // ---------------- folders ----------------

    fun folderUris(): MutableSet<String> =
        prefs.getStringSet(KEY_FOLDERS, emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun excludedUris(): MutableSet<String> =
        prefs.getStringSet(KEY_EXCLUDED, emptySet())?.toMutableSet() ?: mutableSetOf()

    fun addFolder(treeUri: String) {
        val folders = folderUris()
        folders.add(treeUri)
        prefs.edit().putStringSet(KEY_FOLDERS, folders).apply()
    }

    fun removeFolder(treeUri: String) {
        try {
            context.contentResolver.releasePersistableUriPermission(
                Uri.parse(treeUri), Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: Exception) {
            // Permission may already be gone; removing our records is enough.
        }
        val folders = folderUris()
        folders.remove(treeUri)
        prefs.edit().putStringSet(KEY_FOLDERS, folders).apply()

        val excluded = excludedUris()
        excluded.removeAll { it.startsWith(treeUri) }
        prefs.edit().putStringSet(KEY_EXCLUDED, excluded).apply()

        val entries = loadEntries().filter { it.folderUri != treeUri }
        for (e in loadEntries()) {
            if (e.folderUri == treeUri) e.iconFile?.let { File(iconsDir(), it).delete() }
        }
        saveEntries(entries)
    }

    fun folderDisplayName(treeUriStr: String): String {
        try {
            val treeUri = Uri.parse(treeUriStr)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri, DocumentsContract.getTreeDocumentId(treeUri)
            )
            context.contentResolver.query(
                docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0)
                    if (!name.isNullOrBlank()) return name
                }
            }
        } catch (e: Exception) {
            // fall through to the raw uri tail
        }
        return Uri.decode(treeUriStr.substringAfterLast('/')).ifBlank { "Folder" }
    }

    // ---------------- entries persistence ----------------

    fun loadEntries(): MutableList<GameEntry> {
        val file = libraryFile()
        if (!file.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(file.readText())
            val out = mutableListOf<GameEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    GameEntry(
                        id = o.getString("id"),
                        kind = o.getString("kind"),
                        source = o.getString("source"),
                        fileName = o.optString("fileName"),
                        displayName = o.optString("displayName"),
                        size = o.optLong("size"),
                        modified = o.optLong("modified"),
                        iconFile = if (o.has("icon")) o.optString("icon").ifEmpty { null } else null,
                        folderUri = if (o.has("folder")) o.optString("folder").ifEmpty { null } else null,
                        metaParsed = o.optBoolean("metaParsed", false),
                        iconTried = o.optBoolean("iconTried", false)
                    )
                )
            }
            out
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    fun saveEntries(entries: List<GameEntry>) {
        try {
            val arr = JSONArray()
            for (e in entries) {
                val o = JSONObject()
                o.put("id", e.id)
                o.put("kind", e.kind)
                o.put("source", e.source)
                o.put("fileName", e.fileName)
                o.put("displayName", e.displayName)
                o.put("size", e.size)
                o.put("modified", e.modified)
                o.put("icon", e.iconFile ?: "")
                o.put("folder", e.folderUri ?: "")
                o.put("metaParsed", e.metaParsed)
                o.put("iconTried", e.iconTried)
                arr.put(o)
            }
            libraryFile().writeText(arr.toString())
        } catch (e: Exception) {
            // Library persistence is best-effort; a rescan rebuilds it.
        }
    }

    private fun entryId(source: String): String =
        Integer.toHexString(source.hashCode())

    // ---------------- scanning ----------------

    private data class DocHit(val uri: String, val name: String, val size: Long, val modified: Long)

    /** Recursively lists .vxp/.axf documents under a SAF tree uri. */
    private fun scanTree(treeUri: Uri): List<DocHit> {
        val out = mutableListOf<DocHit>()
        val rootId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (t: Throwable) {
            return out
        }
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        var dirsVisited = 0
        var rowsScanned = 0

        fun walk(dirId: String, depth: Int) {
            if (depth > 8 || out.size > 5000 || dirsVisited > 500 || rowsScanned > 200_000) return
            dirsVisited++
            val childrenUri = try {
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId)
            } catch (t: Throwable) {
                return
            }
            val cursor = try {
                context.contentResolver.query(childrenUri, projection, null, null, null)
            } catch (t: Throwable) {
                null
            } ?: return
            try {
                cursor.use { c ->
                    val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (idIdx < 0 || nameIdx < 0) return
                    while (c.moveToNext()) {
                        rowsScanned++
                        if (rowsScanned > 200_000) return
                        try {
                            val docId = c.getString(idIdx) ?: continue
                            val name = c.getString(nameIdx) ?: continue
                            val mime = if (mimeIdx >= 0) c.getString(mimeIdx) ?: "" else ""
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                                walk(docId, depth + 1)
                            } else if (name.endsWith(".vxp", true) || name.endsWith(".axf", true)) {
                                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                                out.add(
                                    DocHit(
                                        docUri.toString(), name,
                                        if (sizeIdx >= 0) c.getLong(sizeIdx) else -1L,
                                        if (modIdx >= 0) c.getLong(modIdx) else 0L
                                    )
                                )
                            }
                        } catch (t: Throwable) {
                            // Skip a malformed row; keep scanning siblings.
                        }
                    }
                }
            } catch (t: Throwable) {
                // Provider died or returned a broken cursor: stop this branch.
            }
        }

        try {
            walk(rootId, 0)
        } catch (t: Throwable) {
        }
        return out
    }

    /**
     * Rebuilds the entry list: legacy single-file imports, every imported
     * folder, metadata (name/icon) parsed for new or changed games only.
     * Safe to call on every refresh; call from a background thread.
     */
    fun refreshEntries(): List<GameEntry> {
        Diag.mark("scan:start")
        val bySource = LinkedHashMap<String, GameEntry>()
        for (e in loadEntries()) bySource[e.source] = e

        // Legacy copies in filesDir/games (single-file imports, VIEW intents).
        gamesDir().listFiles()?.forEach { f ->
            if (f.isFile && (f.name.endsWith(".vxp", true) || f.name.endsWith(".axf", true))) {
                val src = f.absolutePath
                val existing = bySource[src]
                if (existing == null) {
                    bySource[src] = GameEntry(
                        entryId(src), "file", src, f.name, f.name, f.length(),
                        f.lastModified(), null
                    )
                } else {
                    existing.size = f.length()
                    existing.modified = f.lastModified()
                }
            }
        }

        // Folder games. Each tree is permission-checked first and
        // scanned behind its own guard: a revoked or unreadable grant
        // (or a broken provider) skips that folder instead of failing
        // the whole refresh — the app always opens.
        val excluded = excludedUris()
        for (treeStr in folderUris()) {
            val treeUri = Uri.parse(treeStr)
            val granted = try {
                context.contentResolver.persistedUriPermissions.any {
                    it.uri.toString() == treeStr && it.isReadPermission
                }
            } catch (t: Throwable) {
                false
            }
            if (!granted) {
                Diag.mark("scan:skip-noperm")
                continue
            }
            val hits = try {
                scanTree(treeUri)
            } catch (t: Throwable) {
                Diag.mark("scan:folder-failed:" + t.message)
                emptyList()
            }
            Diag.mark("scan:folder:" + hits.size)
            for (hit in hits) {
                if (hit.uri in excluded) continue
                val existing = bySource[hit.uri]
                if (existing == null) {
                    bySource[hit.uri] = GameEntry(
                        entryId(hit.uri), "uri", hit.uri, hit.name, hit.name,
                        hit.size, hit.modified, null, treeStr
                    )
                } else {
                    val sizeChanged = hit.size in 1..existing.size && hit.size != existing.size
                    val modChanged = hit.modified != 0L && hit.modified != existing.modified
                    if (hit.size > 0) existing.size = hit.size
                    if (hit.modified != 0L) existing.modified = hit.modified
                    if (sizeChanged || modChanged) existing.metaParsed = false
                    existing.folderUri = treeStr
                }
            }
        }

        // Drop file entries whose file was deleted outside the app.
        val entries = bySource.values.filter { e ->
            e.kind != "file" || File(e.source).exists()
        }.toMutableList()

        // Parse name/icon for entries that need it (new or changed).
        for (e in entries) {
            if (!e.metaParsed) {
                try {
                    parseMeta(e)
                } catch (t: Throwable) {
                    // One bad package must not abort the whole refresh.
                    e.metaParsed = true
                }
            }
        }

        Diag.mark("scan:done:" + entries.size)
        val sorted = entries.sortedBy { it.displayName.lowercase() }
        saveEntries(sorted)
        return sorted
    }

    /** Local playable file for an entry; copies SAF games into the cache. */
    fun ensureLocalCopy(entry: GameEntry): File {
        if (entry.kind == "file") return File(entry.source)
        val target = File(cacheDir(), "${entry.id}.vxp")
        if (target.exists() && entry.size > 0 && target.length() == entry.size) return target
        val input = context.contentResolver.openInputStream(Uri.parse(entry.source))
            ?: throw IllegalStateException("Stream kosong")
        input.use { ins ->
            FileOutputStream(target).use { out -> ins.copyTo(out) }
        }
        if (target.length() == 0L) {
            target.delete()
            throw IllegalStateException("File kosong")
        }
        return target
    }

    fun removeEntry(entry: GameEntry) {
        entry.iconFile?.let { File(iconsDir(), it).delete() }
        if (entry.kind == "file") {
            File(entry.source).delete()
        } else {
            val excluded = excludedUris()
            excluded.add(entry.source)
            prefs.edit().putStringSet(KEY_EXCLUDED, excluded).apply()
            File(cacheDir(), "${entry.id}.vxp").delete()
        }
        saveEntries(loadEntries().filter { it.source != entry.source })
    }

    fun iconPath(entry: GameEntry): String? {
        val name = entry.iconFile ?: return null
        val f = File(iconsDir(), name)
        return if (f.exists()) f.absolutePath else null
    }

    // ---------------- metadata (name + icon) ----------------

    private fun readEntryBytes(entry: GameEntry): ByteArray? {
        return try {
            when (entry.kind) {
                "file" -> {
                    val f = File(entry.source)
                    if (f.length() > MAX_META_BYTES) null else f.readBytes()
                }
                else -> context.contentResolver.openInputStream(Uri.parse(entry.source))
                    ?.use { ins ->
                        // Bounded read: never slurp an unbounded stream
                        // into memory while parsing metadata.
                        val bos = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        var result: ByteArray? = null
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) {
                                result = bos.toByteArray()
                                break
                            }
                            total += n
                            if (total > MAX_META_BYTES) {
                                result = null
                                break
                            }
                            bos.write(buf, 0, n)
                        }
                        result
                    }
            }
        } catch (t: Throwable) {
            null
        }
    }

    private fun parseMeta(entry: GameEntry) {
        Diag.mark("parse:" + entry.fileName)
        entry.metaParsed = true
        val lowerFile = entry.fileName.lowercase()
        val fallbackName = if (lowerFile.endsWith(".vxp") || lowerFile.endsWith(".axf")) {
            entry.fileName.dropLast(4).ifBlank { entry.fileName }
        } else {
            entry.fileName
        }
        entry.displayName = fallbackName
        if (entry.size > MAX_META_BYTES) return
        val bytes = readEntryBytes(entry) ?: return
        if (entry.size <= 0) entry.size = bytes.size.toLong()
        try {
            val result = VxpLoader.loadPackage(bytes, entry.fileName)
            if (result is LoadResult.Ok) {
                val pkg = result.pkg
                pkg.info.appName?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    entry.displayName = it.replace('\n', ' ').trim()
                }
                // Icons are extracted separately (see extractAndSaveIcon):
                // decoding game-supplied images is native code that must
                // never run inside the name-parsing path.
            }
        } catch (t: Throwable) {
            // Keep the filename-based name; the game may still run.
            // Throwable (not just Exception): an OutOfMemoryError while
            // parsing one bad package must not kill the app.
        }
    }

    /**
     * Background icon extraction, run after the library is already on
     * screen. Each attempt is persisted BEFORE native decoding, so a
     * decoder fault on one file cannot loop: the next launch skips it
     * and the stage log shows where it stopped. [onDone] runs on this
     * background thread when finished (results already saved).
     */
    fun refreshIcons(entries: List<GameEntry>, onDone: () -> Unit) {
        Thread {
            try {
                Diag.mark("icons:start")
                for (e in entries) {
                    if (e.iconFile == null && !e.iconTried) {
                        e.iconTried = true
                        saveEntries(entries)
                        Diag.mark("icon:" + e.fileName)
                        try {
                            extractAndSaveIcon(e)
                        } catch (t: Throwable) {
                        }
                        saveEntries(entries)
                    }
                }
                Diag.mark("icons:done")
            } catch (t: Throwable) {
            }
            try {
                onDone()
            } catch (t: Throwable) {
            }
        }.start()
    }

    /**
     * Extracts and caches the game's icon PNG. Called only from the
     * icon pass, after the attempt has been persisted (iconTried), so
     * a native decoder fault on this file cannot loop forever.
     */
    private fun extractAndSaveIcon(entry: GameEntry) {
        if (entry.size > MAX_META_BYTES) return
        val bytes = readEntryBytes(entry) ?: return
        val pkg = try {
            val r = VxpLoader.loadPackage(bytes, entry.fileName)
            if (r is LoadResult.Ok) r.pkg else null
        } catch (t: Throwable) {
            null
        } ?: return
        val icon = extractIcon(pkg) ?: return
        try {
            val scaled = scaleDown(icon, 256)
            val iconName = "${entry.id}.png"
            try {
                FileOutputStream(File(iconsDir(), iconName)).use { out ->
                    scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                entry.iconFile = iconName
            } catch (t: Throwable) {
                entry.iconFile = null
            }
            if (scaled !== icon) scaled.recycle()
            icon.recycle()
        } catch (t: Throwable) {
        }
    }

    private fun scaleDown(bmp: Bitmap, maxDim: Int): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (maxOf(w, h) <= maxDim) return bmp
        val scale = maxDim.toFloat() / maxOf(w, h)
        return Bitmap.createScaledBitmap(
            bmp, maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()), true
        )
    }

    /**
     * Finds the game's icon inside its packaged resources: an entry named
     * like an icon first, then image-named entries, then the sniffable
     * image closest to a small square. Returns a decoded bitmap or null.
     */
    private fun extractIcon(pkg: LoadedPackage): Bitmap? {
        val image = pkg.resourceBytes
        val entries = pkg.resources.entries
        if (entries.isEmpty()) return null

        // Hard cap on native image-decode attempts: decoding arbitrary
        // game-supplied bytes through Skia is the riskiest operation in
        // the scanner, so try only a few well-named candidates (bounds
        // decode first, then the real decode at sane dimensions).
        var attempts = 0

        fun decodeEntry(e: ResEntry): Bitmap? {
            if (attempts >= 4) return null
            val start = e.offset
            val endLog = start.toLong() + e.size.toLong()
            if (start < 0 || e.size < 100 || e.size > 2 * 1024 * 1024 || endLog > image.size) return null
            attempts++
            val slice = image.copyOfRange(start, start + e.size)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            try {
                BitmapFactory.decodeByteArray(slice, 0, slice.size, opts)
            } catch (err: Throwable) {
                return null
            }
            val w = opts.outWidth
            val h = opts.outHeight
            if (w <= 0 || h <= 0 || w > 512 || h > 512) return null
            opts.inJustDecodeBounds = false
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888
            opts.inSampleSize = if (maxOf(w, h) > 256) 2 else 1
            return try {
                BitmapFactory.decodeByteArray(slice, 0, slice.size, opts)
            } catch (err: Throwable) {
                null
            }
        }

        for (e in entries) {
            if (e.name.lowercase().contains("icon")) decodeEntry(e)?.let { return it }
        }
        for (e in entries) {
            val n = e.name.lowercase()
            if (n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg") ||
                n.endsWith(".gif") || n.endsWith(".bmp")
            ) {
                decodeEntry(e)?.let { return it }
            }
        }
        return null
    }

    companion object {
        private const val KEY_FOLDERS = "tree_uris"
        private const val KEY_EXCLUDED = "excluded_uris"
        private const val MAX_META_BYTES = 64L * 1024 * 1024
    }
}
