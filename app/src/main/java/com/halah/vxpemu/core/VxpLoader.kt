package com.halah.vxpemu.core

import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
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
    val error: String? = null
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

    /** Returns ELF bytes for plain and zlib/gzip compressed packages, or null. */
    fun elfBytes(bytes: ByteArray): ByteArray? {
        if (isElf(bytes)) return bytes
        val inflated = tryInflate(bytes) ?: return null
        return if (isElf(inflated)) inflated else null
    }

    fun inspect(bytes: ByteArray, fileName: String): VxpInfo {
        val hint = screenHint(fileName)
        return try {
            val elf = elfBytes(bytes)
            if (elf != null) {
                val compressed = !isElf(bytes)
                parseElf(elf, fileName, bytes.size, hint, compressed)
            } else {
                val head = bytes.take(4).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
                VxpInfo(
                    fileName = fileName,
                    size = bytes.size,
                    format = "Bukan ELF/zlib yang dikenal (header: $head)",
                    isElf = false,
                    screenHint = hint,
                    strings = extractStrings(bytes)
                )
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

    private fun tryInflate(bytes: ByteArray): ByteArray? {
        if (bytes.size < 2) return null
        val first = bytes[0].toInt() and 0xFF
        return try {
            when {
                first == 0x1F && (bytes[1].toInt() and 0xFF) == 0x8B ->
                    GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
                first == 0x78 -> InflaterInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
                else -> null
            }
        } catch (e: Exception) {
            null
        }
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
