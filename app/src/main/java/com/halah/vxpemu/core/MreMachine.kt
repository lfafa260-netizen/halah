package com.halah.vxpemu.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.io.File
import java.io.RandomAccessFile
import java.util.Calendar
import java.util.Collections
import java.util.Locale
import kotlin.random.Random

/**
 * Host side of the MRE runtime.
 *
 * The guest is a position-independent ARM ELF that finds every platform
 * service by name through vm_get_sym_entry() (passed in R0 to the ELF entry
 * point, see ArmCpu). This machine assigns each requested vm_* name a small
 * trampoline slot in the API region; calling a slot traps back here, where
 * the service is implemented against: a 240x320 (or filename-hinted) screen,
 * a guest heap, an in-app virtual file system for guest save files, and an
 * event loop that delivers CREATE / PAINT / keypad / timer callbacks to the
 * callbacks the guest registers.
 *
 * Compatibility is experimental (v1.0.0): unknown vm_* services return 0 and
 * are logged once, so a tester can report exactly what a game needs next.
 * Audio and networking are stubs for now.
 */
class MreMachine(
    private val context: Context,
    private val vxpFile: File?,
    private val demo: Boolean,
    private val onLog: (String) -> Unit
) {
    companion object {
        const val MSG_PAINT = 1
        const val MSG_ACTIVE = 2
        const val MSG_INACTIVE = 3
        const val MSG_CREATE = 4
        const val MSG_QUIT = 5
        const val MSG_KEY = 6
        const val KEY_EVENT_DOWN = 0
        const val KEY_EVENT_UP = 1

        // Key codes delivered to the guest keypad callback. Experimental
        // mapping (digits first, then navigation) — see README.
        const val KEY_0 = 0
        const val KEY_1 = 1
        const val KEY_2 = 2
        const val KEY_3 = 3
        const val KEY_4 = 4
        const val KEY_5 = 5
        const val KEY_6 = 6
        const val KEY_7 = 7
        const val KEY_8 = 8
        const val KEY_9 = 9
        const val KEY_STAR = 10
        const val KEY_HASH = 11
        const val KEY_UP = 12
        const val KEY_DOWN = 13
        const val KEY_LEFT = 14
        const val KEY_RIGHT = 15
        const val KEY_LSK = 16
        const val KEY_RSK = 17
        const val KEY_OK = 18
        const val KEY_CALL = 19
        const val KEY_END = 20

        private const val HEAP_BASE = 0x20000000
        private const val HEAP_LIMIT = 0x24000000
        private const val STACK_TOP = 0x30080000.toInt()
        private const val SLICE = 60_000
        private const val MAX_COPY = 16 * 1024 * 1024
    }

    val memory = GuestMemory()
    val cpu = ArmCpu(memory, { slotOffset -> handleApiTrap(slotOffset) }, { msg -> log(msg) })

    var screenW = 240
        private set
    var screenH = 320
        private set
    var frameBitmap: Bitmap = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        private set

    val instructionCount: Long get() = cpu.instructions
    val haltReasonText: String get() = cpu.haltReason
    val isHalted: Boolean get() = cpu.halted

    private var pixels = IntArray(240 * 320) { 0xFF000000.toInt() }
    private var booted = false
    private var fatal = false
    private var loadBase = 0

    // vm_* symbol slots (slot 0 is vm_get_sym_entry itself)
    private val apiSlots = HashMap<String, Int>()
    private val slotNames = HashMap<Int, String>()
    private var nextSlot = 1

    // guest heap
    private var heapNext = HEAP_BASE
    private val allocSizes = HashMap<Int, Int>()
    private val freeBlocks = mutableListOf<Pair<Int, Int>>()

    // layers / canvas
    private var canvasAddr = 0
    private var flatResolverAddr = 0
    private var canvasW = 0
    private var canvasH = 0

    // guest callbacks & events
    private var sysevtCb = 0
    private var kbdCb = 0
    private var timerCb = 0
    private var penCb = 0
    private var createSent = false
    private var callingGuest = false
    private var waitingRequested = false
    private var exitRequested = false
    private var lastPaintAt = 0L
    private var timerEnabled = false
    private var timerId = 1
    private var timerIntervalMs = 100L
    private var nextTimerAt = 0L
    private val pendingKeys = java.util.concurrent.ConcurrentLinkedQueue<Pair<Int, Boolean>>()
    private val pressedKeys: MutableSet<Int> = Collections.synchronizedSet(HashSet<Int>())

    // guest files
    private val guestFsDir: File = File(context.filesDir, "guestfs")
    private val openFiles = HashMap<Int, RandomAccessFile>()
    private var nextFileHandle = 100

    // misc host state
    private val random = Random(System.nanoTime())
    private val logOnceKeys = HashSet<String>()
    private val unknownCounts = HashMap<String, Int>()
    private var logHaltShown = false

    // text rendering cache
    private var textCacheLine: String? = null
    private var textCacheBitmap: Bitmap? = null
    private var textCachePixels: IntArray? = null
    private var textCacheW = 0
    private var textCacheH = 0

    // demo mode
    private var demoX = 100
    private var demoY = 140
    private var demoFrame = 0

    init {
        guestFsDir.mkdirs()
        apiSlots["vm_get_sym_entry"] = 0
        slotNames[0] = "vm_get_sym_entry"
        presentPixels()
    }

    // ---------------- public control ----------------

    fun start() {
        if (!booted) boot()
    }

    fun resetMachine() {
        for ((_, raf) in openFiles) try { raf.close() } catch (e: Exception) { /* ignore */ }
        openFiles.clear()
        nextFileHandle = 100
        memory.clear()
        cpu.reset()
        apiSlots.clear()
        slotNames.clear()
        apiSlots["vm_get_sym_entry"] = 0
        slotNames[0] = "vm_get_sym_entry"
        nextSlot = 1
        heapNext = HEAP_BASE
        allocSizes.clear()
        freeBlocks.clear()
        canvasAddr = 0
        flatResolverAddr = 0
        canvasW = 0
        canvasH = 0
        sysevtCb = 0; kbdCb = 0; timerCb = 0; penCb = 0
        createSent = false
        callingGuest = false
        waitingRequested = false
        exitRequested = false
        timerEnabled = false
        pendingKeys.clear()
        pressedKeys.clear()
        fatal = false
        booted = false
        logHaltShown = false
        pixels.fill(0xFF000000.toInt())
        presentPixels()
        boot()
    }

    fun pressKey(code: Int, down: Boolean) {
        if (down) pressedKeys.add(code) else pressedKeys.remove(code)
        pendingKeys.offer(Pair(code, down))
    }

    fun tick() {
        if (demo) {
            if (!booted) boot()
            demoTick()
            return
        }
        if (!booted) {
            boot()
            return
        }
        if (fatal) return
        if (!cpu.halted) {
            // The guest startup relocation/BSS clear may overwrite the
            // resolver slot; re-publish vm_get_sym_entry every frame.
            if (flatResolverAddr != 0) {
                memory.write32(flatResolverAddr, ArmCpu.API_BASE)
            }
            cpu.runSlice(SLICE)
            return
        }
        when (cpu.haltReason) {
            "guest returned", "waiting" -> deliverNextEvent()
            "exit" -> {
                if (!logHaltShown) {
                    logHaltShown = true
                    log("Game memanggil exit. Tekan Ulang untuk menjalankan lagi.")
                }
            }
            else -> {
                if (cpu.haltReason.isNotEmpty() && !logHaltShown) {
                    logHaltShown = true
                    log("Guest berhenti: ${cpu.haltReason} (instruksi: ${cpu.instructions}). Tekan Ulang setelah reset, atau kirim log ini sebagai laporan bug.")
                }
            }
        }
    }

    // ---------------- boot / loader ----------------

    private fun boot() {
        booted = true
        if (demo) {
            demoX = 100; demoY = 140; demoFrame = 0
            log("Mode demo: gerakkan kotak dengan D-Pad, tombol OK mengubahnya.")
            return
        }
        val f = vxpFile
        if (f == null) {
            fatal = true
            log("Tidak ada file game.")
            return
        }
        val bytes = try {
            f.readBytes()
        } catch (e: Exception) {
            fatal = true
            log("Gagal membaca ${f.name}: ${e.message}")
            return
        }
        val loaded = when (val result = VxpLoader.loadPackage(bytes, f.name)) {
            is LoadResult.Ok -> result.pkg
            is LoadResult.Fail -> {
                fatal = true
                val head = bytes.take(4).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
                drawMessage(
                    "Format .vxp tidak didukung",
                    "Header: $head",
                    result.reason.take(90)
                )
                log("Format tidak dikenal (header $head): ${result.reason}")
                return
            }
        }
        val info = loaded.info
        val hint = info.screenHint ?: info.tagResolution
        if (hint != null && (hint.first != screenW || hint.second != screenH)) {
            resizeScreen(hint.first, hint.second)
            log("Layar mengikuti ${if (info.screenHint != null) "nama file" else "tag resolusi"}: ${hint.first}x${hint.second}")
        }
        if (loaded.flat != null) {
            bootFlat(loaded, f.name)
            return
        }
        val elf = loaded.image
        var minVaddr = Int.MAX_VALUE
        for (seg in info.segments) {
            if (seg.type != 1) continue
            if (seg.vaddr.toLong() and 0xFFFFFFFFL < minVaddr.toLong() and 0xFFFFFFFFL) {
                // track minimum as unsigned via long compare below
            }
            if (minVaddr == Int.MAX_VALUE || (seg.vaddr.toLong() and 0xFFFFFFFFL) < (minVaddr.toLong() and 0xFFFFFFFFL)) {
                minVaddr = seg.vaddr
            }
            val len = minOf(seg.fileSz, (elf.size - seg.offset).coerceAtLeast(0))
            if (len > 0 && seg.offset >= 0) {
                memory.writeBytes(seg.vaddr, elf, seg.offset, len)
            }
        }
        loadBase = if (minVaddr == Int.MAX_VALUE) 0 else minVaddr
        applyRelocations(info, elf)

        val entry = when {
            info.entry != 0 -> info.entry
            info.symbols["vm_main"] != null -> info.symbols["vm_main"]!!
            info.symbols["_start"] != null -> info.symbols["_start"]!!
            info.symbols["main"] != null -> info.symbols["main"]!!
            else -> 0
        }
        if (entry == 0) {
            fatal = true
            drawMessage("Entry point tidak ditemukan", "File ELF tanpa entry/vm_main.", "Game ini pakai format boot lain.")
            log("ELF tidak punya entry point dan simbol vm_main/_start/main.")
            return
        }
        // Boot protocol (firmware): R9 = data base just above the image,
        // five-word boot block at R9-0x80 [SP, vm_get_sym_entry, heap_base,
        // heap_limit, stack_size], R0 = vm_get_sym_entry slot (also the
        // gcc_entry first argument), SP = guest stack, LR = exit sentinel.
        val initArray = info.sectionByName(".init_array")
        val imageEnd = info.segments.filter { it.type == 1 }
            .map { (it.vaddr.toLong() and 0xFFFFFFFFL) + (it.memSz.toLong() and 0xFFFFFFFFL) }
            .maxOrNull() ?: 0L
        val dataBase = if (imageEnd in 1..0x7E000000L) {
            ((((imageEnd + 3) and 0xFFFFFFFCL) + 0x80L).toInt())
        } else 0
        if (dataBase != 0) writeBootBlock(dataBase, dataBase)
        cpu.r[9] = dataBase
        cpu.r[13] = STACK_TOP
        cpu.r[14] = ArmCpu.EXIT_ADDR
        cpu.r[15] = entry and 0xFFFFFFFE.toInt()
        cpu.thumb = (entry and 1) == 1
        cpu.r[0] = ArmCpu.API_BASE // slot 0: vm_get_sym_entry
        cpu.r[1] = initArray?.addr ?: 0
        cpu.r[2] = if (initArray != null && initArray.entrySize > 0) initArray.size / initArray.entrySize else 0
        log(
            "Boot ${f.name} (${VxpLoader.formatSize(bytes.size)}, ${info.format}) " +
                "entry=0x${entry.toString(16)} segmen=${info.segments.count { it.type == 1 }} " +
                "vm_main=${info.symbols["vm_main"]?.let { "0x" + it.toString(16) } ?: "-"} " +
                "layar=${screenW}x$screenH"
        )
    }

    /** Five-word boot argument block below the data segment + idle words above SP. */
    private fun writeBootBlock(dataBase: Int, heapBase: Int) {
        if (dataBase == 0) return
        val stackSize = 128 * 1024
        val heapLimit = maxOf(heapBase, STACK_TOP - stackSize)
        val argsBase = dataBase - 0x80
        val words = intArrayOf(STACK_TOP, ArmCpu.API_BASE, heapBase, heapLimit, stackSize)
        for (i in words.indices) {
            memory.write32(argsBase + i * 4, words[i])
        }
        for (i in 0..3) {
            memory.write32(STACK_TOP + i * 4, ArmCpu.EXIT_ADDR)
        }
    }

    /**
     * Boot a compressed flat image (no ELF header): read-only code mapped at
     * the image base, writable data relocated to the R9 static base with the
     * initialised copy left at its link address (the startup stub copies it),
     * BSS zero tail, resolver slot published with vm_get_sym_entry.
     */
    private fun bootFlat(loaded: LoadedPackage, fileName: String) {
        val flat = loaded.flat ?: return
        val image = loaded.image
        val imageBase = 0x00100000
        memory.writeBytes(imageBase, image)
        val roEnd = imageBase + flat.roSize
        val alignedBoot = (roEnd + flat.rwSize + 3) and 0xFFFFFFFC.toInt()
        val dataBase = alignedBoot + 0x80
        if (flat.rwSize > 0) {
            memory.writeBytes(dataBase, image, flat.roSize, flat.rwSize)
        }
        val heapBase = dataBase + flat.rwSize + flat.bssSize
        writeBootBlock(dataBase, heapBase)
        val slot = VxpLoader.findFlatResolverSlot(image)
        flatResolverAddr = if (slot != null && slot in 0..0x100000) dataBase + slot else 0
        if (flatResolverAddr != 0) {
            memory.write32(flatResolverAddr, ArmCpu.API_BASE)
        }
        cpu.r[9] = dataBase
        cpu.r[0] = ArmCpu.API_BASE // vm_get_sym_entry slot
        cpu.r[1] = 0
        cpu.r[2] = 0
        cpu.r[13] = STACK_TOP
        cpu.r[14] = ArmCpu.EXIT_ADDR
        cpu.r[15] = imageBase
        cpu.thumb = false
        log(
            "Boot flat terkompresi $fileName (${loaded.formatDesc}) " +
                "RO=${flat.roSize} RW=${flat.rwSize} BSS=${flat.bssSize} " +
                "dataBase=0x${dataBase.toString(16)} resolverSlot=${slot?.let { "0x" + it.toString(16) } ?: "-"} " +
                "layar=${screenW}x$screenH"
        )
    }

    private fun applyRelocations(info: VxpInfo, elf: ByteArray) {
        val dyn = info.segments.firstOrNull { it.type == 2 } ?: return
        fun elfU32(off: Int): Int =
            (elf[off].toInt() and 0xFF) or ((elf[off + 1].toInt() and 0xFF) shl 8) or
                ((elf[off + 2].toInt() and 0xFF) shl 16) or ((elf[off + 3].toInt() and 0xFF) shl 24)

        var relAddr = 0; var relSz = 0
        var relaAddr = 0; var relaSz = 0
        var jmpRel = 0; var pltRelSz = 0; var pltIsRela = false
        var symTab = 0; var strTab = 0; var symEnt = 16
        var off = dyn.offset
        val end = minOf(dyn.offset + dyn.fileSz, elf.size)
        while (off + 8 <= end) {
            val tag = elfU32(off)
            val value = elfU32(off + 4)
            when (tag) {
                0 -> break
                17 -> relAddr = value
                18 -> relSz = value
                7 -> relaAddr = value
                8 -> relaSz = value
                23 -> jmpRel = value
                2 -> pltRelSz = value
                20 -> pltIsRela = value == 18
                6 -> symTab = value
                5 -> strTab = value
                11 -> symEnt = if (value > 0) value else 16
            }
            off += 8
        }

        fun applyRange(start: Int, size: Int, isRela: Boolean) {
            if (start == 0 || size <= 0) return
            val ent = if (isRela) 12 else 8
            var a = start
            val e = start + size
            var count = 0
            while (a + ent <= e) {
                val fix = memory.read32(a)
                val infoWord = memory.read32(a + 4)
                val addend = if (isRela) memory.read32(a + 8) else 0
                val sym = (infoWord ushr 8) and 0xFFFFFF
                val type = infoWord and 0xFF
                var symValue = 0
                if (sym != 0 && symTab != 0) {
                    val entryAddr = symTab + sym * symEnt
                    val nameOff = memory.read32(entryAddr)
                    val symName = if (strTab != 0) readAnsi(strTab + nameOff) else ""
                    symValue = if (symName.startsWith("vm_")) {
                        trampolineFor(symName)
                    } else {
                        memory.read32(entryAddr + 4)
                    }
                }
                val value = when (type) {
                    0 -> memory.read32(fix)
                    2 -> symValue + addend // R_ARM_ABS32
                    23 -> loadBase + addend // R_ARM_RELATIVE
                    21 -> symValue // R_ARM_GLOB_DAT
                    22 -> symValue // R_ARM_JUMP_SLOT
                    else -> {
                        logOnce("reloc$type", "Relokasi ARM tipe $type dilewati (fix 0x${fix.toString(16)})")
                        memory.read32(fix)
                    }
                }
                memory.write32(fix, value)
                count++
                a += ent
            }
            if (count > 0) log("Relokasi: $count entri diterapkan")
        }

        applyRange(relAddr, relSz, false)
        applyRange(relaAddr, relaSz, true)
        applyRange(jmpRel, pltRelSz, pltIsRela)
    }

    // ---------------- screen ----------------

    private fun resizeScreen(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || w > 2000 || h > 3000) return
        screenW = w
        screenH = h
        pixels = IntArray(w * h) { 0xFF000000.toInt() }
        frameBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        canvasAddr = 0
        canvasW = 0
        canvasH = 0
        textCacheLine = null
    }

    private fun presentPixels() {
        try {
            frameBitmap.setPixels(pixels, 0, screenW, 0, 0, screenW, screenH)
        } catch (e: Exception) {
            // bitmap size changed concurrently; next present will fix it
        }
    }

    private fun drawMessage(vararg lines: String) {
        pixels.fill(0xFF0F172A.toInt())
        var y = 24
        for (line in lines) {
            drawTextPixels(line, 12, y, 0xFFFFFF)
            y += 22
        }
        presentPixels()
    }

    private fun argbFromColor(c: Int): Int {
        if ((c ushr 16) != 0) {
            return if ((c ushr 24) != 0) c else (0xFF000000.toInt() or c)
        }
        val r5 = (c ushr 11) and 31
        val g6 = (c ushr 5) and 63
        val b5 = c and 31
        val r = (r5 shl 3) or (r5 shr 2)
        val g = (g6 shl 2) or (g6 shr 4)
        val b = (b5 shl 3) or (b5 shr 2)
        return (0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
    }

    private fun fillRectPixels(x: Int, y: Int, w: Int, h: Int, color: Int) {
        val argb = argbFromColor(color)
        val x0 = maxOf(0, x)
        val y0 = maxOf(0, y)
        val x1 = minOf(screenW, x + w)
        val y1 = minOf(screenH, y + h)
        var yy = y0
        while (yy < y1) {
            var xx = x0
            val row = yy * screenW
            while (xx < x1) {
                pixels[row + xx] = argb
                xx++
            }
            yy++
        }
    }

    private fun setPixel(x: Int, y: Int, color: Int) {
        if (x in 0 until screenW && y in 0 until screenH) {
            pixels[y * screenW + x] = argbFromColor(color)
        }
    }

    private fun drawLinePixels(x1: Int, y1: Int, x2: Int, y2: Int, color: Int) {
        var x0 = x1
        var y0 = y1
        val dx = kotlin.math.abs(x2 - x1)
        val sx = if (x1 < x2) 1 else -1
        val dy = -kotlin.math.abs(y2 - y1)
        val sy = if (y1 < y2) 1 else -1
        var err = dx + dy
        while (true) {
            setPixel(x0, y0, color)
            if (x0 == x2 && y0 == y2) break
            val e2 = 2 * err
            if (e2 >= dy) { err += dy; x0 += sx }
            if (e2 <= dx) { err += dx; y0 += sy }
        }
    }

    private fun drawTextPixels(text: String, x: Int, y: Int, color: Int) {
        if (text.isEmpty()) return
        val argb = argbFromColor(if (color == 0) 0xFFFFFF else color)
        val lines = text.split("\n")
        var lineY = y
        for (line in lines) {
            if (line.isNotEmpty()) {
                renderTextLine(line, x, lineY, argb)
            }
            lineY += 18
        }
    }

    private fun renderTextLine(line: String, x: Int, y: Int, argb: Int) {
        if (textCacheLine != line || textCacheBitmap == null) {
            val paint = Paint().apply {
                this.color = Color.WHITE
                textSize = 14f
                typeface = Typeface.MONOSPACE
                isAntiAlias = false
            }
            val w = maxOf(1, paint.measureText(line).toInt() + 2)
            val h = 18
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Canvas(bmp).drawText(line, 0f, 14f, paint)
            val pix = IntArray(w * h)
            bmp.getPixels(pix, 0, w, 0, 0, w, h)
            textCacheBitmap = bmp
            textCachePixels = pix
            textCacheW = w
            textCacheH = h
            textCacheLine = line
        }
        val pix = textCachePixels ?: return
        val dr = (argb ushr 16) and 0xFF
        val dg = (argb ushr 8) and 0xFF
        val db = argb and 0xFF
        var row = 0
        while (row < textCacheH) {
            val py = y + row
            if (py in 0 until screenH) {
                var col = 0
                while (col < textCacheW) {
                    val px = x + col
                    if (px in 0 until screenW) {
                        val a = (pix[row * textCacheW + col] ushr 24) and 0xFF
                        if (a > 0) {
                            val idx = py * screenW + px
                            if (a == 255) {
                                pixels[idx] = argb
                            } else {
                                val dst = pixels[idx]
                                val r = (((dst ushr 16) and 0xFF) * (255 - a) + dr * a) / 255
                                val g = (((dst ushr 8) and 0xFF) * (255 - a) + dg * a) / 255
                                val b = ((dst and 0xFF) * (255 - a) + db * a) / 255
                                pixels[idx] = (0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
                            }
                        }
                    }
                    col++
                }
            }
            row++
        }
    }

    private fun ensureCanvas(): Int {
        if (canvasAddr != 0 && canvasW == screenW && canvasH == screenH) return canvasAddr
        val size = screenW * screenH * 2
        val addr = heapAlloc(size)
        if (addr == 0) {
            logOnce("canvas-alloc", "Gagal alokasi canvas ${screenW}x$screenH")
            return 0
        }
        canvasAddr = addr
        canvasW = screenW
        canvasH = screenH
        memory.fillZero(addr, size)
        return addr
    }

    private fun presentCanvas() {
        if (canvasAddr == 0) return
        val count = canvasW * canvasH
        var i = 0
        while (i < count) {
            val v = memory.read16(canvasAddr + i * 2)
            pixels[i] = argbFromColor(v)
            i++
        }
        presentPixels()
    }

    // ---------------- guest heap ----------------

    private fun heapAlloc(sizeIn: Int): Int {
        if (sizeIn <= 0 || sizeIn > MAX_COPY * 4) return 0
        val size = (sizeIn + 7) and 0xFFFFFFF8.toInt()
        var i = 0
        while (i < freeBlocks.size) {
            val (addr, blockSize) = freeBlocks[i]
            if (blockSize >= size && blockSize < size * 2 + 64) {
                freeBlocks.removeAt(i)
                allocSizes[addr] = blockSize
                return addr
            }
            i++
        }
        if (heapNext + size > HEAP_LIMIT) return 0
        val addr = heapNext
        heapNext += size
        allocSizes[addr] = size
        return addr
    }

    private fun heapFree(addr: Int) {
        val size = allocSizes.remove(addr) ?: return
        freeBlocks.add(Pair(addr, size))
    }

    // ---------------- guest strings / memory helpers ----------------

    private fun arg(index: Int): Int {
        if (index < 4) return cpu.r[index]
        val sp = cpu.r[13]
        return memory.read32(sp + (index - 4) * 4)
    }

    fun readAnsi(addr: Int, max: Int = 4096): String {
        if (addr == 0) return ""
        val sb = StringBuilder()
        var i = 0
        while (i < max) {
            val b = memory.read8(addr + i)
            if (b == 0) break
            sb.append(b.toChar())
            i++
        }
        return sb.toString()
    }

    fun readWide(addr: Int, maxChars: Int = 2048): String {
        if (addr == 0) return ""
        val sb = StringBuilder()
        var i = 0
        while (i < maxChars) {
            val c = memory.read16(addr + i * 2)
            if (c == 0) break
            sb.append(c.toChar())
            i++
        }
        return sb.toString()
    }

    private fun isWideAt(addr: Int): Boolean {
        if (addr == 0) return false
        val b0 = memory.read8(addr)
        val b1 = memory.read8(addr + 1)
        val b2 = memory.read8(addr + 2)
        val b3 = memory.read8(addr + 3)
        return b1 == 0 && b0 != 0 && (b3 == 0 || (b0 in 32..126 && b2 in 32..126))
    }

    fun readStringGuess(addr: Int): String {
        if (addr == 0) return ""
        return if (isWideAt(addr)) readWide(addr) else readAnsi(addr)
    }

    private fun writeAnsi(addr: Int, s: String) {
        if (addr == 0) return
        var i = 0
        while (i < s.length) {
            memory.write8(addr + i, s[i].code)
            i++
        }
        memory.write8(addr + s.length, 0)
    }

    private fun writeWide(addr: Int, s: String) {
        if (addr == 0) return
        var i = 0
        while (i < s.length) {
            memory.write16(addr + i * 2, s[i].code)
            i++
        }
        memory.write16(addr + s.length * 2, 0)
    }

    private fun writeStringGuess(addr: Int, s: String, wide: Boolean) {
        if (wide) writeWide(addr, s) else writeAnsi(addr, s)
    }

    private fun ansiLen(addr: Int, max: Int = 65536): Int {
        if (addr == 0) return 0
        var i = 0
        while (i < max && memory.read8(addr + i) != 0) i++
        return i
    }

    private fun wideLen(addr: Int, max: Int = 32768): Int {
        if (addr == 0) return 0
        var i = 0
        while (i < max && memory.read16(addr + i * 2) != 0) i++
        return i
    }

    private fun copyMemory(dst: Int, src: Int, length: Int) {
        if (dst == 0 || src == 0 || length <= 0) return
        val len = minOf(length, MAX_COPY)
        val bytes = memory.readBytes(src, len)
        memory.writeBytes(dst, bytes)
    }

    // ---------------- API traps ----------------

    private fun trampolineFor(name: String): Int {
        val existing = apiSlots[name]
        if (existing != null) return ArmCpu.API_BASE + existing * 8
        val slot = nextSlot++
        apiSlots[name] = slot
        slotNames[slot] = name
        return ArmCpu.API_BASE + slot * 8
    }

    private fun handleApiTrap(slotOffset: Int) {
        val slot = slotOffset / 8
        val name = slotNames[slot] ?: "vm_unknown_$slot"
        val result = try {
            dispatchVm(name)
        } catch (e: Exception) {
            logOnce("api-ex:$name", "API $name error: ${e.message}")
            0
        }
        cpu.r[0] = result
        val lr = cpu.r[14]
        cpu.r[15] = lr and 0xFFFFFFFE.toInt()
        cpu.thumb = (lr and 1) == 1
        if (exitRequested) {
            cpu.halted = true
            cpu.haltReason = "exit"
        } else if (waitingRequested) {
            waitingRequested = false
            cpu.halted = true
            cpu.haltReason = "guest returned"
        }
    }

    // ---------------- events ----------------

    private fun deliverNextEvent() {
        val now = System.currentTimeMillis()
        if (!createSent && sysevtCb != 0) {
            createSent = true
            log("Event CREATE -> callback 0x${sysevtCb.toString(16)}")
            callGuest(sysevtCb, MSG_CREATE, 0)
            return
        }
        val key = pendingKeys.poll()
        if (key != null) {
            if (kbdCb != 0) {
                callGuest(kbdCb, key.first, if (key.second) KEY_EVENT_DOWN else KEY_EVENT_UP)
                return
            }
            if (sysevtCb != 0) {
                callGuest(sysevtCb, MSG_KEY, key.first)
                return
            }
        }
        if (timerCb != 0 && timerEnabled && now >= nextTimerAt) {
            nextTimerAt = now + timerIntervalMs
            callGuest(timerCb, timerId, 0)
            return
        }
        if (sysevtCb != 0 && now - lastPaintAt >= 33) {
            lastPaintAt = now
            callGuest(sysevtCb, MSG_PAINT, 0)
            return
        }
        if (penCb != 0 && pendingKeys.isEmpty()) {
            // pen events are only delivered via kbd fallback above for now
        }
    }

    private fun callGuest(cb: Int, a0: Int, a1: Int) {
        if (cb == 0 || callingGuest) return
        callingGuest = true
        val savedR = cpu.r.copyOf()
        val savedThumb = cpu.thumb
        val savedN = cpu.flagN; val savedZ = cpu.flagZ; val savedC = cpu.flagC; val savedV = cpu.flagV
        exitRequested = false
        cpu.halted = false
        cpu.haltReason = ""
        cpu.r[0] = a0
        cpu.r[1] = a1
        cpu.r[2] = 0
        cpu.r[3] = 0
        cpu.r[14] = ArmCpu.EXIT_ADDR
        cpu.r[15] = cb and 0xFFFFFFFE.toInt()
        cpu.thumb = (cb and 1) == 1
        try {
            cpu.runSlice(SLICE)
        } catch (e: Exception) {
            log("Callback 0x${cb.toString(16)} crash: ${e.message}")
        }
        val wasExit = exitRequested
        System.arraycopy(savedR, 0, cpu.r, 0, 16)
        cpu.thumb = savedThumb
        cpu.flagN = savedN; cpu.flagZ = savedZ; cpu.flagC = savedC; cpu.flagV = savedV
        cpu.halted = true
        cpu.haltReason = if (wasExit) "exit" else "guest returned"
        callingGuest = false
    }

    // ---------------- vm_* dispatch ----------------

    private fun dispatchVm(rawName: String): Int {
        val name = rawName.lowercase(Locale.ROOT)
        val a0 = arg(0); val a1 = arg(1); val a2 = arg(2); val a3 = arg(3)

        if (name == "vm_get_sym_entry") {
            val sym = readStringGuess(a0)
            if (sym.isEmpty()) return 0
            return trampolineFor(sym)
        }
        if (name.contains("exit_app") || name == "vm_exit" || name.contains("app_exit") || name == "vm_quit_app") {
            exitRequested = true
            log("vm_exit_app dipanggil")
            return 0
        }
        // ---- callback registration ----
        if ((name.contains("_reg_") || name.startsWith("vm_register")) &&
            (name.contains("cb") || name.contains("callback") || name.contains("sysevt") ||
                name.contains("kbd") || name.contains("key") || name.contains("timer") ||
                name.contains("pen") || name.contains("touch"))
        ) {
            val cb = if (a1 != 0) a1 else a0
            when {
                name.contains("kbd") || name.contains("key") -> kbdCb = cb
                name.contains("timer") -> { timerCb = cb; timerEnabled = true; nextTimerAt = System.currentTimeMillis() + timerIntervalMs }
                name.contains("pen") || name.contains("touch") -> penCb = cb
                else -> sysevtCb = cb
            }
            logOnce("reg:$name", "$rawName cb=0x${cb.toString(16)}")
            return 0
        }
        // ---- timers ----
        if (name.contains("timer")) {
            when {
                name.contains("create") -> {
                    if (a1 != 0 && a1 != 1) timerCb = a1
                    timerEnabled = true
                    nextTimerAt = System.currentTimeMillis() + timerIntervalMs
                    return 1
                }
                name.contains("start") -> {
                    timerEnabled = true
                    val interval = listOf(a0, a1, a2).firstOrNull { it in 1..60000 }
                    if (interval != null) timerIntervalMs = interval.toLong()
                    nextTimerAt = System.currentTimeMillis() + timerIntervalMs
                    return 0
                }
                name.contains("stop") || name.contains("delete") || name.contains("cancel") -> {
                    timerEnabled = false
                    return 0
                }
                else -> return 0
            }
        }
        // ---- screen size ----
        if (name.contains("scr") || name.contains("screen")) {
            if (name.contains("width") || name.contains("scr_w") || name.endsWith("_w")) return screenW
            if (name.contains("height") || name.contains("scr_h") || name.endsWith("_h")) return screenH
        }
        // ---- layers / canvas ----
        if (name.contains("layer") || name.contains("canvas")) {
            when {
                name.contains("lock") -> return ensureCanvas()
                name.contains("unlock") || name.contains("flush") || name.contains("update") -> { presentCanvas(); return 0 }
                name.contains("blt") -> { presentCanvas(); return 0 }
                name.contains("create") -> {
                    if (a0 in 64..2000 && a1 in 64..3000 && (a0 != screenW || a1 != screenH)) {
                        resizeScreen(a0, a1)
                        log("Layer dibuat dengan ukuran ${a0}x$a1")
                    }
                    ensureCanvas()
                    return 1
                }
                name.contains("set_size") || name.contains("resize") -> {
                    if (a0 in 64..2000 && a1 in 64..3000) resizeScreen(a0, a1)
                    return 0
                }
                name.contains("get_canvas") || (name.contains("canvas") && name.contains("get")) -> return ensureCanvas()
                name.contains("width") -> return screenW
                name.contains("height") -> return screenH
                else -> return 0
            }
        }
        // ---- graphics ----
        if (name.contains("fill_rect") || name.contains("fillrect") || (name.contains("fill") && name.contains("rect"))) {
            if (a0 in 0..16 && arg(5) != 0) {
                fillRectPixels(a1, a2, a3, arg(4), arg(5))
            } else if (a0 <= 16 && a1 <= screenW && a2 <= screenH) {
                fillRectPixels(a1, a2, a3, arg(4), arg(5))
            } else {
                fillRectPixels(a0, a1, a2 - a0, a3 - a1, arg(4))
            }
            presentPixels()
            return 0
        }
        if (name.contains("draw_pixel") || name.contains("set_pixel") || name.contains("put_pixel")) {
            if (a0 in 0..16) setPixel(a1, a2, a3) else setPixel(a0, a1, a2)
            presentPixels()
            return 0
        }
        if (name.contains("draw_line") && name.contains("draw")) {
            if (a0 in 0..16) drawLinePixels(a1, a2, a3, arg(4), arg(5)) else drawLinePixels(a0, a1, a2, a3, arg(4))
            presentPixels()
            return 0
        }
        if (name.contains("draw_text") || name.contains("drawtext") || name.contains("text_out") || name.contains("draw_string")) {
            var textAddr = 0
            var textIdx = -1
            var idx = 0
            while (idx < 6) {
                val cand = arg(idx)
                val s = readStringGuess(cand)
                if (s.isNotEmpty() && s.all { it.code in 9..126 || it.code >= 0xA0 }) {
                    textAddr = cand
                    textIdx = idx
                    break
                }
                idx++
            }
            if (textAddr != 0) {
                val coords = (0 until textIdx).map { arg(it) }.filter { it in 0..3000 }
                val x = if (coords.isNotEmpty()) coords[0] else 0
                val y = if (coords.size > 1) coords[1] else 0
                val color = arg(textIdx + 1)
                drawTextPixels(readStringGuess(textAddr), x, y, color)
                presentPixels()
            } else {
                logOnce("drawtext-empty", "$rawName: tidak menemukan pointer teks")
            }
            return 0
        }
        if (name.contains("blt") || (name.contains("image") && name.contains("draw"))) {
            if (name.contains("blt")) presentCanvas()
            logOnce("blt:$name", "$rawName belum didukung penuh (gambar resource)")
            return 0
        }
        if (name.contains("graphic") || name.contains("draw")) {
            logOnce("gfx:$name", "$rawName (graphics) diabaikan, return 0")
            return 0
        }
        // ---- files ----
        if (name.contains("file")) {
            return dispatchFile(name, rawName)
        }
        // ---- tags / resources ----
        if (name.contains("get_vm_tag")) {
            val tagId = a1
            val buf = a2
            val sizeOut = a3
            // Best effort: tag 5 is the SDK version string in several runtimes.
            val text = if (tagId == 5) "3.0.0" else ""
            if (sizeOut != 0) memory.write32(sizeOut, text.length * 2)
            if (buf != 0 && text.isNotEmpty()) writeWide(buf, text)
            logOnce("vm_tag", "vm_get_vm_tag(tag=$tagId) -> \"$text\"")
            return if (text.isEmpty()) 0 else 1
        }
        if (name.contains("resource") || name.contains("get_res")) {
            logOnce("res:$name", "$rawName (resource) belum didukung, return 0")
            return 0
        }
        // ---- heap ----
        if (name.contains("malloc")) {
            return heapAlloc(a0)
        }
        if (name.contains("calloc")) {
            val total = a0.toLong() * (a1.toLong() and 0xFFFFFFFFL)
            if (total <= 0 || total > MAX_COPY * 4L) return 0
            val addr = heapAlloc(total.toInt())
            if (addr != 0) memory.fillZero(addr, total.toInt())
            return addr
        }
        if (name == "vm_free" || name.endsWith("_free")) {
            heapFree(a0)
            return 0
        }
        if (name.contains("realloc")) {
            val newSize = a1
            if (newSize <= 0) return a0
            val newAddr = heapAlloc(newSize)
            if (newAddr == 0) return 0
            if (a0 != 0) {
                val oldSize = allocSizes[a0] ?: newSize
                copyMemory(newAddr, a0, minOf(oldSize, newSize))
                heapFree(a0)
            }
            return newAddr
        }
        if (name.contains("max_alloc") || name.contains("total_mem") || name.contains("mre_mem") ||
            name.contains("memory_size") || name.contains("mem_size")
        ) {
            return 4 * 1024 * 1024
        }
        // ---- memset / memcpy / string library ----
        if (name.contains("memcpy") || name.contains("memmove")) {
            copyMemory(a0, a1, a2)
            return a0
        }
        if (name.contains("memset")) {
            if (a0 != 0 && a2 in 1..MAX_COPY) {
                val bytes = ByteArray(a2) { a1.toByte() }
                memory.writeBytes(a0, bytes)
            }
            return a0
        }
        if (name.contains("memcmp")) {
            val len = minOf(a2, MAX_COPY)
            var i = 0
            while (i < len) {
                val d = memory.read8(a0 + i) - memory.read8(a1 + i)
                if (d != 0) return d
                i++
            }
            return 0
        }
        if (name.contains("wstrlen")) return wideLen(a0)
        if (name.contains("strlen")) return ansiLen(a0)
        if (name.contains("wstrcpy") || name.contains("wcscpy")) {
            val s = readWide(a1)
            writeWide(a0, s)
            return a0
        }
        if (name.contains("strcpy") || name.contains("strcat")) {
            val isCat = name.contains("strcat")
            val s = readAnsi(a1)
            if (isCat) {
                val at = a0 + ansiLen(a0)
                writeAnsi(at, s)
            } else {
                writeAnsi(a0, s)
            }
            return a0
        }
        if (name.contains("wstrcmp") || name.contains("wcscmp")) {
            return readWide(a0).compareTo(readWide(a1))
        }
        if (name.contains("strcmp")) {
            return readAnsi(a0).compareTo(readAnsi(a1))
        }
        if (name.contains("strncmp") || name.contains("wstrncmp")) {
            val wide = name.contains("w")
            val s1 = if (wide) readWide(a0) else readAnsi(a0)
            val s2 = if (wide) readWide(a1) else readAnsi(a1)
            val n = a2
            val m = minOf(s1.length, s2.length, n)
            var i = 0
            while (i < m) {
                if (s1[i] != s2[i]) return s1[i].code - s2[i].code
                i++
            }
            return s1.length - s2.length
        }
        if (name.contains("printf")) {
            return doSprintf(name)
        }
        // ---- time / random / sleep / wait ----
        if (name.contains("signal_wait") || name == "vm_wait" || name.contains("wait_event") || name.contains("event_wait")) {
            waitingRequested = true
            return 0
        }
        if (name.contains("gettick") || name.contains("get_tick") || name.contains("tick_count")) {
            return (System.currentTimeMillis() and 0xFFFFFFFFL).toInt()
        }
        if (name.contains("srand")) {
            return 0
        }
        if (name.contains("rand")) {
            val bound = a0
            return if (bound in 2..1_000_000) random.nextInt(bound) else random.nextInt()
        }
        if (name.contains("get_time") || name.contains("systime") || name.contains("system_time") || name.contains("get_date")) {
            val cal = Calendar.getInstance()
            return when {
                name.contains("year") -> cal.get(Calendar.YEAR)
                name.contains("month") -> cal.get(Calendar.MONTH) + 1
                name.contains("day") -> cal.get(Calendar.DAY_OF_MONTH)
                name.contains("hour") -> cal.get(Calendar.HOUR_OF_DAY)
                name.contains("minute") || name.contains("min") -> cal.get(Calendar.MINUTE)
                name.contains("second") || name.contains("sec") -> cal.get(Calendar.SECOND)
                else -> System.currentTimeMillis().toInt()
            }
        }
        if (name.contains("sleep") || name == "vm_delay") {
            val ms = a0.toLong().coerceIn(0, 30)
            if (ms > 0) try { Thread.sleep(ms) } catch (e: Exception) { /* ignore */ }
            return 0
        }
        // ---- system info ----
        if (name.contains("mre_version") || name == "vm_get_version" || name.contains("sys_version")) {
            logOnce("mre-version", "vm_get_mre_version -> 3.0.0 (0x30000)")
            return 0x00030000
        }
        if (name.contains("is_support") || name.contains("support_pen") || name.contains("support_key")) {
            return if (name.contains("pen") || name.contains("touch")) 0 else 1
        }
        if (name.contains("sim_card") && name.contains("count")) return 1
        if (name.contains("handle") && (name.contains("vm") || name.contains("app"))) return 1
        if (name.contains("is_key_down") || name.contains("key_is_down") || name.contains("get_key_state")) {
            return if (pressedKeys.contains(a0)) 1 else 0
        }
        if (name.contains("log")) {
            val s = readStringGuess(a0)
            if (s.isNotEmpty() && s.length < 300) log("guest: $s")
            return 0
        }
        if (name.contains("beep") || name.contains("vibrat") || name.contains("audio") ||
            name.contains("sound") || name.contains("midi")
        ) {
            logOnce("audio:$name", "$rawName (audio) belum didukung, return 0")
            return 0
        }
        if (name.contains("http") || name.contains("socket") || name.contains("tcp") ||
            name.contains("udp") || name.contains("network") || name.contains("gprs")
        ) {
            logOnce("net:$name", "$rawName (network) tidak tersedia, return -1")
            return -1
        }

        val count = (unknownCounts[rawName] ?: 0) + 1
        unknownCounts[rawName] = count
        if (count == 1) {
            log("vm_* belum didukung: $rawName(${a0}, ${a1}, ${a2}, ${a3}) -> 0")
        }
        return 0
    }

    private fun dispatchFile(name: String, rawName: String): Int {
        val a0 = arg(0); val a1 = arg(1); val a2 = arg(2)

        if (name.contains("get_filename") || name.contains("tmp_filename")) {
            val path = vxpFile?.absolutePath ?: "demo.vxp"
            writeStringGuess(a0, path, name.contains("wfile") || name.contains("_w"))
            return a0
        }
        if (name.contains("open") || (name.contains("create") && name.contains("file"))) {
            val path = readStringGuess(a0)
            var mode = readStringGuess(a1)
            if (mode.isEmpty()) mode = "r"
            val file = guestFileFor(path)
            return try {
                val raf = openGuestFile(file, mode)
                val handle = nextFileHandle++
                openFiles[handle] = raf
                logOnce("fopen:$path", "File dibuka: $path mode=$mode -> handle $handle")
                handle
            } catch (e: Exception) {
                logOnce("fopen-fail:$path", "File gagal dibuka: $path (${e.message})")
                -1
            }
        }
        if (name.contains("close")) {
            val raf = openFiles.remove(a0)
            try { raf?.close() } catch (e: Exception) { /* ignore */ }
            return 0
        }
        if (name.contains("dir") || name.contains("find_first") || name.contains("find_next") || name.contains("list")) {
            return 0
        }
        if (name.contains("getsize") || name.contains("get_size") || name.contains("file_size") || name.contains("size")) {
            // Handles are >=100; a path pointer is not. Support both shapes.
            val raf = openFiles[a0]
            val size: Long = when {
                raf != null -> raf.length()
                a0 != 0 -> guestFileFor(readStringGuess(a0)).length()
                else -> 0L
            }
            if (a1 != 0 && openFiles.containsKey(a0)) {
                memory.write32(a1, size.toInt())
            } else if (a1 != 0 && a0 == 0) {
                memory.write32(a1, size.toInt())
            }
            if (raf == null && a0 != 0 && a1 != 0 && !openFiles.containsKey(a0) && readStringGuess(a0).isNotEmpty()) {
                // vm_file_getsize(path-ish, out) already handled by the write above when a0 is a path
                memory.write32(a1, size.toInt())
            }
            return size.toInt()
        }
        if (name.contains("seek")) {
            val raf = openFiles[a0] ?: return -1
            val offset = a1.toLong()
            val whence = a2
            return try {
                val pos = when (whence) {
                    1 -> raf.filePointer + offset
                    2 -> raf.length() + offset
                    else -> offset
                }
                raf.seek(maxOf(0L, pos))
                0
            } catch (e: Exception) {
                -1
            }
        }
        if (name.contains("tell") || name.contains("get_pos") || name.contains("file_pos")) {
            val raf = openFiles[a0] ?: return -1
            return try { raf.filePointer.toInt() } catch (e: Exception) { -1 }
        }
        if (name.contains("read")) {
            val raf = openFiles[a0] ?: return -1
            val want = a2.coerceIn(0, MAX_COPY)
            if (want == 0 || a1 == 0) return 0
            return try {
                val buf = ByteArray(want)
                val n = raf.read(buf)
                if (n > 0) memory.writeBytes(a1, buf, 0, n)
                if (n < 0) 0 else n
            } catch (e: Exception) {
                -1
            }
        }
        if (name.contains("write")) {
            val raf = openFiles[a0] ?: return -1
            return try {
                if (name.contains("string")) {
                    val s = readStringGuess(a1)
                    val bytesOut = s.toByteArray(Charsets.UTF_8)
                    raf.write(bytesOut)
                    bytesOut.size
                } else {
                    val len = a2.coerceIn(0, MAX_COPY)
                    val bytesOut = memory.readBytes(a1, len)
                    raf.write(bytesOut)
                    len
                }
            } catch (e: Exception) {
                -1
            }
        }
        if (name.contains("delete") || name.contains("remove") || name.contains("unlink")) {
            val f = guestFileFor(readStringGuess(a0))
            return if (f.delete()) 0 else -1
        }
        if (name.contains("mkdir") || name.contains("create_dir")) {
            val f = guestFileFor(readStringGuess(a0))
            return if (f.mkdirs() || f.exists()) 0 else -1
        }
        if (name.contains("exist")) {
            val f = guestFileFor(readStringGuess(a0))
            return if (f.exists()) 1 else 0
        }
        if (name.contains("rename")) {
            val from = guestFileFor(readStringGuess(a0))
            val to = guestFileFor(readStringGuess(a1))
            to.parentFile?.mkdirs()
            return if (from.renameTo(to)) 0 else -1
        }
        logOnce("file:$rawName", "$rawName (file) belum didukung, return 0")
        return 0
    }

    private fun openGuestFile(file: File, mode: String): RandomAccessFile {
        file.parentFile?.mkdirs()
        return when {
            mode.contains("w") -> {
                val raf = RandomAccessFile(file, "rw")
                raf.setLength(0)
                raf
            }
            mode.contains("a") -> {
                val raf = RandomAccessFile(file, "rw")
                raf.seek(raf.length())
                raf
            }
            mode.contains("+") -> {
                if (!file.exists()) file.createNewFile()
                RandomAccessFile(file, "rw")
            }
            else -> {
                if (!file.exists()) throw java.io.FileNotFoundException(file.path)
                RandomAccessFile(file, "r")
            }
        }
    }

    private fun guestFileFor(path: String): File {
        var p = path.replace('\\', '/')
        p = Regex("^[A-Za-z]:").replace(p, "")
        while (p.startsWith("/")) p = p.substring(1)
        val parts = p.split("/").map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .map { Regex("[^A-Za-z0-9._-]+").replace(it, "_") }
            .filter { it.isNotEmpty() }
        var f = guestFsDir
        for (part in parts) f = File(f, part)
        if (parts.isEmpty()) f = File(guestFsDir, "file.bin")
        return f
    }

    // ---------------- sprintf ----------------

    private fun doSprintf(name: String): Int {
        var dst = arg(0)
        var fmtAddr = arg(1)
        var firstVarArg = 2
        var limit = -1
        if (name.contains("snprintf")) {
            limit = arg(1)
            fmtAddr = arg(2)
            firstVarArg = 3
        }
        if (dst == 0 || fmtAddr == 0) return 0
        val wide = isWideAt(fmtAddr)
        val fmt = readStringGuess(fmtAddr)

        val argSource: (Int) -> Int
        if (name.contains("vsprintf") || name.contains("vsnprintf")) {
            val va = arg(firstVarArg)
            val deref = if (va != 0) memory.read32(va) else 0
            val base = if (va != 0 && deref in 0x1000..0x7FFFFFFF.toInt() && deref != va) deref else va
            argSource = { idx -> memory.read32(base + idx * 4) }
        } else {
            argSource = { idx -> arg(firstVarArg + idx) }
        }

        val sb = StringBuilder()
        var i = 0
        var argIdx = 0
        while (i < fmt.length) {
            val ch = fmt[i]
            if (ch != '%') {
                sb.append(ch)
                i++
                continue
            }
            i++
            if (i >= fmt.length) break
            if (fmt[i] == '%') {
                sb.append('%')
                i++
                continue
            }
            val flags = StringBuilder()
            while (i < fmt.length && fmt[i] in "-+ #0") {
                flags.append(fmt[i])
                i++
            }
            var width = 0
            var hasWidth = false
            while (i < fmt.length && fmt[i].isDigit()) {
                hasWidth = true
                width = width * 10 + (fmt[i] - '0')
                i++
            }
            if (i < fmt.length && fmt[i] == '.') {
                i++
                while (i < fmt.length && fmt[i].isDigit()) i++
            }
            while (i < fmt.length && fmt[i] in "hljztL") i++
            if (i >= fmt.length) break
            val conv = fmt[i]
            i++
            val v = argSource(argIdx++)
            var text = when (conv) {
                'd', 'i' -> v.toString()
                'u' -> (v.toLong() and 0xFFFFFFFFL).toString()
                'x' -> Integer.toHexString(v)
                'X' -> Integer.toHexString(v).uppercase(Locale.ROOT)
                'o' -> Integer.toOctalString(v)
                'c' -> v.toChar().toString()
                's' -> readStringGuess(v)
                'p' -> "0x" + Integer.toHexString(v)
                'f', 'g', 'e' -> try {
                    java.lang.Float.intBitsToFloat(v).toDouble().toString()
                } catch (e: Exception) {
                    "0"
                }
                else -> v.toString()
            }
            if (hasWidth && width > text.length) {
                val pad = width - text.length
                text = if (flags.contains('-')) {
                    text + " ".repeat(pad)
                } else if (flags.contains('0') && conv in "diouxXu") {
                    val sign = if (text.startsWith("-")) "-" else ""
                    val body = if (sign.isEmpty()) text else text.substring(1)
                    sign + "0".repeat(pad) + body
                } else {
                    " ".repeat(pad) + text
                }
            }
            sb.append(text)
        }

        var out = sb.toString()
        if (limit > 0 && out.length >= limit) out = out.substring(0, limit - 1)
        writeStringGuess(dst, out, wide)
        return sb.length
    }

    // ---------------- demo mode ----------------

    private fun demoTick() {
        demoFrame++
        val speed = 3
        if (pressedKeys.contains(KEY_LEFT)) demoX -= speed
        if (pressedKeys.contains(KEY_RIGHT)) demoX += speed
        if (pressedKeys.contains(KEY_UP)) demoY -= speed
        if (pressedKeys.contains(KEY_DOWN)) demoY += speed
        if (pressedKeys.isEmpty()) {
            demoX += if (demoFrame % 120 < 60) 1 else -1
        }
        demoX = demoX.coerceIn(0, screenW - 28)
        demoY = demoY.coerceIn(40, screenH - 28)
        // background gradient
        var y = 0
        while (y < screenH) {
            val rowColor = (0xFF000000.toInt()) or ((22 + y / 8) shl 16) or ((60 + y / 10) shl 8) or (110 + y / 12)
            var x = 0
            val rowBase = y * screenW
            while (x < screenW) {
                pixels[rowBase + x] = (0xFF000000.toInt()) or (((rowColor ushr 16) and 0xFF) shl 16) or (((rowColor ushr 8) and 0xFF) shl 8) or (rowColor and 0xFF)
                x++
            }
            y++
        }
        fillRectPixels(demoX, demoY, 28, 28, 0xF59E0B)
        fillRectPixels(demoX + 6, demoY + 6, 16, 16, 0x0F766E)
        val ok = pressedKeys.contains(KEY_OK)
        drawTextPixels("HALAH VXP DEMO", 16, 14, 0xFFFFFF)
        drawTextPixels("Geser: D-Pad", 16, 34, 0xA5F3FC)
        drawTextPixels(if (ok) "OK ditekan!" else "Tekan OK di keypad", 16, screenH - 28, 0xFDE68A)
        presentPixels()
    }

    // ---------------- logging ----------------

    fun log(msg: String) {
        try {
            onLog(msg)
        } catch (e: Exception) {
            // UI may be gone during teardown; logging must never crash the guest thread
        }
    }

    private fun logOnce(key: String, msg: String) {
        if (logOnceKeys.add(key)) log(msg)
    }
}
