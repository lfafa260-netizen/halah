package com.halah.vxpemu.core

/**
 * Guest RAM facade over the native C engine (app/src/main/cpp/halah_engine.c).
 *
 * The page table, protected resolver word and bulk transfers that used to be
 * interpreted in Kotlin now run in native code for speed; this class keeps the
 * exact same API and semantics so the rest of the machine is unchanged
 * (including the write8 protected-word quirk: only the exact protected
 * address is dropped).
 *
 * The native Engine lives for the process lifetime, like the previous Kotlin
 * object graph: the app runs a single machine, created once by MreMachine.
 */
class GuestMemory {

    internal val handle: Long = nativeCreate()

    fun clear() = nativeClear(handle)

    fun protectWord(addr: Int, value: Int) = nativeProtectWord(handle, addr, value)

    fun read8(addr: Int): Int = nativeRead8(handle, addr)

    fun write8(addr: Int, value: Int) = nativeWrite8(handle, addr, value)

    fun read16(addr: Int): Int = nativeRead16(handle, addr)

    fun write16(addr: Int, value: Int) = nativeWrite16(handle, addr, value)

    fun read32(addr: Int): Int = nativeRead32(handle, addr)

    fun write32(addr: Int, value: Int) = nativeWrite32(handle, addr, value)

    fun readBytes(addr: Int, length: Int): ByteArray = nativeReadBytes(handle, addr, length)

    fun writeBytes(addr: Int, src: ByteArray, srcOffset: Int, length: Int) =
        nativeWriteBytes(handle, addr, src, srcOffset, length)

    fun writeBytes(addr: Int, src: ByteArray) = writeBytes(addr, src, 0, src.size)

    fun fillZero(addr: Int, length: Int) = nativeFillZero(handle, addr, length)

    fun readShortsInto(addr: Int, out: ShortArray) = nativeReadShorts(handle, addr, out)

    fun writeShorts(addr: Int, src: ShortArray) = nativeWriteShorts(handle, addr, src)

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeClear(handle: Long)
    private external fun nativeProtectWord(handle: Long, addr: Int, value: Int)
    private external fun nativeRead8(handle: Long, addr: Int): Int
    private external fun nativeRead16(handle: Long, addr: Int): Int
    private external fun nativeRead32(handle: Long, addr: Int): Int
    private external fun nativeWrite8(handle: Long, addr: Int, value: Int)
    private external fun nativeWrite16(handle: Long, addr: Int, value: Int)
    private external fun nativeWrite32(handle: Long, addr: Int, value: Int)
    private external fun nativeReadBytes(handle: Long, addr: Int, length: Int): ByteArray
    private external fun nativeWriteBytes(
        handle: Long, addr: Int, src: ByteArray, offset: Int, length: Int
    )

    private external fun nativeFillZero(handle: Long, addr: Int, length: Int)
    private external fun nativeReadShorts(handle: Long, addr: Int, out: ShortArray)
    private external fun nativeWriteShorts(handle: Long, addr: Int, src: ShortArray)

    companion object {
        const val PAGE_SIZE = 4096

        init {
            System.loadLibrary("halah_engine")
        }
    }
}
