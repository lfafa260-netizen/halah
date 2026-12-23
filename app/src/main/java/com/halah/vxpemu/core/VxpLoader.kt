package com.halah.vxpemu.core

import org.tukaani.xz.LZMAInputStream
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

data class ElfSegment(
    val type: Int,
    val offset: Int,
    val vaddr: Int,
    val fileSz: Int,
    val memSz: Int,
    val flags: Int,
    val align: Int
)

data class ElfSection(
    val name: String,
    val type: Int,
    val addr: Int,
    val offset: Int,
    val size: Int,
    val link: Int,
    val entrySize: Int
)

/** Section sizes of a compressed (flat, header-less) .vxp image. */
data class FlatLayout(
    val roSize: Int,
    val rwSize: Int,
    val bssSize: Int,
    val resOffset: Int,
    val resSize: Int
)

/** A package payload ready to map into guest memory. */
data class LoadedPackage(
    val image: ByteArray,
    val entry: Int,
    val formatDesc: String,
    val info: VxpInfo,
    val flat: FlatLayout? = null
)

/** Result of trying to load a package, with a human-readable failure reason. */
sealed class LoadResult {
    data class Ok(val pkg: LoadedPackage) : LoadResult()
    data class Fail(val reason: String) : LoadResult()
}

data class VxpInfo(
    val fileName: String,
    val size: Int,
    val format: String,
    val isElf: Boolean,
    val elfClass: Int = 0,
    val machine: Int = 0,
    val entry: Int = 0,
    val segments: List<ElfSegment> = emptyList(),
    val sections: List<ElfSection> = emptyList(),
    val symbols: Map<String, Int> = emptyMap(),
    val screenHint: Pair<Int, Int>? = null,
    val strings: List<String> = emptyList(),
    val error: String? = null,
    val appName: String? = null,
    val ramKb: Int? = null,
    val tagResolution: Pair<Int, Int>? = null,
    val flat: FlatLayout? = null,
    val tagIds: List<Int> = emptyList()
) {
    fun sectionByName(name: String): ElfSection? = sections.firstOrNull { it.name == name }
}

/**
 * Loader/inspector for MRE packages.
 *
 * A .vxp file is a 32-bit little-endian ARM ELF (optionally zlib-compressed,
 * recognised by the 0x78 first byte; some firmware images are gzip) with
 * metadata tags appended. .axf packages from the older VRE generation are
 * plain ELF too. This object only parses structures — mapping the segments
 * into guest memory happens in MreMachine.
 */
object VxpLoader {

    fun isElf(data: ByteArray): Boolean =
        data.size >= 4 &&
            data[0] == 0x7F.toByte() && data[1] == 'E'.code.toByte() &&
            data[2] == 'L'.code.toByte() && data[3] == 'F'.code.toByte()

    const val MAX_IMAGE_SIZE = 32 * 1024 * 1024

    /** Returns ELF bytes for plain ELF and whole-stream compressed ELF packages, or null. */
    fun elfBytes(bytes: ByteArray): ByteArray? {
        if (isElf(bytes)) return bytes
        val inflated = tryWholeStreams(bytes) ?: return null
        return if (isElf(inflated.first)) inflated.first else null
    }

    fun inspect(bytes: ByteArray, fileName: String): VxpInfo {
        val hint = screenHint(fileName)
        return try {
            when (val result = loadPackage(bytes, fileName)) {
                is LoadResult.Ok -> result.pkg.info
                is LoadResult.Fail -> {
                    val head = bytes.take(4).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
                    val tags = parseTags(bytes)
                    VxpInfo(
                        fileName = fileName,
                        size = bytes.size,
                        format = "Format tidak dikenal (header: $head)",
                        isElf = false,
                        screenHint = hint,
                        strings = extractStrings(bytes),
                        error = result.reason,
                        appName = tags?.let { decodeTagString(it.tags[0x04] ?: ByteArray(0)).ifEmpty { null } },
                        tagIds = tags?.tags?.keys?.sorted() ?: emptyList()
                    )
                }
            }
        } catch (e: Exception) {
            VxpInfo(
                fileName = fileName,
                size = bytes.size,
                format = "Gagal membaca file",
                isElf = false,
                screenHint = hint,
                error = e.message
            )
        }
    }

    /**
     * Load any supported package layout into a ready-to-map memory image:
     * plain ELF, compressed flat layout (zlib/LZMA sections described by the
     * 40-byte descriptor before the tag block), or a whole-file compressed
     * stream (zlib/gzip/LZMA-alone/raw LZMA1/XZ/raw-deflate) wrapping an ELF.
     */
    fun loadPackage(bytes: ByteArray, fileName: String): LoadResult {
        val hint = screenHint(fileName)
        val errors = mutableListOf<String>()

        if (isElf(bytes)) {
            return try {
                val info = applyTags(
                    parseElf(bytes, fileName, bytes.size, hint, compressed = false),
                    parseTags(bytes)
                )
                LoadResult.Ok(LoadedPackage(bytes, info.entry, "ELF .vxp/.axf", info))
            } catch (e: Exception) {
                LoadResult.Fail("ELF rusak: ${e.message}")
            }
        }

        // Compressed flat layout must be tried before whole-stream inflate:
        // inflating the file as one zlib stream would only yield the RO part.
        val descriptor = compressedDescriptor(bytes)
        if (descriptor != null) {
            try {
                return LoadResult.Ok(buildFlatFromDescriptor(bytes, fileName, descriptor.first, hint))
            } catch (e: Exception) {
                errors.add("layout terkompresi: ${e.message}")
            }
        }

        val whole = tryWholeStreams(bytes)
        if (whole != null) {
            val (data, desc) = whole
            if (isElf(data)) {
                try {
                    val info = applyTags(
                        parseElf(data, fileName, bytes.size, hint, compressed = true).copy(format = desc),
                        parseTags(data) ?: parseTags(bytes)
                    )
                    return LoadResult.Ok(LoadedPackage(data, info.entry, desc, info))
                } catch (e: Exception) {
                    errors.add("$desc: ${e.message}")
                }
            } else if (data.isNotEmpty()) {
                // Single compressed stream holding a flat (header-less) image.
                val flat = FlatLayout(data.size, 0, 0, 0, 0)
                val info = applyTags(
                    VxpInfo(
                        fileName = fileName,
                        size = bytes.size,
                        format = "$desc (flat, tanpa header ELF)",
                        isElf = false,
                        screenHint = hint,
                        strings = extractStrings(data),
                        flat = flat
                    ),
                    parseTags(bytes) ?: parseTags(data)
                )
                return LoadResult.Ok(LoadedPackage(data, 0, desc, info, flat))
            }
        }

        if (errors.isEmpty()) {
            errors.add("bukan ELF, bukan layout terkompresi (descriptor 36-byte), dan bukan stream zlib/LZMA/XZ yang valid")
        }
        return LoadResult.Fail(errors.joinToString("; "))
    }

    // ---------- compressed flat layout ----------

    private fun buildFlatFromDescriptor(
        data: ByteArray,
        fileName: String,
        words: IntArray,
        hint: Pair<Int, Int>?
    ): LoadedPackage {
        val ro = inflateSection(data, words[0], words[1], words[2], "RO")
        val rw = if (words[5] == 0) ByteArray(0) else inflateSection(data, words[3], words[4], words[5], "RW")
        val total = words[2] + words[5] + words[6]
        val image = ByteArray(total)
        System.arraycopy(ro, 0, image, 0, ro.size)
        if (rw.isNotEmpty()) System.arraycopy(rw, 0, image, ro.size, rw.size)
        val flat = FlatLayout(words[2], words[5], words[6], words[7], words[8])
        fun kindName(offset: Int): String = if (isZlibStream(data, offset)) "zlib" else "LZMA1"
        val formatDesc = "Layout terkompresi ${kindName(words[0])} RO + ${kindName(words[3])} RW (flat, tanpa ELF)"
        val info = applyTags(
            VxpInfo(
                fileName = fileName,
                size = data.size,
                format = formatDesc,
                isElf = false,
                entry = 0,
                screenHint = hint,
                strings = extractStrings(image),
                flat = flat
            ),
            parseTags(data)
        )
        return LoadedPackage(image, 0, formatDesc, info, flat)
    }

    /**
     * The 40-byte `compress_ads_elf_info` descriptor sits immediately before
     * the tag block: [roOff, roSize, orgRoSize, rwOff, rwSize, orgRwSize,
     * ziSize, resOff, resSize, 36]. Returns (words, tagOffset) when valid.
     */
    private fun compressedDescriptor(data: ByteArray): Pair<IntArray, Int>? {
        if (data.size < 52) return null
        val tagOffset = u32(data, data.size - 12)
        if (tagOffset <= 40 || tagOffset > data.size) return null
        val descOff = tagOffset - 40
        val words = IntArray(10) { u32(data, descOff + it * 4) }
        if (words[9] != 36) return null
        val totalOrg = words[2].toLong() + words[5].toLong() + words[6].toLong()
        if (words[2] < 0 || words[5] < 0 || words[6] < 0) return null
        if (totalOrg <= 0 || totalOrg > MAX_IMAGE_SIZE) return null
        val streams = listOf(Pair(words[0], words[1]), Pair(words[3], words[4]))
        for ((off, size) in streams) {
            if (off < 0 || size < 0) return null
            if (off.toLong() + size.toLong() > tagOffset.toLong()) return null
        }
        if (words[8] > 0 && (words[7] < 0 || words[7].toLong() + words[8].toLong() > data.size.toLong())) {
            return null
        }
        if (!isZlibStream(data, words[0]) && lzmaProps(data, words[0]) == null) return null
        if (words[5] > 0 && !isZlibStream(data, words[3]) && lzmaProps(data, words[3]) == null) return null
        return Pair(words, tagOffset)
    }

    private fun isZlibStream(data: ByteArray, offset: Int): Boolean {
        if (offset < 0 || offset + 2 > data.size) return false
        val cmf = data[offset].toInt() and 0xFF
        val flg = data[offset + 1].toInt() and 0xFF
        return (cmf and 0x0F) == 8 && (cmf ushr 4) <= 7 && (flg and 0x20) == 0 &&
            (((cmf shl 8) or flg) % 31) == 0
    }

    /** VXP raw LZMA1 streams carry a 5-byte prefix: props byte + dictionary size (LE). */
    private fun lzmaProps(data: ByteArray, offset: Int): Int? {
        if (offset < 0 || offset + 6 > data.size) return null
        val props = data[offset].toInt() and 0xFF
        if (props > 224) return null
        if (data[offset + 5] != 0.toByte()) return null // range coder init byte
        return props
    }

    private fun dictClamped(data: ByteArray, offset: Int): Int {
        val d = u32(data, offset + 1).toLong() and 0xFFFFFFFFL
        return minOf(d, 16L * 1024 * 1024).toInt().coerceAtLeast(4096)
    }

    private fun inflateSection(data: ByteArray, offset: Int, size: Int, expected: Int, label: String): ByteArray {
        if (expected < 0 || expected > MAX_IMAGE_SIZE) {
            throw IOException("$label: ukuran hasil tidak masuk akal ($expected)")
        }
        if (offset < 0 || size < 0 || offset.toLong() + size.toLong() > data.size.toLong()) {
            throw IOException("$label: stream di luar file")
        }
        val slice = data.copyOfRange(offset, offset + size)
        val out: ByteArray = when {
            isZlibStream(slice, 0) -> {
                InflaterInputStream(ByteArrayInputStream(slice)).use { readLimited(it, expected + 1) }
            }
            lzmaProps(slice, 0) != null -> {
                val props = slice[0]
                val payload = slice.copyOfRange(5, slice.size)
                LZMAInputStream(ByteArrayInputStream(payload), expected.toLong(), props, dictClamped(slice, 0))
                    .use { readLimited(it, expected + 1) }
            }
            else -> throw IOException("$label: header stream tidak dikenal")
        }
        if (out.size != expected) {
            throw IOException("$label: hasil ${out.size} byte, diharapkan $expected")
        }
        return out
    }

    // ---------- whole-stream decompression ----------

    private fun readLimited(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n == -1) break
            total += n
            if (total > max) throw IOException("hasil dekompresi lebih dari $max byte")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Try zlib/gzip/XZ/LZMA-alone/raw-LZMA1/raw-deflate whole-file streams. Returns (bytes, description). */
    private fun tryWholeStreams(bytes: ByteArray): Pair<ByteArray, String>? {
        if (bytes.size >= 2 && bytes[0] == 0x78.toByte()) {
            try {
                val out = InflaterInputStream(ByteArrayInputStream(bytes)).use { readLimited(it, MAX_IMAGE_SIZE) }
                if (out.isNotEmpty()) return Pair(out, "zlib")
            } catch (e: Exception) { /* fall through */ }
        }
        if (bytes.size >= 3 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()) {
            try {
                val out = GZIPInputStream(ByteArrayInputStream(bytes)).use { readLimited(it, MAX_IMAGE_SIZE) }
                if (out.isNotEmpty()) return Pair(out, "gzip")
            } catch (e: Exception) { /* fall through */ }
        }
        if (bytes.size >= 6 &&
            bytes[0] == 0xFD.toByte() && bytes[1] == 0x37.toByte() && bytes[2] == 0x7A.toByte() &&
            bytes[3] == 0x58.toByte() && bytes[4] == 0x5A.toByte() && bytes[5] == 0x00.toByte()
        ) {
            try {
                val out = XZInputStream(ByteArrayInputStream(bytes)).use { readLimited(it, MAX_IMAGE_SIZE) }
                if (out.isNotEmpty()) return Pair(out, "XZ")
            } catch (e: Exception) { /* fall through */ }
        }
        // Legacy .lzma alone format: props(1) + dict(4) + uncompressed size(8) + stream.
        if (bytes.size >= 14 && (bytes[0].toInt() and 0xFF) <= 224) {
            try {
                val out = LZMAInputStream(ByteArrayInputStream(bytes)).use { readLimited(it, MAX_IMAGE_SIZE) }
                if (out.isNotEmpty()) return Pair(out, "LZMA (.lzma alone)")
            } catch (e: Exception) { /* fall through */ }
            // Raw LZMA1 with the 5-byte VXP prefix (size unknown: end marker).
            val props = lzmaProps(bytes, 0)
            if (props != null) {
                try {
                    val payload = bytes.copyOfRange(5, bytes.size)
                    val out = LZMAInputStream(
                        ByteArrayInputStream(payload), -1L, bytes[0], dictClamped(bytes, 0)
                    ).use { readLimited(it, MAX_IMAGE_SIZE) }
                    if (out.isNotEmpty()) return Pair(out, "raw LZMA1")
                } catch (e: Exception) { /* fall through */ }
            }
        }
        // Raw deflate (no zlib wrapper).
        try {
            val out = InflaterInputStream(ByteArrayInputStream(bytes), Inflater(true)).use {
                readLimited(it, MAX_IMAGE_SIZE)
            }
            if (out.isNotEmpty() && isElf(out)) return Pair(out, "raw deflate")
        } catch (e: Exception) { /* fall through */ }
        return null
    }

    // ---------- VDE10 tag block ----------

    data class TagBlock(val offset: Int, val tags: Map<Int, ByteArray>)

    fun parseTags(data: ByteArray): TagBlock? {
        if (data.size < 12) return null
        val offset = u32(data, data.size - 12)
        if (offset <= 0 || offset >= data.size) return null
        val tags = mutableMapOf<Int, ByteArray>()
        var pos = offset
        var count = 0
        while (count <= 4096) {
            if (pos + 8 > data.size) return null
            val id = u32(data, pos)
            val sz = u32(data, pos + 4)
            pos += 8
            if (id == 0 || id < 0 || id > 0x1000) return TagBlock(offset, tags)
            if (sz < 0 || pos.toLong() + sz.toLong() > data.size.toLong()) return null
            tags[id] = data.copyOfRange(pos, pos + sz)
            pos += sz
            count++
        }
        return null
    }

    fun decodeTagString(raw: ByteArray): String {
        if (raw.isEmpty()) return ""
        val zerosOdd = raw.indices.count { it % 2 == 1 && raw[it] == 0.toByte() }
        val zerosEven = raw.indices.count { it % 2 == 0 && raw[it] == 0.toByte() }
        val isUcs2 = raw.size % 2 == 0 && zerosOdd > 0 && zerosOdd >= zerosEven
        val decoded = if (isUcs2) {
            String(raw, Charsets.UTF_16LE)
        } else {
            try {
                String(raw, charset("GB18030"))
            } catch (e: Exception) {
                String(raw, Charsets.UTF_8)
            }
        }
        return decoded.trimEnd('\u0000')
    }

    private fun applyTags(info: VxpInfo, tags: TagBlock?, flat: FlatLayout? = info.flat): VxpInfo {
        if (tags == null) return if (flat != info.flat) info.copy(flat = flat) else info
        val nameRaw = tags.tags[0x04]
        val appName = nameRaw?.let { decodeTagString(it).trim().ifEmpty { null } }
        val ramRaw = tags.tags[0x0F]
        val ramKb = if (ramRaw != null && ramRaw.size >= 4) u32(ramRaw, 0) else null
        val resRaw = tags.tags[0x10]
        val res = if (resRaw != null && resRaw.size >= 4) {
            val w = ((resRaw[0].toInt() and 0xFF) or ((resRaw[1].toInt() and 0xFF) shl 8)).toShort().toInt()
            val h = ((resRaw[2].toInt() and 0xFF) or ((resRaw[3].toInt() and 0xFF) shl 8)).toShort().toInt()
            if (w in 16..2000 && h in 16..3000) Pair(w, h) else null
        } else null
        return info.copy(
            appName = appName,
            ramKb = ramKb,
            tagResolution = res,
            tagIds = tags.tags.keys.sorted(),
            flat = flat
        )
    }

    // ---------- resolver slot scan (for flat compressed images) ----------

    /**
     * Find the RW-relative slot where the firmware publishes the
     * vm_get_sym_entry address, by recognising the toolchain's lazy-resolver
     * stub shapes. Ported from the VxpEmu loader scans.
     */
    fun findFlatResolverSlot(image: ByteArray): Int? =
        scanResolverLiteral(image) ?: scanArmStub(image)

    private fun wordAt(data: ByteArray, offset: Int): Int? {
        if (offset < 0 || offset + 4 > data.size) return null
        return u32(data, offset)
    }

    private fun scanResolverLiteral(data: ByteArray): Int? {
        var offset = 12
        while (offset + 12 <= data.size) {
            val add = wordAt(data, offset) ?: return null
            val reg = (add ushr 12) and 0xF
            val isAddSb = (add and 0x0FEF0000) == 0x00800000 &&
                (add and 0xFF) == 0x09 && ((add ushr 16) and 0xF) == reg
            if (!isAddSb) {
                offset += 4
                continue
            }
            val load = wordAt(data, offset + 4) ?: return null
            val call = wordAt(data, offset + 8) ?: return null
            if ((load and 0xFFFF0000.toInt()) != 0xE5900000.toInt() ||
                ((load ushr 16) and 0xF) != reg ||
                (call and 0x0FFFFFF0) != 0x012FFF30 ||
                (call and 0xF) != reg
            ) {
                offset += 4
                continue
            }
            val nameLoaded = (2..3).any { back ->
                val w = wordAt(data, offset - back * 4)
                w != null && (w and 0xFFFFF000.toInt()) == 0xE28F0000.toInt()
            }
            if (!nameLoaded) {
                offset += 4
                continue
            }
            var back = 8
            while (back < 32) {
                if (offset < back) break
                val at = offset - back
                val insn = wordAt(data, at) ?: return null
                if ((insn and 0xFFFFF000.toInt()) == 0xE59F0000.toInt() && ((insn ushr 12) and 0xF) == reg) {
                    val literal = at + 8 + (insn and 0xFFF)
                    val slot = wordAt(data, literal) ?: return null
                    if (slot in 0..0x1000) return slot
                    break
                }
                back += 4
            }
            offset += 4
        }
        return null
    }

    private fun scanArmStub(data: ByteArray): Int? {
        var offset = 20
        while (offset + 4 <= data.size) {
            val marker = wordAt(data, offset) ?: return null
            if (marker != 0xE5941220.toInt()) {
                offset += 4
                continue
            }
            val bne = wordAt(data, offset - 4) ?: return null
            val cmp = wordAt(data, offset - 8) ?: return null
            val load = wordAt(data, offset - 12) ?: return null
            if ((bne and 0xFF000000.toInt()) != 0x1A000000.toInt() || cmp != 0xE3500000.toInt() ||
                (load and 0xFFFFF000.toInt()) != 0xE5940000.toInt()
            ) {
                offset += 4
                continue
            }
            var addPos: Int? = null
            var back = 16
            while (back < 48) {
                if (offset < back) break
                if (wordAt(data, offset - back) == 0xE0844009.toInt()) {
                    addPos = offset - back
                    break
                }
                back += 4
            }
            val ap = addPos
            if (ap == null) {
                offset += 4
                continue
            }
            var found: Int? = null
            back = 4
            while (back < 64) {
                if (ap < back) break
                val insn = wordAt(data, ap - back) ?: return null
                if ((insn and 0x0FFF0000) == 0x059F0000 && ((insn ushr 12) and 0xF) == 4) {
                    val literal = ap - back + 8 + (insn and 0xFFF)
                    val table = wordAt(data, literal)
                    if (table != null) found = table + 0x220
                    break
                }
                back += 4
            }
            if (found != null) return found
            offset += 4
        }
        return null
    }

    fun formatSize(size: Int): String = when {
        size < 1024 -> "$size B"
        size < 1024 * 1024 -> "%.1f KB".format(size / 1024.0)
        else -> "%.2f MB".format(size / (1024.0 * 1024.0))
    }

    fun screenHint(fileName: String): Pair<Int, Int>? {
        val m = Regex("""(\d{3,4})\s*[xX]\s*(\d{3,4})""").find(fileName) ?: return null
        val w = m.groupValues[1].toIntOrNull() ?: return null
        val h = m.groupValues[2].toIntOrNull() ?: return null
        return if (w in 64..1200 && h in 64..2000) Pair(w, h) else null
    }

    private fun u16(d: ByteArray, off: Int): Int =
        (d[off].toInt() and 0xFF) or ((d[off + 1].toInt() and 0xFF) shl 8)

    private fun u32(d: ByteArray, off: Int): Int =
        (d[off].toInt() and 0xFF) or ((d[off + 1].toInt() and 0xFF) shl 8) or
            ((d[off + 2].toInt() and 0xFF) shl 16) or ((d[off + 3].toInt() and 0xFF) shl 24)

    private fun cstr(d: ByteArray, off: Int): String {
        if (off < 0 || off >= d.size) return ""
        val sb = StringBuilder()
        var i = off
        while (i < d.size && d[i] != 0.toByte() && sb.length < 256) {
            sb.append(d[i].toInt().toChar())
            i++
        }
        return sb.toString()
    }

    private fun parseElf(
        d: ByteArray,
        fileName: String,
        originalSize: Int,
        hint: Pair<Int, Int>?,
        compressed: Boolean
    ): VxpInfo {
        require(d.size >= 52) { "ELF terlalu pendek" }
        val elfClass = d[4].toInt() and 0xFF
        val machine = u16(d, 18)
        val entry = u32(d, 20)
        val phOff = u32(d, 28)
        val shOff = u32(d, 32)
        val phEntSize = u16(d, 42).let { if (it == 0) 32 else it }
        val phNum = u16(d, 44)
        val shEntSize = u16(d, 46).let { if (it == 0) 40 else it }
        val shNum = u16(d, 48)
        val shStrNdx = u16(d, 50)

        val segments = mutableListOf<ElfSegment>()
        var i = 0
        while (i < phNum) {
            val off = phOff + i * phEntSize
            if (off + 32 <= d.size) {
                segments.add(
                    ElfSegment(
                        type = u32(d, off),
                        offset = u32(d, off + 4),
                        vaddr = u32(d, off + 8),
                        fileSz = u32(d, off + 16),
                        memSz = u32(d, off + 20),
                        flags = u32(d, off + 24),
                        align = u32(d, off + 28)
                    )
                )
            }
            i++
        }

        // Section headers first (raw), names resolved via the shstrtab section.
        val rawSections = mutableListOf<ElfSection>()
        i = 0
        while (i < shNum) {
            val off = shOff + i * shEntSize
            if (off + 40 <= d.size) {
                rawSections.add(
                    ElfSection(
                        name = "#$i",
                        type = u32(d, off + 4),
                        addr = u32(d, off + 12),
                        offset = u32(d, off + 16),
                        size = u32(d, off + 20),
                        link = u32(d, off + 24),
                        entrySize = u32(d, off + 36)
                    )
                )
                // keep the name offset for resolving below
                rawSections[rawSections.lastIndex] = rawSections.last().copy(name = u32(d, off).toString())
            }
            i++
        }
        val sections = mutableListOf<ElfSection>()
        val shstr = rawSections.getOrNull(shStrNdx)
        for (raw in rawSections) {
            var name = raw.name
            if (shstr != null) {
                val nameOff = raw.name.toIntOrNull() ?: -1
                if (nameOff >= 0) name = cstr(d, shstr.offset + nameOff)
            }
            sections.add(raw.copy(name = name))
        }

        // Symbol table (SHT_SYMTAB = 2): name -> value. Used for vm_main fallback.
        val symbols = mutableMapOf<String, Int>()
        for (sec in sections) {
            if (sec.type != 2 || sec.entrySize <= 0) continue
            val strSec = sections.getOrNull(sec.link) ?: continue
            var off = sec.offset
            val end = minOf(sec.offset + sec.size, d.size)
            while (off + 16 <= end) {
                val nameOff = u32(d, off)
                val value = u32(d, off + 4)
                if (nameOff != 0 && value != 0) {
                    val nm = cstr(d, strSec.offset + nameOff)
                    if (nm.isNotEmpty()) symbols[nm] = value
                }
                off += sec.entrySize
            }
        }

        val format = if (compressed) "ELF .vxp (zlib)" else "ELF .vxp/.axf"
        return VxpInfo(
            fileName = fileName,
            size = originalSize,
            format = format,
            isElf = true,
            elfClass = elfClass,
            machine = machine,
            entry = entry,
            segments = segments,
            sections = sections,
            symbols = symbols,
            screenHint = hint,
            strings = extractStrings(d)
        )
    }

    /** Extract a few printable UCS-2LE runs (MRE stores text as UCS-2) for the info dialog. */
    fun extractStrings(d: ByteArray): List<String> {
        val out = mutableListOf<String>()
        val limit = minOf(d.size, 4 * 1024 * 1024)
        var i = 0
        while (i + 1 < limit && out.size < 24) {
            val c = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8)
            if (c in 32..126) {
                val sb = StringBuilder()
                var j = i
                while (j + 1 < limit) {
                    val ch = (d[j].toInt() and 0xFF) or ((d[j + 1].toInt() and 0xFF) shl 8)
                    if (ch !in 32..126) break
                    sb.append(ch.toChar())
                    j += 2
                }
                if (sb.length >= 4) {
                    val s = sb.toString()
                    if (s !in out) out.add(s)
                    i = j
                    continue
                }
            }
            i += 2
        }
        return out
    }
}
