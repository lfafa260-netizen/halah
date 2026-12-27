package com.halah.vxpemu.core

import com.halah.vxpemu.Diag
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Vibrator
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.Calendar
import java.util.Collections
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Host side of the MRE runtime.
 *
 * The boot protocol mirrors the reference VxpEmu machine: the image is
 * mapped at RAM_BASE (0x100000) with its link-time virtual addresses as the
 * offset, dynamic relocations are applied with RAM_BASE as the load bias,
 * VRE 1.x writable blocks are relocated above the executable area and
 * addressed through R9, the vm_get_sym_entry resolver slot is published in
 * the block the guest's import stubs read (and protected from the guest's
 * own startup relocation), and the five-word boot block
 * [SP, vm_get_sym_entry, heap_base, heap_limit, stack_size] sits at
 * data_base-0x80. Registers at entry: R9=data_base, R0=API_BASE (slot 0,
 * vm_get_sym_entry), R1=R2=0, SP=stack top, LR=IDLE marker.
 *
 * Services are resolved by name through vm_get_sym_entry into slots in the
 * API region (API_BASE + slot*4); fetching a slot traps back here. The
 * dispatch implements the vm_* surface the corpus actually calls: layered
 * RGB565 graphics with guest-owned canvases, images decoded from guest
 * memory, the packaged .vm_res resource directory, file I/O over a virtual
 * file system seeded with the package itself, timers, keyboard/pen/sysevt
 * callbacks, heap allocation, and MIDI/WAV audio playback.
 */
class MreMachine(
    private val context: Context,
    private val vxpFile: File?,
    private val demo: Boolean,
    private val onLog: (String) -> Unit
) {
    companion object {
        // System event ids (vmpromng.h)
        const val MSG_PAINT = 1
        const val MSG_ACTIVE = 2
        const val MSG_INACTIVE = 3
        const val MSG_CREATE = 4
        const val MSG_QUIT = 5
        const val MSG_HIDE = 6
        const val MSG_KEY = 7

        // Keyboard callback event types (vmkeypad.h)
        const val KEY_EVENT_UP = 1
        const val KEY_EVENT_DOWN = 2

        // Pen event types (vmio.h)
        const val PEN_EVENT_DOWN = 1
        const val PEN_EVENT_UP = 2
        const val PEN_EVENT_MOVE = 3

        // Platform key codes (vmkeypad.h): navigation/soft keys are
        // negative, digits are their ASCII codes, star/pound their symbols.
        const val KEY_UP = -1
        const val KEY_DOWN = -2
        const val KEY_LEFT = -3
        const val KEY_RIGHT = -4
        const val KEY_OK = -5
        const val KEY_LSK = -6
        const val KEY_RSK = -7
        const val KEY_CLEAR = -8
        const val KEY_STAR = 42
        const val KEY_HASH = 35
        const val KEY_0 = 48
        const val KEY_1 = 49
        const val KEY_2 = 50
        const val KEY_3 = 51
        const val KEY_4 = 52
        const val KEY_5 = 53
        const val KEY_6 = 54
        const val KEY_7 = 55
        const val KEY_8 = 56
        const val KEY_9 = 57
        // Physical call/end buttons on the host keypad (not MRE key codes):
        // END asks the guest to quit via MSG_QUIT, CALL is delivered as a key.
        const val KEY_CALL = -9
        const val KEY_END = -10

        const val RAM_BASE = 0x00100000
        private const val STACK_SIZE = 128 * 1024
        private const val STACK_SCRATCH = 0x1000
        private const val API_SCRATCH_SIZE = 0x1000
        private const val MIN_RAM_KB = 8192
        private const val MAX_LAYERS = 4
        private const val HEAP_SIZE = 256 * 1024
        private const val VM_CANVAS_DATA_OFFSET = 32
        private const val TRANSPARENT_KEY = 0xF81F
        private const val SURFACE_HANDLE_LIMIT = 0x1000
        private const val GLYPH_HEIGHT = 16
        private const val MAX_GUEST_IMAGE_BYTES = 4 * 1024 * 1024
        private const val STRING_SCAN_LIMIT = 4096
        private const val MEMORY_MOVE_LIMIT = 1024 * 1024
        private const val MAX_COPY = 64 * 1024 * 1024
        private const val SLICE = 300_000
        // Total instructions a single guest callback (CREATE/PAINT/key/timer)
        // may run before callGuest gives up and discards its progress. A
        // heavy first PAINT (resource load + decompression + first draw)
        // needs millions of instructions — far beyond one SLICE — so this
        // budget must be generous (see callGuest).
        private const val CALLBACK_INSTRUCTION_BUDGET = 32_000_000
        private const val INSTRUCTIONS_PER_TICK = 6000L

        private val NOOP_DYNAMIC_IMPORTS = setOf(
            "__register_frame_info", "__deregister_frame_info", "_Jv_RegisterClasses"
        )

        /** Draw calls that must materialise the primary canvas when no layer exists yet. */
        private val DRAWS_TO_SCREEN = setOf(
            "vm_graphic_fillrect", "vm_graphic_fill_rect", "vm_graphic_fill_rect_ex",
            "vm_graphic_drawtext", "vm_graphic_textout", "vm_graphic_textout_to_layer",
            "vm_graphic_textout_to_layer_by_baseline", "vm_graphic_set_pixel",
            "vm_graphic_line", "vm_graphic_line_ex", "vm_graphic_rect", "vm_graphic_rect_ex",
            "vm_graphic_roundrect", "vm_graphic_roundrect_ex", "vm_graphic_fill_rect",
            "vm_graphic_fill_roundrect", "vm_graphic_fill_roundrect_ex", "vm_graphic_polygon",
            "vm_graphic_fill_polygon", "vm_graphic_gradient_paint_rect",
            "vm_graphic_clear_layer_bg", "vm_graphic_blt", "vm_graphic_bitblt",
            "vm_graphic_blt_ex", "vm_dd_blt", "vm_dd_fillrect", "vm_dd_line",
            "vm_graphic_drawrect", "vm_graphic_fill_ellipse_ex", "vm_graphic_fill_ellipse",
            "vm_graphic_draw_image_from_memory", "vm_graphic_draw_gif", "vm_graphic_draw_image",
            "vm_graphic_draw_image_ex", "vm_graphic_setpixel", "vm_graphic_drawline",
            "vm_dd_img_flood", "vm_graphic_ellipse", "vm_graphic_set_pixel_ex",
            "vm_graphic_lock", "vm_graphic_flush_buffer", "vm_initialize_screen_buffer"
        )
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

    // boot layout
    private var dataBase = 0
    private var bootHeapBase = 0
    private var bootHeapLimit = 0
    private var stackTop = 0
    private var ramSizeBytes = MIN_RAM_KB * 1024
    private var resolverSlotAddr = 0

    // vm_* symbol slots (slot 0 is vm_get_sym_entry itself)
    private val apiSlots = HashMap<String, Int>()
    private val slotNames = HashMap<Int, String>()
    private var nextSlot = 1

    // guest heap (bump + best-fit free list, shared by vm_malloc & canvases)
    private var heapNext = 0
    private val allocations = mutableListOf<Pair<Int, Int>>()
    private val freedBlocks = mutableListOf<Pair<Int, Int>>()

    // graphics layers / images
    private class Layer(
        var x: Int, var y: Int, var w: Int, var h: Int,
        val buffer: ShortArray,
        var transparentColor: Int,
        var guestBuf: Int = 0,
        var alpha: Int = 255
    ) {
        // Bounding box (exclusive max) of host-drawn pixels in [buffer] not
        // yet pushed to guest RAM. Host draw ops write only the shadow
        // buffer; pushLayerDirty() bulk-syncs the dirty rect to guest RAM
        // before anything reads the surface from RAM.
        var dirty: Boolean = false
        var dirtyX0: Int = 0
        var dirtyY0: Int = 0
        var dirtyX1: Int = 0
        var dirtyY1: Int = 0
        // Per-layer clip rect (MREmu AppGraphic::layer::clip), inclusive
        // right/bottom edges, applied when flag is set.
        var clip: ClipRect = ClipRect()
    }

    /** Clip rectangle, MREmu-style: inclusive right/bottom when [flag]. */
    private class ClipRect(
        var flag: Boolean = false,
        var x1: Int = 0,
        var y1: Int = 0,
        var x2: Int = 0,
        var y2: Int = 0
    )

    private class ImageEntry(
        var canvas: Int,
        var prop: Int,
        val w: Int,
        val h: Int,
        var pixels: ShortArray,
        var transparent: Int = TRANSPARENT_KEY,
        val decoded: Boolean,
        // Whether the transparent colour actually applies (MREmu cfp.flag).
        // Opaque images must not key out 0xF81F pixels.
        var transEnabled: Boolean = false,
        var frameCount: Int = 1
    )

    private val layers = mutableListOf<Layer>()
    private val images = mutableListOf<ImageEntry>()
    private var activeLayer = 0
    private var implicitPrimary = false
    private var globalColor = 0
    private var fontSize = 12
    private var textClip: IntArray? = null // left, top, right, bottom
    // Global clip rect (MREmu AppGraphic::clip) + old-style screen buffer
    // state (GraphicOld.cpp): lock/initialize create a fullscreen layer
    // addressed by vm_graphic_get_buffer().
    private var globalClip = ClipRect()
    private var oldLayer = -1
    private var oldLayerInited = false
    // Set by vm_graphic_flush_screen: deliver PAINT at the next event
    // opportunity instead of waiting for the 33 ms throttle (MREmu runs
    // the PAINT callback synchronously there; Halah cannot re-enter).
    private var paintRequested = false

    // guest callbacks & events
    private var sysevtCb = 0
    private var kbdCb = 0
    private var penCb = 0
    private var resProvider = 0
    private var providerDepth = 0
    private var createSent = false
    private var callingGuest = false
    private var exitRequested = false
    private var quitRequested = false
    private var lastPaintAt = 0L
    private var frameCount = 0L

    private class TimerRec(val id: Int, val periodMs: Long, val callback: Int, var nextAtMs: Long)
    private val timers = mutableListOf<TimerRec>()
    private var nextTimerId = 1

    private data class PenEvent(val evt: Int, val x: Int, val y: Int)

    private val pendingKeys = java.util.concurrent.ConcurrentLinkedQueue<Pair<Int, Boolean>>()
    private val pendingPen = java.util.concurrent.ConcurrentLinkedQueue<PenEvent>()
    private val pendingMsgs = java.util.concurrent.ConcurrentLinkedQueue<Pair<Int, Int>>()
    private val pressedKeys: MutableSet<Int> = Collections.synchronizedSet(HashSet<Int>())
    private var penDownPos: Pair<Int, Int>? = null

    // file selector (vm_selector_run)
    private var selBrowsing = false
    private var selCallback = 0
    private var selFiles: List<String> = emptyList()
    private var selIndex = 0

    // guest virtual file system
    private val guestFsDir: File = File(context.filesDir, "guestfs")
    private val vfsFiles = HashMap<String, ByteArray>()
    private val vfsAliases = HashMap<String, String>()

    private class OpenFile(val key: String, var pos: Int)
    private val openFiles = HashMap<Int, OpenFile>()
    private var nextHandle = 1

    private class FindSession(val matches: List<Pair<String, Int>>, var cursor: Int)
    private val findSessions = mutableListOf<FindSession>()

    // package facts for resource APIs / exec filename
    private var resourcesDir: ResourceDir = ResourceDir.EMPTY
    private var resourceBytes: ByteArray = ByteArray(0)
    private var resourceBias = 0
    private var execFilenameStr = "c:\\app.vxp"
    private var execKey = "app.vxp"

    // misc host state
    private var randState = 1
    private var apiStringSlot = 0
    private var volume = 80
    private var bgVolume = -1
    private val logOnceKeys = HashSet<String>()
    private val unknownCounts = HashMap<String, Int>()
    private var logHaltShown = false

    // audio: independent PCM channels so one-shot SFX never kill the
    // background music track (the system mixer sums concurrent tracks)
    private var bgmTrack: AudioTrack? = null
    private var bgmThread: Thread? = null
    @Volatile private var bgmStop = false
    private var sfxTrack: AudioTrack? = null
    private var sfxThread: Thread? = null
    @Volatile private var sfxStop = false
    private var mediaPlayer: MediaPlayer? = null
    private var midiPlaying = false
    private var midiPaused = false
    private var midiStartAtMs = 0L
    private var midiIdCounter = 0
    /** MREmu Bitstream: host PCM ring fed by vm_bitstream_audio_put_data. */
    private class Bitstream(val srcAddr: Int, val native: Boolean) {
        val buffer = ShortArray(10 * 1024)
        var rate = 44100
        var channels = 1
        var bits = 16
        var dataSizeSamples = 0
        var finished = false
    }

    private val bitstreams = mutableMapOf<Int, Bitstream>()
    private var nextBitstreamId = 1
    private var bitstreamVolume6 = 4
    private val bitstreamLock = Object()
    @Volatile private var bitstreamThread: Thread? = null
    @Volatile private var bitstreamRunning = false

    // ---- MREmu dyn_array / res2 / sockets / xml-error state ----
    private val dynArrayStructs = mutableSetOf<Int>()
    private var res2Parsed = false
    private val res2Map = mutableMapOf<Int, IntArray>()
    private var resStringsBlock = 0
    private val resStringsMap = mutableMapOf<Int, Int>()
    private val resAllocCache = mutableMapOf<Int, Int>()
    private class TcpState(val socket: Socket, val cb: Int, val handle: Int) {
        val inQueue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
        @Volatile var inOffset = 0
        @Volatile var eof = false
        @Volatile var closed = false
    }
    private val tcpStates = mutableMapOf<Int, TcpState>()
    private val udpSockets = mutableMapOf<Int, DatagramSocket>()
    private val udpCallbacks = mutableMapOf<Int, Int>()
    private val udpPackets = mutableMapOf<Int, MutableList<Triple<ByteArray, String, Int>>>()
    private val udpPacketsLock = Object()
    private var nextSockHandle = 1
    private val pendingSockEvents = java.util.concurrent.ConcurrentLinkedQueue<Triple<Int, Int, Int>>()
    private var xmlLastError = ""

    private var mixedOpen = false

    // text rendering cache (single-entry: the guest redraws the same lines)
    private var textCacheText: String? = null
    private var textCacheBitmap: Bitmap? = null
    private var textCachePixels: IntArray? = null
    private var textCacheW = 0
    private var textCacheH = 0
    private var textPaint: Paint? = null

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
        stopAudio()
        openFiles.clear()
        nextHandle = 1
        memory.clear()
        cpu.reset()
        apiSlots.clear()
        slotNames.clear()
        apiSlots["vm_get_sym_entry"] = 0
        slotNames[0] = "vm_get_sym_entry"
        nextSlot = 1
        heapNext = 0
        allocations.clear()
        freedBlocks.clear()
        layers.clear()
        images.clear()
        activeLayer = 0
        implicitPrimary = false
        globalColor = 0
        fontSize = 12
        textClip = null
        globalClip = ClipRect()
        oldLayer = -1
        oldLayerInited = false
        paintRequested = false
        stopAllBitstreams()
        bitstreams.clear()
        dynArrayStructs.clear()
        res2Parsed = false
        res2Map.clear()
        resStringsBlock = 0
        resStringsMap.clear()
        resAllocCache.clear()
        for ((_, st) in tcpStates) {
            st.closed = true
            try { st.socket.close() } catch (e: Exception) { /* ignore */ }
        }
        tcpStates.clear()
        for ((_, ds) in udpSockets) {
            try { ds.close() } catch (e: Exception) { /* ignore */ }
        }
        udpSockets.clear()
        udpCallbacks.clear()
        synchronized(udpPacketsLock) { udpPackets.clear() }
        pendingSockEvents.clear()
        xmlLastError = ""
        dataBase = 0
        bootHeapBase = 0
        bootHeapLimit = 0
        stackTop = 0
        resolverSlotAddr = 0
        sysevtCb = 0; kbdCb = 0; penCb = 0; resProvider = 0; providerDepth = 0
        createSent = false
        callingGuest = false
        exitRequested = false
        quitRequested = false
        timers.clear()
        nextTimerId = 1
        pendingKeys.clear()
        pendingPen.clear()
        pendingMsgs.clear()
        pressedKeys.clear()
        penDownPos = null
        selBrowsing = false
        selCallback = 0
        vfsFiles.clear()
        vfsAliases.clear()
        findSessions.clear()
        resourcesDir = ResourceDir.EMPTY
        resourceBytes = ByteArray(0)
        resourceBias = 0
        randState = 1
        apiStringSlot = 0
        volume = 80
        bgVolume = -1
        frameCount = 0
        lastPaintAt = 0L
        fatal = false
        booted = false
        logHaltShown = false
        pixels.fill(0xFF000000.toInt())
        presentPixels()
        loadPersistedVfs()
        boot()
    }

    fun pressKey(code: Int, down: Boolean) {
        if (down) pressedKeys.add(code) else pressedKeys.remove(code)
        pendingKeys.offer(Pair(code, down))
    }

    fun penDown(x: Int, y: Int) {
        penDownPos = Pair(x, y)
        pendingPen.offer(PenEvent(PEN_EVENT_DOWN, x, y))
    }

    fun penMove(x: Int, y: Int) {
        if (penDownPos == null) return
        penDownPos = Pair(x, y)
        pendingPen.offer(PenEvent(PEN_EVENT_MOVE, x, y))
    }

    fun penUp(x: Int, y: Int) {
        penDownPos = null
        pendingPen.offer(PenEvent(PEN_EVENT_UP, x, y))
    }

    /** User pressed the End/call-end button: deliver MSG_QUIT when the guest next parks. */
    fun requestQuit() {
        quitRequested = true
    }

    fun releaseAudio() {
        stopAudio()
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
        frameCount++
        // The firmware re-asserts the resolver slot every frame; guest
        // memcpy traffic (host-side writes) can bypass the word guard.
        if (resolverSlotAddr != 0) {
            memory.protectWord(resolverSlotAddr, ArmCpu.API_BASE)
        }
        if (!cpu.halted) {
            cpu.runSlice(SLICE)
            if (!cpu.halted) {
                if (!selBrowsing) flushGuestCanvases(null)
                return
            }
        }
        when (cpu.haltReason) {
            "guest returned" -> {
                deliverNextEvent()
                if (!selBrowsing) {
                    if (cpu.halted && cpu.haltReason != "exit") {
                        flushGuestCanvases(null)
                    }
                } else {
                    drawFileSelector()
                }
            }
            "exit" -> {
                if (!logHaltShown) {
                    logHaltShown = true
                    log("Game memanggil exit (vm_exit_app). Tekan Ulang untuk menjalankan lagi.")
                }
            }
            else -> {
                if (cpu.haltReason.isNotEmpty() && !logHaltShown) {
                    logHaltShown = true
                    log("Guest berhenti: ${cpu.haltReason} (instruksi: ${cpu.instructions}). PC=0x${cpu.pc().toString(16)} LR=0x${cpu.r[14].toString(16)}. Tekan Ulang setelah reset, atau kirim log ini sebagai laporan bug.")
                }
                if (!selBrowsing) flushGuestCanvases(null)
            }
        }
    }

    // ---------------- boot ----------------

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
        resourcesDir = loaded.resources
        resourceBytes = loaded.resourceBytes
        resourceBias = resourcesDir.offsetBias(resourceBytes)
        val ramKb = info.ramKb
        ramSizeBytes = (if (ramKb != null && ramKb > 0) maxOf(ramKb, MIN_RAM_KB) else MIN_RAM_KB) * 1024

        val hint = info.screenHint ?: info.tagResolution
        if (hint != null && (hint.first != screenW || hint.second != screenH)) {
            resizeScreen(hint.first, hint.second)
            log("Layar mengikuti ${if (info.screenHint != null) "nama file" else "tag resolusi"}: ${hint.first}x${hint.second}")
        }
        seedPackageInVfs(loaded, f.name)
        if (loaded.flat != null) {
            bootFlat(loaded, f.name)
        } else {
            bootElf(loaded, f.name)
        }
    }

    private fun ul(v: Int): Long = v.toLong() and 0xFFFFFFFFL

    private fun apiScratchBase(): Int = stackTop - STACK_SIZE - API_SCRATCH_SIZE

    /** Shared tail of both boot paths (reference boot protocol). */
    private fun setupBoot(
        dataBaseIn: Int,
        heapBase: Int,
        pc: Int,
        thumb: Boolean,
        resolverAddr: Int,
        fileName: String,
        desc: String
    ) {
        dataBase = dataBaseIn
        resolverSlotAddr = resolverAddr
        stackTop = RAM_BASE + ramSizeBytes + STACK_SCRATCH
        val heapLimit = maxOf(heapBase, stackTop - STACK_SIZE - API_SCRATCH_SIZE)
        bootHeapBase = heapBase
        bootHeapLimit = heapLimit
        heapNext = heapBase
        // Five-word boot argument block below the data segment.
        val argsBase = dataBase - 0x80
        val words = intArrayOf(stackTop, ArmCpu.API_BASE, heapBase, heapLimit, STACK_SIZE)
        for (i in words.indices) {
            memory.write32(argsBase + i * 4, words[i])
        }
        // The firmware enters as a function call: returns out of the entry
        // point land on the idle marker above the stack.
        for (i in 0..3) {
            memory.write32(stackTop + i * 4, ArmCpu.IDLE_ADDR)
        }
        cpu.r[9] = dataBase
        cpu.r[0] = ArmCpu.API_BASE // vm_get_sym_entry slot
        cpu.r[1] = 0
        cpu.r[2] = 0
        cpu.r[13] = stackTop
        cpu.r[14] = ArmCpu.IDLE_ADDR
        cpu.r[15] = pc and 0xFFFFFFFE.toInt()
        cpu.thumb = thumb
        cpu.halted = false
        cpu.haltReason = ""
        log(
            "Boot $fileName ($desc) dataBase=0x${dataBase.toString(16)} heap=0x${heapBase.toString(16)}..0x${heapLimit.toString(16)} " +
                "stackTop=0x${stackTop.toString(16)} resolver=${if (resolverAddr != 0) "0x${resolverAddr.toString(16)}" else "-"} " +
                "layar=${screenW}x$screenH res=${resourcesDir.entries.size}"
        )
    }

    private fun bootElf(loaded: LoadedPackage, fileName: String) {
        val elf = loaded.elf
        if (elf == null) {
            fatal = true
            drawMessage("ELF tidak dapat diuraikan", "Header/segmen ELF tidak valid.", "Kirim file ini sebagai laporan bug.")
            log("ELF tidak dapat diuraikan (bukan ARM ELF32 valid?).")
            return
        }
        val image = loaded.image
        var imageEnd = 0L
        for (seg in elf.segments) {
            val size = maxOf(ul(seg.fileSize), ul(seg.memSize))
            val end = ul(seg.vaddr) + size
            if (end > imageEnd) imageEnd = end
            var len = ul(seg.fileSize).toInt()
            val off = seg.fileOffset
            if (off < 0 || off >= image.size) len = 0
            if (len > image.size - off) len = image.size - off
            if (len > 0) {
                memory.writeBytes(RAM_BASE + seg.vaddr, image, off, len)
            }
        }
        applyElfRelocations(elf, imageEnd.toInt())

        // VRE 1.x: writable data is linked at address 0 and addressed
        // through R9. Relocate the initialised head above the executable
        // area, publish the resolver slot, and reserve the boot block above
        // the head (the guest startup stub copies from the link copy).
        val vre = elf.textEnd != null
        val rwImage = mutableListOf<Pair<Int, ByteArray>>()
        var rwHeadEnd = 0L
        if (vre) {
            val textEndL = ul(elf.textEnd!!)
            for (sec in elf.sections) {
                if (sec.kind != 1 || !sec.isWritable() || !sec.isAlloc()) continue
                if (ul(sec.addr) >= textEndL || sec.size == 0) continue
                val start = sec.offset
                if (start < 0 || start >= image.size) continue
                val len = minOf(ul(sec.size), (image.size - start).toLong()).toInt()
                if (len <= 0) continue
                val bytes = image.copyOfRange(start, start + len)
                rwImage.add(Pair(sec.addr, bytes))
                val headEnd = ul(sec.addr) + len
                if (headEnd > rwHeadEnd) rwHeadEnd = headEnd
            }
        }
        val bootBaseL = if (vre) ul(elf.textEnd!!) + rwHeadEnd else imageEnd
        val dataBaseL = RAM_BASE.toLong() + ((bootBaseL + 3) and 0xFFFFFFFCL) + 0x80L
        val dataBaseInt = dataBaseL.toInt()
        val heapBase = if (vre) dataBaseInt + (elf.rwSize ?: 0) else dataBaseInt
        for ((offset, bytes) in rwImage) {
            memory.writeBytes(dataBaseInt + offset, bytes)
        }
        var resolverAddr = 0
        if (vre && elf.resolverSlot != null) {
            resolverAddr = dataBaseInt + elf.resolverSlot!!
            memory.protectWord(resolverAddr, ArmCpu.API_BASE)
        }
        // Firmware enters through the image's entry symbol; a few packers
        // leave e_entry at 0/1. Fall back to gcc_entry (the GCC runtime
        // shim that stores the resolver and calls vm_main), else vm_main,
        // when the header entry cannot be right.
        var entryValue = elf.entry
        val entryIsBogus = (entryValue and 0xFFFFFFFE.toInt()) == 0 ||
            elf.sections.filter { it.isAlloc() && it.isExec() }
                .minOfOrNull { it.addr }?.let { (entryValue and 0xFFFFFFFE.toInt()) < it } == true
        if (entryIsBogus) {
            val fallback = loaded.info.symbols["gcc_entry"] ?: loaded.info.symbols["vm_main"]
            if (fallback != null && fallback != 0) {
                entryValue = fallback
                log("Entry ELF tidak valid — memakai simbol entry 0x${fallback.toString(16)}")
            }
        }
        val entryPc = RAM_BASE + (entryValue and 0xFFFFFFFE.toInt())
        setupBoot(
            dataBaseInt, heapBase, entryPc, (entryValue and 1) == 1, resolverAddr,
            fileName, "ELF ${if (elf.eType == 3) "ET_DYN" else "ET_EXEC"} reloc=${elf.relocations.size}" +
                (if (vre) " VRE" else "")
        )
    }

    private fun bootFlat(loaded: LoadedPackage, fileName: String) {
        val flat = loaded.flat ?: return
        val image = loaded.image
        memory.writeBytes(RAM_BASE, image)
        val dataBaseL = RAM_BASE.toLong() +
            (((flat.roSize.toLong() + flat.rwSize.toLong()) + 3) and 0xFFFFFFFCL) + 0x80L
        val dataBaseInt = dataBaseL.toInt()
        if (flat.rwSize > 0) {
            val srcEnd = minOf(flat.roSize + flat.rwSize, image.size)
            if (srcEnd > flat.roSize) {
                memory.writeBytes(dataBaseInt, image, flat.roSize, srcEnd - flat.roSize)
            }
        }
        val heapBase = dataBaseInt + flat.rwSize + flat.bssSize
        var resolverAddr = 0
        val slot = VxpLoader.findFlatResolverSlot(image)
        if (slot != null) {
            resolverAddr = dataBaseInt + slot
            memory.protectWord(resolverAddr, ArmCpu.API_BASE)
        }
        setupBoot(
            dataBaseInt, heapBase, RAM_BASE, false, resolverAddr,
            fileName, "flat terkompresi RO=${flat.roSize} RW=${flat.rwSize} BSS=${flat.bssSize}"
        )
    }

    /**
     * Apply ET_DYN relocations with RAM_BASE as the load bias. Undefined
     * imports outside the known no-op set still get a BX LR thunk (and a log
     * line) instead of aborting the boot.
     */
    private fun applyElfRelocations(elf: ElfImageData, imageEnd: Int) {
        val thunks = HashMap<String, Int>()
        for (rel in elf.relocations) {
            val symbol = rel.symbol ?: continue
            if (symbol.defined || thunks.containsKey(symbol.name)) continue
            if (symbol.name !in NOOP_DYNAMIC_IMPORTS) {
                logOnce(
                    "dynsym:${symbol.name}",
                    "Import dinamis '${symbol.name}' tidak dikenal platform — dipetakan ke thunk kosong."
                )
            }
            val thunk = RAM_BASE + imageEnd + 0x20 + 4 * thunks.size
            memory.write32(thunk, 0xE12FFF1E.toInt()) // BX LR
            thunks[symbol.name] = thunk
        }
        var applied = 0
        for (rel in elf.relocations) {
            val target = RAM_BASE + rel.target
            when (rel.kind) {
                23 -> { // R_ARM_RELATIVE: B + A (A stored at the target for REL)
                    val addend = rel.addend ?: memory.read32(target)
                    memory.write32(target, RAM_BASE + addend)
                    applied++
                }
                2, 22 -> { // R_ARM_ABS32 / R_ARM_JUMP_SLOT
                    val symbol = rel.symbol ?: continue
                    val addend = rel.addend ?: memory.read32(target)
                    val value = if (symbol.defined) {
                        RAM_BASE + symbol.value + addend
                    } else {
                        val thunk = thunks[symbol.name] ?: continue
                        thunk + addend
                    }
                    memory.write32(target, value)
                    applied++
                }
                else -> logOnce("reloc-kind:${rel.kind}", "Jenis relokasi ARM ${rel.kind} dilewati di 0x${rel.target.toString(16)}")
            }
        }
        if (elf.relocations.isNotEmpty()) {
            log("Relokasi dinamis: $applied/${elf.relocations.size} diterapkan, ${thunks.size} thunk")
        }
    }

    // ---------------- screen ----------------

    private fun resizeScreen(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || w > 2000 || h > 3000) return
        screenW = w
        screenH = h
        pixels = IntArray(w * h) { 0xFF000000.toInt() }
        frameBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        layers.clear()
        images.clear()
        activeLayer = 0
        implicitPrimary = false
        textClip = null
        textCacheText = null
    }

    /** Incremented every time pixels are actually uploaded to [frameBitmap]. */
    @Volatile
    var frameVersion = 0
        private set

    private fun presentPixels() = presentPixels(0, screenH - 1)

    private fun presentPixels(firstRow: Int, lastRow: Int) {
        if (lastRow < firstRow || screenW <= 0 || screenH <= 0) return
        try {
            val rows = lastRow - firstRow + 1
            frameBitmap.setPixels(pixels, firstRow * screenW, screenW, 0, firstRow, screenW, rows)
            frameVersion++
        } catch (e: Exception) {
            // bitmap size changed concurrently; next present will fix it
        }
    }

    private fun drawMessage(vararg lines: String) {
        pixels.fill(0xFF0F172A.toInt())
        var y = 24
        for (line in lines) {
            drawTextDirect(line, 12, y, 0xFFFFFF)
            y += 22
        }
        presentPixels()
    }

    private fun argbFrom565(c: Int): Int {
        val v = c and 0xFFFF
        val r5 = (v ushr 11) and 31
        val g6 = (v ushr 5) and 63
        val b5 = v and 31
        val r = (r5 shl 3) or (r5 shr 2)
        val g = (g6 shl 2) or (g6 shr 5)
        val b = (b5 shl 3) or (b5 shr 2)
        return (0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
    }

    private fun rgb565(r: Int, g: Int, b: Int): Int =
        (((r and 0xF8) shl 8) or ((g and 0xFC) shl 3) or ((b and 0xF8) shr 3))

    // ---------------- guest heap ----------------

    /**
     * Bump allocator with a best-fit free list, mirroring the reference
     * guest_alloc: minimum 16-byte payload, 4-byte alignment, split the
     * tail of an oversized free block.
     */
    private fun guestAlloc(bytesIn: Int, limit: Int): Int {
        val bytes = maxOf(bytesIn, 16)
        val aligned = (bytes + 3) and 0xFFFFFFFC.toInt()
        if (aligned <= 0) return 0
        var bestIdx = -1
        var bestLen = Int.MAX_VALUE
        var i = 0
        while (i < freedBlocks.size) {
            val len = freedBlocks[i].second
            if (len >= aligned && len < bestLen) {
                bestLen = len
                bestIdx = i
            }
            i++
        }
        if (bestIdx >= 0) {
            val (addr, len) = freedBlocks.removeAt(bestIdx)
            val claimed = if (len > aligned + 8) {
                freedBlocks.add(Pair(addr + aligned, len - aligned))
                aligned
            } else {
                len
            }
            allocations.add(Pair(addr, claimed))
            return addr
        }
        if (heapNext.toLong() + aligned.toLong() > ul(limit)) return 0
        val ptr = heapNext
        heapNext += aligned
        allocations.add(Pair(ptr, aligned))
        return ptr
    }

    private fun guestFree(ptr: Int): Boolean {
        var index = -1
        var i = 0
        while (i < allocations.size) {
            val (addr, len) = allocations[i]
            if (ptr >= addr && ptr.toLong() - addr.toLong() < len.toLong()) {
                index = i
                break
            }
            i++
        }
        if (index < 0) return false
        val block = allocations.removeAt(index)
        freedBlocks.add(block)
        return true
    }

    private fun allocGuestCanvas(bytes: Int): Int = guestAlloc(bytes, apiScratchBase())

    // ---------------- layers / images ----------------

    private fun ensurePrimaryCanvas(): Int {
        if (layers.isEmpty()) {
            val w = screenW
            val h = screenH
            val ptr = allocGuestCanvas(w * h * 2)
            layers.add(
                Layer(0, 0, w, h, ShortArray(w * h), 0xFFFFFFFF.toInt(), ptr, 255)
            )
            implicitPrimary = true
            activeLayer = 0
        }
        return layers[0].guestBuf
    }

    private fun ensureLayer(handle: Int) {
        if (handle < 0 || handle >= layers.size) {
            ensurePrimaryCanvas()
        }
    }

    private fun addLayer(x: Int, y: Int, w: Int, h: Int, transparent: Int, canvasPixels: Int?): Int {
        if (w <= 0 || h <= 0) return -1
        if (implicitPrimary && canvasPixels == null && layers.isNotEmpty()) {
            val primary = layers[0]
            if (x == primary.x && y == primary.y && w == primary.w && h == primary.h) {
                implicitPrimary = false
                primary.transparentColor = transparent
                return 0
            }
        }
        if (layers.size >= MAX_LAYERS) return -1
        val bytesL = w.toLong() * h.toLong() * 2L
        if (bytesL > 64L * 1024 * 1024) return -1
        val guestBuf = canvasPixels ?: allocGuestCanvas(bytesL.toInt())
        if (guestBuf == 0) return -1
        val handle = layers.size
        layers.add(
            Layer(x, y, w, h, ShortArray(w * h), transparent, guestBuf, 255)
        )
        if (handle == 0) activeLayer = 0
        return handle
    }

    private fun lendPrimaryCanvas(): Int = ensurePrimaryCanvas()

    private fun layerByHandle(handle: Int): Layer? =
        if (handle in layers.indices) layers[handle] else null

    private fun markLayerDirty(layer: Layer, x: Int, y: Int) {
        if (!layer.dirty) {
            layer.dirty = true
            layer.dirtyX0 = x
            layer.dirtyY0 = y
            layer.dirtyX1 = x + 1
            layer.dirtyY1 = y + 1
        } else {
            if (x < layer.dirtyX0) layer.dirtyX0 = x
            if (y < layer.dirtyY0) layer.dirtyY0 = y
            if (x + 1 > layer.dirtyX1) layer.dirtyX1 = x + 1
            if (y + 1 > layer.dirtyY1) layer.dirtyY1 = y + 1
        }
    }

    /**
     * Push host-drawn shadow pixels to guest RAM in bulk (native rect copy).
     * Host draw ops deliberately avoid per-pixel guest writes: a fullscreen
     * fill used to cost tens of thousands of JNI calls. Anything that reads
     * the surface from guest RAM (compose, blits, get_pixel) pushes first.
     */
    private fun pushLayerDirty(layer: Layer) {
        if (!layer.dirty) return
        layer.dirty = false
        if (layer.guestBuf == 0) return
        val x0 = layer.dirtyX0.coerceIn(0, layer.w)
        val y0 = layer.dirtyY0.coerceIn(0, layer.h)
        val x1 = layer.dirtyX1.coerceIn(x0, layer.w)
        val y1 = layer.dirtyY1.coerceIn(y0, layer.h)
        if (x1 <= x0 || y1 <= y0) return
        memory.pushShortsRect(
            layer.guestBuf, layer.w, layer.buffer, layer.w, x0, y0, x1 - x0, y1 - y0
        )
    }

    /**
     * Refresh the host shadow from guest RAM (captures guest direct writes
     * to its canvas). Pushes first so pending host draws are not lost.
     */
    private fun pullLayerPixels(layer: Layer) {
        pushLayerDirty(layer)
        if (layer.guestBuf == 0) return
        memory.readShortsInto(layer.guestBuf, layer.buffer)
    }

    private fun putPixel(layer: Layer, px: Int, py: Int, color: Int) {
        if (px < 0 || py < 0 || px >= layer.w || py >= layer.h) return
        layer.buffer[py * layer.w + px] = color.toShort()
        markLayerDirty(layer, px, py)
    }

    private fun fillLayer(layer: Layer, color: Int) {
        layer.buffer.fill(color.toShort())
        layer.dirty = true
        layer.dirtyX0 = 0
        layer.dirtyY0 = 0
        layer.dirtyX1 = layer.w
        layer.dirtyY1 = layer.h
    }

    private fun markLayerDirtyRect(layer: Layer, x0: Int, y0: Int, x1: Int, y1: Int) {
        if (!layer.dirty) {
            layer.dirty = true
            layer.dirtyX0 = x0
            layer.dirtyY0 = y0
            layer.dirtyX1 = x1
            layer.dirtyY1 = y1
        } else {
            if (x0 < layer.dirtyX0) layer.dirtyX0 = x0
            if (y0 < layer.dirtyY0) layer.dirtyY0 = y0
            if (x1 > layer.dirtyX1) layer.dirtyX1 = x1
            if (y1 > layer.dirtyY1) layer.dirtyY1 = y1
        }
    }

    /** Solid-fill a rect of the shadow buffer (pre-clipped to the layer). */
    private fun fillLayerRect(layer: Layer, x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
        val c = color.toShort()
        var yy = y0
        while (yy < y1) {
            val base = yy * layer.w
            java.util.Arrays.fill(layer.buffer, base + x0, base + x1, c)
            yy++
        }
        markLayerDirtyRect(layer, x0, y0, x1, y1)
    }

    private var composeBuf = IntArray(0)

    /**
     * Compose the selected layers onto the screen with the native engine.
     * Host-drawn shadow pixels are pushed to guest RAM first; composition
     * then reads guest RAM (host draws and guest direct writes alike) and
     * reports the changed row band against the presented frame. A full
     * flush starts from black; a partial flush (explicit handles)
     * composites over the current frame so other layers stay visible.
     * Transparency: a 565-range transparentColor is the key color (skipped
     * on every layer, including the first); 0xFFFFFFFF means fully opaque.
     */
    /** MREmu vm_graphic_flush_layer pacing: sleep to the next 30 fps boundary. */
    private fun paceFlushLayer() {
        try {
            val nowUs = System.nanoTime() / 1000L
            val remainUs = 33333L - (nowUs % 33333L)
            if (remainUs > 500L) Thread.sleep(remainUs / 1000L)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun deleteLayerInternal(handle: Int, freeBuf: Boolean) {
        if (handle !in layers.indices) return
        val removed = layers.removeAt(handle)
        if (freeBuf && removed.guestBuf != 0) guestFree(removed.guestBuf)
        if (handle < activeLayer) activeLayer--
        if (handle < oldLayer) oldLayer--
        if (oldLayer >= layers.size) oldLayer = -1
        if (activeLayer >= layers.size) activeLayer = maxOf(0, layers.size - 1)
        if (layers.isEmpty()) implicitPrimary = false
    }

    private fun flushGuestCanvases(handles: List<Int>?) {
        if (layers.isEmpty()) return
        val selected: List<Int> = handles ?: layers.indices.toList()
        val selLayers = ArrayList<Layer>(selected.size)
        for (handle in selected) {
            val layer = layers.getOrNull(handle) ?: continue
            pushLayerDirty(layer)
            selLayers.add(layer)
        }
        if (selLayers.isEmpty()) return

        val frameSize = screenW * screenH
        if (composeBuf.size != frameSize) composeBuf = IntArray(frameSize)
        if (pixels.size != frameSize) pixels = IntArray(frameSize) { 0xFF000000.toInt() }
        // MREmu keeps the screen buffer between flushes: pixels not covered
        // by any opaque layer pixel keep their previous value. Clearing to
        // black here punched holes in games that flush overlays only.
        System.arraycopy(pixels, 0, composeBuf, 0, frameSize)

        val n = selLayers.size
        val xs = IntArray(n)
        val ys = IntArray(n)
        val ws = IntArray(n)
        val hs = IntArray(n)
        val addrs = IntArray(n)
        val keys = IntArray(n)
        val alphas = IntArray(n)
        for (i in 0 until n) {
            val layer = selLayers[i]
            xs[i] = layer.x
            ys[i] = layer.y
            ws[i] = layer.w
            hs[i] = layer.h
            addrs[i] = layer.guestBuf
            keys[i] = if (ul(layer.transparentColor) <= 0xFFFFL) {
                layer.transparentColor and 0xFFFF
            } else {
                -1
            }
            alphas[i] = layer.alpha.coerceIn(1, 255)
        }
        val res = memory.compose(
            composeBuf, pixels, screenW, screenH, false,
            xs, ys, ws, hs, addrs, keys, alphas
        )
        // Refresh host shadows from guest RAM so subsequent host read-ops
        // (flatten, layer-sourced blits) see guest direct writes.
        for (layer in selLayers) pullLayerPixels(layer)
        if (res[0] == 0) return
        val firstRow = res[1]
        val lastRow = res[2]
        var y = firstRow
        while (y <= lastRow) {
            System.arraycopy(composeBuf, y * screenW, pixels, y * screenW, screenW)
            y++
        }
        presentPixels(firstRow, lastRow)
    }

    /** Reserve guest RAM for [header] bytes of metadata followed by [body]. */
    private fun publishBlock(header: Int, body: ByteArray): Int {
        val total = header + body.size
        val ptr = allocGuestCanvas(total)
        if (ptr == 0) return 0
        if (body.isNotEmpty()) {
            memory.writeBytes(ptr + header, body)
        }
        return ptr
    }

    private fun makeProp(
        w: Int, h: Int, byteLen: Int,
        flag: Int = 0, trans: Int = TRANSPARENT_KEY
    ): ByteArray {
        // struct frame_prop: flag@0, width@6, height@8, trans_color@14, offset@16 (20 bytes).
        val prop = ByteArray(20)
        prop[0] = flag.toByte()
        prop[6] = w.toByte()
        prop[7] = (w ushr 8).toByte()
        prop[8] = h.toByte()
        prop[9] = (h ushr 8).toByte()
        prop[14] = trans.toByte()
        prop[15] = (trans ushr 8).toByte()
        prop[16] = byteLen.toByte()
        prop[17] = (byteLen ushr 8).toByte()
        prop[18] = (byteLen ushr 16).toByte()
        prop[19] = (byteLen ushr 24).toByte()
        return prop
    }

    private fun putU16(b: ByteArray, off: Int, v: Int) {
        b[off] = v.toByte()
        b[off + 1] = (v ushr 8).toByte()
    }

    private fun putU32(b: ByteArray, off: Int, v: Int) {
        b[off] = v.toByte()
        b[off + 1] = (v ushr 8).toByte()
        b[off + 2] = (v ushr 16).toByte()
        b[off + 3] = (v ushr 24).toByte()
    }

    /** Write the 32-byte MTKCANVAS signature + first frame property (MREmu layout). */
    private fun writeCanvasHeader(
        canvas: Int, frameCount: Int, format: Int, flag: Int,
        w: Int, h: Int, transColor: Int, offset: Int
    ) {
        val hdr = ByteArray(32)
        val magic = "MTKCANVAS".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, hdr, 0, 9)
        hdr[9] = frameCount.toByte()
        hdr[10] = 0xFF.toByte()
        hdr[11] = format.toByte()
        hdr[12] = flag.toByte()
        putU16(hdr, 17, w)
        putU16(hdr, 19, h)
        putU32(hdr, 24, transColor)
        putU32(hdr, 28, offset)
        memory.writeBytes(canvas, hdr)
    }

    private fun registerImage(image: ImageEntry) {
        val slot = images.indexOfFirst { it.canvas == 0 }
        if (slot >= 0) images[slot] = image else images.add(image)
    }

    private fun imageIndex(canvas: Int): Int? {
        var i = 0
        while (i < images.size) {
            if (images[i].canvas == canvas && canvas != 0) return i
            i++
        }
        val idx = canvas - 1
        if (idx in images.indices && images[idx].canvas != 0) return idx
        return null
    }

    private fun imageByCanvas(canvas: Int): ImageEntry? = imageIndex(canvas)?.let { images[it] }

    private fun releaseImage(canvas: Int) {
        val index = imageIndex(canvas) ?: return
        val image = images[index]
        val pixelsPtr = image.canvas + VM_CANVAS_DATA_OFFSET
        if (layers.any { it.guestBuf == pixelsPtr }) return
        val canvasBlock = image.canvas
        val propBlock = image.prop
        image.canvas = 0
        image.prop = 0
        image.pixels = ShortArray(0)
        if (canvasBlock != 0) guestFree(canvasBlock)
        if (propBlock != 0) guestFree(propBlock)
    }

    private fun containsGuest(addr: Int): Boolean {
        val u = ul(addr)
        val lo = ul(RAM_BASE)
        val hi = lo + ramSizeBytes.toLong() + STACK_SCRATCH + API_SCRATCH_SIZE
        return u in lo until hi
    }

    private fun guestRamAvailable(addr: Int): Int {
        if (!containsGuest(addr)) return 0
        val remaining = (ul(RAM_BASE) + ramSizeBytes + STACK_SCRATCH + API_SCRATCH_SIZE) - ul(addr)
        return minOf(remaining, MAX_GUEST_IMAGE_BYTES.toLong()).toInt().coerceAtLeast(0)
    }

    private class DecodedFrame(val w: Int, val h: Int, val pixels: ShortArray, val hasTrans: Boolean)

    private fun bitmapToFrame(bmp: Bitmap): DecodedFrame? {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096) {
            bmp.recycle()
            return null
        }
        val argb = IntArray(w * h)
        bmp.getPixels(argb, 0, w, 0, 0, w, h)
        bmp.recycle()
        val pixels565 = ShortArray(w * h)
        var hasTrans = false
        var i = 0
        while (i < argb.size) {
            val px = argb[i]
            val a = (px ushr 24) and 0xFF
            if (a < 0x40) {
                pixels565[i] = TRANSPARENT_KEY.toShort()
                hasTrans = true
            } else {
                pixels565[i] = rgb565((px ushr 16) and 0xFF, (px ushr 8) and 0xFF, px and 0xFF).toShort()
            }
            i++
        }
        return DecodedFrame(w, h, pixels565, hasTrans)
    }

    /** Split an animated GIF into full-canvas frames (MREmu load_image_gif). */
    private fun decodeGifFrames(data: ByteArray): List<DecodedFrame>? {
        val movie = try {
            android.graphics.Movie.decodeByteArray(data, 0, data.size)
        } catch (e: Exception) {
            null
        } ?: return null
        val w = movie.width()
        val h = movie.height()
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096) return null
        val duration = movie.duration()
        val endT = if (duration > 0) duration else 1
        val frames = mutableListOf<DecodedFrame>()
        var lastHash = 0
        val scratch = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cnv = Canvas(scratch)
        var t = 0
        var samples = 0
        while (t < endT && samples < 600) {
            movie.setTime(t)
            cnv.drawColor(0)
            movie.draw(cnv, 0f, 0f)
            val copy = Bitmap.createBitmap(scratch)
            val f = bitmapToFrame(copy)
            if (f != null) {
                var hash = 1
                for (v in f.pixels) hash = hash * 31 + v.toInt()
                if (frames.isEmpty() || hash != lastHash) {
                    frames.add(f)
                    lastHash = hash
                }
            }
            t += 10
            samples++
        }
        scratch.recycle()
        return if (frames.isEmpty()) null else frames
    }

    /** Decode an encoded image stream from guest memory to RGB565 frames. */
    private fun decodeGuestImageFrames(addr: Int, len: Int): List<DecodedFrame>? {
        if (addr == 0) return null
        var available = guestRamAvailable(addr)
        if (len > 0) available = minOf(available, len)
        if (available < 8) return null
        val data = memory.readBytes(addr, available)
        val isGif = data.size > 3 &&
            data[0] == 'G'.code.toByte() && data[1] == 'I'.code.toByte() && data[2] == 'F'.code.toByte()
        if (isGif) {
            val frames = decodeGifFrames(data)
            if (frames != null && frames.isNotEmpty()) return frames
        }
        val bmp = try {
            BitmapFactory.decodeByteArray(data, 0, data.size)
        } catch (e: Exception) {
            null
        } ?: return null
        val single = bitmapToFrame(bmp) ?: return null
        return listOf(single)
    }

    /** First frame only (legacy draw-image paths). */
    private fun decodeGuestImage(addr: Int, len: Int): Triple<Int, Int, ShortArray>? {
        val f = decodeGuestImageFrames(addr, len)?.firstOrNull() ?: return null
        return Triple(f.w, f.h, f.pixels)
    }

    private fun loadGuestImage(addr: Int, len: Int): Int {
        val frames = decodeGuestImageFrames(addr, len) ?: return 0
        // Canvas body: frame0 data, then (frame_property + data) per extra
        // frame; the 32-byte header carries signature + first frame property.
        val parts = mutableListOf<ByteArray>()
        var bodySize = 0
        for ((idx, f) in frames.withIndex()) {
            if (idx > 0) {
                val cfp = ByteArray(20)
                cfp[0] = if (f.hasTrans) 1 else 0
                putU16(cfp, 5, f.w)
                putU16(cfp, 7, f.h)
                putU32(cfp, 12, if (f.hasTrans) TRANSPARENT_KEY else -1)
                putU32(cfp, 16, f.pixels.size * 2)
                parts.add(cfp)
                bodySize += 20
            }
            val pb = ByteArray(f.pixels.size * 2)
            var i = 0
            while (i < f.pixels.size) {
                val v = f.pixels[i].toInt() and 0xFFFF
                pb[i * 2] = v.toByte()
                pb[i * 2 + 1] = (v ushr 8).toByte()
                i++
            }
            parts.add(pb)
            bodySize += pb.size
        }
        val body = ByteArray(bodySize)
        var off = 0
        for (part in parts) {
            System.arraycopy(part, 0, body, off, part.size)
            off += part.size
        }
        val canvas = publishBlock(VM_CANVAS_DATA_OFFSET, body)
        if (canvas == 0) return 0
        val f0 = frames[0]
        writeCanvasHeader(
            canvas, frames.size, 0,
            if (f0.hasTrans) 1 else 0, f0.w, f0.h,
            if (f0.hasTrans) TRANSPARENT_KEY else -1,
            f0.pixels.size * 2
        )
        val propAddr = publishBlock(
            0,
            makeProp(
                f0.w, f0.h, f0.pixels.size * 2,
                if (f0.hasTrans) 1 else 0,
                if (f0.hasTrans) TRANSPARENT_KEY else 0xFFFF
            )
        )
        if (propAddr == 0) {
            guestFree(canvas)
            return 0
        }
        registerImage(
            ImageEntry(
                canvas, propAddr, f0.w, f0.h, f0.pixels, TRANSPARENT_KEY, true,
                f0.hasTrans, frames.size
            )
        )
        return canvas
    }

    private fun createCanvas(wIn: Int, hIn: Int): Int {
        if (wIn <= 0 || hIn <= 0) return 0
        val bytes = wIn * hIn * 2
        val canvas = publishBlock(VM_CANVAS_DATA_OFFSET, ByteArray(bytes))
        if (canvas == 0) return 0
        writeCanvasHeader(canvas, 1, 0, 0, wIn, hIn, 0, bytes)
        val propAddr = publishBlock(0, makeProp(wIn, hIn, bytes))
        if (propAddr == 0) {
            guestFree(canvas)
            return 0
        }
        registerImage(
            ImageEntry(canvas, propAddr, wIn, hIn, ShortArray(0), TRANSPARENT_KEY, false, false, 1)
        )
        return canvas
    }

    private fun drawImageBytes(handle: Int, x: Int, y: Int, addr: Int, len: Int): Boolean {
        val (w, h, pixels565) = decodeGuestImage(addr, len) ?: return false
        var index = if (handle < 0 || handle !in layers.indices) activeLayer else handle
        if (index !in layers.indices) {
            ensurePrimaryCanvas()
            index = activeLayer
        }
        val layer = layers.getOrNull(index) ?: return false
        var row = 0
        while (row < h) {
            val py = y + row
            if (py in 0 until layer.h) {
                var col = 0
                while (col < w) {
                    val px = x + col
                    if (px in 0 until layer.w) {
                        val v = pixels565[row * w + col].toInt() and 0xFFFF
                        if (v != TRANSPARENT_KEY) {
                            putPixel(layer, px, py, v)
                        }
                    }
                    col++
                }
            }
            row++
        }
        return true
    }

    /** (pixel pointer, width, height) of a guest buffer, or null. */
    private fun surfaceExtent(buffer: Int): Triple<Int, Int, Int>? {
        if (buffer == 0) {
            val ptr = ensurePrimaryCanvas()
            val layer = layers.firstOrNull() ?: return null
            pushLayerDirty(layer)
            return Triple(ptr, layer.w, layer.h)
        }
        if (ul(buffer) < SURFACE_HANDLE_LIMIT.toLong()) {
            val layer = layerByHandle(buffer) ?: return null
            pushLayerDirty(layer)
            return Triple(layer.guestBuf, layer.w, layer.h)
        }
        val image = imageSurfaceExtent(buffer)
        for (layer in layers) {
            val head = layer.guestBuf
            if (head != buffer && (image != null || head + VM_CANVAS_DATA_OFFSET != buffer)) {
                continue
            }
            pushLayerDirty(layer)
            return Triple(head, layer.w, layer.h)
        }
        return image
    }

    private fun imageSurfaceExtent(buffer: Int): Triple<Int, Int, Int>? {
        for (image in images) {
            if (image.canvas == 0) continue
            val px = image.canvas + VM_CANVAS_DATA_OFFSET
            if (buffer == image.canvas || buffer == px) {
                return Triple(px, image.w, image.h)
            }
        }
        return null
    }

    // ---------------- canvas headers (MREmu Canvas.cpp semantics) ----------------
    // In-memory canvas layout: 12-byte signature ("MTKCANVAS" + frame_count
    // + 0xFF + color_format), then per frame a packed 20-byte
    // canvas_frame_property {flag u8, left u16, top u16, width u16,
    // height u16, delay u16, trans_color_index u8, trans_color u32,
    // offset u32} followed by the pixel data. Formats: 0=RGB565,
    // 1=RGB888, 2=RGBA8888, 3=PARGB8888.

    private class FrameInfo(
        val flag: Int, val left: Int, val top: Int, val width: Int, val height: Int,
        val delay: Int, val transColor: Int, val offset: Int, val dataAddr: Int
    )

    private fun isCanvasMagic(addr: Int): Boolean {
        if (addr == 0) return false
        val b = try {
            memory.readBytes(addr, 9)
        } catch (e: Exception) {
            return false
        }
        if (b.size < 9) return false
        for (i in 0 until 9) {
            if (b[i] != "MTKCANVAS"[i].code.toByte()) return false
        }
        return true
    }

    /** Signature address for a canvas pointer (data or signature), or 0. */
    private fun findCanvasSignature(buf: Int): Int {
        if (buf == 0) return 0
        if (isCanvasMagic(buf)) return buf
        val alt = buf - VM_CANVAS_DATA_OFFSET
        if (alt != 0 && isCanvasMagic(alt)) return alt
        return 0
    }

    private fun canvasFrame(sig: Int, frameIndexIn: Int): FrameInfo? {
        if (sig == 0) return null
        var idx = frameIndexIn
        if (idx > 0) idx-- // MREmu get_canvas_frame_by_ind quirk (1-based > 0)
        val count = maxOf(memory.read8(sig + 9), 1)
        if (idx < 0 || idx >= count) return null
        var off = 12
        var cfp = sig + 12
        var i = 0
        while (i < idx) {
            cfp = sig + off
            off += 20 + memory.read32(cfp + 16)
            i++
        }
        cfp = sig + off
        return FrameInfo(
            flag = memory.read8(cfp),
            left = memory.read16(cfp + 1),
            top = memory.read16(cfp + 3),
            width = memory.read16(cfp + 5),
            height = memory.read16(cfp + 7),
            delay = memory.read16(cfp + 9),
            transColor = memory.read32(cfp + 12),
            offset = memory.read32(cfp + 16),
            dataAddr = cfp + 20
        )
    }

    /**
     * A resolved drawing surface (MREmu: canvas_frame_property of the
     * target). [layer] is set for layer-backed surfaces (host shadow);
     * [image] for registered canvases. Format 0 is RGB565.
     */
    private class Surface(
        val dataAddr: Int,
        val w: Int,
        val h: Int,
        val format: Int,
        val transFlag: Boolean,
        val transColor: Int,
        val layer: Layer?,
        val image: ImageEntry?
    )

    private fun layerTrans(layer: Layer): Pair<Boolean, Int> =
        if (ul(layer.transparentColor) <= 0xFFFFL) {
            Pair(true, layer.transparentColor and 0xFFFF)
        } else {
            Pair(false, -1)
        }

    private fun resolveSurface(buffer: Int): Surface? {
        if (buffer == 0) {
            val ptr = ensurePrimaryCanvas()
            val layer = layers.firstOrNull() ?: return null
            pushLayerDirty(layer)
            val (f, c) = layerTrans(layer)
            return Surface(ptr, layer.w, layer.h, 0, f, c, layer, null)
        }
        if (ul(buffer) < SURFACE_HANDLE_LIMIT.toLong()) {
            val layer = layerByHandle(buffer) ?: return null
            pushLayerDirty(layer)
            val (f, c) = layerTrans(layer)
            return Surface(layer.guestBuf, layer.w, layer.h, 0, f, c, layer, null)
        }
        for (layer in layers) {
            if (layer.guestBuf != 0 &&
                (buffer == layer.guestBuf || buffer == layer.guestBuf + VM_CANVAS_DATA_OFFSET)
            ) {
                pushLayerDirty(layer)
                val (f, c) = layerTrans(layer)
                return Surface(layer.guestBuf, layer.w, layer.h, 0, f, c, layer, null)
            }
        }
        for (image in images) {
            if (image.canvas == 0) continue
            if (buffer == image.canvas || buffer == image.canvas + VM_CANVAS_DATA_OFFSET) {
                return Surface(
                    image.canvas + VM_CANVAS_DATA_OFFSET, image.w, image.h, 0,
                    image.transEnabled, image.transparent, null, image
                )
            }
        }
        val sig = findCanvasSignature(buffer)
        if (sig != 0) {
            val frame = canvasFrame(sig, 0) ?: return null
            if (frame.width <= 0 || frame.height <= 0) return null
            return Surface(
                frame.dataAddr, frame.width, frame.height, memory.read8(sig + 11),
                frame.flag != 0, frame.transColor, null, null
            )
        }
        return null
    }

    /**
     * Buffer-form fallback for raw guest pixel blocks that are neither
     * layers nor canvases (legacy games pass malloc'd framebuffers);
     * treated as an RGB565 screen-stride block, as the old host did.
     */
    private fun resolveSurfaceOrRaw(buffer: Int): Surface? {
        if (buffer == 0) return null
        return resolveSurface(buffer) ?: Surface(buffer, screenW, screenH, 0, false, -1, null, null)
    }

    private fun color565ToRgba(c: Int): Int {
        val r = ((c ushr 11) and 0x1F) * 255 / 31
        val g = ((c ushr 5) and 0x3F) * 255 / 63
        val b = (c and 0x1F) * 255 / 31
        return (r shl 24) or (g shl 16) or (b shl 8) or 0xFF
    }

    /** [stX, stY, endX, endY) — box ∩ surface ∩ global clip ∩ layer clip. */
    private fun clipBox(surf: Surface, x0: Int, y0: Int, x1: Int, y1: Int): IntArray {
        var stX = maxOf(x0, 0)
        var stY = maxOf(y0, 0)
        var enX = minOf(x1, surf.w)
        var enY = minOf(y1, surf.h)
        if (globalClip.flag) {
            stX = maxOf(stX, globalClip.x1)
            stY = maxOf(stY, globalClip.y1)
            enX = minOf(enX, globalClip.x2 + 1)
            enY = minOf(enY, globalClip.y2 + 1)
        }
        val lc = surf.layer?.clip
        if (lc != null && lc.flag) {
            stX = maxOf(stX, lc.x1)
            stY = maxOf(stY, lc.y1)
            enX = minOf(enX, lc.x2 + 1)
            enY = minOf(enY, lc.y2 + 1)
        }
        if (enX < stX) enX = stX
        if (enY < stY) enY = stY
        return intArrayOf(stX, stY, enX, enY)
    }

    /** Fill a pre-clipped box. Layer surfaces must be pulled by the caller. */
    private fun surfFillRect(surf: Surface, x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
        if (x1 <= x0 || y1 <= y0) return
        val layer = surf.layer
        if (layer != null) {
            fillLayerRect(layer, x0, y0, x1, y1, color)
        } else if (surf.dataAddr != 0) {
            if (surf.format == 0) {
                memory.fill565(surf.dataAddr, surf.w, x0, y0, x1 - x0, y1 - y0, color and 0xFFFF)
            } else {
                val bpp = colorBytesPerPixel(surf.format)
                val packed = color565ToRgba(color and 0xFFFF)
                var y = y0
                while (y < y1) {
                    var x = x0
                    while (x < x1) {
                        val cell = memory.readBytes(surf.dataAddr + (y * surf.w + x) * bpp, bpp)
                        writeColorAt(cell, 0, surf.format, surf.transColor, packed)
                        memory.writeBytes(surf.dataAddr + (y * surf.w + x) * bpp, cell)
                        x++
                    }
                    y++
                }
            }
        }
    }

    private fun surfPixel(surf: Surface, x: Int, y: Int, color: Int) {
        val layer = surf.layer
        if (layer != null) {
            putPixel(layer, x, y, color)
        } else if (surf.dataAddr != 0) {
            if (surf.format == 0) {
                memory.write16(surf.dataAddr + (y * surf.w + x) * 2, color)
            } else {
                val bpp = colorBytesPerPixel(surf.format)
                val cell = memory.readBytes(surf.dataAddr + (y * surf.w + x) * bpp, bpp)
                writeColorAt(cell, 0, surf.format, surf.transColor, color565ToRgba(color and 0xFFFF))
                memory.writeBytes(surf.dataAddr + (y * surf.w + x) * bpp, cell)
            }
        }
    }

    private fun pullSurface(surf: Surface) {
        surf.layer?.let { pullLayerPixels(it) }
    }

    /** Old-style no-buffer APIs target the lock layer, else layer 0 (MREmu GraphicOld). */
    private fun oldStyleSurface(): Surface? {
        val idx = if (oldLayer in layers.indices) oldLayer else 0
        val layer = layerByHandle(idx) ?: layers.firstOrNull() ?: return null
        pushLayerDirty(layer)
        val (f, c) = layerTrans(layer)
        return Surface(layer.guestBuf, layer.w, layer.h, 0, f, c, layer, null)
    }

    private fun guestBlit(
        dst: Int, dxIn: Int, dyIn: Int, src: Int,
        sxIn: Int, syIn: Int, wIn: Int, hIn: Int, alpha: Int, frameIndex: Int = 0
    ) {
        if (src == 0 || wIn <= 0 || hIn <= 0) return
        val dstSurf = resolveSurface(dst)
            ?: Surface(dst, screenW, screenH, 0, false, -1, null, null)
        if (dstSurf.dataAddr == 0) return
        var srcData: Int
        var srcW: Int
        var srcH: Int
        var srcFmt = 0
        var srcTrans = -1
        val xOff: Int
        val yOff: Int
        val sig = findCanvasSignature(src)
        val frame = if (sig != 0) canvasFrame(sig, frameIndex) else null
        if (sig != 0 && frame != null) {
            srcData = frame.dataAddr
            srcW = frame.width
            srcH = frame.height
            srcFmt = memory.read8(sig + 11)
            if (frame.flag != 0) srcTrans = frame.transColor
            xOff = dxIn - sxIn + frame.left
            yOff = dyIn - syIn + frame.top
        } else {
            val ss = resolveSurface(src)
            if (ss != null) {
                srcData = ss.dataAddr
                srcW = ss.w
                srcH = ss.h
                srcFmt = ss.format
                if (ss.transFlag) srcTrans = ss.transColor
                xOff = dxIn - sxIn
                yOff = dyIn - syIn
            } else {
                // Raw guest block: legacy behaviour (stride = width).
                srcData = src
                srcW = wIn
                srcH = hIn
                xOff = dxIn - sxIn
                yOff = dyIn - syIn
            }
        }
        if (srcData == 0 || srcW <= 0 || srcH <= 0) return
        val b = clipBox(dstSurf, dxIn, dyIn, dxIn + wIn, dyIn + hIn)
        val stX = maxOf(b[0], xOff)
        val stY = maxOf(b[1], yOff)
        val enX = minOf(b[2], xOff + srcW)
        val enY = minOf(b[3], yOff + srcH)
        if (enX <= stX || enY <= stY) return
        val srcX0 = stX - xOff
        val srcY0 = stY - yOff
        val bw = enX - stX
        val bh = enY - stY
        if (dstSurf.format == 0 && srcFmt == 0) {
            // Native blit: row copies / key skip / alpha blend in C.
            memory.blit565(
                dstSurf.dataAddr, dstSurf.w, srcData, srcW,
                stX, stY, srcX0, srcY0, bw, bh,
                if (srcTrans >= 0) srcTrans and 0xFFFF else -1, alpha
            )
        } else {
            genericBlit(dstSurf, srcData, srcW, srcH, srcFmt, srcTrans, stX, stY, srcX0, srcY0, bw, bh, alpha)
        }
    }

    // ---- format-converting blit (port of MREmu Blt.cpp master_blt/blend_rgba) ----

    private fun colorBytesPerPixel(fmt: Int): Int = when (fmt) {
        0 -> 2
        1 -> 3
        else -> 4
    }

    /** Packed RGBA (r | g<<8 | b<<16 | a<<24); transparent reads as 0. */
    private fun readColorAt(row: ByteArray, col: Int, fmt: Int, transColor: Int): Int {
        return when (fmt) {
            0 -> {
                val v = (row[col * 2].toInt() and 0xFF) or ((row[col * 2 + 1].toInt() and 0xFF) shl 8)
                if (v == (transColor and 0xFFFF)) {
                    0
                } else {
                    // argbFrom565 is AARRGGBB; repack to RGBA byte order.
                    val argb = argbFrom565(v)
                    ((argb ushr 16) and 0xFF) or
                        (((argb ushr 8) and 0xFF) shl 8) or
                        ((argb and 0xFF) shl 16) or (0xFF shl 24)
                }
            }
            1 -> {
                val r = row[col * 3].toInt() and 0xFF
                val g = row[col * 3 + 1].toInt() and 0xFF
                val b = row[col * 3 + 2].toInt() and 0xFF
                val c = r or (g shl 8) or (b shl 16)
                if (c == transColor) 0 else (0xFF shl 24) or c
            }
            else -> {
                (row[col * 4].toInt() and 0xFF) or
                    ((row[col * 4 + 1].toInt() and 0xFF) shl 8) or
                    ((row[col * 4 + 2].toInt() and 0xFF) shl 16) or
                    ((row[col * 4 + 3].toInt() and 0xFF) shl 24)
            }
        }
    }

    private fun writeColorAt(row: ByteArray, col: Int, fmt: Int, transColor: Int, packed: Int) {
        val r = packed and 0xFF
        val g = (packed ushr 8) and 0xFF
        val b = (packed ushr 16) and 0xFF
        val a = (packed ushr 24) and 0xFF
        when (fmt) {
            0 -> {
                val v = if (a == 0 && transColor != -1) transColor and 0xFFFF else rgb565(r, g, b)
                row[col * 2] = v.toByte()
                row[col * 2 + 1] = (v ushr 8).toByte()
            }
            1 -> {
                if (a == 0 && transColor != -1) {
                    row[col * 3] = transColor.toByte()
                    row[col * 3 + 1] = (transColor ushr 8).toByte()
                    row[col * 3 + 2] = (transColor ushr 16).toByte()
                } else {
                    row[col * 3] = r.toByte()
                    row[col * 3 + 1] = g.toByte()
                    row[col * 3 + 2] = b.toByte()
                }
            }
            else -> {
                row[col * 4] = r.toByte()
                row[col * 4 + 1] = g.toByte()
                row[col * 4 + 2] = b.toByte()
                row[col * 4 + 3] = a.toByte()
            }
        }
    }

    /** MREmu blend_rgba: src-over with optional global alpha / PARGB source. */
    private fun blendRgba(src: Int, dst: Int, globalAlpha: Int, hasGlobalAlpha: Boolean, srcPARGB: Boolean): Int {
        var sr = src and 0xFF
        var sg = (src ushr 8) and 0xFF
        var sb = (src ushr 16) and 0xFF
        var sa = (src ushr 24) and 0xFF
        if (hasGlobalAlpha) {
            sa = sa * globalAlpha / 255
            if (srcPARGB) {
                sr = sr * globalAlpha / 255
                sg = sg * globalAlpha / 255
                sb = sb * globalAlpha / 255
            }
        }
        if (sa == 0) return dst
        if (sa == 255) return src
        var spr = sr
        var spg = sg
        var spb = sb
        if (!srcPARGB) {
            spr = sr * sa / 255
            spg = sg * sa / 255
            spb = sb * sa / 255
        }
        val dr = dst and 0xFF
        val dg = (dst ushr 8) and 0xFF
        val db = (dst ushr 16) and 0xFF
        val da = (dst ushr 24) and 0xFF
        if (da == 255) {
            val inv = 255 - sa
            return (0xFF shl 24) or (spr + dr * inv / 255) or
                (((spg + dg * inv / 255) and 0xFF) shl 8) or
                (((spb + db * inv / 255) and 0xFF) shl 16)
        }
        val oa = sa + da * (255 - sa) / 255
        if (oa == 0) return 0
        val inv = 255 - sa
        val r = (spr * 255 + dr * da * inv / 255) / oa
        val g = (spg * 255 + dg * da * inv / 255) / oa
        val b = (spb * 255 + db * da * inv / 255) / oa
        return (oa shl 24) or (r and 0xFF) or ((g and 0xFF) shl 8) or ((b and 0xFF) shl 16)
    }

    // BISECTION (v1.7.4): the native MREmu blit starts DISABLED so the
    // emulator uses the Kotlin loop that ran reliably on devices in
    // v1.6.0. (The guard/latch below remains for when it is re-enabled
    // after the remaining force-close is isolated.)
    private var nativeBlitOk = false
    private var nativeBlitTraced = false

    private fun genericBlit(
        dstSurf: Surface, srcData: Int, srcW: Int, srcH: Int, srcFmt: Int, srcTrans: Int,
        stX: Int, stY: Int, srcX0: Int, srcY0: Int, bw: Int, bh: Int, alpha: Int
    ) {
        val sbpp = colorBytesPerPixel(srcFmt)
        val dbpp = colorBytesPerPixel(dstSurf.format)
        val dstTrans = if (dstSurf.transFlag) dstSurf.transColor else -1
        val ga = alpha.coerceIn(0, 255)
        val hasAlpha = ga != 255
        // MREmu's C++ master_blt (mremu/Blt.cpp) does the format
        // conversion natively; the loop below is only its fallback.
        // The native call is bounds-checked and fully guarded: any
        // failure (linkage, staging, unexpected values) latches it off
        // and falls through to the Kotlin loop instead of crashing.
        val inBounds = stX >= 0 && stY >= 0 && srcX0 >= 0 && srcY0 >= 0 &&
            stX + bw <= dstSurf.w && stY + bh <= dstSurf.h &&
            srcX0 + bw <= srcW && srcY0 + bh <= srcH
        if (nativeBlitOk && inBounds) {
            if (!nativeBlitTraced) {
                nativeBlitTraced = true
                Diag.mark("blit:native-first:" + srcFmt + "->" + dstSurf.format)
            }
            val done = try {
                memory.blitRgba(
                    dstSurf.dataAddr, dstSurf.w, dstSurf.h, dstSurf.format, dstTrans,
                    srcData, srcW, srcH, srcFmt, srcTrans,
                    stX, stY, srcX0, srcY0, bw, bh, ga, hasAlpha
                )
            } catch (t: Throwable) {
                nativeBlitOk = false
                false
            }
            if (done) {
                Diag.mark("blit:native-ok")
                dstSurf.layer?.let { pullLayerPixels(it) }
                return
            }
        }
        var row = 0
        while (row < bh) {
            val srcRowAddr = srcData + ((srcY0 + row) * srcW + srcX0) * sbpp
            val srcRow = memory.readBytes(srcRowAddr, bw * sbpp)
            val dstRowAddr = dstSurf.dataAddr + ((stY + row) * dstSurf.w + stX) * dbpp
            val dstRow = memory.readBytes(dstRowAddr, bw * dbpp)
            var col = 0
            while (col < bw) {
                val s = readColorAt(srcRow, col, srcFmt, srcTrans)
                val d = readColorAt(dstRow, col, dstSurf.format, dstTrans)
                val bl = blendRgba(s, d, ga, hasAlpha, srcFmt == 3)
                writeColorAt(dstRow, col, dstSurf.format, dstTrans, bl)
                col++
            }
            memory.writeBytes(dstRowAddr, dstRow)
            row++
        }
        dstSurf.layer?.let { pullLayerPixels(it) }
    }

    private fun guestRect(
        buffer: Int, x: Int, y: Int, w: Int, h: Int,
        color: Int, fill: Boolean, radiusIn: Int
    ) {
        if (w <= 0 || h <= 0) return
        val surf = resolveSurface(buffer)
            ?: Surface(buffer, screenW, screenH, 0, false, -1, null, null)
        if (surf.dataAddr == 0) return
        if (radiusIn > 0) {
            roundRectSurface(surf, x, y, w, h, radiusIn, color, fill)
            return
        }
        val b = clipBox(surf, x, y, x + w, y + h)
        if (b[2] <= b[0] || b[3] <= b[1]) return
        pullSurface(surf)
        if (fill) {
            surfFillRect(surf, b[0], b[1], b[2], b[3], color)
        } else {
            // MREmu vm_graphic_rect: four edges inside the clipped box.
            if (x >= b[0] && x < b[2]) surfFillRect(surf, x, b[1], x + 1, b[3], color)
            val xr = x + w - 1
            if (xr >= b[0] && xr < b[2]) surfFillRect(surf, xr, b[1], xr + 1, b[3], color)
            if (y >= b[1] && y < b[3]) surfFillRect(surf, b[0], y, b[2], y + 1, color)
            val yb = y + h - 1
            if (yb >= b[1] && yb < b[3]) surfFillRect(surf, b[0], yb, b[2], yb + 1, color)
        }
    }

    /** MREmu vm_graphic_fill_rect: border in lineColor, interior backColor. */
    private fun fillRectTwoColors(surf: Surface, x: Int, y: Int, w: Int, h: Int, lineColor: Int, backColor: Int) {
        if (w <= 0 || h <= 0) return
        val b = clipBox(surf, x, y, x + w, y + h)
        if (b[2] <= b[0] || b[3] <= b[1]) return
        pullSurface(surf)
        surfFillRect(surf, b[0], b[1], b[2], b[3], backColor)
        if (lineColor == backColor) return
        if (x >= b[0] && x < b[2]) surfFillRect(surf, x, b[1], x + 1, b[3], lineColor)
        val xr = x + w - 1
        if (xr >= b[0] && xr < b[2]) surfFillRect(surf, xr, b[1], xr + 1, b[3], lineColor)
        if (y >= b[1] && y < b[3]) surfFillRect(surf, b[0], y, b[2], y + 1, lineColor)
        val yb = y + h - 1
        if (yb >= b[1] && yb < b[3]) surfFillRect(surf, b[0], yb, b[2], yb + 1, lineColor)
    }

    private fun onRound(dx: Int, dy: Int, r: Int): Boolean {
        if (dx < 0 || dy < 0) return false
        if (dx >= r || dy >= r) return false
        val cx = r - dx
        val cy = r - dy
        val cr = cx * cx + cy * cy
        return cr < r * r && cr > (r - 1) * (r - 1)
    }

    private fun inRound(dx: Int, dy: Int, r: Int): Boolean {
        if (dx < 0 || dy < 0) return false
        if (dx >= r || dy >= r) return true
        val cx = r - dx
        val cy = r - dy
        return cx * cx + cy * cy < r * r
    }

    private fun roundRectSurface(surf: Surface, x: Int, y: Int, w: Int, h: Int, radiusIn: Int, color: Int, fill: Boolean) {
        if (w <= 0 || h <= 0) return
        val b = clipBox(surf, x, y, x + w, y + h)
        if (b[2] <= b[0] || b[3] <= b[1]) return
        val r = minOf(radiusIn, minOf(w, h) / 2).coerceAtLeast(0)
        pullSurface(surf)
        var sy = b[1]
        while (sy < b[3]) {
            var sx = b[0]
            while (sx < b[2]) {
                val dx1 = sx - x
                val dx2 = x + w - 1 - sx
                val dy1 = sy - y
                val dy2 = y + h - 1 - sy
                val draw = if (fill) {
                    inRound(dx1, dy1, r) && inRound(dx2, dy1, r) &&
                        inRound(dx1, dy2, r) && inRound(dx2, dy2, r)
                } else {
                    onRound(dx1, dy1, r) || onRound(dx2, dy1, r) ||
                        onRound(dx1, dy2, r) || onRound(dx2, dy2, r) ||
                        (dx1 >= r && dx2 >= r && (dy1 == 0 || dy2 == 0)) ||
                        (dy1 >= r && dy2 >= r && (dx1 == 0 || dx2 == 0))
                }
                if (draw) surfPixel(surf, sx, sy, color)
                sx++
            }
            sy++
        }
    }

    private fun drawLegacyLine(buffer: Int, x1: Int, y1: Int, x2: Int, y2: Int, color: Int) {
        val surf = if (buffer == 0) {
            oldStyleSurface()
        } else {
            resolveSurface(buffer) ?: Surface(buffer, screenW, screenH, 0, false, -1, null, null)
        }
        if (surf == null || surf.dataAddr == 0) return
        lineSurface(surf, x1, y1, x2, y2, color)
    }

    private fun lineOnLayer(layer: Layer, x1: Int, y1: Int, x2: Int, y2: Int, color: Int) {
        lineSurface(Surface(layer.guestBuf, layer.w, layer.h, 0, false, -1, layer, null), x1, y1, x2, y2, color)
    }

    /** MREmu vm_graphic_line: dominant-axis interpolation inside the clipped box. */
    private fun lineSurface(surf: Surface, x0In: Int, y0In: Int, x1In: Int, y1In: Int, color: Int) {
        var x0 = x0In
        var y0 = y0In
        var x1 = x1In
        var y1 = y1In
        val b = clipBox(surf, 0, 0, surf.w, surf.h)
        if (x0 == x1 && y0 == y1) {
            if (x0 in b[0] until b[2] && y0 in b[1] until b[3]) {
                pullSurface(surf)
                surfPixel(surf, x0, y0, color)
            }
            return
        }
        pullSurface(surf)
        if (kotlin.math.abs(x1 - x0) >= kotlin.math.abs(y1 - y0)) {
            if (x0 > x1) {
                val tx = x0; x0 = x1; x1 = tx
                val ty = y0; y0 = y1; y1 = ty
            }
            val stX = maxOf(b[0], x0)
            val enX = minOf(b[2], x1 + 1)
            val stY = maxOf(b[1], minOf(y0, y1))
            val enY = minOf(b[3], maxOf(y0, y1) + 1)
            var x = stX
            while (x < enX) {
                val y = y1 - (x1 - x) * (y1 - y0) / (x1 - x0)
                if (y in stY until enY) surfPixel(surf, x, y, color)
                x++
            }
        } else {
            if (y0 > y1) {
                val tx = x0; x0 = x1; x1 = tx
                val ty = y0; y0 = y1; y1 = ty
            }
            val stX = maxOf(b[0], minOf(x0, x1))
            val enX = minOf(b[2], maxOf(x0, x1) + 1)
            val stY = maxOf(b[1], y0)
            val enY = minOf(b[3], y1 + 1)
            var y = stY
            while (y < enY) {
                val x = x1 - (y1 - y) * (x1 - x0) / (y1 - y0)
                if (x in stX until enX) surfPixel(surf, x, y, color)
                y++
            }
        }
    }

    private fun ellipseOnLayer(layer: Layer, x: Int, y: Int, w: Int, h: Int, color: Int) {
        fillEllipseSurface(Surface(layer.guestBuf, layer.w, layer.h, 0, false, -1, layer, null), x, y, w, h, color)
    }

    /** MREmu vm_graphic_fill_ellipse: implicit-equation row spans. */
    private fun fillEllipseSurface(surf: Surface, x: Int, y: Int, w: Int, h: Int, color: Int) {
        if (w <= 0 || h <= 0) return
        val b = clipBox(surf, x, y, x + w, y + h)
        if (b[2] <= b[0] || b[3] <= b[1]) return
        pullSurface(surf)
        val rx = w.toLong()
        val ry = h.toLong()
        val rxSq = rx * rx
        val prod = rxSq * ry * ry
        var sy = b[1]
        while (sy < b[3]) {
            val dy = 2L * sy + 1L - 2L * y - h
            val rem = prod - dy * dy * rxSq
            if (rem >= 0) {
                val limit = kotlin.math.floor(kotlin.math.sqrt(rem.toDouble()) / ry.toDouble()).toLong()
                val c = 2L * x + w - 1L
                val lo = maxOf(-Math.floorDiv(-(c - limit), 2L), b[0].toLong())
                val hi = minOf(Math.floorDiv(c + limit, 2L) + 1L, b[2].toLong())
                if (hi > lo) {
                    surfFillRect(surf, lo.toInt(), sy, hi.toInt(), sy + 1, color)
                }
            }
            sy++
        }
    }

    /** MREmu vm_graphic_ellipse outline (integer ellipse walk). */
    private fun ellipseOutlineSurface(surf: Surface, x: Int, y: Int, w: Int, h: Int, color: Int) {
        if (w <= 0 || h <= 0) return
        val b = clipBox(surf, x, y, x + w, y + h)
        if (b[2] <= b[0] || b[3] <= b[1]) return
        pullSurface(surf)
        fun plot(px: Int, py: Int) {
            if (px in b[0] until b[2] && py in b[1] until b[3]) surfPixel(surf, px, py, color)
        }
        var x0 = x
        var y0 = y
        var x1 = x + w - 1
        var y1 = y + h - 1
        var a = kotlin.math.abs(x1 - x0).toLong()
        val bb = kotlin.math.abs(y1 - y0).toLong()
        var b1 = bb and 1L
        var dx = 4L * (1L - a) * bb * bb
        var dy = 4L * (b1 + 1L) * a * a
        var err = dx + dy + b1 * a * a
        if (x0 > x1) {
            x0 = x1
            x1 = (x1 + a).toInt()
        }
        if (y0 > y1) y0 = y1
        y0 += ((bb + 1L) / 2L).toInt()
        y1 = y0 - b1.toInt()
        a *= 8L * a
        b1 = 8L * bb * bb
        do {
            plot(x1, y0)
            plot(x0, y0)
            plot(x0, y1)
            plot(x1, y1)
            val e2 = 2L * err
            if (e2 <= dy) {
                y0++
                y1--
                err += dy
                dy += a
            }
            if (e2 >= dx || 2L * err > dy) {
                x0++
                x1--
                err += dx
                dx += b1
            }
        } while (x0 <= x1)
        while (y0.toLong() - y1.toLong() < bb) {
            plot(x0 - 1, y0)
            plot(x1 + 1, y0)
            y0++
            plot(x0 - 1, y1)
            plot(x1 + 1, y1)
            y1--
        }
    }

    private fun isPointInPath(x: Int, y: Int, points: List<Pair<Int, Int>>): Boolean {
        var j = points.size - 1
        var c = false
        for (i in points.indices) {
            val pi = points[i]
            val pj = points[j]
            if (x == pi.first && y == pi.second) return true
            if ((pi.second > y) != (pj.second > y)) {
                val slope = (x - pi.first) * (pj.second - pi.second) -
                    (pj.first - pi.first) * (y - pi.second)
                if (slope == 0) return true
                if ((slope < 0) != (pj.second < pi.second)) c = !c
            }
            j = i
        }
        return c
    }

    private fun fillPolygonOnLayer(layer: Layer, points: List<Pair<Int, Int>>, color: Int) {
        if (points.size < 3) return
        val surf = Surface(layer.guestBuf, layer.w, layer.h, 0, false, -1, layer, null)
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        for (pt in points) {
            if (pt.first < minX) minX = pt.first
            if (pt.second < minY) minY = pt.second
            if (pt.first > maxX) maxX = pt.first
            if (pt.second > maxY) maxY = pt.second
        }
        val b = clipBox(surf, minX, minY, maxX + 1, maxY + 1)
        if (b[2] <= b[0] || b[3] <= b[1]) return
        pullSurface(surf)
        var sy = b[1]
        while (sy < b[3]) {
            var runStart = -1
            var sx = b[0]
            while (sx < b[2]) {
                val inside = isPointInPath(sx, sy, points)
                if (inside && runStart < 0) runStart = sx
                if (!inside && runStart >= 0) {
                    surfFillRect(surf, runStart, sy, sx, sy + 1, color)
                    runStart = -1
                }
                sx++
            }
            if (runStart >= 0) surfFillRect(surf, runStart, sy, b[2], sy + 1, color)
            sy++
        }
    }

    private fun gradientOnLayer(layer: Layer, x: Int, y: Int, w: Int, h: Int, from: Int, to: Int, vertical: Boolean) {
        if (w <= 0 || h <= 0) return
        fun channel(a: Int, b: Int, t: Float, shift: Int, mask: Int): Int {
            val av = (a ushr shift) and mask
            val bv = (b ushr shift) and mask
            return ((av + (bv - av) * t).roundToInt() and mask) shl shift
        }
        val gsurf = Surface(layer.guestBuf, layer.w, layer.h, 0, false, -1, layer, null)
        val gb = clipBox(gsurf, x, y, x + w, y + h)
        pullSurface(gsurf)
        var py = gb[1]
        val yEnd = gb[3]
        while (py < yEnd) {
            var px = gb[0]
            val xEnd = gb[2]
            while (px < xEnd) {
                val t = if (vertical) {
                    if (h <= 1) 0f else (py - y).toFloat() / (h - 1)
                } else {
                    if (w <= 1) 0f else (px - x).toFloat() / (w - 1)
                }
                val color = channel(from, to, t, 11, 31) or channel(from, to, t, 5, 63) or channel(from, to, t, 0, 31)
                putPixel(layer, px, py, color)
                px++
            }
            py++
        }
    }

    private fun flattenLayers(handles: List<Int>) {
        val active = layerByHandle(activeLayer) ?: return
        pullLayerPixels(active)
        for (handle in handles) {
            if (handle == activeLayer) continue
            val layer = layerByHandle(handle) ?: continue
            pullLayerPixels(layer)
            val namedKey = ul(layer.transparentColor) <= 0xFFFFL
            val key = if (namedKey) layer.transparentColor and 0xFFFF else 0
            var row = 0
            while (row < layer.h) {
                var col = 0
                while (col < layer.w) {
                    val v = layer.buffer[row * layer.w + col].toInt() and 0xFFFF
                    val transparentPx = namedKey && v == key
                    if (!transparentPx) {
                        putPixel(active, layer.x - active.x + col, layer.y - active.y + row, v)
                    }
                    col++
                }
                row++
            }
        }
        // Release the merged overlays (highest index first to keep handles stable).
        val toRemove = handles.filter { it != activeLayer && it in layers.indices }.sortedDescending()
        for (handle in toRemove) {
            val layer = layers.removeAt(handle)
            if (layer.guestBuf != 0) guestFree(layer.guestBuf)
            if (handle < activeLayer) activeLayer--
        }
        if (activeLayer >= layers.size) activeLayer = maxOf(0, layers.size - 1)
    }

    private fun transformCanvas(dst: Int, x: Int, y: Int, src: Int, rotate: Boolean, mode: Int, frameIndex: Int = 0) {
        if (dst == 0 || src == 0) return
        // Source frame (MREmu vm_graphic_rotate/mirror via master_blt).
        var srcData: Int
        var srcW: Int
        var srcH: Int
        var srcFmt = 0
        var srcTrans = -1
        val sig = findCanvasSignature(src)
        val frame = if (sig != 0) canvasFrame(sig, frameIndex) else null
        if (sig != 0 && frame != null) {
            srcData = frame.dataAddr
            srcW = frame.width
            srcH = frame.height
            srcFmt = memory.read8(sig + 11)
            if (frame.flag != 0) srcTrans = frame.transColor
        } else {
            val ss = resolveSurfaceOrRaw(src) ?: return
            srcData = ss.dataAddr
            srcW = ss.w
            srcH = ss.h
            srcFmt = ss.format
            if (ss.transFlag) srcTrans = ss.transColor
        }
        if (srcData == 0 || srcW <= 0 || srcH <= 0) return
        val dstSurf = resolveSurface(dst)
            ?: Surface(dst, screenW, screenH, 0, false, -1, null, null)
        if (dstSurf.dataAddr == 0) return
        val swapDims = rotate && (mode == 0 || mode == 2)
        val outW = if (swapDims) srcH else srcW
        val outH = if (swapDims) srcW else srcH
        val b = clipBox(dstSurf, x, y, x + outW, y + outH)
        if (b[2] <= b[0] || b[3] <= b[1]) return
        val both565 = dstSurf.format == 0 && srcFmt == 0
        val dstTrans = if (dstSurf.transFlag) dstSurf.transColor else -1
        val sbpp = colorBytesPerPixel(srcFmt)
        val dbpp = colorBytesPerPixel(dstSurf.format)
        var sy = b[1]
        while (sy < b[3]) {
            var sx = b[0]
            while (sx < b[2]) {
                val dxr = sx - x
                val dyr = sy - y
                val (srcX, srcY) = when {
                    rotate && mode == 0 -> Pair(dyr, srcH - 1 - dxr) // 90 CW
                    rotate && mode == 1 -> Pair(srcW - 1 - dxr, srcH - 1 - dyr) // 180
                    rotate && mode == 2 -> Pair(srcW - 1 - dyr, dxr) // 270 CW
                    rotate -> Pair(dxr, dyr)
                    mode == 0 -> Pair(srcW - 1 - dxr, dyr) // mirror X
                    else -> Pair(dxr, srcH - 1 - dyr) // mirror Y
                }
                if (srcX in 0 until srcW && srcY in 0 until srcH) {
                    if (both565) {
                        val v = memory.read16(srcData + (srcY * srcW + srcX) * 2)
                        if (srcTrans < 0 || v != (srcTrans and 0xFFFF)) {
                            memory.write16(dstSurf.dataAddr + (sy * dstSurf.w + sx) * 2, v)
                        }
                    } else {
                        val sRow = memory.readBytes(srcData + (srcY * srcW + srcX) * sbpp, sbpp)
                        val dRow = memory.readBytes(dstSurf.dataAddr + (sy * dstSurf.w + sx) * dbpp, dbpp)
                        val sc = readColorAt(sRow, 0, srcFmt, srcTrans)
                        val dc = readColorAt(dRow, 0, dstSurf.format, dstTrans)
                        val bl = blendRgba(sc, dc, 255, false, srcFmt == 3)
                        val out = ByteArray(dbpp)
                        writeColorAt(out, 0, dstSurf.format, dstTrans, bl)
                        memory.writeBytes(dstSurf.dataAddr + (sy * dstSurf.w + sx) * dbpp, out)
                    }
                }
                sx++
            }
            sy++
        }
        if (!both565) dstSurf.layer?.let { pullLayerPixels(it) }
    }

    private fun mirrorBlt(dst: Int, dx: Int, dy: Int, src: Int, w: Int, h: Int) {
        val (srcPtr, sw, sh) = surfaceExtent(src) ?: Triple(src, screenW, screenH)
        val (dstPtr, dstW, dstH) = surfaceExtent(dst) ?: Triple(dst, screenW, screenH)
        if (dstPtr == 0 || srcPtr == 0 || w <= 0 || h <= 0) return
        // Clip to both surfaces. dst(dx+col, dy+row) <- src(row, sw-1-col).
        val colStart = maxOf(0, -dx)
        val rowStart = maxOf(0, -dy)
        val colEnd = minOf(minOf(w, sw), dstW - dx)
        val rowEnd = minOf(minOf(h, sh), dstH - dy)
        if (colEnd <= colStart || rowEnd <= rowStart) return
        val clipW = colEnd - colStart
        val clipH = rowEnd - rowStart
        memory.mirror565(
            dstPtr, dstW, srcPtr, sw,
            dx + colStart, dy + rowStart, sw - colEnd, rowStart, clipW, clipH
        )
    }

    // ---------------- text rendering ----------------

    private fun textPaint(): Paint {
        val existing = textPaint
        if (existing != null) return existing
        val paint = Paint().apply {
            color = Color.WHITE
            textSize = maxOf(10f, fontSize * 1.35f)
            typeface = Typeface.DEFAULT
            isAntiAlias = false
        }
        textPaint = paint
        textCacheText = null
        return paint
    }

    /** Render [text] once and cache its alpha-mask pixels. Returns (w, h, argbPixels). */
    private fun renderTextMask(text: String): Triple<Int, Int, IntArray> {
        if (text == textCacheText && textCacheBitmap != null && textCachePixels != null) {
            return Triple(textCacheW, textCacheH, textCachePixels!!)
        }
        val paint = textPaint()
        val w = maxOf(1, paint.measureText(text).toInt() + 2)
        val fm = paint.fontMetrics
        val h = maxOf(1, (fm.descent - fm.ascent).toInt() + 2)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawText(text, 0f, -fm.ascent + 1f, paint)
        val pix = IntArray(w * h)
        bmp.getPixels(pix, 0, w, 0, 0, w, h)
        textCacheBitmap?.recycle()
        textCacheText = text
        textCacheBitmap = bmp
        textCachePixels = pix
        textCacheW = w
        textCacheH = h
        return Triple(w, h, pix)
    }

    private fun measureTextWidth(text: String): Int {
        if (text.isEmpty()) return 0
        return textPaint().measureText(text).toInt()
    }

    private fun glyphAdvance(ch: Char): Int {
        return maxOf(1, textPaint().measureText(ch.toString()).toInt())
    }

    /** Draw text straight into the screen pixels (demo mode, messages, file selector). */
    private fun drawTextDirect(text: String, x: Int, y: Int, color565: Int) {
        if (text.isEmpty()) return
        val (w, h, pix) = renderTextMask(text)
        val argb = argbFrom565(if (color565 == 0) 0xFFFF else color565)
        val dr = (argb ushr 16) and 0xFF
        val dg = (argb ushr 8) and 0xFF
        val db = argb and 0xFF
        var row = 0
        while (row < h) {
            val py = y + row
            if (py in 0 until screenH) {
                var col = 0
                while (col < w) {
                    val px = x + col
                    if (px in 0 until screenW) {
                        val a = (pix[row * w + col] ushr 24) and 0xFF
                        if (a > 0) {
                            val idx = py * screenW + px
                            if (a == 255) {
                                pixels[idx] = argb
                            } else {
                                val dst = pixels[idx]
                                val r = (((dst ushr 16) and 0xFF) * (255 - a) + dr * a) / 255
                                val g = (((dst ushr 8) and 0xFF) * (255 - a) + dg * a) / 255
                                val b = ((dst and 0xFF) * (255 - a) + db * a) / 255
                                pixels[idx] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
                            }
                        }
                    }
                    col++
                }
            }
            row++
        }
    }

    /** Paint [text] on the layer/raw buffer named by [buffer] (draw_text_at semantics). */
    private fun drawTextAt(buffer: Int, text: String, x: Int, y: Int, color565: Int) {
        if (text.isEmpty()) return
        val (w, h, pix) = renderTextMask(text)
        val layer: Layer?
        if (ul(buffer) < SURFACE_HANDLE_LIMIT.toLong()) {
            val idx = if (buffer in layers.indices) buffer else activeLayer
            layer = layerByHandle(idx)
            if (layer == null && buffer == 0) {
                ensurePrimaryCanvas()
                return drawTextAt(buffer, text, x, y, color565)
            }
        } else {
            layer = layers.firstOrNull {
                it.guestBuf == buffer || it.guestBuf + VM_CANVAS_DATA_OFFSET == buffer
            }
        }
        // Effective clip: text clip (exclusive x2/y2) intersected with the
        // global clip and the layer clip (both inclusive right/bottom) —
        // MREmu vm_graphic_textout intersects all active clips.
        val gc = globalClip
        val lc = layer?.clip
        fun clipped(px: Int, py: Int): Boolean {
            val clip = textClip
            if (clip != null && (px < clip[0] || py < clip[1] || px >= clip[2] || py >= clip[3])) return true
            if (gc.flag && (px < gc.x1 || py < gc.y1 || px > gc.x2 || py > gc.y2)) return true
            if (lc != null && lc.flag && (px < lc.x1 || py < lc.y1 || px > lc.x2 || py > lc.y2)) return true
            return false
        }
        if (layer == null) {
            if (buffer == 0) return
            // Buffer form: frame/format aware surface (MREmu textout into the
            // destination canvas frame 0).
            val surf = resolveSurfaceOrRaw(buffer) ?: return
            val b = clipBox(surf, x, y, x + w, y + h)
            if (b[2] <= b[0] || b[3] <= b[1]) return
            pullSurface(surf)
            val r8 = ((color565 ushr 11) and 0x1F) * 255 / 31
            val g8 = ((color565 ushr 5) and 0x3F) * 255 / 63
            val b8 = (color565 and 0x1F) * 255 / 31
            var row = 0
            while (row < h) {
                val py = y + row
                if (py in b[1] until b[3]) {
                    var col = 0
                    while (col < w) {
                        val px = x + col
                        if (px in b[0] until b[2] && !clipped(px, py) &&
                            ((pix[row * w + col] ushr 24) and 0xFF) > 127
                        ) {
                            if (surf.format == 0) {
                                memory.write16(surf.dataAddr + (py * surf.w + px) * 2, color565)
                            } else {
                                val bpp = colorBytesPerPixel(surf.format)
                                val cell = memory.readBytes(
                                    surf.dataAddr + (py * surf.w + px) * bpp, bpp
                                )
                                writeColorAt(
                                    cell, 0, surf.format, -1,
                                    (r8 shl 24) or (g8 shl 16) or (b8 shl 8) or 0xFF
                                )
                                memory.writeBytes(surf.dataAddr + (py * surf.w + px) * bpp, cell)
                            }
                        }
                        col++
                    }
                }
                row++
            }
            return
        }
        pullLayerPixels(layer)
        var row = 0
        while (row < h) {
            val py = y + row
            if (py in 0 until layer.h) {
                var col = 0
                while (col < w) {
                    val px = x + col
                    if (px in 0 until layer.w && !clipped(px, py) &&
                        ((pix[row * w + col] ushr 24) and 0xFF) > 127
                    ) {
                        putPixel(layer, px, py, color565)
                    }
                    col++
                }
            }
            row++
        }
    }

    // ---------------- guest strings / memory helpers ----------------

    private fun arg(index: Int): Int {
        if (index < 4) return cpu.r[index]
        return stackWord(index - 4)
    }

    private fun stackWord(index: Int): Int = memory.read32(cpu.r[13] + index * 4)

    fun readAnsi(addr: Int, max: Int = STRING_SCAN_LIMIT): String {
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

    /** UCS-2 path read (the file APIs take VMWSTR paths). */
    private fun readGuestPath(addr: Int, maxChars: Int = 260): String = readWide(addr, maxChars)

    /** Narrow C-string read (resource names, symbol names). */
    private fun readGuestCstr(addr: Int, max: Int = 260): String = readAnsi(addr, max)

    private fun readGuestBytes(addr: Int, max: Int): ByteArray {
        if (addr == 0 || max <= 0) return ByteArray(0)
        val raw = memory.readBytes(addr, max)
        var i = 0
        while (i < raw.size && raw[i] != 0.toByte()) i++
        return if (i == raw.size) raw else raw.copyOf(i)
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

    /** Write UCS-2 text with a unit budget (incl. terminator space). Returns units written excl. NUL. */
    private fun writeUcs2(addr: Int, text: String, maxUnits: Int): Int {
        if (addr == 0 || maxUnits <= 0) return 0
        val count = minOf(text.length, maxUnits - 1)
        var i = 0
        while (i < count) {
            memory.write16(addr + i * 2, text[i].code)
            i++
        }
        memory.write16(addr + count * 2, 0)
        return count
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

    private fun narrowToUcs2(dst: Int, size: Int, src: Int, ascii: Boolean): Int {
        val units = size / 2
        if (dst == 0 || units == 0) return -1
        val raw = readGuestBytes(src, 1024)
        val text = if (ascii) {
            String(raw, Charsets.ISO_8859_1)
        } else {
            decodeGb(raw)
        }
        val written = writeUcs2(dst, text, units)
        return if (written == 0) -1 else 0
    }

    private fun ucs2ToNarrow(dst: Int, size: Int, src: Int, ascii: Boolean): Int {
        val cap = size
        if (dst == 0 || cap == 0) return -1
        val text = readWide(src, 1024)
        val out = mutableListOf<Byte>()
        for (ch in text) {
            if (ascii) {
                if (out.size + 1 >= cap) break
                out.add(if (ch.code in 0..127) ch.code.toByte() else '?'.code.toByte())
            } else {
                val encoded = encodeGb(ch.toString())
                if (out.size + encoded.size + 1 > cap) break
                for (b in encoded) out.add(b)
            }
        }
        var i = 0
        while (i < out.size) {
            memory.write8(dst + i, out[i].toInt())
            i++
        }
        memory.write8(dst + out.size, 0)
        return 0
    }

    private fun decodeGb(bytes: ByteArray): String {
        return try {
            String(bytes, charset("GB18030"))
        } catch (e: Exception) {
            String(bytes, Charsets.UTF_8)
        }
    }

    private fun encodeGb(s: String): ByteArray {
        return try {
            s.toByteArray(charset("GBK"))
        } catch (e: Exception) {
            s.toByteArray(Charsets.UTF_8)
        }
    }

    // API scratch string publishing (IMEI, language code, UCS-2 conversions...).
    private fun nextApiStringSlot(): Int {
        if (stackTop == 0) return 0
        val slots = (API_SCRATCH_SIZE / 256 - 1).coerceAtLeast(1)
        val slot = apiStringSlot % slots
        apiStringSlot = (apiStringSlot + 1) % slots
        return apiScratchBase() + (slot + 1) * 256
    }

    private fun publishWideString(text: String): Int {
        val ptr = nextApiStringSlot()
        if (ptr == 0) return 0
        val room = (apiScratchBase() + API_SCRATCH_SIZE - ptr).coerceAtLeast(0)
        writeUcs2(ptr, text, room / 2)
        return ptr
    }

    private fun publishNarrowString(bytes: ByteArray): Int {
        val ptr = nextApiStringSlot()
        if (ptr == 0) return 0
        memory.writeBytes(ptr, bytes)
        return ptr
    }

    private fun guestTicks(): Int {
        val fromInstructions = cpu.instructions / INSTRUCTIONS_PER_TICK
        val fromFrames = frameCount * 33
        return maxOf(fromInstructions, fromFrames).toInt()
    }

    // ---------------- API traps ----------------

    private fun trampolineFor(name: String): Int {
        val existing = apiSlots[name]
        if (existing != null) return ArmCpu.API_BASE + existing * 4
        val slot = nextSlot++
        apiSlots[name] = slot
        slotNames[slot] = name
        return ArmCpu.API_BASE + slot * 4
    }

    private fun setPc(value: Int) {
        cpu.thumb = (value and 1) == 1
        cpu.r[15] = if (cpu.thumb) value and 0xFFFFFFFE.toInt() else value and 0xFFFFFFFC.toInt()
    }

    private fun bitstreamFreq(enumPending: Int): Int = when (enumPending) {
        0 -> 8000
        1 -> 11025
        2 -> 16000
        3 -> 22050
        4 -> 24000
        5 -> 32000
        6 -> 44100
        7 -> 48000
        else -> -1
    }

    private fun bitstreamTrackFor(rate: Int, channels: Int): AudioTrack? {
        return try {
            val chMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val enc = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioTrack.getMinBufferSize(rate, chMask, enc)
            if (minBuf < 0) return null
            val bufSize = maxOf(minBuf, rate * channels * 2 / 5)
            val at = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(chMask)
                        .setEncoding(enc)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (at.state != AudioTrack.STATE_INITIALIZED) {
                at.release()
                return null
            }
            at.play()
            at
        } catch (e: Exception) {
            null
        }
    }

    private fun ensureBitstreamThread() {
        if (bitstreamThread?.isAlive == true) return
        bitstreamRunning = true
        val th = Thread {
            var track: AudioTrack? = null
            var trackKey = ""
            var stopLoop = false
            while (bitstreamRunning && !stopLoop) {
                var chunk: ShortArray? = null
                var mainBits: Bitstream? = null
                synchronized(bitstreamLock) {
                    if (bitstreams.isEmpty()) {
                        try {
                            bitstreamLock.wait(50L)
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            stopLoop = true
                        }
                    } else {
                        mainBits = bitstreams.values.firstOrNull { it.dataSizeSamples > 0 && !it.finished }
                            ?: bitstreams.values.firstOrNull { it.dataSizeSamples > 0 }
                        if (mainBits != null) {
                            val take = minOf(mainBits!!.dataSizeSamples, 2048)
                            chunk = ShortArray(take)
                            System.arraycopy(mainBits!!.buffer, 0, chunk, 0, take)
                            val rem = mainBits!!.dataSizeSamples - take
                            if (rem > 0) {
                                System.arraycopy(mainBits!!.buffer, take, mainBits!!.buffer, 0, rem)
                            }
                            mainBits!!.dataSizeSamples = rem
                        }
                    }
                }
                val mb = mainBits
                if (chunk != null && mb != null) {
                    val key = "${mb.rate}/${mb.channels}"
                    if (trackKey != key) {
                        try { track?.stop() } catch (e: Exception) { /* ignore */ }
                        try { track?.release() } catch (e: Exception) { /* ignore */ }
                        track = null
                        trackKey = key
                        track = bitstreamTrackFor(mb.rate, mb.channels)
                    }
                    val t = track
                    if (t != null) {
                        try {
                            t.setVolume((bitstreamVolume6 * 100 / 6) / 100f)
                        } catch (e: Exception) { /* ignore */ }
                        val data = chunk
                        val cb = ByteArray(data.size * 2)
                        var i = 0
                        while (i < data.size) {
                            val v = data[i].toInt()
                            cb[i * 2] = v.toByte()
                            cb[i * 2 + 1] = (v ushr 8).toByte()
                            i++
                        }
                        var written = 0
                        while (written < cb.size) {
                            val n = t.write(cb, written, cb.size - written)
                            if (n <= 0) break
                            written += n
                        }
                    }
                } else {
                    try {
                        Thread.sleep(10L)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
            try { track?.stop() } catch (e: Exception) { /* ignore */ }
            try { track?.release() } catch (e: Exception) { /* ignore */ }
        }
        th.name = "halah-bitstream"
        th.isDaemon = true
        bitstreamThread = th
        th.start()
    }

    private fun stopAllBitstreams() {
        synchronized(bitstreamLock) {
            bitstreams.clear()
            bitstreamLock.notifyAll()
        }
    }

    private fun bitstreamPutData(bs: Bitstream, addr: Int, len: Int) {
        if (len <= 0) return
        val bytes = memory.readBytes(addr, len)
        synchronized(bitstreamLock) {
            var i = 0
            while (i + 1 < bytes.size) {
                if (bs.dataSizeSamples >= bs.buffer.size) break
                val v = (bytes[i].toInt() and 0xFF) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
                bs.buffer[bs.dataSizeSamples] = v.toShort()
                bs.dataSizeSamples++
                i += 2
            }
            bitstreamLock.notifyAll()
        }
    }

    private fun bitstreamFreeSamples(bs: Bitstream): Int = bs.buffer.size - bs.dataSizeSamples

    // ---------------- MREmu vm_res_* (mre-2.0 table), dyn_array, sockets ----------------

    private fun resU32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun ensureRes2Map() {
        if (res2Parsed) return
        res2Parsed = true
        val entry = resourcesDir.entries.firstOrNull { it.name.equals("mre-2.0", true) } ?: return
        val start = entry.offset
        val end = start + entry.size
        if (start < 0 || entry.size < 8 || end > resourceBytes.size) return
        val ids = mutableListOf<Int>()
        val offs = mutableListOf<Int>()
        var pos = start
        while (pos + 8 <= end) {
            val id = resU32(resourceBytes, pos)
            if (id == -1) break
            ids.add(id)
            offs.add(resU32(resourceBytes, pos + 4))
            pos += 8
        }
        for (i in ids.indices) {
            val rel = offs[i]
            var abs = rel + resourceBias
            var size = if (i + 1 < offs.size) offs[i + 1] - rel else entry.size - rel
            if (abs < 0 || size < 0 || abs > resourceBytes.size || abs + size > resourceBytes.size) {
                abs = rel
                size = if (i + 1 < offs.size) offs[i + 1] - rel else (start + entry.size) - rel
            }
            if (abs < 0 || size < 0 || abs > resourceBytes.size || abs + size > resourceBytes.size) continue
            res2Map[ids[i]] = intArrayOf(abs, size)
        }
    }

    private fun res2Entry(id: Int): IntArray? {
        ensureRes2Map()
        return res2Map[id]
    }

    private fun resStringsDeinit() {
        if (resStringsBlock != 0) {
            guestFree(resStringsBlock)
            resStringsBlock = 0
        }
        resStringsMap.clear()
    }

    /** MREmu vm_res_init_with_language (VM_RES_SUCCESS=0, NOT_FOUND=-3, OOM=-1). */
    private fun resInitWithLanguage(language: Int): Int {
        val e = res2Entry(language or 0xFFFF0000.toInt()) ?: return -3
        val start = e[0]
        val size = e[1]
        if (size < 4) return -3
        val count = resU32(resourceBytes, start)
        if (count <= 0 || count > 1_000_000) return -3
        val beg = 4 + 8 * count
        if (beg >= size) return -3
        val stringsSize = size - beg
        resStringsDeinit()
        val block = guestAlloc(stringsSize, apiScratchBase())
        if (block == 0) return -1
        memory.writeBytes(block, resourceBytes.copyOfRange(start + beg, start + size))
        resStringsBlock = block
        var i = 0
        while (i < count) {
            val id = resU32(resourceBytes, start + 4 + i * 8)
            if (id == -1) break
            val off = resU32(resourceBytes, start + 4 + i * 8 + 4)
            val rel = off - beg
            if (rel >= 0 && rel < stringsSize) resStringsMap[id] = block + rel
            i++
        }
        return 0
    }

    private fun resGetImageCopy(id: Int): Int {
        resAllocCache[id]?.let { return it }
        val e = res2Entry(id) ?: return 0
        val size = e[1]
        if (size < 0) return 0
        val ptr = guestAlloc(maxOf(size, 1), apiScratchBase())
        if (ptr == 0) return 0
        if (size > 0) memory.writeBytes(ptr, resourceBytes.copyOfRange(e[0], e[0] + size))
        resAllocCache[id] = ptr
        return ptr
    }

    private fun tcpConnect(host: String, port: Int, cb: Int): Int {
        val handle = nextSockHandle++
        val sock = Socket()
        Thread {
            try {
                sock.connect(InetSocketAddress(host, port), 10000)
                val st = TcpState(sock, cb, handle)
                synchronized(tcpStates) { tcpStates[handle] = st }
                if (cb != 0) pendingSockEvents.offer(Triple(cb, handle, 1))
                startTcpReader(st)
            } catch (e: UnknownHostException) {
                try { sock.close() } catch (e2: Exception) { /* ignore */ }
                if (cb != 0) pendingSockEvents.offer(Triple(cb, handle, 5))
            } catch (e: Exception) {
                try { sock.close() } catch (e2: Exception) { /* ignore */ }
                if (cb != 0) pendingSockEvents.offer(Triple(cb, handle, 4))
            }
        }.apply {
            isDaemon = true
            name = "halah-tcp-connect"
        }.start()
        return handle
    }

    private fun startTcpReader(st: TcpState) {
        Thread {
            try {
                val inp = st.socket.getInputStream()
                val buf = ByteArray(4096)
                while (!st.closed) {
                    val n = inp.read(buf)
                    if (n < 0) {
                        st.eof = true
                        if (st.cb != 0) pendingSockEvents.offer(Triple(st.cb, st.handle, 6))
                        break
                    }
                    if (n == 0) continue
                    val wasEmpty = st.inQueue.isEmpty()
                    st.inQueue.offer(buf.copyOf(n))
                    if (wasEmpty && st.cb != 0) pendingSockEvents.offer(Triple(st.cb, st.handle, 3))
                }
            } catch (e: Exception) {
                if (!st.closed) {
                    st.eof = true
                    if (st.cb != 0) pendingSockEvents.offer(Triple(st.cb, st.handle, 4))
                }
            }
        }.apply {
            isDaemon = true
            name = "halah-tcp-read"
        }.start()
    }

    private fun tcpRead(handle: Int, bufAddr: Int, len: Int): Int {
        val st = synchronized(tcpStates) { tcpStates[handle] } ?: return -1
        if (len <= 0) return 0
        var copied = 0
        while (copied < len) {
            val head = st.inQueue.peek() ?: break
            val avail = head.size - st.inOffset
            if (avail <= 0) {
                st.inQueue.poll()
                st.inOffset = 0
                continue
            }
            val take = minOf(avail, len - copied)
            memory.writeBytes(bufAddr + copied, head.copyOfRange(st.inOffset, st.inOffset + take))
            st.inOffset += take
            copied += take
            if (st.inOffset >= head.size) {
                st.inQueue.poll()
                st.inOffset = 0
            }
        }
        if (copied > 0) return copied
        return if (st.eof) -1 else 0
    }

    private fun udpCreate(port: Int, cb: Int): Int {
        val ds = try {
            DatagramSocket(port)
        } catch (e: Exception) {
            return -1
        }
        val handle = nextSockHandle++
        udpSockets[handle] = ds
        udpCallbacks[handle] = cb
        Thread {
            val buf = ByteArray(65507)
            while (!ds.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    ds.receive(pkt)
                } catch (e: Exception) {
                    break
                }
                val data = pkt.data.copyOf(pkt.length)
                val from = pkt.address?.hostAddress ?: ""
                synchronized(udpPacketsLock) {
                    udpPackets.getOrPut(handle) { mutableListOf() }.add(Triple(data, from, pkt.port))
                }
                if (cb != 0) pendingSockEvents.offer(Triple(cb, handle, 3))
            }
        }.apply {
            isDaemon = true
            name = "halah-udp-read"
        }.start()
        return handle
    }

    private fun udpRecvfrom(handle: Int, bufAddr: Int, len: Int, addrStruct: Int): Int {
        if (!udpSockets.containsKey(handle)) return -1
        val pkt = synchronized(udpPacketsLock) {
            val list = udpPackets[handle]
            if (list.isNullOrEmpty()) null else list.removeAt(0)
        } ?: return 0
        val data = pkt.first
        val n = minOf(len, data.size)
        if (n > 0 && bufAddr != 0) memory.writeBytes(bufAddr, data.copyOf(n))
        if (addrStruct != 0) {
            memory.write16(addrStruct, 4)
            memory.write16(addrStruct + 2, pkt.third)
            val ip = try {
                InetAddress.getByName(pkt.second).address
            } catch (e: Exception) {
                ByteArray(4)
            }
            memory.writeBytes(addrStruct + 4, ip.copyOf(4))
        }
        return n
    }

    private fun udpSendto(handle: Int, bufAddr: Int, len: Int, addrStruct: Int): Int {
        val ds = udpSockets[handle] ?: return -1
        if (addrStruct == 0 || len < 0) return -1
        val port = memory.read16(addrStruct + 2)
        val ipBytes = memory.readBytes(addrStruct + 4, 4)
        val data = if (len > 0) memory.readBytes(bufAddr, len) else ByteArray(0)
        return try {
            val ia = InetAddress.getByAddress(ipBytes)
            ds.send(DatagramPacket(data, data.size, InetSocketAddress(ia, port)))
            len
        } catch (e: Exception) {
            -1
        }
    }

    private fun handleApiTrap(slotOffset: Int) {
        val slot = slotOffset / 4
        val name = slotNames[slot] ?: "vm_unknown_$slot"
        val result = try {
            if (layers.isEmpty() && name in DRAWS_TO_SCREEN) ensurePrimaryCanvas()
            dispatchVm(name)
        } catch (e: Exception) {
            logOnce("api-ex:$name", "API $name error: ${e.message}")
            0
        }
        cpu.r[0] = result
        setPc(cpu.r[14])
        if (exitRequested) {
            cpu.halted = true
            cpu.haltReason = "exit"
        }
    }

    // ---------------- events ----------------

    private fun deliverNextEvent() {
        val now = System.currentTimeMillis()
        if (selBrowsing) {
            handleSelectorEvent()
            return
        }
        if (!createSent && sysevtCb != 0) {
            createSent = true
            callGuest(sysevtCb, MSG_CREATE, 0, 0)
            return
        }
        if (sysevtCb != 0 && (paintRequested || now - lastPaintAt >= 33)) {
            paintRequested = false
            lastPaintAt = now
            callGuest(sysevtCb, MSG_PAINT, 0, 0)
            return
        }
        val key = pendingKeys.poll()
        if (key != null) {
            if (kbdCb != 0) {
                callGuest(kbdCb, if (key.second) KEY_EVENT_DOWN else KEY_EVENT_UP, key.first, 0)
                return
            }
            if (sysevtCb != 0) {
                callGuest(sysevtCb, MSG_KEY, key.first, 0)
                return
            }
            // No handler yet: re-queue at the tail so the press is not lost.
            pendingKeys.offer(key)
            return
        }
        val pen = pendingPen.poll()
        if (pen != null) {
            if (penCb != 0) {
                callGuest(penCb, pen.evt, pen.x, pen.y)
            }
            return
        }
        val sockEvt = pendingSockEvents.poll()
        if (sockEvt != null) {
            if (sockEvt.first != 0) callGuest(sockEvt.first, sockEvt.second, sockEvt.third, 0)
            return
        }
        val msg = pendingMsgs.poll()
        if (msg != null) {
            if (sysevtCb != 0) callGuest(sysevtCb, msg.first, msg.second, 0)
            return
        }
        val dueTimer = timers.firstOrNull { now >= it.nextAtMs }
        if (dueTimer != null) {
            dueTimer.nextAtMs = now + dueTimer.periodMs
            callGuest(dueTimer.callback, dueTimer.id, 0, 0)
            return
        }
        if (quitRequested) {
            quitRequested = false
            if (sysevtCb != 0) {
                callGuest(sysevtCb, MSG_QUIT, 0, 0)
                return
            }
            exitRequested = true
            cpu.halted = true
            cpu.haltReason = "exit"
        }
    }

    private fun callGuest(cb: Int, a0: Int, a1: Int, a2: Int) {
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
        cpu.r[2] = a2
        cpu.r[3] = 0
        cpu.r[14] = ArmCpu.IDLE_ADDR
        setPc(cb)
        try {
            // Run the callback to completion (guest returns to IDLE),
            // slicing repeatedly. A single SLICE is NOT enough: a heavy
            // PAINT (resource load + decompression + first draw) runs
            // millions of instructions, and restoring registers after one
            // slice discarded all progress — every PAINT restarted from
            // scratch and never reached the screen flush (black screen).
            var budget = CALLBACK_INSTRUCTION_BUDGET
            while (!cpu.halted && budget > 0) {
                val n = cpu.runSlice(SLICE)
                budget -= n
                if (n == 0) break
            }
            if (!cpu.halted) {
                logOnce(
                    "callback-budget",
                    "Callback 0x${cb.toString(16)} melebihi anggaran $CALLBACK_INSTRUCTION_BUDGET instruksi dan dihentikan. Kirim pesan ini sebagai laporan bug."
                )
            }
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

    /** Run the guest's registered resource-provider callback synchronously (legacy bitblt). */
    private fun legacyImageResource(id: Int): Pair<Int, Int> {
        if (providerDepth > 0 || resProvider == 0) return Pair(0, 0)
        providerDepth++
        try {
            val savedR = cpu.r.copyOf()
            val savedThumb = cpu.thumb
            val savedN = cpu.flagN; val savedZ = cpu.flagZ; val savedC = cpu.flagC; val savedV = cpu.flagV
            val savedExit = exitRequested
            val lenPtr = cpu.r[13] - 8
            memory.write32(lenPtr, 0)
            cpu.r[13] = lenPtr
            cpu.r[0] = id
            cpu.r[1] = lenPtr
            cpu.r[2] = 0
            cpu.r[3] = 0
            cpu.r[14] = ArmCpu.IDLE_ADDR
            cpu.halted = false
            cpu.haltReason = ""
            exitRequested = false
            setPc(resProvider)
            var budget = 2_000_000
            while (budget > 0 && !cpu.halted) {
                val n = cpu.runSlice(50_000)
                budget -= n
                if (n == 0) break
            }
            val ok = cpu.haltReason == "guest returned" || !cpu.halted
            val result = cpu.r[0]
            val len = memory.read32(lenPtr)
            System.arraycopy(savedR, 0, cpu.r, 0, 16)
            cpu.thumb = savedThumb
            cpu.flagN = savedN; cpu.flagZ = savedZ; cpu.flagC = savedC; cpu.flagV = savedV
            exitRequested = savedExit
            cpu.halted = false
            cpu.haltReason = ""
            return if (ok) Pair(result, len) else Pair(0, 0)
        } finally {
            providerDepth--
        }
    }

    // ---------------- file selector (vm_selector_run) ----------------

    private fun handleSelectorEvent() {
        val key = pendingKeys.peek()
        if (key != null) {
            pendingKeys.poll()
            val (code, down) = key
            if (down) {
                when (code) {
                    KEY_UP -> {
                        if (selIndex > 0) selIndex--
                        return
                    }
                    KEY_DOWN -> {
                        if (selIndex < selFiles.size - 1) selIndex++
                        return
                    }
                    KEY_RSK -> {
                        finishSelector(null)
                        return
                    }
                    KEY_OK, KEY_LSK -> {
                        finishSelector(selFiles.getOrNull(selIndex))
                        return
                    }
                }
            }
            return
        }
        val pen = pendingPen.poll()
        if (pen != null && pen.evt == PEN_EVENT_UP && pen.y >= 30) {
            val rows = maxOf(1, (screenH - 56) / 20)
            val row = (pen.y - 30) / 20
            val pageStart = (selIndex / rows) * rows
            val path = selFiles.getOrNull(pageStart + row)
            if (path != null && row < rows) finishSelector(path)
        }
    }

    private fun finishSelector(selected: String?) {
        selBrowsing = false
        flushGuestCanvases(null)
        var ptr = 0
        var len = 0
        if (selected != null) {
            val path = "e:\\" + selected.replace('/', '\\')
            val sb = StringBuilder()
            for (ch in path) {
                sb.append(ch)
            }
            sb.append('\u0000')
            val bytes = ByteArray(sb.length * 2)
            var i = 0
            while (i < sb.length) {
                val c = sb[i].code
                bytes[i * 2] = c.toByte()
                bytes[i * 2 + 1] = (c ushr 8).toByte()
                i++
            }
            ptr = publishBlock(0, bytes)
            len = if (ptr != 0) sb.length - 1 else 0
        }
        val cb = selCallback
        selCallback = 0
        if (cb != 0) callGuest(cb, ptr, len, 0)
        if (ptr != 0) guestFree(ptr)
    }

    private fun drawFileSelector() {
        pixels.fill(argbFrom565(0x18C5))
        drawTextDirect("Select a file", 8, 6, 0xFFFF)
        if (selFiles.isEmpty()) {
            drawTextDirect("No files in guest storage", 8, 30, 0xFFFF)
        }
        val rows = maxOf(1, (screenH - 56) / 20)
        val first = (selIndex / rows) * rows
        var row = 0
        while (row < rows) {
            val idx = first + row
            if (idx >= selFiles.size) break
            val y = 30 + row * 20
            if (idx == selIndex) {
                drawTextDirect(">", 8, y, 0xFFE0)
            }
            drawTextDirect(selFiles[idx], 24, y, 0xFFFF)
            row++
        }
        drawTextDirect("OK Open    RSK Cancel", 8, screenH - 20, 0xFFFF)
        presentPixels()
    }

    // ---------------- virtual file system ----------------

    private fun normalizeKey(path: String): String {
        var p = path.trimStart('/').replace('\\', '/').lowercase(Locale.ROOT)
        if (p.length >= 2 && p[0].isLetter() && (p[1] == ':' || (p[1] == '/' && p.length == 2))) {
            p = p.substring(2)
        }
        p = p.trimStart('/')
        val parts = mutableListOf<String>()
        for (part in p.split('/')) {
            when {
                part.isEmpty() || part == "." -> { /* skip */ }
                part == ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(part)
            }
        }
        return parts.joinToString("/")
    }

    private fun vfsResolveKey(key: String): String? {
        if (vfsFiles.containsKey(key)) return key
        val target = vfsAliases[key] ?: return null
        return if (vfsFiles.containsKey(target)) target else null
    }

    private fun vfsExists(path: String): Boolean = vfsResolveKey(normalizeKey(path)) != null

    private fun vfsRead(path: String): ByteArray? {
        val key = vfsResolveKey(normalizeKey(path)) ?: return null
        return vfsFiles[key]
    }

    private fun diskFileFor(key: String): File {
        val safe = key.replace(Regex("[^a-z0-9._/-]"), "_")
        var f = guestFsDir
        for (part in safe.split('/')) {
            if (part.isNotEmpty()) f = File(f, part)
        }
        return f
    }

    private fun persistKey(key: String) {
        try {
            val f = diskFileFor(key)
            f.parentFile?.mkdirs()
            vfsFiles[key]?.let { f.writeBytes(it) }
        } catch (e: Exception) {
            // persistence is best-effort
        }
    }

    private fun deletePersisted(key: String) {
        try {
            diskFileFor(key).delete()
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun loadPersistedVfs() {
        try {
            if (!guestFsDir.exists()) return
            guestFsDir.walkTopDown().forEach { file ->
                if (file.isFile) {
                    val rel = file.relativeTo(guestFsDir).path.replace(File.separatorChar, '/')
                    vfsFiles[rel.lowercase(Locale.ROOT)] = file.readBytes()
                }
            }
        } catch (e: Exception) {
            // ignore corrupt persisted files
        }
    }

    /** Seed the package image under its exec name (+ aliases) like the firmware does. */
    private fun seedPackageInVfs(loaded: LoadedPackage, fileName: String) {
        val ext = if (fileName.lowercase(Locale.ROOT).endsWith(".axf")) "axf" else "vxp"
        val tagName = loaded.info.appName?.takeIf { it.isNotEmpty() }
        val baseName = tagName ?: "app"
        val hasSuffix = baseName.substringAfterLast('.', "").equals(ext, ignoreCase = true) &&
            baseName.contains('.')
        execFilenameStr = if (hasSuffix) "c:\\$baseName" else "c:\\$baseName.$ext"
        execKey = normalizeKey(execFilenameStr)
        vfsFiles[execKey] = loaded.resourceBytes
        if (tagName != null) {
            val nameKey = normalizeKey(tagName)
            if (nameKey != execKey) vfsAliases[nameKey] = execKey
        }
        val dot = execKey.lastIndexOf('.')
        if (dot > 0) {
            val resKey = execKey.substring(0, dot) + ".res"
            if (resKey != execKey) vfsAliases[resKey] = execKey
        }
    }

    private fun globMatch(pattern: String, text: String): Boolean {
        var p = 0
        var t = 0
        var starP = -1
        var starT = -1
        while (t < text.length) {
            if (p < pattern.length && (pattern[p] == '?' || pattern[p] == text[t])) {
                p++
                t++
            } else if (p < pattern.length && pattern[p] == '*') {
                starP = p
                starT = t
                p++
            } else if (starP >= 0) {
                p = starP + 1
                starT++
                t = starT
            } else {
                return false
            }
        }
        while (p < pattern.length && pattern[p] == '*') p++
        return p == pattern.length
    }

    /** Directory enumeration: (key, size) pairs matching [pattern], sorted by key. */
    private fun vfsFind(pattern: String): List<Pair<String, Int>> {
        val key = normalizeKey(pattern)
        val slash = key.lastIndexOf('/')
        val dir = if (slash >= 0) key.substring(0, slash + 1) else ""
        val mask = if (slash >= 0) key.substring(slash + 1) else key
        val out = mutableListOf<Pair<String, Int>>()
        for ((path, data) in vfsFiles) {
            if (!path.startsWith(dir)) continue
            val rest = path.substring(dir.length)
            if (rest.contains('/')) continue
            if (globMatch(mask, rest)) out.add(Pair(path, data.size))
        }
        out.sortBy { it.first }
        return out
    }

    private fun fillFileinfo(ext: Boolean, info: Int, session: FindSession) {
        val cursor = session.cursor
        val (path, size) = session.matches.getOrNull(cursor) ?: return
        session.cursor++
        if (info == 0) return
        val guestPath = "A:\\" + path.replace('/', '\\')
        if (ext) {
            val name = path.substringAfterLast('/')
            val dot = name.lastIndexOf('.')
            val stem = if (dot >= 0) name.substring(0, dot) else name
            val suffix = if (dot >= 0) name.substring(dot + 1) else ""
            val head = ByteArray(8)
            val tail = ByteArray(3)
            var i = 0
            while (i < minOf(8, stem.length)) {
                head[i] = stem[i].code.toByte()
                i++
            }
            i = 0
            while (i < minOf(3, suffix.length)) {
                tail[i] = suffix[i].code.toByte()
                i++
            }
            memory.writeBytes(info, head)
            memory.writeBytes(info + 8, tail)
            writeUcs2(info + 12, guestPath, 260)
            memory.write32(info + 532, 0)
            memory.write32(info + 536, size)
        } else {
            writeUcs2(info, guestPath, 260)
            memory.write32(info + 520, size)
        }
    }

    // ---------------- resources ----------------

    private fun resourceLookup(name: String): ByteArray? =
        resourcesDir.data(resourceBytes, name)

    private fun containerBytes(file: String): ByteArray? {
        vfsRead(file)?.let { return it }
        return resourceLookup(file)
    }

    private fun resourceLookupNamedFile(file: String, name: String): ByteArray? {
        resourceLookup(name)?.let { return it }
        val bytes = containerBytes(file) ?: return null
        val dir = VxpLoader.locateResources(bytes) ?: return null
        return dir.data(bytes, name)
    }

    private fun resourceLookupOffset(file: String, name: String): Int? {
        resourcesDir.get(name)?.let { return it.offset }
        if (file.isEmpty()) return null
        val bytes = containerBytes(file) ?: return null
        val dir = VxpLoader.locateResources(bytes) ?: return null
        return dir.get(name)?.offset
    }

    // ---------------- audio ----------------

    private fun audioGain(): Float {
        val v = if (bgVolume >= 0) bgVolume else volume
        return (v.coerceIn(0, 100) / 100f)
    }

    private fun sfxGain(): Float = (volume.coerceIn(0, 100) / 100f)

    private fun applyAudioGain() {
        val g = audioGain()
        try {
            bgmTrack?.setVolume(g)
        } catch (e: Exception) { /* ignore */ }
        try {
            sfxTrack?.setVolume(sfxGain())
        } catch (e: Exception) { /* ignore */ }
        try {
            mediaPlayer?.setVolume(g, g)
        } catch (e: Exception) { /* ignore */ }
    }

    private fun stopPcmChannel(bgm: Boolean) {
        if (bgm) {
            bgmStop = true
            try { bgmThread?.interrupt() } catch (e: Exception) { /* ignore */ }
            bgmThread = null
            try { bgmTrack?.stop() } catch (e: Exception) { /* ignore */ }
            try { bgmTrack?.release() } catch (e: Exception) { /* ignore */ }
            bgmTrack = null
            midiPlaying = false
            midiPaused = false
        } else {
            sfxStop = true
            try { sfxThread?.interrupt() } catch (e: Exception) { /* ignore */ }
            sfxThread = null
            try { sfxTrack?.stop() } catch (e: Exception) { /* ignore */ }
            try { sfxTrack?.release() } catch (e: Exception) { /* ignore */ }
            sfxTrack = null
        }
    }

    /** Stops the background-music PCM channel (legacy name kept for callers). */
    private fun stopAudioTrackOnly() = stopPcmChannel(true)

    private fun stopMediaOnly() {
        try {
            mediaPlayer?.stop()
        } catch (e: Exception) { /* ignore */ }
        try {
            mediaPlayer?.release()
        } catch (e: Exception) { /* ignore */ }
        mediaPlayer = null
    }

    private fun stopAudio() {
        stopPcmChannel(true)
        stopPcmChannel(false)
        stopMediaOnly()
    }

    /**
     * Play 16-bit mono PCM on a background thread. [bgm] selects the music
     * channel (MIDI render, looping WAV/music files, mixed play) or the SFX
     * channel (one-shot effects, beeps). The channels run on independent
     * AudioTracks so one-shot effects no longer cut off background music.
     */
    private fun playPcm(pcm: ByteArray, sampleRate: Int, loop: Boolean = false, bgm: Boolean = true) {
        if (bgm) {
            stopPcmChannel(true)
            stopMediaOnly()
        } else {
            stopPcmChannel(false)
        }
        val track = try {
            // Legacy constructor: AudioTrack.Builder needs API 26 (minSdk 21).
            @Suppress("DEPRECATION")
            AudioTrack(
                android.media.AudioManager.STREAM_MUSIC,
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(4096, sampleRate * 2 / 5),
                AudioTrack.MODE_STREAM
            )
        } catch (e: Exception) {
            logOnce("audiotrack", "AudioTrack gagal dibuat: ${e.message}")
            return
        }
        if (bgm) {
            bgmTrack = track
            bgmStop = false
        } else {
            sfxTrack = track
            sfxStop = false
        }
        applyAudioGain()
        val thread = Thread({
            try {
                track.play()
                var offset = 0
                while (if (bgm) !bgmStop else !sfxStop) {
                    if (bgm && midiPaused) {
                        try {
                            Thread.sleep(20)
                        } catch (e: InterruptedException) {
                            break
                        }
                        continue
                    }
                    if (offset >= pcm.size) {
                        if (loop && pcm.isNotEmpty()) {
                            offset = 0
                        } else {
                            break
                        }
                    }
                    val chunk = minOf(pcm.size - offset, 8192)
                    val written = track.write(pcm, offset, chunk)
                    if (written < 0) break
                    offset += written
                }
            } catch (e: Exception) {
                // playback stopped externally
            }
        }, if (bgm) "vxp-audio-bgm" else "vxp-audio-sfx")
        thread.isDaemon = true
        if (bgm) bgmThread = thread else sfxThread = thread
        thread.start()
    }

    /** Play compressed audio (MP3/AMR/OGG/WAV) from bytes via MediaPlayer. */
    private fun playMediaBytes(bytes: ByteArray, loop: Boolean = false): Boolean {
        stopAudioTrackOnly()
        stopMediaOnly()
        return try {
            val tmp = File(context.cacheDir, "bg_audio.tmp")
            tmp.writeBytes(bytes)
            val player = MediaPlayer()
            player.setDataSource(tmp.absolutePath)
            player.setOnCompletionListener {
                try { it.release() } catch (e: Exception) { /* ignore */ }
                if (mediaPlayer === it) mediaPlayer = null
            }
            player.prepare()
            player.isLooping = loop
            applyAudioGain()
            player.start()
            mediaPlayer = player
            applyAudioGain()
            true
        } catch (e: Exception) {
            logOnce("media-play", "Audio file gagal diputar: ${e.message}")
            false
        }
    }

    private fun playWavBytes(bytes: ByteArray, loop: Boolean = false, bgm: Boolean = true): Boolean {
        // Minimal RIFF/WAVE reader for 8/16-bit PCM.
        if (bytes.size < 44) return false
        fun tag(off: Int) = String(bytes, off, 4, Charsets.US_ASCII)
        if (tag(0) != "RIFF" || tag(8) != "WAVE") return false
        var channels = 1
        var rate = 22050
        var bits = 16
        var dataStart = -1
        var dataLen = 0
        var p = 12
        while (p + 8 <= bytes.size) {
            val id = tag(p)
            val size = (bytes[p + 4].toInt() and 0xFF) or ((bytes[p + 5].toInt() and 0xFF) shl 8) or
                ((bytes[p + 6].toInt() and 0xFF) shl 16) or ((bytes[p + 7].toInt() and 0xFF) shl 24)
            if (id == "fmt " && p + 24 <= bytes.size) {
                channels = (bytes[p + 10].toInt() and 0xFF) or ((bytes[p + 11].toInt() and 0xFF) shl 8)
                rate = (bytes[p + 12].toInt() and 0xFF) or ((bytes[p + 13].toInt() and 0xFF) shl 8) or
                    ((bytes[p + 14].toInt() and 0xFF) shl 16) or ((bytes[p + 15].toInt() and 0xFF) shl 24)
                bits = (bytes[p + 22].toInt() and 0xFF) or ((bytes[p + 23].toInt() and 0xFF) shl 8)
            } else if (id == "data") {
                dataStart = p + 8
                dataLen = minOf(size, bytes.size - dataStart)
                break
            }
            if (size < 0) break
            p += 8 + size + (size and 1)
        }
        if (dataStart < 0 || rate !in 4000..48000) return false
        val frameSize = maxOf(1, channels) * (bits / 8).coerceAtLeast(1)
        val frames = dataLen / frameSize
        if (frames <= 0) return false
        val pcm = ByteArray(frames * 2)
        val chCount = maxOf(1, channels)
        val bytesPerSample = (bits / 8).coerceAtLeast(1)
        var i = 0
        while (i < frames) {
            val at = dataStart + i * frameSize
            var sum = 0
            var ch = 0
            while (ch < chCount) {
                val cat = at + ch * bytesPerSample
                sum += when (bits) {
                    8 -> ((bytes[cat].toInt() and 0xFF) - 128) shl 8
                    16 -> ((bytes[cat].toInt() and 0xFF) or
                        ((bytes[cat + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
                    else -> 0
                }
                ch++
            }
            val v = sum / chCount
            pcm[i * 2] = v.toByte()
            pcm[i * 2 + 1] = (v shr 8).toByte()
            i++
        }
        playPcm(pcm, rate, loop, bgm)
        return true
    }

    private fun isGuestPtr(v: Int): Boolean = v != 0 && containsGuest(v)

    // ---------------- vm_* dispatch ----------------

    private fun dispatchVm(rawName: String): Int {
        val name = rawName
        val a0 = arg(0); val a1 = arg(1); val a2 = arg(2); val a3 = arg(3)
        val s0 = stackWord(0); val s1 = stackWord(1); val s2 = stackWord(2); val s3 = stackWord(3)

        when (name) {
            // ---- bootstrap & registration ----
            "vm_get_sym_entry" -> {
                val sym = readStringGuess(a0)
                if (sym.isEmpty()) return 0
                return trampolineFor(sym)
            }
            "vm_reg_sysevt_callback" -> { sysevtCb = a0; return 1 }
            "vm_reg_keyboard_callback" -> { kbdCb = a0; return 1 }
            "vm_reg_pen_callback" -> { penCb = a0; return 1 }
            "vm_reg_res_provider" -> { resProvider = a0; return 0 }
            "vm_reg_msg_proc" -> return 1
            "vm_exit_app" -> {
                exitRequested = true
                log("vm_exit_app dipanggil")
                return 1
            }
            "vm_post_msg" -> {
                pendingMsgs.offer(Pair(a1, a2))
                return 1
            }
            "vm_create_window" -> return 1
            "vm_destroy_window", "vm_show_window", "vm_hide_window" -> return 0

            // ---- heap ----
            "vm_malloc", "vm_global_malloc" -> return guestAlloc(a0, apiScratchBase())
            "vm_calloc" -> {
                val size = a0
                val ptr = guestAlloc(size, apiScratchBase())
                if (ptr != 0 && size > 0) memory.fillZero(ptr, minOf(size, maxOf(0, apiScratchBase() - ptr)))
                return ptr
            }
            "vm_free", "vm_global_free" -> { guestFree(a0); return 0 }
            "vm_realloc" -> {
                val size = a1
                if (size <= 0) return a0
                val aligned = (maxOf(size, 16) + 3) and 0xFFFFFFFC.toInt()
                val limit = apiScratchBase()
                if (heapNext.toLong() + aligned.toLong() > ul(limit)) return 0
                val ptr = heapNext
                heapNext += aligned
                allocations.add(Pair(ptr, aligned))
                if (a0 != 0) copyMemory(ptr, a0, size)
                return ptr
            }
            "vm_get_malloc_stat" -> {
                val ptr = apiScratchBase()
                if (ptr == 0) return 0
                val total = (ul(ptr) - ul(bootHeapBase)).toInt().coerceAtLeast(0)
                var released = 0L
                for ((_, len) in freedBlocks) released += len
                val freeNow = minOf(ul(ptr) - ul(heapNext).coerceAtMost(ul(ptr)) + released, total.toLong())
                memory.write32(ptr, total)
                memory.write32(ptr + 4, total - freeNow.toInt())
                memory.write32(ptr + 8, freeNow.toInt())
                return ptr
            }
            "vm_global_get_max_alloc_size", "vm_get_mre_total_mem_size" -> return HEAP_SIZE

            // ---- timers ----
            "vm_create_timer", "vm_create_timer_ex" -> {
                val id = nextTimerId++
                val period = maxOf(ul(a0), 33L)
                timers.add(TimerRec(id, period, a1, System.currentTimeMillis() + period))
                return id
            }
            "vm_delete_timer", "vm_delete_timer_ex" -> {
                val idx = timers.indexOfFirst { it.id == a0 }
                if (idx < 0) return 0
                timers.removeAt(idx)
                return 1
            }

            // ---- file selector ----
            "vm_selector_run" -> {
                if (a0 == 0 && a2 != 0 && !selBrowsing) {
                    val dir = readGuestPath(a1)
                    val normalized = normalizeKey(dir).trimEnd('/')
                    val pattern = if (normalized.isEmpty()) "*" else "$normalized/*"
                    selFiles = vfsFind(pattern)
                        .map { it.first }
                        .filter { it != execKey }
                    selCallback = a2
                    selIndex = 0
                    selBrowsing = true
                    drawFileSelector()
                    log("Pemilih file dibuka (${selFiles.size} file di guest storage)")
                    return 0
                }
                return -1
            }

            "vm_get_exec_filename", "vm_get_filename" -> {
                val written = writeUcs2(a0, execFilenameStr, 260)
                return if (written == 0) -1 else 0
            }
        }

        // ---- files (own block for readability) ----
        when (name) {
            "vm_file_open" -> return fileOpen(a0, a1)
            "vm_file_close" -> { openFiles.remove(a0); return 1 }
            "vm_file_commit" -> return if (openFiles.containsKey(a0)) 0 else -1
            "vm_file_read" -> return fileRead(a0, a1, a2, a3)
            "vm_file_write" -> return fileWrite(a0, a1, a2, a3)
            "vm_file_getsize" -> {
                val f = openFiles[a0] ?: return -1
                return vfsFiles[f.key]?.size ?: -1
            }
            "vm_file_getfilesize" -> {
                val f = openFiles[a0] ?: return -1
                val size = vfsFiles[f.key]?.size ?: return -1
                if (a1 != 0) memory.write32(a1, size)
                return 0
            }
            "vm_file_seek" -> {
                val f = openFiles[a0] ?: return -1
                val size = (vfsFiles[f.key]?.size ?: 0).toLong()
                val off = a1.toLong()
                val target = when (a2) {
                    0, 1 -> off
                    2 -> f.pos.toLong() + off
                    3 -> size + off
                    else -> return -1
                }
                if (target < 0 || target > 0xFFFFFFFFL) return -1
                f.pos = target.toInt()
                return 0
            }
            "vm_file_tell" -> {
                val f = openFiles[a0] ?: return -1
                return f.pos
            }
            "vm_file_is_eof" -> {
                val f = openFiles[a0] ?: return 1
                val size = vfsFiles[f.key]?.size ?: return 1
                return if (f.pos >= size) 1 else 0
            }
            "vm_file_delete" -> {
                val key = normalizeKey(readGuestPath(a0))
                val actual = vfsResolveKey(key) ?: return -1
                vfsFiles.remove(actual)
                deletePersisted(actual)
                return 0
            }
            "vm_file_rename" -> {
                val from = readGuestPath(a0)
                val to = readGuestPath(a1)
                val data = vfsRead(from) ?: return -1
                val toKey = normalizeKey(to)
                vfsFiles[toKey] = data
                persistKey(toKey)
                vfsResolveKey(normalizeKey(from))?.let {
                    vfsFiles.remove(it)
                    deletePersisted(it)
                }
                return 0
            }
            "vm_file_mkdir" -> return 1
            "vm_file_rmdir" -> {
                val prefix = normalizeKey(readGuestPath(a0)).trimEnd('/')
                val doomed = vfsFiles.keys.filter { it == prefix || it.startsWith("$prefix/") }
                for (k in doomed) {
                    vfsFiles.remove(k)
                    deletePersisted(k)
                }
                return 0
            }
            "vm_file_get_attributes" -> return if (vfsExists(readGuestPath(a0))) 0x20 else -1
            "vm_file_set_attributes" -> return if (vfsExists(readGuestPath(a0))) 0 else -1
            "vm_file_get_modify_time" -> {
                if (!vfsExists(readGuestPath(a0))) return -1
                if (a1 != 0) {
                    var i = 0
                    while (i < 6) {
                        memory.write32(a1 + i * 4, 0)
                        i++
                    }
                }
                return 0
            }
            "vm_get_disk_info" -> {
                if (a1 == 0) return 0
                val total = 16 * 1024 * 1024
                val value = when (a2) {
                    0 -> total / 2
                    1 -> total
                    else -> 0
                }
                memory.write32(a1 + a2 * 4, value)
                return 0
            }
            "vm_find_first", "vm_find_first_ext" -> {
                val matches = vfsFind(readGuestPath(a0))
                if (matches.isEmpty()) return -1
                val session = FindSession(matches, 0)
                fillFileinfo(name == "vm_find_first_ext", a1, session)
                findSessions.add(session)
                return findSessions.size
            }
            "vm_find_next", "vm_find_next_ext" -> {
                val session = findSessions.getOrNull(a0 - 1) ?: return -1
                if (session.cursor >= session.matches.size) return -1
                fillFileinfo(name == "vm_find_next_ext", a1, session)
                return 0
            }
            "vm_find_close", "vm_find_close_ext" -> {
                val idx = a0 - 1
                if (idx in findSessions.indices) {
                    findSessions[idx] = FindSession(emptyList(), 0)
                }
                return 0
            }
            "vm_get_disk_free_space" -> return 0x40000000
            "vm_get_system_driver" -> return 'c'.code
            "vm_get_removeable_driver", "vm_get_removable_driver" -> return 'e'.code
        }

        // ---- packaged resources ----
        when (name) {
            "vm_load_resource" -> {
                val resName = readGuestCstr(a0)
                val data = resourceLookup(resName)
                val ptr = data?.let { publishBlock(0, it) } ?: 0
                if (a1 != 0) memory.write32(a1, data?.size ?: 0)
                return ptr
            }
            "vm_load_resource_from_file" -> {
                val file = readGuestPath(a0)
                val resName = readGuestCstr(a1)
                val data = resourceLookupNamedFile(file, resName)
                val ptr = data?.let { publishBlock(0, it) } ?: 0
                if (a2 != 0) memory.write32(a2, data?.size ?: 0)
                return ptr
            }
            "vm_get_resource_offset_from_file" -> {
                val file = readGuestPath(a0)
                val resName = readGuestCstr(a1)
                return resourceLookupOffset(file, resName) ?: 0
            }
            "vm_get_resource_offset" -> {
                for (ptr in intArrayOf(a0, a1)) {
                    if (ptr == 0) continue
                    val resName = readGuestCstr(ptr)
                    val found = resourceLookupOffset("", resName)
                    if (found != null) return found
                }
                return 0
            }
            "vm_resource_get_data" -> {
                val start = ul(a1) + ul(resourceBias)
                val end = start + ul(a2)
                if (start > resourceBytes.size || end > resourceBytes.size || end < start) return -1
                val copy = resourceBytes.copyOfRange(start.toInt(), end.toInt())
                memory.writeBytes(a0, copy)
                return 0
            }
            "vm_get_res_header" -> return 0
            "vm_res_init", "vm_res_init_with_language" -> {
                return resInitWithLanguage(a0)
            }
            "vm_res_deinit" -> {
                if (resStringsBlock == 0) return -3
                resStringsDeinit()
                return 0
            }
            "vm_res_get_string" -> {
                val addr = resStringsMap[a0] ?: return 0
                if (a1 != 0) {
                    var units = 0
                    while (units < 8192 && memory.read16(addr + units * 2) != 0) units++
                    memory.write32(a1, (units + 1) * 2)
                }
                return addr
            }
            "vm_res_get_image_and_size", "vm_res_get_image", "vm_res_get_audio" -> {
                val ptr = resGetImageCopy(a0)
                if (ptr != 0 && a1 != 0) {
                    val e = res2Entry(a0)
                    if (e != null) memory.write32(a1, e[1])
                }
                return ptr
            }
            "vm_res_delete" -> {
                val ptr = resAllocCache.remove(a0) ?: return -3
                guestFree(ptr)
                return 0
            }
            "vm_create_dyn_array" -> {
                // struct: block_size@0 init_size@4 inc_size@8 count@12 capacity@16 ptr@20
                if (a0 < 0 || a1 <= 0 || a2 < 0) return 0
                val arr = guestAlloc(24, apiScratchBase())
                if (arr == 0) return 0
                val dataPtr = guestAlloc(maxOf(a0 * a2, 1), apiScratchBase())
                if (dataPtr == 0) {
                    guestFree(arr)
                    return 0
                }
                memory.write32(arr, a2)
                memory.write32(arr + 4, a0)
                memory.write32(arr + 8, a1)
                memory.write32(arr + 12, 0)
                memory.write32(arr + 16, a0)
                memory.write32(arr + 20, dataPtr)
                dynArrayStructs.add(arr)
                return arr
            }
            "vm_dyn_array_add" -> {
                if (a0 == 0 || a1 == 0) return -1
                var ptr = memory.read32(a0 + 20)
                val blockSize = memory.read32(a0)
                var count = memory.read32(a0 + 12)
                var capacity = memory.read32(a0 + 16)
                val incSize = memory.read32(a0 + 8)
                if (ptr == 0) return -1
                if (count >= capacity) {
                    val newCap = capacity + incSize
                    val newPtr = guestAlloc(maxOf(newCap * blockSize, 1), apiScratchBase())
                    if (newPtr == 0) return -1
                    if (count > 0 && blockSize > 0) {
                        memory.writeBytes(newPtr, memory.readBytes(ptr, count * blockSize))
                    }
                    guestFree(ptr)
                    ptr = newPtr
                    capacity = newCap
                    memory.write32(a0 + 16, capacity)
                    memory.write32(a0 + 20, ptr)
                }
                memory.writeBytes(ptr + count * blockSize, memory.readBytes(a1, blockSize))
                count++
                memory.write32(a0 + 12, count)
                return 0
            }
            "vm_dyn_array_del" -> {
                if (a0 == 0) return -1
                val ptr = memory.read32(a0 + 20)
                val blockSize = memory.read32(a0)
                val count = memory.read32(a0 + 12)
                val idx = a1
                if (ptr == 0 || idx < 0 || idx >= count) return -1
                val tail = count - idx - 1
                if (tail > 0 && blockSize > 0) {
                    val bytes = memory.readBytes(ptr + (idx + 1) * blockSize, tail * blockSize)
                    memory.writeBytes(ptr + idx * blockSize, bytes)
                }
                memory.write32(a0 + 12, count - 1)
                return 0
            }
            "vm_dyn_array_del_all" -> {
                if (a0 == 0 || memory.read32(a0 + 20) == 0) return -1
                memory.write32(a0 + 12, 0)
                return 0
            }
            "vm_free_dyn_array" -> {
                if (a0 != 0 && dynArrayStructs.remove(a0)) {
                    val ptr = memory.read32(a0 + 20)
                    if (ptr != 0) guestFree(ptr)
                    guestFree(a0)
                }
                return 0
            }
        }

        // ---- graphics: layers & canvases ----
        when (name) {
            "vm_graphic_create_layer", "vm_graphic_create_layer_ex", "vm_gdi_create_layer" -> {
                val x = a0.toShort().toInt()
                val y = a1.toShort().toInt()
                val w = a2 and 0xFFFF
                val h = a3 and 0xFFFF
                val tc = s0
                var canvasPixels: Int? = null
                if (name == "vm_graphic_create_layer_ex") {
                    val cand = s2
                    val ext = imageSurfaceExtent(cand)
                    if (ext != null && ext.second == w && ext.third >= h) {
                        canvasPixels = ext.first
                    } else {
                        // Guest-supplied canvas buffer (MREmu create_layer_ex:
                        // signature at buf or buf-VM_CANVAS_DATA_OFFSET).
                        val sig = findCanvasSignature(cand)
                        val frame = if (sig != 0) canvasFrame(sig, 0) else null
                        if (frame != null) canvasPixels = frame.dataAddr
                    }
                }
                return addLayer(x, y, w, h, tc, canvasPixels)
            }
            "vm_graphic_create_layer_cf" -> {
                // (cf, x, y, w, h, trans_color*, mode, buf, buf_size) — MREmu
                // accepts only 16-bit format and creates with trans = -1.
                if (a0 != 0) return -1
                val cx = a1.toShort().toInt()
                val cy = a2.toShort().toInt()
                val cw = a3 and 0xFFFF
                val ch = s0 and 0xFFFF
                var canvasPixels: Int? = null
                val ext = imageSurfaceExtent(s3)
                if (ext != null && ext.second == cw && ext.third >= ch) {
                    canvasPixels = ext.first
                } else {
                    val sig = findCanvasSignature(s3)
                    val frame = if (sig != 0) canvasFrame(sig, 0) else null
                    if (frame != null) canvasPixels = frame.dataAddr
                }
                return addLayer(cx, cy, cw, ch, -1, canvasPixels)
            }
            "vm_graphic_get_blt_layer_count" -> return layers.size
            "vm_graphic_get_layer_buffer" -> {
                val layer = layerByHandle(a0) ?: return 0
                return layer.guestBuf
            }
            "vm_graphic_get_buffer" -> {
                val layer = layerByHandle(a0)
                if (layer != null) {
                    return layer.guestBuf
                }
                return lendPrimaryCanvas()
            }
            "vm_graphic_get_canvas_buffer" -> {
                return if (a0 != 0) a0 else lendPrimaryCanvas()
            }
            "vm_graph_get_buffer" -> return lendPrimaryCanvas()
            "vm_graphic_flush_buffer", "vm_graph_flush_buffer" -> {
                // MREmu GraphicOld: flush the lock layer if there is one.
                if (oldLayer in layers.indices) {
                    paceFlushLayer()
                    flushGuestCanvases(listOf(oldLayer))
                } else {
                    flushGuestCanvases(null)
                }
                return 0
            }
            "vm_graphic_flush_screen", "vm_graph_flush_screen" -> {
                flushGuestCanvases(null)
                paintRequested = true
                return 0
            }
            "vm_graphic_flush_layer", "vm_graphic_flush_layer_non_block", "vm_gdi_flush_layer" -> {
                val count = minOf(ul(a1), MAX_LAYERS.toLong()).toInt()
                if (count <= 0) return -1
                val handles = mutableListOf<Int>()
                var i = 0
                while (i < count) {
                    val handle = memory.read32(a0 + i * 4)
                    if (handle !in layers.indices) return -1
                    handles.add(handle)
                    i++
                }
                if (name == "vm_graphic_flush_layer") paceFlushLayer()
                flushGuestCanvases(handles)
                return 0
            }
            "vm_graphic_active_layer" -> {
                return if (a0 in layers.indices) {
                    activeLayer = a0
                    0
                } else {
                    -1
                }
            }
            "vm_gdi_active_layer" -> {
                if (a0 in layers.indices) activeLayer = a0
                return activeLayer
            }
            "vm_dd_active_layer" -> {
                if (layers.isEmpty()) ensurePrimaryCanvas()
                if (a0 in layers.indices) activeLayer = a0
                return 0
            }
            "vm_graphic_delete_layer", "vm_gdi_delete_layer" -> {
                val hIndex = a0
                if (hIndex < 0 || hIndex != layers.size - 1) return -1
                deleteLayerInternal(hIndex, true)
                return 0
            }
            "vm_graphic_flatten_layer" -> {
                val count = ul(a1).toInt()
                if (count <= 0 || count > MAX_LAYERS) return -1
                val handles = mutableListOf<Int>()
                var ok = true
                var i = 0
                while (i < count) {
                    val handle = memory.read32(a0 + i * 4)
                    if (handle !in layers.indices) {
                        ok = false
                        break
                    }
                    handles.add(handle)
                    i++
                }
                if (!ok || activeLayer !in layers.indices) return -1
                flattenLayers(handles)
                return 0
            }
            "vm_graphic_get_layer_position" -> {
                val layer = layerByHandle(a0) ?: return 0
                return (layer.x and 0xFFFF) or ((layer.y and 0xFFFF) shl 16)
            }
            "vm_graphic_set_clip" -> {
                globalClip = ClipRect(true, a0, a1, a2, a3)
                return 0
            }
            "vm_graphic_reset_clip" -> {
                globalClip.flag = false
                return 0
            }
            "vm_graphic_set_layer_clip" -> {
                val layer = layerByHandle(a0) ?: return -1
                layer.clip = ClipRect(
                    true,
                    a1.toShort().toInt(), a2.toShort().toInt(),
                    a3.toShort().toInt(), s0.toShort().toInt()
                )
                return 0
            }
            "vm_graphic_get_layer_clip" -> {
                val layer = layerByHandle(a0) ?: return -1
                if (a1 == 0) return -1
                val c = layer.clip
                memory.write16(a1, c.x1)
                memory.write16(a1 + 2, c.y1)
                memory.write16(a1 + 4, c.x2)
                memory.write16(a1 + 6, c.y2)
                memory.write8(a1 + 8, if (c.flag) 1 else 0)
                return 0
            }
            "vm_dd_set_clip" -> {
                globalClip = ClipRect(true, a0, a1, a0 + a2 - 1, a1 + a3 - 1)
                return 0
            }
            "vm_dd_initialize_clip_rect", "vm_dd_reset_clip", "vm_dd_reset_clip_rect",
            "vm_graph_initialize_clip_rect" -> {
                globalClip = ClipRect(true, 0, 0, screenW, screenH)
                return 0
            }
            "vm_graphic_translate_layer" -> {
                val layer = layerByHandle(a0) ?: return -1
                layer.x = a1
                layer.y = a2
                return 0
            }
            "vm_graphic_set_text_clip" -> {
                textClip = intArrayOf(a0, a1, a2, a3)
                return 0
            }
            "vm_graphic_reset_text_clip" -> { textClip = null; return 0 }
            "vm_graphic_set_layer_opacity", "vm_graphic_set_alpha_blending_layer" -> {
                layerByHandle(a0)?.alpha = minOf(ul(a1), 255L).toInt()
                return 0
            }
            "vm_graphic_lock" -> {
                if (oldLayer == -1 && !oldLayerInited) {
                    oldLayer = addLayer(0, 0, screenW, screenH, -1, null)
                    globalClip = ClipRect(true, 0, 0, screenW, screenH)
                }
                return 0
            }
            "vm_graphic_unlock" -> {
                if (oldLayer in layers.indices) {
                    paceFlushLayer()
                    flushGuestCanvases(listOf(oldLayer))
                    if (!oldLayerInited) {
                        deleteLayerInternal(oldLayer, true)
                        oldLayer = -1
                    }
                }
                return 0
            }
            "vm_gdi_lock_layer_canvas", "vm_gdi_unlock_layer_canvas" -> return 0
            "vm_graphic_clear_layer_bg" -> {
                val handle = if (a0 < 0) activeLayer else a0
                val layer = layerByHandle(handle) ?: return -1
                val (hasKey, key) = layerTrans(layer)
                if (!hasKey) return -1
                val surf = Surface(layer.guestBuf, layer.w, layer.h, 0, true, key, layer, null)
                fillRectTwoColors(surf, 0, 0, layer.w, layer.h, key, key)
                return 0
            }
            "vm_graphic_clean" -> {
                val layer = layers.firstOrNull() ?: return 0
                fillLayer(layer, 0)
                pushLayerDirty(layer)
                return 0
            }
            "vm_graph_clean" -> {
                val surf = resolveSurfaceOrRaw(a0)
                if (surf != null) {
                    fillRectTwoColors(surf, 0, 0, surf.w, surf.h, a1 and 0xFFFF, a1 and 0xFFFF)
                }
                return 0
            }
            "vm_dd_clean" -> {
                val surf = resolveSurfaceOrRaw(a0)
                if (surf != null) {
                    fillRectTwoColors(surf, 0, 0, 1000, 1000, a1 and 0xFFFF, a1 and 0xFFFF)
                }
                return 0
            }
            "vm_graphic_create_canvas" -> return createCanvas(a0 and 0xFFFF, a1 and 0xFFFF)
            "vm_graphic_create_canvas_cf" -> return createCanvas(a1 and 0xFFFF, a2 and 0xFFFF)
            "vm_graphic_release_canvas", "vm_graphic_release_canvas_ex" -> {
                releaseImage(a0)
                return 0
            }
            "vm_graphic_canvas_set_trans_color" -> {
                val image = images.firstOrNull { it.canvas == a0 }
                if (image == null) return -1
                image.transparent = a1 and 0xFFFF
                image.transEnabled = true
                // Reflect into the in-RAM canvas header (cfp flag/trans_color).
                memory.write8(image.canvas + 12, 1)
                memory.write32(image.canvas + 24, a1)
                return 0
            }
            "vm_graphic_get_bits_per_pixel" -> return 2
            "vm_graphic_setcolor" -> {
                globalColor = memory.read32(a0) and 0xFFFF
                return 0
            }
            "vm_graphic_set_font" -> {
                fontSize = a1.coerceIn(6, 64)
                textPaint = null
                textCacheText = null
                return 1
            }
            "vm_font_set_font_size", "vm_font_set_font_style" -> return 0
            "vm_graphic_get_screen_width", "vm_graph_get_screen_width" -> return screenW
            "vm_graphic_get_screen_height", "vm_graph_get_screen_height" -> return screenH
            "vm_graphic_is_r2l_state" -> return 0
            "vm_initialize_screen_buffer" -> {
                if (oldLayer == -1 && !oldLayerInited) {
                    oldLayer = addLayer(0, 0, screenW, screenH, -1, null)
                    if (oldLayer != -1) oldLayerInited = true
                }
                globalClip = ClipRect(true, 0, 0, screenW, screenH)
                return 0
            }
            "vm_finalize_screen_buffer" -> {
                if (oldLayerInited) {
                    if (oldLayer in layers.indices) deleteLayerInternal(oldLayer, true)
                    oldLayer = -1
                    oldLayerInited = false
                }
                return 0
            }
            "vm_graphic_load_image", "vm_dd_load_image", "vm_graph_load_image" -> {
                val handle = loadGuestImage(a0, a1)
                return if (handle == 0 && name == "vm_graphic_load_image") -1 else handle
            }
            "vm_graphic_get_img_property", "vm_dd_get_img_property" -> {
                return imageByCanvas(a0)?.prop ?: 0
            }
            "vm_graphic_get_img_property_ex" -> {
                val len = if (a1 > 0) minOf(a1, MAX_GUEST_IMAGE_BYTES) else guestRamAvailable(a0)
                if (len < 8 || a2 == 0) return -1
                val bytes = memory.readBytes(a0, len)
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                try {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                } catch (e: Exception) {
                    return -1
                }
                if (opts.outWidth <= 0 || opts.outHeight <= 0) return -1
                memory.write32(a2, opts.outWidth)
                memory.write32(a2 + 4, opts.outHeight)
                return 0
            }
            "vm_graphic_get_frame_number", "vm_dd_get_frame_number" -> {
                val image = imageByCanvas(a0)
                if (image != null) return image.frameCount
                val sig = findCanvasSignature(a0)
                if (sig != 0) return maxOf(memory.read8(sig + 9), 1)
                return 0
            }
            "vm_graphic_get_canvas_buffer_size" -> {
                val sig = findCanvasSignature(a0)
                if (sig == 0) return -1
                var offset = 12
                val count = maxOf(memory.read8(sig + 9), 1)
                var i = 0
                while (i < count) {
                    val cfp = sig + offset
                    offset += 20 + memory.read32(cfp + 16)
                    i++
                }
                return offset
            }
            "vm_graphic_get_img_buffer" -> {
                val sig = findCanvasSignature(a0)
                if (sig == 0) return 0
                return canvasFrame(sig, a1)?.dataAddr ?: 0
            }
        }

        // ---- graphics: drawing primitives ----
        when (name) {
            "vm_graphic_fill_rect" -> {
                val surf = resolveSurfaceOrRaw(a0)
                if (surf != null) {
                    fillRectTwoColors(surf, a1, a2, a3, s0, s1 and 0xFFFF, s2 and 0xFFFF)
                }
                return 0
            }
            "vm_graphic_fill_rect_ex" -> {
                if (ul(a0) < layers.size.toLong()) {
                    guestRect(a0, a1.toShort().toInt(), a2.toShort().toInt(), a3.toShort().toInt(),
                        s0.toShort().toInt(), globalColor, true, 0)
                }
                return 0
            }
            "vm_graphic_fillrect" -> {
                val surf = oldStyleSurface() ?: return 0
                val color = s0 and 0xFFFF
                fillRectTwoColors(surf, a0, a1, a2, a3, color, color)
                return 0
            }
            "vm_graph_fillrect" -> {
                val surf = resolveSurfaceOrRaw(a0)
                if (surf != null) {
                    fillRectTwoColors(
                        surf,
                        a1.toShort().toInt(), a2.toShort().toInt(),
                        a3.toShort().toInt(), s0.toShort().toInt(),
                        s1 and 0xFFFF, s2 and 0xFFFF
                    )
                }
                return 0
            }
            "vm_dd_fillrect" -> {
                guestRect(a0, a1.toShort().toInt(), a2.toShort().toInt(), a3.toShort().toInt(),
                    s0.toShort().toInt(), s1 and 0xFFFF, true, 0)
                return 0
            }
            "vm_graphic_drawrect" -> {
                val surf = oldStyleSurface() ?: return 0
                guestRect(
                    surf.dataAddr,
                    a0.toShort().toInt(), a1.toShort().toInt(),
                    a2.toShort().toInt(), a3.toShort().toInt(),
                    s0 and 0xFFFF, false, 0
                )
                return 0
            }
            "vm_graphic_rect" -> {
                ensureLayer(a0)
                guestRect(a0, a1.toShort().toInt(), a2.toShort().toInt(), a3.toShort().toInt(),
                    s0.toShort().toInt(), ((s1) and 0xFFFF), false, 0)
                return 0
            }
            "vm_graphic_rect_ex" -> {
                ensureLayer(a0)
                guestRect(a0, a1.toShort().toInt(), a2.toShort().toInt(), a3.toShort().toInt(),
                    s0.toShort().toInt(), globalColor, false, 0)
                return 0
            }
            "vm_graphic_roundrect", "vm_graphic_roundrect_ex",
            "vm_graphic_fill_roundrect", "vm_graphic_fill_roundrect_ex" -> {
                val x = a1.toShort().toInt()
                val y = a2.toShort().toInt()
                val w = a3.toShort().toInt()
                val h = s0.toShort().toInt()
                val radius = s1.toShort().toInt()
                val color = if (name.endsWith("_ex")) globalColor else (s2 and 0xFFFF)
                val fill = name.startsWith("vm_graphic_fill_")
                guestRect(a0, x, y, w, h, color, fill, radius)
                return 0
            }
            "vm_graphic_fill_ellipse" -> {
                val surf = resolveSurfaceOrRaw(a0)
                if (surf != null) {
                    fillEllipseSurface(
                        surf,
                        a1.toShort().toInt(), a2.toShort().toInt(),
                        a3.toShort().toInt(), s0.toShort().toInt(),
                        s1 and 0xFFFF
                    )
                }
                return 0
            }
            "vm_graphic_ellipse" -> {
                val surf = resolveSurfaceOrRaw(a0)
                if (surf != null) {
                    ellipseOutlineSurface(
                        surf,
                        a1.toShort().toInt(), a2.toShort().toInt(),
                        a3.toShort().toInt(), s0.toShort().toInt(),
                        s1 and 0xFFFF
                    )
                }
                return 0
            }
            "vm_graphic_fill_ellipse_ex" -> {
                ensureLayer(a0)
                val layer = layerByHandle(a0) ?: return 0
                ellipseOnLayer(
                    layer,
                    a1.toShort().toInt(), a2.toShort().toInt(),
                    a3.toShort().toInt(), s0.toShort().toInt(),
                    globalColor
                )
                return 0
            }
            "vm_graphic_line" -> {
                val surf = resolveSurfaceOrRaw(a0)
                if (surf != null) {
                    lineSurface(
                        surf,
                        a1.toShort().toInt(), a2.toShort().toInt(),
                        a3.toShort().toInt(), s0.toShort().toInt(),
                        s1 and 0xFFFF
                    )
                }
                return 0
            }
            "vm_graphic_line_ex" -> {
                ensureLayer(a0)
                val layer = layerByHandle(a0) ?: return 0
                lineOnLayer(
                    layer,
                    a1.toShort().toInt(), a2.toShort().toInt(),
                    a3.toShort().toInt(), s0.toShort().toInt(),
                    globalColor
                )
                return 0
            }
            "vm_graphic_drawline" -> {
                drawLegacyLine(
                    0,
                    a0.toShort().toInt(), a1.toShort().toInt(),
                    a2.toShort().toInt(), a3.toShort().toInt(),
                    s0 and 0xFFFF
                )
                return 0
            }
            "vm_dd_line" -> {
                drawLegacyLine(
                    a0,
                    a1.toShort().toInt(), a2.toShort().toInt(),
                    a3.toShort().toInt(), s0.toShort().toInt(),
                    s1 and 0xFFFF
                )
                return 0
            }
            "vm_graphic_set_pixel" -> {
                val surf = resolveSurfaceOrRaw(a0)
                if (surf != null) {
                    val b = clipBox(surf, a1, a2, a1 + 1, a2 + 1)
                    if (b[2] > b[0] && b[3] > b[1]) {
                        pullSurface(surf)
                        surfPixel(surf, a1, a2, a3 and 0xFFFF)
                    }
                }
                return 0
            }
            "vm_graphic_set_pixel_ex" -> {
                val layer = layerByHandle(a0) ?: return 0
                val surf = Surface(layer.guestBuf, layer.w, layer.h, 0, false, -1, layer, null)
                val b = clipBox(surf, a1, a2, a1 + 1, a2 + 1)
                if (b[2] > b[0] && b[3] > b[1]) {
                    pullSurface(surf)
                    surfPixel(surf, a1, a2, globalColor)
                }
                return 0
            }
            "vm_graphic_setpixel" -> {
                val surf = oldStyleSurface()
                if (surf != null) {
                    val x = a0.toShort().toInt()
                    val y = a1.toShort().toInt()
                    val b = clipBox(surf, x, y, x + 1, y + 1)
                    if (b[2] > b[0] && b[3] > b[1]) {
                        pullSurface(surf)
                        surfPixel(surf, x, y, a2 and 0xFFFF)
                    }
                }
                return 0
            }
            "vm_graphic_get_pixel" -> {
                val surf = resolveSurfaceOrRaw(a0) ?: return 0
                val x = a1
                val y = a2
                if (x < 0 || y < 0 || x >= surf.w || y >= surf.h) return 0
                return memory.read16(surf.dataAddr + (y * surf.w + x) * 2)
            }
            "vm_graphic_fill_polygon" -> {
                ensureLayer(a0)
                val count = minOf(ul(a2), 64L).toInt()
                val points = mutableListOf<Pair<Int, Int>>()
                var i = 0
                while (i < count) {
                    points.add(Pair(
                        memory.read32(a1 + i * 8).toShort().toInt(),
                        memory.read32(a1 + i * 8 + 4).toShort().toInt()
                    ))
                    i++
                }
                layerByHandle(a0)?.let { fillPolygonOnLayer(it, points, globalColor) }
                return 0
            }
            "vm_graphic_polygon" -> {
                ensureLayer(a0)
                val count = minOf(ul(a2), 64L).toInt()
                val points = mutableListOf<Pair<Int, Int>>()
                var i = 0
                while (i < count) {
                    points.add(Pair(
                        memory.read32(a1 + i * 8).toShort().toInt(),
                        memory.read32(a1 + i * 8 + 4).toShort().toInt()
                    ))
                    i++
                }
                val layer = layerByHandle(activeLayer)
                if (layer != null && points.size >= 2) {
                    var j = 0
                    while (j + 1 < points.size) {
                        lineOnLayer(layer, points[j].first, points[j].second, points[j + 1].first, points[j + 1].second, globalColor)
                        j++
                    }
                    lineOnLayer(layer, points.last().first, points.last().second, points.first().first, points.first().second, globalColor)
                }
                return 0
            }
            "vm_graphic_gradient_paint_rect" -> {
                ensureLayer(a0)
                val layer = layerByHandle(a0) ?: return 0
                gradientOnLayer(
                    layer,
                    a1.toShort().toInt(), a2.toShort().toInt(),
                    a3.toShort().toInt(), s0.toShort().toInt(),
                    s1 and 0xFFFF, s2 and 0xFFFF, s3 != 0
                )
                return 0
            }
            "vm_graphic_drawtext" -> {
                val x = a0.toShort().toInt()
                val y = a1.toShort().toInt()
                val units = if (a3 == 0) 256 else minOf(ul(a3), 256L).toInt()
                val text = readWide(a2, units)
                var color = s0 and 0xFFFF
                if (color == 0) color = 0xFFFF
                drawTextAt(0, text, x, y, color)
                return 0
            }
            "vm_graph_drawtext" -> {
                val text = readWide(a2, minOf(ul(a3), 1024L).toInt())
                val color = s0 and 0xFFFF
                ensurePrimaryCanvas()
                drawTextAt(activeLayer, text, a0.toShort().toInt(), a1.toShort().toInt(), color)
                return 0
            }
            "vm_graphic_textout" -> {
                val text = readWide(a3, 512)
                val color = s0 and 0xFFFF
                drawTextAt(a0, text, a1.toShort().toInt(), a2.toShort().toInt(), color)
                return 0
            }
            "vm_graphic_textout_to_layer", "vm_graphic_textout_to_layer_by_baseline" -> {
                val x = a1.toShort().toInt()
                var y = a2.toShort().toInt()
                val length: Int
                if (name.endsWith("_by_baseline")) {
                    val baseline = s1.toShort().toInt()
                    y += baseline - (GLYPH_HEIGHT - 2)
                    length = minOf(ul(s0), 512L).toInt()
                } else {
                    length = 512
                }
                val text = readWide(a3, length)
                drawTextAt(a0, text, x, y, globalColor)
                return 0
            }
            "vm_graphic_get_string_width", "vm_graph_get_string_width" -> {
                val text = readWide(a0, 256)
                var width = 0
                for (ch in text) {
                    if (ch.isISOControl()) continue
                    width += glyphAdvance(ch)
                }
                return width
            }
            "vm_graphic_get_string_height" -> return GLYPH_HEIGHT
            "vm_graphic_get_character_height", "vm_graph_get_character_height" -> return GLYPH_HEIGHT
            "vm_graphic_get_character_width" -> {
                val ch = (a0 and 0xFFFF).toChar()
                return glyphAdvance(ch)
            }
            "vm_graphic_measure_character" -> {
                val ch = (a0 and 0xFFFF).toChar()
                if (a1 != 0) memory.write32(a1, glyphAdvance(ch))
                if (a2 != 0) memory.write32(a2, GLYPH_HEIGHT)
                return 0
            }
            "vm_graphic_get_character_info" -> {
                val ch = (a0 and 0xFFFF).toChar()
                val advance = glyphAdvance(ch)
                if (a1 == 0) return -1
                val fields = intArrayOf(advance, advance, GLYPH_HEIGHT, GLYPH_HEIGHT - 2, 2)
                var i = 0
                while (i < fields.size) {
                    memory.write32(a1 + i * 4, fields[i])
                    i++
                }
                return 0
            }
            "vm_graphic_get_string_baseline" -> return GLYPH_HEIGHT - 2
            "vm_graphic_get_char_baseline_alllang" -> return GLYPH_HEIGHT
            "vm_graphic_get_char_num_in_width" -> {
                // MREmu: accumulate ch_w+1+gap; report the first char that
                // straddles the width boundary.
                val text = readWide(a0, 1024)
                val width = a1
                val gap = a3
                var wAcc = 0
                var i = 0
                while (i < text.length) {
                    val ch = text[i]
                    if (!ch.isISOControl()) {
                        val adv = glyphAdvance(ch) + gap
                        if (width >= wAcc && width < wAcc + adv) return i
                        wAcc += adv
                    }
                    i++
                }
                return text.length
            }
            "vm_graphic_textout_by_baseline" -> {
                // MREmu ignores the baseline argument for now.
                val text = readWide(a3, minOf(ul(s0), 512L).toInt())
                drawTextAt(a0, text, a1.toShort().toInt(), a2.toShort().toInt(), s1 and 0xFFFF)
                return 0
            }
            "vm_graphic_show_truncated_text" -> {
                // (dest_layer_handle, x, y, xwidth, st, truncated_symbol, bordered, color)
                if (a0 !in layers.indices) return 1
                if (s0 == 0) return 1
                val x = a1.toShort().toInt()
                val y = a2.toShort().toInt()
                val xwidth = a3
                val st = readWide(s0, 1024)
                val sym = if (s1 != 0) readWide(s1, 64) else ""
                val color = s3 and 0xFFFF
                fun strWidth(t: String): Int {
                    var acc = 0
                    for (ch in t) if (!ch.isISOControl()) acc += glyphAdvance(ch)
                    return acc
                }
                if (strWidth(st) <= xwidth) {
                    drawTextAt(a0, st, x, y, color)
                    return 0
                }
                var truncW = 0
                var truncN = 0
                while (truncN < sym.length) {
                    val cw = glyphAdvance(sym[truncN])
                    if (truncW + cw > xwidth) break
                    truncW += cw
                    truncN++
                }
                var textW = 0
                var textN = 0
                while (textN < st.length) {
                    val cw = glyphAdvance(st[textN])
                    if (textW + cw + truncW > xwidth) break
                    textW += cw
                    textN++
                }
                drawTextAt(a0, st.substring(0, textN), x, y, color)
                if (sym.isNotEmpty()) {
                    drawTextAt(a0, sym.substring(0, truncN), x + textW, y, color)
                }
                return 0
            }
            "vm_graphic_is_use_vector_font" -> return 0
            "vm_get_string_width_height_ex", "vm_graphic_measure_string" -> {
                val text = readStringGuess(a0)
                val count = text.length
                val width = minOf(count * maxOf(fontSize, 6) / 2, 0xFFFF)
                if (a1 != 0) memory.write32(a1, width)
                if (a2 != 0) memory.write32(a2, maxOf(fontSize, 8))
                return width
            }
            "vm_graphic_draw_image_from_memory" -> {
                val drew = drawImageBytes(
                    a0,
                    a1.toShort().toInt(), a2.toShort().toInt(),
                    a3, s0
                )
                return if (drew) 0 else -1
            }
            "vm_graphic_draw_gif" -> {
                val drew = drawImageBytes(-1, 0, 0, a0, a1)
                return if (drew) 0 else -1
            }
            "vm_graphic_draw_image", "vm_graphic_draw_image_ex" -> {
                val image = imageByCanvas(a0) ?: return -1
                ensurePrimaryCanvas()
                val layer = layerByHandle(activeLayer) ?: return -1
                var row = 0
                while (row < image.h) {
                    var col = 0
                    while (col < image.w) {
                        val v = image.pixels[row * image.w + col].toInt() and 0xFFFF
                        if (!image.transEnabled || v != image.transparent) {
                            putPixel(layer, a1.toShort().toInt() + col, a2.toShort().toInt() + row, v)
                        }
                        col++
                    }
                    row++
                }
                return 0
            }
            "vm_graphic_bitblt" -> {
                if (resProvider != 0 && ul(a0) < ul(RAM_BASE) && !containsGuest(a3)) {
                    val (addr, len) = legacyImageResource(a0)
                    val drew = len != 0 && drawImageBytes(-1, a1, a2, addr, len)
                    return if (drew) 0 else -1
                }
                guestBlit(a0, a1, a2, a3, s0, s1, s2, s3, 0xFF)
                return 0
            }
            "vm_graphic_blt", "vm_dd_blt", "vm_graph_blt", "vm_gdi_bitblt" -> {
                guestBlit(a0, a1, a2, a3, s0, s1, s2, s3, 0xFF, stackWord(4))
                return 0
            }
            "vm_graphic_blt_ex" -> {
                val alpha = minOf(ul(stackWord(5)), 255L).toInt()
                guestBlit(a0, a1, a2, a3, s0, s1, s2, s3, alpha, stackWord(4))
                return 0
            }
            "vm_dd_img_flood" -> {
                val dstExt = surfaceExtent(a0)
                val tileExt = imageSurfaceExtent(a3)
                if (dstExt != null && tileExt != null) {
                    val dx = a1
                    val dy = a2
                    val right = minOf(dx + s0, dstExt.second)
                    val bottom = minOf(dy + s1, dstExt.third)
                    var y = maxOf(dy, 0)
                    while (y < bottom) {
                        val sy = Math.floorMod(y - dy, tileExt.third)
                        val hh = minOf(tileExt.third - sy, bottom - y)
                        var x = maxOf(dx, 0)
                        while (x < right) {
                            val sx = Math.floorMod(x - dx, tileExt.second)
                            val ww = minOf(tileExt.second - sx, right - x)
                            guestBlit(a0, x, y, a3, sx, sy, ww, hh, 0xFF)
                            x += ww
                        }
                        y += hh
                    }
                }
                return 0
            }
            "vm_graphic_rotate" -> {
                transformCanvas(a0, a1, a2, a3, true, s1, s0)
                return 0
            }
            "vm_graphic_mirror" -> {
                transformCanvas(a0, a1, a2, a3, false, s1, s0)
                return 0
            }
            "vm_graph_mirror" -> {
                mirrorBlt(a0, a1, a2, a3, s0, s1)
                return 0
            }
        }

        // ---- strings & C library ----
        when (name) {
            "strlen" -> {
                var len = 0
                while (len < STRING_SCAN_LIMIT && memory.read8(a0 + len) != 0) len++
                return len
            }
            "strcpy" -> { writeAnsi(a0, readAnsi(a1, STRING_SCAN_LIMIT)); return a0 }
            "strcat" -> {
                val at = a0 + ansiLen(a0, STRING_SCAN_LIMIT)
                writeAnsi(at, readAnsi(a1, STRING_SCAN_LIMIT))
                return a0
            }
            "strncpy" -> {
                val limit = minOf(ul(s0), STRING_SCAN_LIMIT.toLong()).toInt()
                val buf = ByteArray(limit)
                var i = 0
                while (i < limit) {
                    buf[i] = memory.read8(a1 + i).toByte()
                    i++
                }
                memory.writeBytes(a0, buf)
                return a0
            }
            "strcmp" -> return compareNarrow(a0, a1, STRING_SCAN_LIMIT)
            "strncmp" -> {
                val limit = minOf(ul(s0), STRING_SCAN_LIMIT.toLong()).toInt()
                return compareNarrow(a0, a1, limit)
            }
            "strchr" -> {
                val needle = a1 and 0xFF
                val length = ansiLen(a0, STRING_SCAN_LIMIT)
                var i = 0
                while (i <= length) {
                    if (memory.read8(a0 + i) == needle) return a0 + i
                    i++
                }
                return 0
            }
            "strtoi" -> {
                val text = readAnsi(a0, 64).trimStart()
                var idx = 0
                var negative = false
                if (idx < text.length && text[idx] == '-') {
                    negative = true
                    idx++
                } else if (idx < text.length && text[idx] == '+') {
                    idx++
                }
                var value = 0L
                while (idx < text.length && text[idx].isDigit()) {
                    value = minOf(value * 10 + (text[idx] - '0'), Int.MAX_VALUE.toLong())
                    idx++
                }
                return if (negative) (-value).toInt() else value.toInt()
            }
            "wstrlen" -> {
                var len = 0
                while (len < STRING_SCAN_LIMIT && memory.read16(a0 + len * 2) != 0) len++
                return len * 2
            }
            "vm_wstrlen" -> {
                var len = 0
                while (len < STRING_SCAN_LIMIT && memory.read16(a0 + len * 2) != 0) len++
                return len
            }
            "wstrcmp", "vm_wstrcmp" -> {
                val cmp = readWide(a0, STRING_SCAN_LIMIT).compareTo(readWide(a1, STRING_SCAN_LIMIT))
                return when {
                    cmp < 0 -> -1
                    cmp > 0 -> 1
                    else -> 0
                }
            }
            "wstrncmp", "vm_wstrncmp" -> {
                val count = minOf(ul(a2), 4096L).toInt()
                val left = readWide(a0, count)
                val right = readWide(a1, count)
                var i = 0
                while (i < count) {
                    val ca = if (i < left.length) left[i].code else 0
                    val cb = if (i < right.length) right[i].code else 0
                    if (ca != cb) return ca - cb
                    i++
                }
                return 0
            }
            "wstrcpy", "vm_wstrcpy" -> {
                writeWide(a0, readWide(a1, STRING_SCAN_LIMIT))
                return a0
            }
            "wstrcat", "vm_wstrcat" -> {
                val at = a0 + wideLen(a0, STRING_SCAN_LIMIT) * 2
                writeWide(at, readWide(a1, STRING_SCAN_LIMIT))
                return a0
            }
            "wstrncpy", "vm_wstrncpy" -> {
                val units = maxOf(1, a2)
                writeUcs2(a0, readWide(a1, STRING_SCAN_LIMIT), units)
                return a0
            }
            "vm_wstarts_with" -> return if (readWide(a0, STRING_SCAN_LIMIT).startsWith(readWide(a1, STRING_SCAN_LIMIT))) 1 else 0
            "vm_wends_with" -> return if (readWide(a0, STRING_SCAN_LIMIT).endsWith(readWide(a1, STRING_SCAN_LIMIT))) 1 else 0
            "vm_wstrchr" -> {
                val text = readWide(a0, STRING_SCAN_LIMIT)
                val needle = (a1 and 0xFFFF).toChar()
                val idx = text.indexOf(needle)
                return if (idx >= 0) a0 + idx * 2 else 0
            }
            "vm_wstrstr" -> {
                val text = readWide(a0, STRING_SCAN_LIMIT)
                val needle = readWide(a1, STRING_SCAN_LIMIT)
                val idx = text.indexOf(needle)
                return if (idx >= 0) a0 + idx * 2 else 0
            }
            "vm_safe_wstrcpy" -> {
                val capacity = a1
                if (capacity <= 0 || !containsGuest(a2)) return -1
                val text = readWide(a2, capacity - 1)
                writeUcs2(a0, text, capacity)
                return text.length
            }
            "vm_lower_case", "vm_upper_case" -> {
                val lower = name == "vm_lower_case"
                val len = ansiLen(a0, 512)
                var i = 0
                while (i < len) {
                    val b = memory.read8(a0 + i)
                    val c = b.toChar()
                    val out = if (lower) c.lowercaseChar() else c.uppercaseChar()
                    memory.write8(a0 + i, out.code)
                    i++
                }
                return a0
            }
            "memset", "wmemset" -> {
                val count = minOf(ul(s0), MEMORY_MOVE_LIMIT.toLong()).toInt()
                if (a0 != 0 && count > 0) {
                    val buf = ByteArray(count) { (a2 and 0xFF).toByte() }
                    memory.writeBytes(a0, buf)
                }
                return a0
            }
            "memcpy", "memmove", "wmemcpy" -> {
                val count = minOf(ul(s0), MEMORY_MOVE_LIMIT.toLong()).toInt()
                copyMemory(a0, a1, count)
                return a0
            }
            "memcmp" -> {
                val count = minOf(ul(s0), MEMORY_MOVE_LIMIT.toLong()).toInt()
                var i = 0
                while (i < count) {
                    val d = memory.read8(a0 + i) - memory.read8(a1 + i)
                    if (d != 0) return d
                    i++
                }
                return 0
            }
            "vm_memcpy" -> {
                val count = minOf(ul(a2), MAX_COPY.toLong()).toInt()
                copyMemory(a0, a1, count)
                return a0
            }
            "rand" -> {
                randState = randState * 1103515245 + 12345
                return (randState ushr 16) and 0x7FFF
            }
            "srand" -> { randState = a0; return 0 }
            "vm_ascii_to_ucs2" -> return narrowToUcs2(a0, a1, a2, true)
            "vm_gb2312_to_ucs2" -> {
                val cap = minOf(ul(a1), 1024L).toInt()
                val raw = readGuestBytes(a2, cap)
                val text = decodeGb(raw)
                var i = 0
                val units = text.length
                while (i < units) {
                    memory.write16(a0 + i * 2, text[i].code)
                    i++
                }
                memory.write16(a0 + units * 2, 0)
                return units
            }
            "vm_ucs2_to_gb2312" -> return ucs2ToNarrow(a0, a1, a2, false)
            "vm_ucs2_to_ascii" -> return ucs2ToNarrow(a0, a1, a2, true)
            "vm_ucs2_string" -> {
                val raw = readGuestBytes(a0, 512)
                return publishWideString(decodeGb(raw))
            }
            "vm_chset_convert" -> return chsetConvert(a0, a1, a2, a3, s0)
            "vm_vsprintf" -> return doVsprintf(a0, a1, a2)
            "vm_sprintf", "vm_snprintf", "sprintf", "snprintf", "vsprintf", "vsnprintf" -> {
                return doSprintf(name)
            }
            "vm_app_log" -> {
                val fmt = readAnsi(a0, 512)
                val seq = intArrayOf(a1, a2, a3)
                var idx = 0
                val source: (Int) -> Int = { n ->
                    val v = if (n < 3) seq[n] else stackWord(n - 3)
                    idx = n + 1
                    v
                }
                val out = formatString(fmt, source)
                log("guest: $out")
                return 0
            }
        }

        // ---- time / random / system queries ----
        when (name) {
            "vm_get_time", "vm_get_tick_count" -> return guestTicks()
            "vm_get_curr_utc" -> {
                if (a0 != 0) memory.write32(a0, 0)
                return 0
            }
            "vm_get_sys_time_zone" -> return 0
            "vm_get_time_year" -> return Calendar.getInstance().get(Calendar.YEAR)
            "vm_get_time_month" -> return Calendar.getInstance().get(Calendar.MONTH) + 1
            "vm_get_time_day" -> return Calendar.getInstance().get(Calendar.DAY_OF_MONTH)
            "vm_get_time_hour" -> return Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            "vm_get_time_minute" -> return Calendar.getInstance().get(Calendar.MINUTE)
            "vm_get_time_second" -> return Calendar.getInstance().get(Calendar.SECOND)
            "vm_sleep", "vm_delay" -> {
                val ms = ul(a0).coerceIn(0, 30)
                if (ms > 0) {
                    try { Thread.sleep(ms) } catch (e: Exception) { /* ignore */ }
                }
                return 0
            }
            "vm_get_sys_property" -> return if (a0 == 0x41) 1 else 0
            "vm_get_utc", "vm_get_current_utc" -> {
                if (a0 == 0) return -1
                memory.write32(a0, (System.currentTimeMillis() / 1000L).toInt())
                return 0
            }
            "vm_get_sysconf" -> {
                if (a0 == 0) return 0
                val key = normalizeKey("d:\\sysconf.dat")
                val data = vfsFiles[key]
                val buf = ByteArray(128)
                if (data != null && data.size == 128) System.arraycopy(data, 0, buf, 0, 128)
                memory.writeBytes(a0, buf)
                return 1
            }
            "vm_set_sysconf" -> {
                if (a0 == 0) return 0
                val key = normalizeKey("d:\\sysconf.dat")
                vfsFiles[key] = memory.readBytes(a0, 128)
                persistKey(key)
                return 1
            }
            "vm_get_app_state_list" -> {
                if (a0 == 0) return 0
                val key = normalizeKey("d:\\app_state.dat")
                val data = vfsFiles[key]
                val buf = ByteArray(8000)
                if (data != null && data.size == 8000) System.arraycopy(data, 0, buf, 0, 8000)
                memory.writeBytes(a0, buf)
                return 1
            }
            "vm_set_app_state_list" -> {
                if (a0 == 0) return 0
                val key = normalizeKey("d:\\app_state.dat")
                vfsFiles[key] = memory.readBytes(a0, 8000)
                persistKey(key)
                return 1
            }
            "vm_sim_get_prefer_sim_card" -> return 1
            "vm_start_app", "vm_start_app_with_para" -> {
                // MREmu pushes a launch event to its AppManager; this host
                // runs one app per machine, so note it and return (void there).
                log("vm_start_app requested (single-app host): ${readWide(a0, 256)}")
                return 0
            }
            "vm_input_close_screen", "vm_input_move_cursor_to_start" -> return 0
            "vm_input_set_editor_title" -> return if (a0 == 0) 0 else 1
            "vm_srv_sensor_is_available" -> return 0
            "vm_srv_sensor_start_listen", "vm_srv_sensor_stop_listen",
            "vm_srv_sensor_enable_mode", "vm_srv_sensor_disable_mode" -> return -1
            "vm_xml_get_error" -> {
                val err = xmlLastError
                xmlLastError = ""
                return publishNarrowString((err + "\u0000").toByteArray(Charsets.US_ASCII))
            }
            "vm_get_language" -> return 0
            "vm_get_language_ssc", "vm_get_gmobi_language" ->
                return publishNarrowString(byteArrayOf('z'.code.toByte(), 'h'.code.toByte(), 0))
            "vm_get_gmobi_ua" ->
                return publishNarrowString("VRE/1.0 (Halah)\u0000".toByteArray(Charsets.US_ASCII))
            "vm_get_imei" -> return publishNarrowString("123456789012345\u0000".toByteArray(Charsets.US_ASCII))
            "vm_get_imsi" -> return publishNarrowString("460000000000000\u0000".toByteArray(Charsets.US_ASCII))
            "vm_get_operator" -> return 0
            "vm_get_operator_code" -> return publishWideString("46000")
            "vm_query_operator_code" -> {
                if (a1 < 6) return -1
                memory.writeBytes(a0, "46000\u0000".toByteArray(Charsets.US_ASCII))
                return 0
            }
            "vm_sim_card_count", "vm_has_sim_card", "vm_sim_max_card_count" -> return 1
            "vm_sim_get_active_sim_card" -> return 0
            "vm_set_active_sim_card" -> return if (a0 == 0) 0 else -1
            "vm_get_sim_card_status" -> return if (a0 == 0) 1 else 0
            "vm_get_battery_level" -> return 50
            "vm_sms_get_sc_address_syn" -> {
                val cap = a1 / 2
                if (a0 != 0 && cap > 1) {
                    writeUcs2(a0, "+8613800000000", cap)
                    return 0
                }
                return -1
            }
            "vm_sms_set_interrupt_event_handler_forpay" -> return 0
            "vm_is_support_keyborad", "vm_is_support_keyboard" -> return 1
            "vm_is_support_wifi", "vm_is_wifi_connected", "vm_is_finger_touch_version",
            "vm_is_support_pen_touch" -> return 0
            "vm_get_keypad_type" -> return 0
            "vm_pmng_get_current_handle" -> return 1
            "vm_pmng_state", "vm_destroy_service" -> return 0
            "vm_switch_power_saving_mode" -> return 0
            "vm_kbd_set_mode" -> return 1
            "vm_pen_configure_sampling_period" -> return 0
            "vm_get_vm_tag" -> return 0
            "vm_get_mre_version", "vm_get_version" -> return 0x00030000
            "vm_appmgr_is_installed" -> return 0
            "vm_appmgr_get_installed_list" -> {
                if (a2 != 0) memory.write32(a2, 0)
                return 0
            }
            "vm_create_service" -> {
                logOnce("service", "vm_create_service(${a0.toString(16)}, ${a1.toString(16)}) tidak tersedia")
                return -1
            }
            "vm_create_sensor_instance", "vm_set_sensor_numeric_option",
            "vm_srv_sensor_start_listen", "vm_register_sensor_notify", "vm_start_sensor" -> return 0
            "vm_vibrator_once" -> {
                try {
                    @Suppress("DEPRECATION")
                    val vib = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                    vib?.vibrate(ul(a0).coerceIn(0, 5000))
                } catch (e: Exception) {
                    // no permission / no vibrator: silently succeed like the firmware stub
                }
                return 0
            }
        }

        // ---- network (offline stubs with the firmware's failure answers) ----
        when (name) {
            "vm_is_support_wifi" -> return 1
            "vm_wifi_is_connected" -> return 1
            "vm_tcp_connect", "vm_tcp_connect_nb" -> {
                return tcpConnect(readAnsi(a0, 256), a1, a3)
            }
            "vm_tcp_close" -> {
                val st = synchronized(tcpStates) { tcpStates.remove(a0) }
                if (st != null) {
                    st.closed = true
                    try { st.socket.close() } catch (e: Exception) { /* ignore */ }
                }
                return 0
            }
            "vm_tcp_read" -> return tcpRead(a0, a1, a2)
            "vm_tcp_write" -> {
                val st = synchronized(tcpStates) { tcpStates[a0] } ?: return -1
                return try {
                    val data = memory.readBytes(a1, maxOf(a2, 0))
                    val out = st.socket.getOutputStream()
                    out.write(data)
                    out.flush()
                    a2
                } catch (e: Exception) {
                    -1
                }
            }
            "vm_udp_create" -> return udpCreate(a0, a2)
            "vm_udp_sendto" -> return udpSendto(a0, a1, a2, a3)
            "vm_udp_recvfrom" -> return udpRecvfrom(a0, a1, a2, a3)
            "vm_udp_close" -> {
                udpSockets.remove(a0)?.let {
                    try { it.close() } catch (e: Exception) { /* ignore */ }
                }
                udpCallbacks.remove(a0)
                synchronized(udpPacketsLock) { udpPackets.remove(a0) }
                return 0
            }
            "vm_soc_get_host_by_name" -> {
                // (apn, host, result, callback) — MREmu resolves directly for
                // IP literals and async otherwise; resolve synchronously here
                // and fill vm_soc_dns_result {address[5], num, error_cause}.
                if (a1 == 0 || a2 == 0) return -10
                val host = readAnsi(a1, 256)
                try {
                    val v4 = InetAddress.getAllByName(host).filterIsInstance<Inet4Address>()
                    val num = minOf(5, v4.size)
                    var i = 0
                    while (i < num) {
                        memory.writeBytes(a2 + i * 4, v4[i].address)
                        i++
                    }
                    memory.write32(a2 + 20, num)
                    memory.write32(a2 + 24, 0)
                    return 0
                } catch (e: Exception) {
                    memory.write32(a2 + 20, 0)
                    memory.write32(a2 + 24, -1)
                    return -1
                }
            }
            "vm_http_free_handle", "vm_cancel_all_http_sessions", "vm_cancel_asyn_http_req" -> return 0
            "vm_https_register_wps_cntxt_and_callback" -> return if (a1 != 0) 0 else -1
            "vm_https_send_set_channel_req" -> return 0
            "vm_asyn_http_req",
            "vm_get_default_apn_info", "vm_open_wap_url", "vm_get_host_by_name" -> return -1
            "vm_storage_open", "vm_sm_load", "vm_daemon_create_service" -> return -1
        }

        // ---- audio ----
        when (name) {
            "vm_set_volume" -> {
                // Titles use both conventions: a 0..100 percentage and the
                // codec 0..6 level scale. Values <= 6 are the level scale;
                // treating them as percents left games virtually silent.
                val v = ul(a0)
                volume = if (v <= 6L) (v * 100L / 6L).toInt() else minOf(v, 100L).toInt()
                applyAudioGain()
                return 0
            }
            "vm_get_volume" -> return volume
            "vm_audio_set_volume_type" -> {
                bgVolume = minOf(ul(a1), 100L).toInt()
                applyAudioGain()
                return 0
            }
            "vm_audio_set_bg_play_volume" -> {
                bgVolume = minOf(ul(a0), 100L).toInt()
                applyAudioGain()
                return 0
            }
            "vm_audio_suspend_bg_play", "vm_audio_pause_bg_play" -> {
                pauseAudio()
                return 0
            }
            "vm_audio_resume_bg_play" -> {
                resumeAudio()
                return 0
            }
            "vm_audio_stop_bg_play", "vm_audio_stop" -> {
                stopAudio()
                return 0
            }
            "vm_audio_mixed_open" -> { mixedOpen = true; return 0 }
            "vm_audio_mixed_close" -> { mixedOpen = false; stopAudio(); return 0 }
            "vm_audio_mixed_stop" -> { stopAudio(); return 0 }
            "vm_audio_mixed_play" -> return mixedPlay(a0, a1)
            "vm_audio_mixed_pause" -> { pauseAudio(); return 0 }
            "vm_audio_mixed_resume" -> { resumeAudio(); return 0 }
            "vm_audio_mixed_close_all" -> { mixedOpen = false; stopAudio(); return 0 }
            "vm_audio_mixed_get_time" -> { writeAudioElapsed(a1, a0); return 0 }
            "vm_audio_mixed_set_start_time", "vm_audio_mixed_set_speedup_mode", "vm_midi_set_type" -> return 0
            "vm_audio_pause" -> { pauseAudio(); return 0 }
            "vm_audio_resume" -> { resumeAudio(); return 0 }
            "vm_audio_terminate_background_play" -> { stopAudio(); return 0 }
            "vm_audio_is_app_playing" -> return if (audioIsPlaying()) 1 else 0
            "vm_audio_get_time" -> { writeAudioElapsed(a1, a0); return 0 }
            "vm_audio_play_bytes", "vm_audio_play_bytes_no_block" -> {
                val bytes = audioBytesFromArgs(a0, a1)
                return if (bytes != null && sniffAudioBytes(bytes, loop = false, bgm = false)) 0 else -1
            }
            "vm_audio_play_file", "vm_audio_play_file_ex" -> {
                val bytes = audioBytesFromPathAddr(a0) ?: audioBytesFromPathAddr(a1)
                return if (bytes != null && sniffAudioBytes(bytes, loop = false, bgm = false)) 0 else -1
            }
            "vm_audio_play_beep" -> return if (playBeep()) 0 else -1
            "vm_audio_bytes_duration" -> {
                val bytes = audioBytesFromArgs(a0, a1)
                val ms = if (bytes != null) audioDurationMs(bytes) else 0
                if (isGuestPtr(a2)) memory.write32(a2, ms)
                return ms
            }
            "vm_midi_play_by_bytes", "vm_midi_play_by_bytes_ex" -> return midiPlayByBytes(a0, a1)
            "vm_midi_play", "vm_midi_play_ex" -> return midiPlayByResource(a0)
            "vm_midi_stop", "vm_midi_stop_all" -> {
                stopAudioTrackOnly()
                return 0
            }
            "vm_bitstream_audio_open_pcm" -> {
                if (a0 == 0) return -1
                var codec = 0
                var stereo = 0
                var bits = 16
                var freqEnum = 6
                if (a1 != 0 && a2 != 0) {
                    // Native (SW): scalar args.
                    codec = a1
                    freqEnum = a2
                    stereo = if (s0 != 0) 1 else 0
                    bits = s1
                } else if (a1 != 0) {
                    // Non-native packed struct.
                    codec = memory.read8(a1)
                    stereo = memory.read32(a1 + 4)
                    bits = memory.read8(a1 + 8)
                    freqEnum = memory.read8(a1 + 9)
                }
                val freq = bitstreamFreq(freqEnum)
                if (codec != 0 || bits != 16 || freq <= 0) return -1
                val bs = Bitstream(a0, a1 != 0 && a2 != 0)
                bs.rate = freq
                bs.channels = if (stereo != 0) 2 else 1
                bs.bits = bits
                val id: Int
                synchronized(bitstreamLock) {
                    id = nextBitstreamId++
                    bitstreams[id] = bs
                }
                ensureBitstreamThread()
                return id
            }
            "vm_bitstream_audio_start" -> {
                val bs = bitstreams[a0] ?: return -1
                bs.finished = false
                return 0
            }
            "vm_bitstream_audio_pause" -> {
                val bs = bitstreams[a0] ?: return -1
                bs.finished = true
                return 0
            }
            "vm_bitstream_audio_stop" -> {
                val bs = bitstreams[a0] ?: return -1
                bs.finished = true
                bs.dataSizeSamples = 0
                return 0
            }
            "vm_bitstream_audio_close" -> {
                synchronized(bitstreamLock) { bitstreams.remove(a0) }
                return 0
            }
            "vm_bitstream_audio_set_volume" -> {
                bitstreamVolume6 = a1.coerceIn(0, 6)
                return 0
            }
            "vm_bitstream_audio_get_volume" -> return bitstreamVolume6
            "vm_bitstream_audio_put_data" -> {
                val bs = bitstreams[a0] ?: return -1
                bitstreamPutData(bs, a1, a2)
                return 0
            }
            "vm_bitstream_audio_get_buffer_status" -> {
                val bs = bitstreams[a0] ?: return -1
                if (a1 != 0) {
                    memory.write32(a1, bs.buffer.size)
                    memory.write32(a1 + 4, bitstreamFreeSamples(bs))
                }
                return 0
            }
            "vm_bitstream_audio_get_play_time" -> {
                val bs = bitstreams[a0] ?: return -1
                return if (bs.channels > 0) (bs.buffer.size - bs.dataSizeSamples) * 1000 / bs.rate else 0
            }
            "vm_bitstream_audio_set_play_time" -> return -1
            "vm_midi_pause" -> {
                midiPaused = true
                try { bgmTrack?.pause() } catch (e: Exception) { /* ignore */ }
                return 0
            }
            "vm_midi_resume" -> {
                midiPaused = false
                try { bgmTrack?.play() } catch (e: Exception) { /* ignore */ }
                return 0
            }
            "vm_midi_get_time" -> {
                if (a1 != 0) {
                    val elapsed = if (midiPlaying) (System.currentTimeMillis() - midiStartAtMs).toInt() else 0
                    memory.write32(a1, elapsed)
                }
                return 0
            }
            "vm_get_sys_scene", "vm_mul_lang_init", "vm_init_window_system",
            "vm_graph_initialize", "vm_graph_release_surface",
            "vm_editor_redraw_ime_screen", "vm_mul_lang_deinit",
            "vm_phb_get_used_contacts_count" -> return 0
        }

        val count = (unknownCounts[rawName] ?: 0) + 1
        unknownCounts[rawName] = count
        if (count == 1) {
            log("vm_* belum didukung: $rawName(${a0}, ${a1}, ${a2}, ${a3}) -> 0")
        }
        return 0
    }

    private fun compareNarrow(a: Int, b: Int, limit: Int): Int {
        var i = 0
        while (i < limit) {
            val ca = memory.read8(a + i)
            val cb = memory.read8(b + i)
            if (ca != cb) return ca - cb
            if (ca == 0) return 0
            i++
        }
        return 0
    }

    private fun fileOpen(pathAddr: Int, mode: Int): Int {
        val path = readGuestPath(pathAddr)
        val key = normalizeKey(path)
        if (vfsResolveKey(key) == null && key.endsWith(".res")) {
            val archiveName = normalizeKey(execFilenameStr + ".res")
            if (key == archiveName) {
                resourcesDir.standaloneArchive(resourceBytes)?.let { vfsFiles[key] = it }
            }
        }
        val exists = vfsResolveKey(key) != null
        if (!exists && (mode and 1) != 0) {
            return -1 // read-only open of a missing file fails
        }
        if (!exists) {
            vfsFiles[key] = ByteArray(0)
        }
        val actualKey = vfsResolveKey(key) ?: return -1
        val id = nextHandle++
        openFiles[id] = OpenFile(actualKey, 0)
        return id
    }

    private fun fileRead(handle: Int, buf: Int, lenIn: Int, nreadOut: Int): Int {
        val f = openFiles[handle] ?: return -1
        val data = vfsFiles[f.key] ?: return -1
        if (f.pos > data.size) {
            if (nreadOut != 0) memory.write32(nreadOut, 0)
            return 0
        }
        val want = minOf(ul(lenIn), (data.size - f.pos).toLong())
        if (want > 0 && buf != 0) {
            memory.writeBytes(buf, data.copyOfRange(f.pos, f.pos + want.toInt()))
        }
        if (nreadOut != 0) memory.write32(nreadOut, want.toInt())
        f.pos += want.toInt()
        return want.toInt()
    }

    private fun fileWrite(handle: Int, buf: Int, lenIn: Int, writtenOut: Int): Int {
        val f = openFiles[handle] ?: return -1
        val len = minOf(ul(lenIn), MAX_COPY.toLong()).toInt()
        if (len < 0) return -1
        val bytes = if (len > 0 && buf != 0) memory.readBytes(buf, len) else ByteArray(0)
        val cur = vfsFiles[f.key] ?: ByteArray(0)
        val needed = f.pos + bytes.size
        val next = if (needed > cur.size) ByteArray(needed) else cur.copyOf()
        if (bytes.isNotEmpty()) {
            System.arraycopy(bytes, 0, next, f.pos, bytes.size)
        }
        vfsFiles[f.key] = next
        persistKey(f.key)
        f.pos += bytes.size
        if (writtenOut != 0) memory.write32(writtenOut, bytes.size)
        return bytes.size
    }

    private fun chsetConvert(from: Int, to: Int, src: Int, dst: Int, dstSize: Int): Int {
        if (dst == 0 || dstSize <= 0) return -1
        val text = decodeChset(from, src) ?: return -1
        return encodeChset(to, dst, dstSize, text)
    }

    private fun decodeChset(id: Int, src: Int): String? {
        return when (id) {
            25 -> decodeGb(readGuestBytes(src, 4096)) // GB2312 -> via GB18030 superset
            37 -> String(readGuestBytes(src, 4096), Charsets.UTF_8)
            38 -> readWide(src, 4096)
            else -> null
        }
    }

    private fun encodeChset(id: Int, dst: Int, dstSize: Int, text: String): Int {
        return when (id) {
            38 -> {
                val written = writeUcs2(dst, text, dstSize / 2)
                if (written == 0 && text.isNotEmpty()) -1 else 0
            }
            37 -> {
                val bytes = text.toByteArray(Charsets.UTF_8)
                val room = (dstSize - 1).coerceAtLeast(0)
                val n = minOf(bytes.size, room)
                memory.writeBytes(dst, bytes.copyOf(n))
                memory.write8(dst + n, 0)
                0
            }
            25 -> {
                val bytes = encodeGb(text)
                val room = (dstSize - 1).coerceAtLeast(0)
                val n = minOf(bytes.size, room)
                memory.writeBytes(dst, bytes.copyOf(n))
                memory.write8(dst + n, 0)
                0
            }
            else -> -1
        }
    }

    // ---------------- audio entry points ----------------

    private fun pauseAudio() {
        midiPaused = true
        try { bgmTrack?.pause() } catch (e: Exception) { /* ignore */ }
        try { mediaPlayer?.pause() } catch (e: Exception) { /* ignore */ }
    }

    private fun resumeAudio() {
        midiPaused = false
        try { bgmTrack?.play() } catch (e: Exception) { /* ignore */ }
        try {
            if (mediaPlayer != null && mediaPlayer?.isPlaying == false) mediaPlayer?.start()
        } catch (e: Exception) { /* ignore */ }
    }

    private fun audioIsPlaying(): Boolean {
        try {
            if (bgmTrack?.playState == AudioTrack.PLAYSTATE_PLAYING) return true
            if (sfxTrack?.playState == AudioTrack.PLAYSTATE_PLAYING) return true
        } catch (e: Exception) { /* ignore */ }
        try {
            if (mediaPlayer?.isPlaying == true) return true
        } catch (e: Exception) { /* ignore */ }
        return (midiPlaying && bgmThread?.isAlive == true) || sfxThread?.isAlive == true
    }

    /** Route audio bytes by content (RIFF WAV / SMF MIDI / compressed) to a player. */
    private fun sniffAudioBytes(bytes: ByteArray, loop: Boolean, bgm: Boolean = true): Boolean {
        if (bytes.isEmpty()) return false
        fun has(tag: String): Boolean =
            bytes.size >= tag.length && String(bytes, 0, tag.length, Charsets.US_ASCII) == tag
        return when {
            has("RIFF") -> playWavBytes(bytes, loop, bgm)
            has("MThd") -> {
                val pcm = MidiSynth.render(bytes)
                if (pcm == null) {
                    false
                } else {
                    playPcm(pcm, MidiSynth.SAMPLE_RATE, loop, bgm)
                    true
                }
            }
            else -> playMediaBytes(bytes, loop)
        }
    }

    /** Resolve the (data, length) argument pair used by the audio APIs, in either order. */
    private fun audioBytesFromArgs(a0: Int, a1: Int): ByteArray? {
        val (ptr, len) = when {
            isGuestPtr(a0) && ul(a1) <= MAX_GUEST_IMAGE_BYTES.toLong() -> Pair(a0, a1)
            isGuestPtr(a1) && ul(a0) <= MAX_GUEST_IMAGE_BYTES.toLong() -> Pair(a1, a0)
            else -> Pair(a0, a1)
        }
        if (!isGuestPtr(ptr)) return null
        var avail = guestRamAvailable(ptr)
        if (avail <= 0) return null
        val head = memory.readBytes(ptr, minOf(avail, 4))
        val isSmf = head.size >= 4 && String(head, 0, 4, Charsets.US_ASCII) == "MThd"
        // Some titles pass a bogus/short length for SMF streams; the chunk
        // walk in MidiSynth tolerates trailing bytes, so read it all.
        if (!isSmf && len > 0) avail = minOf(avail, len)
        if (avail <= 0) return null
        return memory.readBytes(ptr, avail)
    }

    /** Read an audio file named by a guest string: guest FS first, then embedded resources. */
    private fun audioBytesFromPathAddr(addr: Int): ByteArray? {
        if (addr == 0) return null
        val path = readStringGuess(addr)
        if (path.isEmpty() || path.length > 260 || path.any { it.code < 32 }) return null
        vfsRead(path)?.let { return it }
        resourcesDir.data(resourceBytes, path)?.let { return it }
        val base = path.substringAfterLast('/').substringAfterLast('\\')
        if (base != path) resourcesDir.data(resourceBytes, base)?.let { return it }
        return null
    }

    private fun playBeep(): Boolean {
        // Short 880 Hz sine; vm_audio_play_beep presets vary by title.
        val rate = 22050
        val frames = rate * 15 / 100
        val pcm = ByteArray(frames * 2)
        var i = 0
        while (i < frames) {
            val attack = (i.toDouble() / (rate * 0.005)).coerceAtMost(1.0)
            val release = ((frames - i).toDouble() / (rate * 0.02)).coerceAtMost(1.0)
            val env = minOf(attack, release).coerceIn(0.0, 1.0)
            val v = (Math.sin(2.0 * Math.PI * 880.0 * i / rate) * 0.5 * env * Short.MAX_VALUE).toInt()
            pcm[i * 2] = v.toByte()
            pcm[i * 2 + 1] = (v shr 8).toByte()
            i++
        }
        playPcm(pcm, rate, false, bgm = false)
        return true
    }

    private fun audioDurationMs(bytes: ByteArray): Int {
        if (bytes.isEmpty()) return 0
        fun has(tag: String, off: Int): Boolean =
            bytes.size >= off + tag.length && String(bytes, off, tag.length, Charsets.US_ASCII) == tag
        if (has("RIFF", 0) && has("WAVE", 8)) {
            var channels = 1
            var rate = 0
            var bits = 16
            var dataLen = 0
            var p = 12
            while (p + 8 <= bytes.size) {
                val id = String(bytes, p, 4, Charsets.US_ASCII)
                val size = (bytes[p + 4].toInt() and 0xFF) or ((bytes[p + 5].toInt() and 0xFF) shl 8) or
                    ((bytes[p + 6].toInt() and 0xFF) shl 16) or ((bytes[p + 7].toInt() and 0xFF) shl 24)
                if (size < 0) break
                if (id == "fmt " && p + 24 <= bytes.size) {
                    channels = (bytes[p + 10].toInt() and 0xFF) or ((bytes[p + 11].toInt() and 0xFF) shl 8)
                    rate = (bytes[p + 12].toInt() and 0xFF) or ((bytes[p + 13].toInt() and 0xFF) shl 8) or
                        ((bytes[p + 14].toInt() and 0xFF) shl 16) or ((bytes[p + 15].toInt() and 0xFF) shl 24)
                    bits = (bytes[p + 22].toInt() and 0xFF) or ((bytes[p + 23].toInt() and 0xFF) shl 8)
                } else if (id == "data") {
                    dataLen = minOf(size, bytes.size - (p + 8))
                    break
                }
                p += 8 + size + (size and 1)
            }
            val frameSize = maxOf(1, channels) * maxOf(1, bits / 8)
            return if (rate > 0) dataLen / frameSize * 1000 / rate else 0
        }
        if (has("MThd", 0)) {
            val pcm = MidiSynth.render(bytes) ?: return 0
            return pcm.size / 2 * 1000 / MidiSynth.SAMPLE_RATE
        }
        return try {
            val tmp = File(context.cacheDir, "bg_audio.tmp")
            tmp.writeBytes(bytes)
            val mp = MediaPlayer()
            try {
                mp.setDataSource(tmp.absolutePath)
                mp.prepare()
                maxOf(0, mp.duration)
            } finally {
                try { mp.release() } catch (e: Exception) { /* ignore */ }
            }
        } catch (e: Exception) {
            0
        }
    }

    private fun audioElapsedMs(): Int =
        if (midiPlaying) (System.currentTimeMillis() - midiStartAtMs).toInt() else 0

    private fun writeAudioElapsed(vararg ptrs: Int) {
        for (p in ptrs) {
            if (isGuestPtr(p)) {
                memory.write32(p, audioElapsedMs())
                return
            }
        }
    }

    private fun midiPlayByBytes(a0: Int, a1: Int): Int {
        midiIdCounter++
        val id = midiIdCounter
        val data = audioBytesFromArgs(a0, a1)
        if (data == null || data.isEmpty()) {
            logOnce("midi-ptr", "vm_midi_play_by_bytes: pointer data tidak valid (0x${a0.toString(16)})")
            return id
        }
        // Titles hand this API SMF MIDI, but also MP3/AMR/WAV payloads;
        // route by content instead of assuming SMF.
        if (sniffAudioBytes(data, loop = false)) {
            midiPlaying = true
            midiStartAtMs = System.currentTimeMillis()
        } else {
            logOnce("midi-decode", "vm_midi_play_by_bytes: stream audio tidak dapat dimainkan (${data.size} byte)")
        }
        return id
    }

    private fun mixedPlay(a0: Int, a1: Int): Int {
        // SDK layouts seen in titles: (path), (type, path), (data, length).
        // Mixed (background) playback loops until the app stops it.
        val bytes = audioBytesFromPathAddr(a0)
            ?: audioBytesFromPathAddr(a1)
            ?: audioBytesFromArgs(a0, a1)
        if (bytes == null || bytes.isEmpty()) {
            logOnce("mixed-play", "vm_audio_mixed_play: sumber audio tidak ditemukan")
            return -1
        }
        mixedOpen = true
        return if (sniffAudioBytes(bytes, loop = true)) 0 else -1
    }

    private fun midiPlayByResource(a0: Int): Int {
        midiIdCounter++
        val id = midiIdCounter
        // (1) a0 may be a guest path to a music file.
        val byPath = audioBytesFromPathAddr(a0)
        if (byPath != null && sniffAudioBytes(byPath, loop = false)) {
            midiPlaying = true
            midiStartAtMs = System.currentTimeMillis()
            return id
        }
        // (2) a0 may be a numeric resource id resolved through the app's
        // registered resource provider (same protocol as legacy blits).
        if (resProvider != 0 && a0 in 0..1_000_000) {
            try {
                val (ptr, len) = legacyImageResource(a0)
                if (isGuestPtr(ptr) && len > 0) {
                    val avail = minOf(guestRamAvailable(ptr), len)
                    if (avail > 0 && sniffAudioBytes(memory.readBytes(ptr, avail), loop = false)) {
                        midiPlaying = true
                        midiStartAtMs = System.currentTimeMillis()
                        return id
                    }
                }
            } catch (e: Exception) {
                // provider disagrees; fall through to embedded resources
            }
        }
        // (3) embedded .vm_res directory: index or numeric name.
        val byIndex = resourcesDir.entries.getOrNull(a0)?.let { e ->
            val end = e.offset.toLong() + e.size.toLong()
            if (e.offset >= 0 && end <= resourceBytes.size) {
                resourceBytes.copyOfRange(e.offset, end.toInt())
            } else {
                null
            }
        }
        val bytes = byIndex ?: resourcesDir.data(resourceBytes, a0.toString())
        if (bytes != null && sniffAudioBytes(bytes, loop = false)) {
            midiPlaying = true
            midiStartAtMs = System.currentTimeMillis()
        }
        return id
    }

    // ---------------- sprintf ----------------

    private fun formatString(fmt: String, argSource: (Int) -> Int): String {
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
        return sb.toString()
    }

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

        var out = formatString(fmt, argSource)
        if (limit > 0 && out.length >= limit) out = out.substring(0, limit - 1)
        writeStringGuess(dst, out, wide)
        return out.length
    }

    private fun doVsprintf(dst: Int, fmtAddr: Int, vaList: Int): Int {
        if (dst == 0 || fmtAddr == 0) return 0
        val fmt = readAnsi(fmtAddr, 1024)
        val deref = if (vaList != 0) memory.read32(vaList) else 0
        val base = if (vaList != 0 && deref in 0x1000..0x7FFFFFFF.toInt() && deref != vaList) deref else vaList
        val out = formatString(fmt) { idx -> memory.read32(base + idx * 4) }
        memory.writeBytes(dst, out.toByteArray(Charsets.UTF_8))
        memory.write8(dst + out.length, 0)
        return out.length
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
        var y = 0
        while (y < screenH) {
            val r = 22 + y / 8
            val g = 60 + y / 10
            val b = 110 + y / 12
            val rowColor = 0xFF000000.toInt() or (r.coerceIn(0, 255) shl 16) or
                (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
            var x = 0
            val rowBase = y * screenW
            while (x < screenW) {
                pixels[rowBase + x] = rowColor
                x++
            }
            y++
        }
        fillRectPixels(demoX, demoY, 28, 28, 0xF59E0B)
        fillRectPixels(demoX + 6, demoY + 6, 16, 16, 0x0F766E)
        val ok = pressedKeys.contains(KEY_OK)
        drawTextDirect("HALAH VXP DEMO", 16, 14, 0xFFFFFF)
        drawTextDirect("Geser: D-Pad", 16, 34, 0xA5F3FC)
        drawTextDirect(if (ok) "OK ditekan!" else "Tekan OK di keypad", 16, screenH - 28, 0xFDE68A)
        presentPixels()
    }

    private fun fillRectPixels(x: Int, y: Int, w: Int, h: Int, color565: Int) {
        val argb = argbFrom565(color565)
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
