package com.halah.vxpemu.core

/**
 * Sparse 4 KiB-page guest memory. ELF segments can be linked anywhere in the
 * 32-bit address space, so a flat array indexed by the raw address is not
 * reliable. Pages are allocated on demand; untouched memory reads as zero.
 *
 * Performance notes (this sits on the interpreter's hottest path):
 *  - Pages live in an open-addressing int-keyed table — no `HashMap<Int, …>`
 *    boxing/allocation per access.
 *  - A 4-entry direct-mapped cache keeps sequential code/data/data-stream
 *    working sets in plain array reads.
 *  - 16/32-bit accesses that stay inside one page assemble directly from
 *    the page bytes; canvas sync/fill uses bulk short transfers.
 */
class GuestMemory {
    private var tableKeys = IntArray(INITIAL_CAPACITY) { EMPTY_KEY }
    private var tableVals = arrayOfNulls<ByteArray>(INITIAL_CAPACITY)
    private var tableMask = INITIAL_CAPACITY - 1
    private var tableCount = 0

    private val cacheTags = IntArray(CACHE_SLOTS) { EMPTY_KEY }
    private val cachePages = arrayOfNulls<ByteArray>(CACHE_SLOTS)

    /**
     * Platform-owned word (the vm_get_sym_entry resolver slot). The guest's
     * startup relocation/BSS clear would otherwise zero it and every lazy
     * import would jump to address 0; firmware reserves the word, so guest
     * writes to it are dropped. Host writes go through [protectWord] and the
     * per-frame re-publish in MreMachine (which is a no-op once protected,
     * the value is already there).
     */
    private var protectedAddr = Int.MIN_VALUE
    private val zeroPage = ByteArray(PAGE_SIZE)

    fun clear() {
        tableKeys.fill(EMPTY_KEY)
        tableVals.fill(null)
        tableCount = 0
        cacheTags.fill(EMPTY_KEY)
        cachePages.fill(null)
        protectedAddr = Int.MIN_VALUE
    }

    /** Publish [value] at [addr] and make the word read-only for the guest. */
    fun protectWord(addr: Int, value: Int) {
        protectedAddr = addr
        write32Unchecked(addr, value)
    }

    private fun isProtected(addr: Int) = addr == protectedAddr

    private fun slotOf(index: Int): Int {
        var slot = (index * 2654435761.toInt()) and tableMask
        while (true) {
            val k = tableKeys[slot]
            if (k == EMPTY_KEY || k == index) return slot
            slot = (slot + 1) and tableMask
        }
    }

    private fun pageForRead(index: Int): ByteArray? {
        val cs = index and (CACHE_SLOTS - 1)
        if (cacheTags[cs] == index) return cachePages[cs]
        val slot = slotOf(index)
        if (tableKeys[slot] != index) return null
        val p = tableVals[slot]
        if (p != null) {
            cacheTags[cs] = index
            cachePages[cs] = p
        }
        return p
    }

    private fun pageForWrite(index: Int): ByteArray {
        val cs = index and (CACHE_SLOTS - 1)
        if (cacheTags[cs] == index) {
            val cached = cachePages[cs]
            if (cached != null) return cached
        }
        if (tableCount + 1 > tableKeys.size * 7 / 10) grow()
        val slot = slotOf(index)
        var p = tableVals[slot]
        if (p == null) {
            p = ByteArray(PAGE_SIZE)
            tableKeys[slot] = index
            tableVals[slot] = p
            tableCount++
        }
        cacheTags[cs] = index
        cachePages[cs] = p
        return p
    }

    private fun grow() {
        val oldKeys = tableKeys
        val oldVals = tableVals
        val newCap = oldKeys.size * 2
        tableKeys = IntArray(newCap) { EMPTY_KEY }
        tableVals = arrayOfNulls(newCap)
        tableMask = newCap - 1
        tableCount = 0
        var i = 0
        while (i < oldKeys.size) {
            val k = oldKeys[i]
            if (k != EMPTY_KEY) {
                val s = slotOf(k)
                tableKeys[s] = k
                tableVals[s] = oldVals[i]
                tableCount++
            }
            i++
        }
        cacheTags.fill(EMPTY_KEY)
        cachePages.fill(null)
    }

    fun read8(addr: Int): Int {
        val p = pageForRead(addr ushr 12) ?: return 0
        return p[addr and 0xFFF].toInt() and 0xFF
    }

    private fun write8Unchecked(addr: Int, value: Int) {
        pageForWrite(addr ushr 12)[addr and 0xFFF] = value.toByte()
    }

    fun write8(addr: Int, value: Int) {
        if (isProtected(addr)) return
        write8Unchecked(addr, value)
    }

    fun read16(addr: Int): Int {
        val off = addr and 0xFFF
        if (off < 0xFFF) {
            val p = pageForRead(addr ushr 12) ?: return 0
            return (p[off].toInt() and 0xFF) or ((p[off + 1].toInt() and 0xFF) shl 8)
        }
        return read8(addr) or (read8(addr + 1) shl 8)
    }

    fun write16(addr: Int, value: Int) {
        if (isProtected(addr) || isProtected(addr + 1)) return
        val off = addr and 0xFFF
        if (off < 0xFFF) {
            val p = pageForWrite(addr ushr 12)
            p[off] = value.toByte()
            p[off + 1] = (value ushr 8).toByte()
            return
        }
        write8Unchecked(addr, value)
        write8Unchecked(addr + 1, value ushr 8)
    }

    fun read32(addr: Int): Int {
        val off = addr and 0xFFF
        if (off <= 0xFFC) {
            val p = pageForRead(addr ushr 12) ?: return 0
            return (p[off].toInt() and 0xFF) or
                ((p[off + 1].toInt() and 0xFF) shl 8) or
                ((p[off + 2].toInt() and 0xFF) shl 16) or
                ((p[off + 3].toInt() and 0xFF) shl 24)
        }
        return read8(addr) or (read8(addr + 1) shl 8) or
            (read8(addr + 2) shl 16) or (read8(addr + 3) shl 24)
    }

    fun write32(addr: Int, value: Int) {
        val p = protectedAddr
        if (addr <= p && p < addr + 4) return
        write32Unchecked(addr, value)
    }

    private fun write32Unchecked(addr: Int, value: Int) {
        val off = addr and 0xFFF
        if (off <= 0xFFC) {
            val p = pageForWrite(addr ushr 12)
            p[off] = value.toByte()
            p[off + 1] = (value ushr 8).toByte()
            p[off + 2] = (value ushr 16).toByte()
            p[off + 3] = (value ushr 24).toByte()
            return
        }
        write8Unchecked(addr, value)
        write8Unchecked(addr + 1, value ushr 8)
        write8Unchecked(addr + 2, value ushr 16)
        write8Unchecked(addr + 3, value ushr 24)
    }

    fun readBytes(addr: Int, length: Int): ByteArray {
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val cur = addr + done
            val index = cur ushr 12
            val offset = cur and 0xFFF
            val chunk = minOf(length - done, PAGE_SIZE - offset)
            val p = pageForRead(index)
            if (p != null) {
                System.arraycopy(p, offset, out, done, chunk)
            }
            done += chunk
        }
        return out
    }

    fun writeBytes(addr: Int, src: ByteArray, srcOffset: Int, length: Int) {
        var done = 0
        while (done < length) {
            val cur = addr + done
            val index = cur ushr 12
            val offset = cur and 0xFFF
            val chunk = minOf(length - done, PAGE_SIZE - offset)
            System.arraycopy(src, srcOffset + done, pageForWrite(index), offset, chunk)
            done += chunk
        }
    }

    fun writeBytes(addr: Int, src: ByteArray) = writeBytes(addr, src, 0, src.size)

    fun fillZero(addr: Int, length: Int) {
        var done = 0
        while (done < length) {
            val cur = addr + done
            val index = cur ushr 12
            val offset = cur and 0xFFF
            val chunk = minOf(length - done, PAGE_SIZE - offset)
            System.arraycopy(zeroPage, 0, pageForWrite(index), offset, chunk)
            done += chunk
        }
    }

    /** Bulk little-endian 16-bit read (guest canvas read-back). Missing pages read as zero. */
    fun readShortsInto(addr: Int, out: ShortArray) {
        var i = 0
        while (i < out.size) {
            val cur = addr + i * 2
            val off = cur and 0xFFF
            if (off < 0xFFE) {
                val p = pageForRead(cur ushr 12)
                if (p == null) {
                    out[i] = 0
                    i++
                    continue
                }
                var j = off
                while (j < 0xFFE && i < out.size) {
                    out[i] = ((p[j].toInt() and 0xFF) or
                        ((p[j + 1].toInt() and 0xFF) shl 8)).toShort()
                    i++
                    j += 2
                }
            } else {
                out[i] = read16(cur).toShort()
                i++
            }
        }
    }

    /** Bulk little-endian 16-bit write (guest canvas fill). Honours the protected word. */
    fun writeShorts(addr: Int, src: ShortArray) {
        val p = protectedAddr
        val endExclusive = addr.toLong() + src.size.toLong() * 2
        if (addr <= p && p.toLong() < endExclusive) {
            var i = 0
            while (i < src.size) {
                write16(addr + i * 2, src[i].toInt() and 0xFFFF)
                i++
            }
            return
        }
        var i = 0
        while (i < src.size) {
            val cur = addr + i * 2
            val off = cur and 0xFFF
            if (off < 0xFFE) {
                val pg = pageForWrite(cur ushr 12)
                var j = off
                while (j < 0xFFE && i < src.size) {
                    val v = src[i].toInt() and 0xFFFF
                    pg[j] = v.toByte()
                    pg[j + 1] = (v ushr 8).toByte()
                    i++
                    j += 2
                }
            } else {
                write16(cur, src[i].toInt() and 0xFFFF)
                i++
            }
        }
    }

    companion object {
        const val PAGE_SIZE = 4096
        private const val INITIAL_CAPACITY = 1024
        private const val CACHE_SLOTS = 4
        private const val EMPTY_KEY = Int.MIN_VALUE
    }
}
