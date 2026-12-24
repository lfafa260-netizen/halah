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
    val flags: Int,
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
    val flat: FlatLayout? = null,
    /** Parsed ELF layout (segments/sections/relocations/VRE) for ELF packages, null for flat. */
    val elf: ElfImageData? = null,
    /** Packaged .vm_res resource directory (parsed against [resourceBytes]). */
    val resources: ResourceDir = ResourceDir.EMPTY,
    /**
     * Bytes the resource offsets index into (and the bytes published in the
     * guest VFS under the executable name): the original file for compressed
     * packages, the ELF image itself otherwise.
     */
    val resourceBytes: ByteArray = image
)

/** One loadable PT_LOAD segment (file-backed part). */
data class ElfSeg(
    val vaddr: Int,
    val fileOffset: Int,
    val fileSize: Int,
    val memSize: Int,
    val writable: Boolean
)

/** Raw section header facts the VRE/resolver analysis needs. */
data class ElfSec(
    val kind: Int,
    val flags: Int,
    val addr: Int,
    val offset: Int,
    val size: Int
) {
    fun isAlloc(): Boolean = flags and 0x2 != 0
    fun isExec(): Boolean = flags and 0x4 != 0
    fun isWritable(): Boolean = flags and 0x1 != 0
    fun end(): Int = addr + size
}

/** A symbol from the dynamic symbol table. */
data class DynSymbol(
    val name: String,
    val value: Int,
    val defined: Boolean
)

/** One dynamic relocation waiting to be applied at boot. */
data class DynReloc(
    val target: Int,
    /** R_ARM_ABS32=2, R_ARM_JUMP_SLOT=22, R_ARM_RELATIVE=23. */
    val kind: Int,
    /** Explicit addend for RELA entries; null for REL (implicit in memory). */
    val addend: Int?,
    val symbol: DynSymbol?
)

/**
 * Validated ELF image prepared for boot: segments to map, dynamic
 * relocations to apply with the RAM load bias, the VRE 1.x layout facts
 * (writable block linked at address 0, addressed through R9) and the
 * vm_get_sym_entry resolver slot inside that block.
 */
data class ElfImageData(
    val entry: Int,
    val eType: Int,
    val segments: List<ElfSeg>,
    val sections: List<ElfSec>,
    val relocations: List<DynReloc>,
    val textEnd: Int?,
    val rwSize: Int?,
    val resolverSlot: Int?
)

/** One entry of the packaged resource directory. */
data class ResEntry(
    val name: String,
    /** Offset of the data inside the package image, made absolute. */
    val offset: Int,
    /** Data length in bytes. */
    val size: Int
)

/**
 * The .vm_res resource directory of a package: a flat walk of
 * `[name\0][offset:u32][size:u32]` records terminated by an empty name.
 * Offsets are either file-absolute (MTK toolchain) or section-relative
 * (Gameloft compressed layout); the first record decides the convention
 * for the whole table.
 */
class ResourceDir(
    val base: Int,
    val size: Int,
    val entries: List<ResEntry>
) {
    fun isEmpty(): Boolean = entries.isEmpty()

    fun get(name: String): ResEntry? = entries.firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** The bytes of [name] inside [image], where the offsets were parsed against. */
    fun data(image: ByteArray, name: String): ByteArray? {
        val e = get(name) ?: return null
        val start = e.offset
        val end = start.toLong() + e.size.toLong()
        if (start < 0 || end > image.size) return null
        return image.copyOfRange(start, end.toInt())
    }

    /**
     * Convert offsets exposed by the guest resource APIs to file offsets:
     * the bias added to guest-supplied offsets (the section base for
     * section-relative tables, 0 for absolute ones).
     */
    fun offsetBias(image: ByteArray): Int {
        val first = entries.firstOrNull() ?: return 0
        val stored = readStoredOffset(image)
        return if (stored != null && stored.toLong() + base.toLong() == (first.offset.toLong() and 0xFFFFFFFFL)) {
            base
        } else {
            0
        }
    }

    private fun readStoredOffset(image: ByteArray): Int? {
        var pos = base
        val limit = minOf(image.size, base + 97)
        while (pos < limit && image[pos] != 0.toByte()) pos++
        if (pos >= limit) return null
        val at = pos + 1
        if (at + 4 > image.size) return null
        return u32le(image, at)
    }

    /**
     * Expose the embedded directory as a standalone .res archive starting at
     * offset zero (offsets rewritten section-relative). Null when the
     * validated entries overlap the directory head, i.e. the table is not a
     * real standalone archive.
     */
    fun standaloneArchive(image: ByteArray): ByteArray? {
        if (entries.isEmpty()) return null
        var dataEnd = 0L
        for (e in entries) {
            val end = (e.offset.toLong() and 0xFFFFFFFFL) + (e.size.toLong() and 0xFFFFFFFFL)
            if (end > dataEnd) dataEnd = end
        }
        val baseL = base.toLong() and 0xFFFFFFFFL
        val endL = maxOf(dataEnd, baseL + (size.toLong() and 0xFFFFFFFFL))
        if (baseL < 0 || endL > image.size) return null
        val archive = image.copyOfRange(baseL.toInt(), endL.toInt())
        var pos = 0
        for (e in entries) {
            if (pos >= archive.size) return null
            var nameLen = 0
            while (pos + nameLen < archive.size && archive[pos + nameLen] != 0.toByte()) nameLen++
            if (pos + nameLen >= archive.size) return null
            pos += nameLen + 1
            if (pos + 4 > archive.size) return null
            val rel = (e.offset.toLong() and 0xFFFFFFFFL) - baseL
            if (rel < 0) return null
            val v = rel.toInt()
            archive[pos] = v.toByte()
            archive[pos + 1] = (v ushr 8).toByte()
            archive[pos + 2] = (v ushr 16).toByte()
            archive[pos + 3] = (v ushr 24).toByte()
            pos += 8
        }
        for (e in entries) {
            if ((e.offset.toLong() and 0xFFFFFFFFL) <= baseL + pos) return null
        }
        if (pos >= archive.size) return null
        archive[pos] = 0
        return archive
    }

    companion object {
        val EMPTY = ResourceDir(0, 0, emptyList())
    }
}

/** Little-endian u32 read used by [ResourceDir]. */
internal fun u32le(d: ByteArray, off: Int): Int =
    (d[off].toInt() and 0xFF) or ((d[off + 1].toInt() and 0xFF) shl 8) or
        ((d[off + 2].toInt() and 0xFF) shl 16) or ((d[off + 3].toInt() and 0xFF) shl 24)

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
                LoadResult.Ok(
                    LoadedPackage(
                        bytes, info.entry, "ELF .vxp/.axf", info,
                        flat = null,
                        elf = parseElfImage(bytes),
                        resources = elfResources(bytes),
                        resourceBytes = bytes
                    )
                )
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
                    return LoadResult.Ok(
                        LoadedPackage(
                            data, info.entry, desc, info,
                            flat = null,
                            elf = parseElfImage(data),
                            resources = elfResources(data),
                            resourceBytes = data
                        )
                    )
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
                return LoadResult.Ok(
                    LoadedPackage(
                        data, 0, desc, info, flat,
                        elf = null,
                        resources = locateResources(bytes) ?: ResourceDir.EMPTY,
                        resourceBytes = bytes
                    )
                )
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
        // The descriptor names the resource directory explicitly; its
        // offsets index into the raw on-disk file.
        val resources = if (flat.resSize > 0) {
            parseResources(data, flat.resOffset, flat.resSize)
        } else {
            locateResources(data) ?: ResourceDir.EMPTY
        }
        return LoadedPackage(
            image, 0, formatDesc, info, flat,
            elf = null,
            resources = resources,
            resourceBytes = data
        )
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

    // ---------- full ELF image analysis (segments, relocations, VRE) ----------

    private fun ul(v: Int): Long = v.toLong() and 0xFFFFFFFFL

    /**
     * Parse an ELF image the way the reference loader does: PT_LOAD segments
     * (with the header-repositioned packer fallback), the dynamic table's
     * relocations and symbols, the VRE 1.x SB-relative layout, and the
     * vm_get_sym_entry resolver slot. Returns null for non-ARM/non-ELF data.
     */
    fun parseElfImage(image: ByteArray): ElfImageData? {
        if (image.size < 52) return null
        if (!isElf(image)) return null
        if ((image[4].toInt() and 0xFF) != 1 || (image[5].toInt() and 0xFF) != 1 ||
            (image[6].toInt() and 0xFF) != 1
        ) return null
        val eType = u16(image, 16)
        if (u16(image, 18) != 40) return null // EM_ARM
        if (eType != 2 && eType != 3) return null // ET_EXEC / ET_DYN
        val entry = u32(image, 24)
        val phoff = u32(image, 28)
        val phentsize = u16(image, 42)
        val phnum = u16(image, 44)
        if (phentsize != 32) return null
        val phEnd = phoff.toLong() + phnum.toLong() * phentsize.toLong()
        if (phnum == 0 || phEnd > image.size) return null

        val sections = parseSectionsRaw(image)
        val segments = mutableListOf<ElfSeg>()
        var dynamic: Pair<Int, Int>? = null
        var i = 0
        while (i < phnum) {
            val base = phoff + i * phentsize
            val pType = u32(image, base)
            val pOffset = u32(image, base + 4)
            val pVaddr = u32(image, base + 8)
            val pFilesz = u32(image, base + 16)
            val pMemsz = u32(image, base + 20)
            val pFlags = u32(image, base + 24)
            when (pType) {
                1 -> { // PT_LOAD
                    // Some packers move the header tables to the front and
                    // leave p_offset pointing at the old header area; trust
                    // the executable section at the same vaddr then.
                    var fileOffset = pOffset
                    if (ul(pOffset) < phEnd) {
                        val alt = sections.firstOrNull {
                            it.kind == 1 && it.isExec() && it.addr == pVaddr
                        }
                        if (alt != null) fileOffset = alt.offset
                    }
                    segments.add(ElfSeg(pVaddr, fileOffset, pFilesz, pMemsz, pFlags and 2 != 0))
                }
                2 -> dynamic = Pair(pOffset, pFilesz) // PT_DYNAMIC
            }
            i++
        }
        if (segments.isEmpty()) return null

        val relocations = parseRelocations(image, segments, dynamic)
        val (textEnd, rwSize) = vreLayout(sections, entry)
        val resolverSlot = if (textEnd != null) findElfResolverSlot(image, sections) else null
        return ElfImageData(entry, eType, segments, sections, relocations, textEnd, rwSize, resolverSlot)
    }

    private fun parseSectionsRaw(image: ByteArray): List<ElfSec> {
        val shoff = u32(image, 32)
        val shentsize = u16(image, 46)
        val shnum = u16(image, 48)
        if (shnum == 0 || shentsize != 40) return emptyList()
        val end = shoff.toLong() + shnum.toLong() * shentsize.toLong()
        if (end > image.size) return emptyList()
        val out = mutableListOf<ElfSec>()
        var i = 0
        while (i < shnum) {
            val off = shoff + i * shentsize
            out.add(
                ElfSec(
                    kind = u32(image, off + 4),
                    flags = u32(image, off + 8),
                    addr = u32(image, off + 12),
                    offset = u32(image, off + 16),
                    size = u32(image, off + 20)
                )
            )
            i++
        }
        return out
    }

    /**
     * VRE 1.x layout detection: writable sections linked at address 0 while
     * the executable section sits at its normal base. Returns (textEnd,
     * rwSize) or (null, null): the RW block is addressed through R9 and must
     * be relocated to just above the executable area at boot.
     */
    private fun vreLayout(sections: List<ElfSec>, entry: Int): Pair<Int?, Int?> {
        var execBase: Long = -1
        for (s in sections) {
            if (s.isAlloc() && s.isExec() && s.addr != 0) {
                val a = ul(s.addr)
                if (execBase < 0 || a < execBase) execBase = a
            }
        }
        if (execBase < 0) return Pair(null, null)
        var textEnd = 0L
        var rwEnd = 0L
        var relocatable = false
        for (s in sections) {
            if (!s.isAlloc() || s.size == 0) continue
            val addr = ul(s.addr)
            val end = addr + ul(s.size)
            if (s.isExec() && addr >= execBase) {
                if (end > textEnd) textEnd = end
            } else if (s.isWritable() && s.kind != 8 && addr < execBase) {
                if (end > rwEnd) rwEnd = end
                relocatable = true
            } else if (s.kind == 8 && s.isWritable() && addr < execBase) {
                if (end > rwEnd) rwEnd = end
                relocatable = true
            }
        }
        if (!relocatable || textEnd <= ul(entry)) return Pair(null, null)
        // A large SB-relative initialised section can push its BSS above the
        // executable link base; the adjoining BSS still belongs to RW.
        var grew = true
        while (grew) {
            grew = false
            for (s in sections) {
                if (s.kind == 8 && s.isAlloc() && s.isWritable() && ul(s.addr) == rwEnd) {
                    rwEnd = ul(s.addr) + ul(s.size)
                    grew = true
                }
            }
        }
        return Pair(textEnd.toInt(), rwEnd.toInt())
    }

    /** Resolver slot in an ELF image: scan each executable PROGBITS section. */
    private fun findElfResolverSlot(image: ByteArray, sections: List<ElfSec>): Int? {
        for (sec in sections) {
            if (sec.kind != 1 || !sec.isAlloc() || !sec.isExec()) continue
            val start = sec.offset
            if (start < 0 || start >= image.size) continue
            val end = minOf(start.toLong() + ul(sec.size), image.size.toLong()).toInt()
            if (end <= start) continue
            val slice = image.copyOfRange(start, end)
            scanArmStub(slice)?.let { return it }
            scanThumbStub(slice, sec.addr)?.let { return it }
            scanResolverLiteral(slice)?.let { return it }
        }
        return null
    }

    /**
     * Thumb stub shape: `ldr r1,[pc,#n]; add r1,sb; ldr r1,[r1]; blx r1` —
     * the literal holds the RW-relative resolver slot.
     */
    private fun scanThumbStub(data: ByteArray, sectionAddr: Int): Int? {
        fun halfAt(off: Int): Int? {
            if (off < 0 || off + 2 > data.size) return null
            return (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8)
        }
        var offset = 0
        while (offset + 8 <= data.size) {
            if (halfAt(offset) != 0x4449 || halfAt(offset + 2) != 0x6809 || halfAt(offset + 4) != 0x4788) {
                offset += 2
                continue
            }
            var back = 2
            while (back < 24) {
                if (offset < back) break
                val k = offset - back
                val insn = halfAt(k)
                if (insn != null && (insn and 0xFF00) == 0x4900) {
                    val va = sectionAddr + k
                    val literalVa = ((va + 4) and 0xFFFFFFFC.toInt()) + ((insn and 0xFF) shl 2)
                    val literal = literalVa - sectionAddr
                    val slot = wordAt(data, literal)
                    if (slot != null) return slot
                    break
                }
                back += 2
            }
            offset += 2
        }
        return null
    }

    private fun vaddrToOffset(image: ByteArray, segments: List<ElfSeg>, addr: Int, len: Int): Int? {
        for (seg in segments) {
            val delta = ul(addr) - ul(seg.vaddr)
            if (delta < 0) continue
            val d = delta
            val fs = ul(seg.fileSize)
            if (d <= fs && ul(len) <= fs - d) {
                val off = ul(seg.fileOffset) + d
                if (off <= image.size) return off.toInt()
            }
        }
        return null
    }

    private data class RawReloc(val target: Int, val info: Int, val addend: Int?)

    private fun parseRelocations(
        image: ByteArray,
        segments: List<ElfSeg>,
        dynamic: Pair<Int, Int>?
    ): List<DynReloc> {
        val (dynOffset, dynSize) = dynamic ?: return emptyList()
        val entries = HashMap<Int, Int>()
        var cursor = dynOffset
        val dynEnd = minOf(dynOffset.toLong() + dynSize.toLong(), image.size.toLong()).toInt()
        while (cursor + 8 <= dynEnd) {
            val tag = u32(image, cursor)
            val value = u32(image, cursor + 4)
            cursor += 8
            if (tag == 0) break // DT_NULL
            entries[tag] = value
        }
        val raw = mutableListOf<RawReloc>()
        var maxSymbol = 0

        fun readRelTable(tableAddr: Int, size: Int, ent: Int, isRela: Boolean) {
            if (ent != (if (isRela) 12 else 8) || size <= 0) return
            val start = vaddrToOffset(image, segments, tableAddr, size) ?: return
            var i = 0
            while (i < size / ent) {
                val base = start + i * ent
                if (base + ent > image.size) break
                val target = u32(image, base)
                val info = u32(image, base + 4)
                val addend = if (isRela) u32(image, base + 8) else null
                val sym = (info ushr 8) and 0xFFFFFF
                if (sym > maxSymbol) maxSymbol = sym
                raw.add(RawReloc(target, info, addend))
                i++
            }
        }

        entries[17]?.let { readRelTable(it, entries[18] ?: 0, entries[19] ?: 8, false) } // DT_REL
        entries[7]?.let { readRelTable(it, entries[8] ?: 0, entries[9] ?: 12, true) } // DT_RELA
        entries[23]?.let { addr -> // DT_JMPREL
            val pltSize = entries[2] ?: 0
            when (entries[20] ?: 17) { // DT_PLTREL
                17 -> readRelTable(addr, pltSize, 8, false)
                7 -> readRelTable(addr, pltSize, 12, true)
            }
        }
        if (raw.isEmpty()) return emptyList()

        val symbols = mutableListOf<DynSymbol>()
        if (maxSymbol > 0) {
            val symTabAddr = entries[6]
            val strTabAddr = entries[5]
            val strSize = entries[10] ?: 0
            val symEnt = entries[11] ?: 16
            if (symTabAddr != null && strTabAddr != null && symEnt == 16) {
                val strOff = vaddrToOffset(image, segments, strTabAddr, strSize)
                val symOff = vaddrToOffset(image, segments, symTabAddr, (maxSymbol + 1) * 16)
                if (strOff != null && symOff != null) {
                    var idx = 0
                    while (idx <= maxSymbol) {
                        val base = symOff + idx * 16
                        if (base + 16 > image.size) break
                        val nameOff = u32(image, base)
                        val value = u32(image, base + 4)
                        val section = u16(image, base + 14)
                        val name = if (nameOff in 0 until strSize) {
                            cstr(image, strOff + nameOff)
                        } else {
                            ""
                        }
                        symbols.add(DynSymbol(name, value, section != 0))
                        idx++
                    }
                }
            }
        }

        return raw.map { r ->
            val kind = r.info and 0xFF
            val symIndex = (r.info ushr 8) and 0xFFFFFF
            val symbol = if (kind == 23) null else symbols.getOrNull(symIndex)
            DynReloc(target = r.target, kind = kind, addend = r.addend, symbol = symbol)
        }
    }

    // ---------- packaged resource directory (.vm_res) ----------

    private fun isNameByte(b: Int): Boolean = b in 0x20..0xFF && b != 0x7F

    private fun isAssetName(name: String): Boolean {
        if (name.isEmpty()) return false
        for (ch in name) {
            val c = ch.code
            val ok = c in 0x30..0x39 || c in 0x41..0x5A || c in 0x61..0x7A ||
                c == 0x2E || c == 0x5F || c == 0x2D || c == 0x20 ||
                c == 0x28 || c == 0x29 || c == 0x5B || c == 0x5D || c == 0x2B || c >= 0x80
            if (!ok) return false
        }
        return true
    }

    private fun looksLikeAsset(name: String): Boolean {
        val lower = name.lowercase()
        if (lower == "mre-2.0" || lower == "applogo.img" || lower.endsWith(".img")) return true
        val suffixes = listOf(
            ".png", ".gif", ".bmp", ".jpg", ".jpeg", ".mid", ".midi", ".wav",
            ".res", ".dat", ".txt", ".amr", ".mp3", ".spm", ".bin"
        )
        return suffixes.any { lower.endsWith(it) }
    }

    /**
     * Parse the resource directory that starts at [base] and spans [size]
     * bytes inside [image]. The walk stops at the terminator, a record that
     * does not fit, or 1024 entries; whatever was valid is kept.
     */
    fun parseResources(image: ByteArray, base: Int, size: Int): ResourceDir {
        val entries = mutableListOf<ResEntry>()
        val baseL = ul(base)
        val endL = baseL + ul(size)
        if (size == 0 || endL > image.size) return ResourceDir(base, size, entries)
        var pos = base
        val end = endL.toInt()
        var relative = false
        while (pos < end && entries.size < 1024) {
            var nameLen = 0
            while (pos + nameLen < end && image[pos + nameLen] != 0.toByte()) nameLen++
            if (pos + nameLen >= end) break
            if (nameLen == 0) break // terminator
            if (nameLen > 96) break
            var bad = false
            var k = 0
            while (k < nameLen) {
                if (!isNameByte(image[pos + k].toInt() and 0xFF)) { bad = true; break }
                k++
            }
            if (bad) break
            val name = String(image, pos, nameLen, Charsets.UTF_8)
            pos += nameLen + 1
            if (pos + 8 > end) break
            var offset = ul(u32(image, pos))
            val length = ul(u32(image, pos + 4))
            pos += 8
            if (offset < baseL || relative) {
                offset += baseL
                relative = true
            }
            val dataEnd = if (relative) endL else image.size.toLong()
            if (offset < baseL || offset + length > dataEnd) break
            entries.add(ResEntry(name, offset.toInt(), length.toInt()))
        }
        return ResourceDir(base, size, entries)
    }

    /** Measure the table starting at [base]; returns its span or null. */
    private fun probeTable(image: ByteArray, base: Int): Int? {
        var pos = base
        var span = 0L
        var records = 0
        while (records < 1024) {
            var nameLen = 0
            while (pos + nameLen < image.size && image[pos + nameLen] != 0.toByte()) nameLen++
            if (pos + nameLen >= image.size) return null
            if (nameLen == 0) break
            if (nameLen > 96) return null
            var bad = false
            var k = 0
            while (k < nameLen) {
                if (!isNameByte(image[pos + k].toInt() and 0xFF)) { bad = true; break }
                k++
            }
            if (bad) return null
            pos += nameLen + 1
            if (pos + 8 > image.size) return null
            val offset = ul(u32(image, pos))
            val size = ul(u32(image, pos + 4))
            pos += 8
            val baseL = base.toLong()
            val absolute = when {
                offset >= baseL && offset + size <= image.size -> offset
                baseL + offset + size <= image.size -> baseL + offset
                else -> return null
            }
            val end = absolute + size - baseL
            if (end > span) span = end
            records++
        }
        return if (records > 0) span.toInt() else null
    }

    /**
     * Locate a resource directory in an image with no section header to
     * point at it, by trying every plausible name start. A believable table
     * contains at least one recognisable asset name and only plausible
     * file names.
     */
    fun locateResources(image: ByteArray): ResourceDir? {
        var base = 0
        while (base < image.size) {
            if (isNameByte(image[base].toInt() and 0xFF)) {
                val span = probeTable(image, base)
                if (span != null) {
                    val res = parseResources(image, base, span)
                    if (res.entries.all { isAssetName(it.name) } &&
                        res.entries.any { looksLikeAsset(it.name) }
                    ) {
                        return res
                    }
                }
            }
            base++
        }
        return null
    }

    /** (offset, size) of the named section in an ELF image, if present. */
    fun resourceSectionRange(image: ByteArray, name: String): Pair<Int, Int>? {
        if (image.size < 0x34 || !isElf(image)) return null
        fun word(off: Int): Int? = if (off + 4 <= image.size) u32(image, off) else null
        fun half(off: Int): Int? = if (off + 2 <= image.size) u16(image, off) else null
        val shoff = word(0x20) ?: return null
        val shentsize = half(0x2E) ?: return null
        val shnum = half(0x30) ?: return null
        val shstrndx = half(0x32) ?: return null
        if (shentsize != 40 || shnum == 0 || shstrndx >= shnum) return null
        if (shoff.toLong() + shnum.toLong() * shentsize.toLong() > image.size) return null
        val strtabOff = word(shoff + shstrndx * shentsize + 0x10) ?: return null
        var i = 0
        while (i < shnum) {
            val header = shoff + i * shentsize
            val nameOff = word(header) ?: return null
            val secName = cstr(image, strtabOff + nameOff)
            if (secName == name) {
                val off = word(header + 0x10) ?: return null
                val size = word(header + 0x14) ?: return null
                return Pair(off, size)
            }
            i++
        }
        return null
    }

    /** Resource directory of an ELF package: the .vm_res section when it parses, else a scan. */
    fun elfResources(image: ByteArray): ResourceDir {
        val section = resourceSectionRange(image, ".vm_res")
        if (section != null) {
            val parsed = parseResources(image, section.first, section.second)
            if (!parsed.isEmpty()) return parsed
        }
        return locateResources(image) ?: ResourceDir.EMPTY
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
        // e_entry is at offset 24 (offset 20 is e_version, always 1 — reading
        // it made every ELF boot start at PC 0).
        val entry = u32(d, 24)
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
                        flags = u32(d, off + 8),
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
