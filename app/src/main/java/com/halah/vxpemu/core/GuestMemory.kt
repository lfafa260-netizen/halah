package com.halah.vxpemu.core

/**
 * Sparse 4 KiB-page guest memory. ELF segments can be linked anywhere in the
 * 32-bit address space, so a flat array indexed by the raw address is not
 * reliable. Pages are allocated on demand; untouched memory reads as zero.
 * A one-entry page cache keeps the common sequential-access case fast.
 */
class GuestMemory {
    private val pages = HashMap<Int, ByteArray>()
    private var lastIndex = Int.MIN_VALUE
    private var lastPage: ByteArray? = null

    /**
     * Platform-owned word (the vm_get_sym_entry resolver slot). The guest's
     * startup relocation/BSS clear would otherwise zero it and every lazy
     * import would jump to address 0; firmware reserves the word, so guest
     * writes to it are dropped. Host writes go through [protectWord] and the
     * per-frame re-publish in MreMachine (which is a no-op once protected,
     * the value is already there).
     */
    private var protectedAddr = Int.MIN_VALUE

    fun clear() {
        pages.clear()
        lastIndex = Int.MIN_VALUE
        lastPage = null
        protectedAddr = Int.MIN_VALUE
    }

    /** Publish [value] at [addr] and make the word read-only for the guest. */
    fun protectWord(addr: Int, value: Int) {
        protectedAddr = addr
        write32Unchecked(addr, value)
    }

    private fun isProtected(addr: Int) = addr == protectedAddr

    private fun write32Unchecked(addr: Int, value: Int) {
        write8Unchecked(addr, value)
        write8Unchecked(addr + 1, value ushr 8)
        write8Unchecked(addr + 2, value ushr 16)
        write8Unchecked(addr + 3, value ushr 24)
    }

    private fun write8Unchecked(addr: Int, value: Int) {
        val index = addr ushr 12
        pageForWrite(index)[addr and 0xFFF] = value.toByte()
    }

    private fun pageForWrite(index: Int): ByteArray {
        if (index == lastIndex) {
            val p = lastPage
            if (p != null) return p
        }
        val p = pages.getOrPut(index) { ByteArray(PAGE_SIZE) }
        lastIndex = index
        lastPage = p
        return p
    }

    fun read8(addr: Int): Int {
        val index = addr ushr 12
        val offset = addr and 0xFFF
        val p: ByteArray? = if (index == lastIndex) lastPage else pages[index]
        if (p == null) return 0
        return p[offset].toInt() and 0xFF
    }

    fun write8(addr: Int, value: Int) {
        if (isProtected(addr)) return
        write8Unchecked(addr, value)
    }

    fun read16(addr: Int): Int = read8(addr) or (read8(addr + 1) shl 8)

    fun write16(addr: Int, value: Int) {
        if (isProtected(addr) || isProtected(addr + 1)) return
        write8Unchecked(addr, value)
        write8Unchecked(addr + 1, value ushr 8)
    }

    fun read32(addr: Int): Int =
        read8(addr) or (read8(addr + 1) shl 8) or (read8(addr + 2) shl 16) or (read8(addr + 3) shl 24)

    fun write32(addr: Int, value: Int) {
        val p = protectedAddr
        if (addr <= p && p < addr + 4) return
        write32Unchecked(addr, value)
    }

    fun readBytes(addr: Int, length: Int): ByteArray {
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val cur = addr + done
            val index = cur ushr 12
            val offset = cur and 0xFFF
            val chunk = minOf(length - done, PAGE_SIZE - offset)
            val p: ByteArray? = if (index == lastIndex) lastPage else pages[index]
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
        val zeros = ByteArray(PAGE_SIZE)
        while (done < length) {
            val cur = addr + done
            val index = cur ushr 12
            val offset = cur and 0xFFF
            val chunk = minOf(length - done, PAGE_SIZE - offset)
            System.arraycopy(zeros, 0, pageForWrite(index), offset, chunk)
            done += chunk
        }
    }

    companion object {
        const val PAGE_SIZE = 4096
    }
}
