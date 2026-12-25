package com.halah.vxpemu.core

/**
 * ARMv5TE/Thumb CPU facade over the native C engine
 * (app/src/main/cpp/halah_engine.c).
 *
 * Guest execution (the interpreter loop that used to run in Kotlin) now runs
 * in native code. This class keeps the same fields and methods as the old
 * Kotlin interpreter: [r], [thumb], flags, [halted]/[haltReason],
 * [instructions], [unsupported], [reset], [runSlice] and [pc], with identical
 * semantics (PC pipeline convention, interworking writes, halt strings).
 *
 * State sync: the native side pushes/pulls these fields around every slice
 * and every API trap (see halah_jni.c), so host code (MreMachine's vm_*
 * dispatch) keeps reading/writing plain fields — including setting
 * `halted = true` with `haltReason = "exit"` — exactly as before.
 *
 * Addresses in [API_BASE, API_BASE+0x10000) are not real memory: fetching
 * there traps into the host (MreMachine) which provides the vm_* services.
 * Fetching IDLE_ADDR means the guest entry point / a guest callback returned
 * to the firmware. Both constants mirror the reference VxpEmu machine ABI
 * (API_BASE 0xF0000000, IDLE 0xFFFF0000) because the guest sees them in the
 * boot block, R0 and the resolver slot.
 */
class ArmCpu(
    private val memory: GuestMemory,
    private val onApiTrap: (slot: Int) -> Unit,
    private val onLog: (String) -> Unit
) {
    val r = IntArray(16)
    var thumb = false
    var flagN = false
    var flagZ = false
    var flagC = false
    var flagV = false

    var halted = false
    var haltReason = ""
    var instructions = 0L
        private set
    var unsupported = 0
        private set

    /** Engine unsupported-counter value at the last [reset]; the public
     * [unsupported] count is relative to this, matching the old Kotlin reset. */
    private var unsupportedBase = 0L

    /** Engine unsupported-counter value seen at the previous slice, used to
     * emit the first-seen-kind log line after each slice. */
    private var lastUnsupTotal = 0L

    private val loggedUnsupported = HashSet<Int>()

    init {
        nativeRegisterTrap(memory.handle)
    }

    fun reset() {
        nativeCpuReset(memory.handle)
        r.fill(0)
        thumb = false
        flagN = false; flagZ = false; flagC = false; flagV = false
        halted = false
        haltReason = ""
        unsupported = 0
        val total = nativeUnsupInfo(memory.handle)[2]
        unsupportedBase = total
        lastUnsupTotal = total
    }

    fun runSlice(maxInstructions: Int): Int {
        val n = nativeRunSlice(memory.handle, maxInstructions)
        pullUnsupportedLog()
        return n
    }

    fun pc(): Int = r[15]

    /**
     * Called from the native trap trampoline with the facade fields already
     * synced to the trapping instruction. Runs the host vm_* dispatcher,
     * whose register/flag/halt writes are then synced back to the engine.
     */
    private fun handleApiTrap(slot: Int) {
        onApiTrap(slot)
    }

    private fun pullUnsupportedLog() {
        val info = nativeUnsupInfo(memory.handle)
        val total = info[2]
        if (total != lastUnsupTotal) {
            val kind = info[0].toInt()
            if (loggedUnsupported.add(kind)) {
                onLog("CPU: instruksi belum didukung ke-0x${kind.toString(16)} di PC 0x${info[1].toInt().toString(16)} (dilewati)")
            }
            lastUnsupTotal = total
        }
    }

    private external fun nativeRegisterTrap(handle: Long)
    private external fun nativeRunSlice(handle: Long, maxInstructions: Int): Int
    private external fun nativeCpuReset(handle: Long)

    /** [kind, pc, total] of the most recent unsupported instruction. */
    private external fun nativeUnsupInfo(handle: Long): LongArray

    companion object {
        /** Magic slot region: slot i lives at API_BASE + i*4 (vm_get_sym_entry is slot 0). */
        val API_BASE: Int = 0xF0000000.toInt()
        val API_END: Int = 0xF0010000.toInt()

        /** Firmware idle marker: fetching here means the guest returned. */
        val IDLE_ADDR: Int = 0xFFFF0000.toInt()

        /** Backwards-compatible alias for the idle marker. */
        val EXIT_ADDR: Int = IDLE_ADDR

        init {
            System.loadLibrary("halah_engine")
        }
    }
}
