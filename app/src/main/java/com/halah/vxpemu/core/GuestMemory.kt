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

    /**
     * Composite the described 565 layers (guest RAM addresses in [addrs])
     * into [argb] natively. [prev] is the previously presented frame used
     * for change detection (null = track against the buffer itself).
     * Returns intArrayOf(changed?1:0, firstRow, lastRow).
     */
    fun compose(
        argb: IntArray, prev: IntArray?, sw: Int, sh: Int, fullClear: Boolean,
        xs: IntArray, ys: IntArray, ws: IntArray, hs: IntArray,
        addrs: IntArray, keys: IntArray, alphas: IntArray
    ): IntArray = nativeCompose(
        handle, argb, prev, sw, sh, fullClear, xs, ys, ws, hs, addrs, keys, alphas
    )

    /** Native 565 rectangle copy/blend between guest surfaces (pre-clipped). */
    fun blit565(
        dst: Int, dstStride: Int, src: Int, srcStride: Int,
        dx: Int, dy: Int, sx: Int, sy: Int, w: Int, h: Int, key: Int, alpha: Int
    ) = nativeBlit565(handle, dst, dstStride, src, srcStride, dx, dy, sx, sy, w, h, key, alpha)

    /** Native solid fill of a 565 guest surface rectangle (pre-clipped). */
    fun fill565(addr: Int, stride: Int, x: Int, y: Int, w: Int, h: Int, color: Int) =
        nativeFill565(handle, addr, stride, x, y, w, h, color)

    /** Push a rectangle of a host 565 buffer into guest RAM (layer sync). */
    fun pushShortsRect(
        addr: Int, dstStride: Int, src: ShortArray, srcStride: Int,
        x: Int, y: Int, w: Int, h: Int
    ) = nativePushRect(handle, addr, dstStride, src, srcStride, x, y, w, h)

    /** Native horizontally mirrored blit between guest surfaces (pre-clipped). */
    fun mirror565(
        dst: Int, dstStride: Int, src: Int, srcStride: Int,
        dx: Int, dy: Int, sx: Int, sy: Int, w: Int, h: Int
    ) = nativeMirror565(handle, dst, dstStride, src, srcStride, dx, dy, sx, sy, w, h)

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

    private external fun nativeCompose(
        handle: Long, argb: IntArray, prev: IntArray?, sw: Int, sh: Int,
        fullClear: Boolean, xs: IntArray, ys: IntArray, ws: IntArray,
        hs: IntArray, addrs: IntArray, keys: IntArray, alphas: IntArray
    ): IntArray

    private external fun nativeBlit565(
        handle: Long, dst: Int, dstStride: Int, src: Int, srcStride: Int,
        dx: Int, dy: Int, sx: Int, sy: Int, w: Int, h: Int, key: Int, alpha: Int
    )

    private external fun nativeFill565(
        handle: Long, addr: Int, stride: Int, x: Int, y: Int, w: Int, h: Int, color: Int
    )

    private external fun nativePushRect(
        handle: Long, addr: Int, dstStride: Int, src: ShortArray, srcStride: Int,
        x: Int, y: Int, w: Int, h: Int
    )

    /**
     * Format-converting blit backed by the vendored MREmu C++ core
     * (mremu/Blt.cpp master_blt). Returns false when the request cannot be
     * staged, so callers fall back to the Kotlin loop.
     */
    fun blitRgba(
        dst: Int, dstStride: Int, dstH: Int, dstFmt: Int, dstTrans: Int,
        src: Int, srcStride: Int, srcH: Int, srcFmt: Int, srcTrans: Int,
        dx: Int, dy: Int, sx: Int, sy: Int, w: Int, h: Int,
        alpha: Int, hasAlpha: Boolean
    ): Boolean = nativeBltRgba(
        handle, dst, dstStride, dstH, dstFmt, dstTrans,
        src, srcStride, srcH, srcFmt, srcTrans,
        dx, dy, sx, sy, w, h, alpha, if (hasAlpha) 1 else 0
    )

    private external fun nativeBltRgba(
        handle: Long, dst: Int, dstStride: Int, dstH: Int, dstFmt: Int, dstTrans: Int,
        src: Int, srcStride: Int, srcH: Int, srcFmt: Int, srcTrans: Int,
        dx: Int, dy: Int, sx: Int, sy: Int, w: Int, h: Int,
        alpha: Int, hasAlpha: Int
    ): Boolean

    private external fun nativeMirror565(
        handle: Long, dst: Int, dstStride: Int, src: Int, srcStride: Int,
        dx: Int, dy: Int, sx: Int, sy: Int, w: Int, h: Int
    )

    companion object {
        const val PAGE_SIZE = 4096

        init {
            System.loadLibrary("halah_engine")
        }
    }
}
