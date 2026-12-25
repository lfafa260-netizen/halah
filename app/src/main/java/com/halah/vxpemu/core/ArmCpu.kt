package com.halah.vxpemu.core

/**
 * Minimal ARMv5TE user-mode interpreter (ARM + Thumb-1, plus a few common
 * Thumb-2 encodings: BL/B.W wide branches, MOVW/MOVT and modified-immediate
 * data processing). MRE packages target ARM7EJ-S / ARM9-class cores, i.e.
 * mostly Thumb-1 compiled C/C++.
 *
 * PC convention: r[15] always points at the *next* instruction while an
 * instruction executes (curPc holds the current one). Reads of R15 as an
 * operand use the architectural pipeline offsets (PC+4 in Thumb, PC+8 in ARM).
 * Writing R15 sets the target and R15 bit0 selects Thumb state again (ARM-mode
 * targets are even, Thumb return addresses set by BL are odd).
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

    private var curPc = 0
    private val loggedUnsupported = HashSet<Int>()

    fun reset() {
        r.fill(0)
        thumb = false
        flagN = false; flagZ = false; flagC = false; flagV = false
        halted = false
        haltReason = ""
        unsupported = 0
    }

    fun runSlice(maxInstructions: Int): Int {
        var n = 0
        while (n < maxInstructions && !halted) {
            step()
            n++
        }
        return n
    }

    fun pc(): Int = r[15]

    private fun noteUnsupported(kind: Int, pc: Int) {
        unsupported++
        if (loggedUnsupported.add(kind)) {
            onLog("CPU: instruksi belum didukung ke-0x${kind.toString(16)} di PC 0x${pc.toString(16)} (dilewati)")
        }
    }

    private fun step() {
        instructions++
        val pc = r[15] and 0xFFFFFFFE.toInt()
        curPc = pc
        if (pc in IDLE_ADDR until IDLE_ADDR + 0x1000) {
            halted = true
            haltReason = "guest returned"
            return
        }
        if (pc in API_BASE until API_END) {
            onApiTrap(pc - API_BASE)
            return
        }
        if (pc == 0) {
            halted = true
            haltReason = "PC=0 (crash)"
            return
        }
        if (thumb) {
            val ins = memory.read16(pc)
            val is32 = (ins and 0xF800) == 0xE800 || (ins and 0xF800) == 0xF000 || (ins and 0xF800) == 0xF800
            if (is32) {
                val ins2 = memory.read16(pc + 2)
                r[15] = pc + 4
                execThumb2(ins, ins2)
            } else {
                r[15] = pc + 2
                execThumb(ins)
            }
        } else {
            r[15] = pc + 4
            execArm(memory.read32(pc))
        }
    }

    // ---------- register / flag helpers ----------

    private fun regRead(n: Int): Int {
        if (n == 15) return if (thumb) curPc + 4 else curPc + 8
        return r[n]
    }

    private fun regWrite(n: Int, value: Int) {
        if (n == 15) {
            // Interworking write (BX/BLX/loads/POP): bit 0 selects the
            // instruction set; in ARM state the low two bits do not exist.
            thumb = (value and 1) == 1
            r[15] = if (thumb) value and 0xFFFFFFFE.toInt() else value and 0xFFFFFFFC.toInt()
        } else {
            r[n] = value
        }
    }

    /** Direct relative branch: target is an instruction address, Thumb state is preserved. */
    private fun branchDirect(target: Int) {
        r[15] = if (thumb) target and 0xFFFFFFFE.toInt() else target and 0xFFFFFFFC.toInt()
    }

    private fun setNZ(v: Int) {
        flagN = v < 0
        flagZ = v == 0
    }

    /** Returns result; when [flags] set, updates C (no borrow) and V. */
    private fun addOp(a: Int, b: Int, carryIn: Int, flags: Boolean): Int {
        val ua = a.toLong() and 0xFFFFFFFFL
        val ub = b.toLong() and 0xFFFFFFFFL
        val resU = ua + ub + carryIn
        val res = resU.toInt()
        if (flags) {
            setNZ(res)
            flagC = resU > 0xFFFFFFFFL
            flagV = ((a xor res) and (b xor res)) < 0
        }
        return res
    }

    private fun subOp(a: Int, b: Int, borrowIn: Int, flags: Boolean): Int {
        val ua = a.toLong() and 0xFFFFFFFFL
        val ub = b.toLong() and 0xFFFFFFFFL
        val resU = ua - ub - borrowIn
        val res = resU.toInt()
        if (flags) {
            setNZ(res)
            flagC = resU >= 0 // no borrow
            flagV = ((a xor b) and (a xor res)) < 0
        }
        return res
    }

    // Shift results are packed into a Long (value in bits 0..31, carry in
    // bit 32) instead of allocating a small object per instruction — the
    // interpreter executes tens of millions of shifts per second of gameplay.
    private fun packShift(value: Int, carry: Boolean): Long =
        (value.toLong() and 0xFFFFFFFFL) or (if (carry) 1L shl 32 else 0L)

    private fun shiftImm(value: Int, type: Int, amount: Int): Long {
        if (amount == 0) {
            return when (type) {
                3 -> packShift(regReadCarryRrx(value), flagC) // RRX handled by caller flag
                else -> packShift(value, flagC)
            }
        }
        return when (type) {
            0 -> packShift(value shl amount, if (amount >= 32) false else ((value ushr (32 - amount)) and 1) == 1)
            1 -> packShift(value ushr amount, if (amount >= 32) value < 0 else ((value ushr (amount - 1)) and 1) == 1)
            2 -> packShift(value shr amount, if (amount >= 32) value < 0 else ((value ushr (amount - 1)) and 1) == 1)
            else -> { // ROR
                val a = amount and 31
                if (a == 0) packShift(value, value < 0)
                else packShift((value ushr a) or (value shl (32 - a)), ((value ushr (a - 1)) and 1) == 1)
            }
        }
    }

    private fun regReadCarryRrx(value: Int): Int = (flagC.toInt() shl 31) or (value ushr 1)

    private fun rrx(value: Int): Long =
        packShift((flagC.toInt() shl 31) or (value ushr 1), (value and 1) == 1)

    private fun shiftReg(value: Int, type: Int, amountRaw: Int): Long {
        val amount = amountRaw and 0xFF
        if (amount == 0) return packShift(value, flagC)
        return when (type) {
            0 -> if (amount >= 32) packShift(0, false) else packShift(value shl amount, ((value ushr (32 - amount)) and 1) == 1)
            1 -> if (amount >= 32) packShift(0, value < 0) else packShift(value ushr amount, ((value ushr (amount - 1)) and 1) == 1)
            2 -> if (amount >= 32) packShift(if (value < 0) -1 else 0, value < 0) else packShift(value shr amount, ((value ushr (amount - 1)) and 1) == 1)
            else -> {
                val a = amount and 31
                if (a == 0) packShift(value, value < 0)
                else packShift((value ushr a) or (value shl (32 - a)), ((value ushr (a - 1)) and 1) == 1)
            }
        }
    }

    private fun Boolean.toInt(): Int = if (this) 1 else 0

    private fun loadByteSigned(addr: Int): Int = memory.read8(addr).toByte().toInt()
    private fun loadHalfSigned(addr: Int): Int = memory.read16(addr).toShort().toInt()

    // ---------- Thumb-1 ----------

    private fun execThumb(ins: Int) {
        val top = ins ushr 13
        when {
            top == 0 && ((ins ushr 11) and 3) != 3 -> { // 000xx shift by imm / MOVS
                val op = (ins ushr 11) and 3
                val imm = (ins ushr 6) and 0x1F
                val rm = (ins ushr 3) and 7
                val rd = ins and 7
                val v = regRead(rm)
                val res = shiftImm(v, op, imm)
                val resValue = res.toInt()
                r[rd] = resValue
                setNZ(resValue)
                flagC = (res ushr 32) != 0L
            }
            top == 0 -> { // 00011 add/subtract
                val isImm = (ins ushr 10) and 1 == 1
                val sub = (ins ushr 9) and 1 == 1
                val rn = (ins ushr 6) and 7
                val rm = (ins ushr 3) and 7
                val rd = ins and 7
                val operand2 = if (isImm) rn else regRead(rn)
                val operand1 = regRead(rm)
                val res = if (sub) subOp(operand1, operand2, 0, true) else addOp(operand1, operand2, 0, true)
                r[rd] = res
            }
            top == 1 -> { // 001xx immediate mov/cmp/add/sub (Rd = Rn)
                val op = (ins ushr 11) and 3
                val rdn = (ins ushr 8) and 7
                val imm = ins and 0xFF
                when (op) {
                    0 -> { r[rdn] = imm; setNZ(imm); flagC = false }
                    1 -> { setNZ(subOp(regRead(rdn), imm, 0, true)) ; flagC = flagC }
                    2 -> r[rdn] = addOp(regRead(rdn), imm, 0, true)
                    else -> r[rdn] = subOp(regRead(rdn), imm, 0, true)
                }
                if (op == 1) {
                    // CMP already set flags via subOp
                }
            }
            (ins and 0xFC00) == 0x4000 -> execThumbDataProc(ins)
            (ins and 0xFF00) == 0x4700 -> { // BX / BLX register
                val rm = (ins ushr 3) and 0xF
                val target = regRead(rm)
                if ((ins ushr 7) and 1 == 1) r[14] = r[15] // BLX: LR = next PC (even)
                regWrite(15, target)
            }
            (ins and 0xFC00) == 0x4400 -> execThumbHighReg(ins)
            (ins and 0xF800) == 0x4800 -> { // LDR literal
                val rt = (ins ushr 8) and 7
                val addr = ((curPc + 4) and 0xFFFFFFFC.toInt()) + ((ins and 0xFF) shl 2)
                r[rt] = memory.read32(addr)
            }
            (ins and 0xF000) == 0x5000 -> execThumbLoadStoreReg(ins)
            (ins and 0xE000) == 0x6000 -> execThumbLoadStoreImm(ins, half = false)
            (ins and 0xF000) == 0x8000 -> execThumbLoadStoreImm(ins, half = true)
            (ins and 0xF000) == 0x9000 -> { // SP-relative LDR/STR
                val load = (ins ushr 11) and 1 == 1
                val rt = (ins ushr 8) and 7
                val addr = regRead(13) + ((ins and 0xFF) shl 2)
                if (load) r[rt] = memory.read32(addr) else memory.write32(addr, regRead(rt))
            }
            (ins and 0xF000) == 0xA000 -> { // ADR / ADD Rd, SP
                val rd = (ins ushr 8) and 7
                val imm = (ins and 0xFF) shl 2
                val base = if ((ins ushr 11) and 1 == 0) (curPc + 4) and 0xFFFFFFFC.toInt() else regRead(13)
                r[rd] = base + imm
            }
            (ins and 0xF000) == 0xB000 -> execThumbMisc(ins)
            (ins and 0xF000) == 0xC000 -> execThumbBlock(ins)
            (ins and 0xF000) == 0xD000 -> { // conditional branch / SVC
                val cond = (ins ushr 8) and 0xF
                if (cond == 15) {
                    halted = true
                    haltReason = "SVC ${ins and 0xFF} di PC 0x${curPc.toString(16)}"
                } else if (cond != 14 && condMet(cond)) {
                    var off = ins and 0xFF
                    if (off and 0x80 != 0) off -= 0x100
                    branchDirect(curPc + 4 + (off shl 1))
                }
            }
            top == 7 -> { // 11100 unconditional branch (11101+ handled as Thumb-2 in step())
                var off = ins and 0x7FF
                if (off and 0x400 != 0) off -= 0x800
                branchDirect(curPc + 4 + (off shl 1))
            }
            else -> noteUnsupported(ins, curPc)
        }
    }

    private fun execThumbDataProc(ins: Int) {
        val op = (ins ushr 6) and 0xF
        val rm = (ins ushr 3) and 7
        val rd = ins and 7
        val a = regRead(rd)
        val b = regRead(rm)
        when (op) {
            0 -> { val v = a and b; r[rd] = v; setNZ(v) }
            1 -> { val v = a xor b; r[rd] = v; setNZ(v) }
            2 -> { val s = shiftReg(a, 0, b); val sv = s.toInt(); r[rd] = sv; setNZ(sv); flagC = (s ushr 32) != 0L }
            3 -> { val s = shiftReg(a, 1, b); val sv = s.toInt(); r[rd] = sv; setNZ(sv); flagC = (s ushr 32) != 0L }
            4 -> { val s = shiftReg(a, 2, b); val sv = s.toInt(); r[rd] = sv; setNZ(sv); flagC = (s ushr 32) != 0L }
            5 -> r[rd] = addOp(a, b, flagC.toInt(), true)
            6 -> r[rd] = subOp(a, b, if (flagC) 0 else 1, true)
            7 -> { val s = shiftReg(a, 3, b); val sv = s.toInt(); r[rd] = sv; setNZ(sv); flagC = (s ushr 32) != 0L }
            8 -> setNZ(a and b) // TST
            9 -> { val v = subOp(0, b, 0, false); r[rd] = v; setNZ(v); flagC = b == 0 }
            10 -> subOp(a, b, 0, true) // CMP
            11 -> addOp(a, b, 0, true) // CMN
            12 -> { val v = a or b; r[rd] = v; setNZ(v) }
            13 -> { val v = a * b; r[rd] = v; setNZ(v) }
            14 -> { val v = a and b.inv(); r[rd] = v; setNZ(v) }
            else -> { val v = b.inv(); r[rd] = v; setNZ(v) }
        }
    }

    private fun execThumbHighReg(ins: Int) {
        val op = (ins ushr 8) and 3
        val h1 = (ins ushr 7) and 1
        val h2 = (ins ushr 6) and 1
        val rm = ((ins ushr 3) and 7) or (h2 shl 3)
        val rdLow = ins and 7
        val rd = rdLow or (h1 shl 3)
        when (op) {
            0 -> { // ADD (also to PC/SP); ADD to PC is a direct in-mode branch (jump tables)
                val v = regRead(rd) + regRead(rm)
                if (rd == 15) branchDirect(v) else r[rd] = v
            }
            1 -> { // CMP
                if (rd == 15 || rm == 15) noteUnsupported(ins, curPc) else subOp(regRead(rd), regRead(rm), 0, true)
            }
            2 -> { // MOV
                val v = regRead(rm)
                if (rd == 15) regWrite(15, v) else r[rd] = v
            }
            else -> noteUnsupported(ins, curPc)
        }
    }

    private fun execThumbLoadStoreReg(ins: Int) {
        val op = (ins ushr 9) and 7
        val rm = (ins ushr 6) and 7
        val rn = (ins ushr 3) and 7
        val rd = ins and 7
        val addr = regRead(rn) + regRead(rm)
        when (op) {
            0 -> memory.write32(addr, regRead(rd))
            1 -> memory.write16(addr, regRead(rd))
            2 -> memory.write8(addr, regRead(rd))
            3 -> r[rd] = loadByteSigned(addr)
            4 -> r[rd] = memory.read32(addr)
            5 -> r[rd] = memory.read16(addr)
            6 -> r[rd] = memory.read8(addr)
            else -> r[rd] = loadHalfSigned(addr)
        }
    }

    private fun execThumbLoadStoreImm(ins: Int, half: Boolean) {
        val load = (ins ushr 11) and 1 == 1
        val rn = (ins ushr 3) and 7
        val rd = ins and 7
        if (half) {
            val addr = regRead(rn) + (((ins ushr 6) and 0x1F) shl 1)
            if (load) r[rd] = memory.read16(addr) else memory.write16(addr, regRead(rd))
        } else {
            val byte = (ins ushr 12) and 1 == 1
            val imm = (ins ushr 6) and 0x1F
            val addr = regRead(rn) + if (byte) imm else (imm shl 2)
            if (load) {
                r[rd] = if (byte) memory.read8(addr) else memory.read32(addr)
            } else {
                if (byte) memory.write8(addr, regRead(rd)) else memory.write32(addr, regRead(rd))
            }
        }
    }

    private fun execThumbMisc(ins: Int) {
        when {
            (ins and 0xFE00) == 0xB000 -> { // ADD/SUB SP, imm7*4
                val imm = (ins and 0x7F) shl 2
                r[13] = if ((ins ushr 7) and 1 == 1) r[13] - imm else r[13] + imm
            }
            (ins and 0xFE00) == 0xB400 -> { // PUSH (bit8 = LR)
                var list = ins and 0xFF
                if ((ins ushr 8) and 1 == 1) list = list or (1 shl 14)
                var addr = r[13]
                var i = 0
                while (i < 16) {
                    if ((list ushr i) and 1 == 1) {
                        addr -= 4
                        memory.write32(addr, r[i])
                        if (i == 15) regWrite(15, r[i])
                    }
                    i++
                }
                r[13] = addr
            }
            (ins and 0xFE00) == 0xBC00 -> { // POP (bit8 = PC)
                var list = ins and 0xFF
                val toPc = (ins ushr 8) and 1 == 1
                if (toPc) list = list or (1 shl 15)
                var addr = r[13]
                var pcValue = 0
                var hasPc = false
                var i = 0
                while (i < 16) {
                    if ((list ushr i) and 1 == 1) {
                        val v = memory.read32(addr)
                        if (i == 15) { pcValue = v; hasPc = true } else r[i] = v
                        addr += 4
                    }
                    i++
                }
                r[13] = addr
                if (hasPc) regWrite(15, pcValue)
            }
            (ins and 0xFF00) == 0xB200 -> { // SXTH/SXTB/UXTH/UXTB
                val op = (ins ushr 6) and 3
                val rm = (ins ushr 3) and 7
                val rd = ins and 7
                val v = regRead(rm)
                r[rd] = when (op) {
                    0 -> v.toShort().toInt()
                    1 -> v.toByte().toInt()
                    2 -> v and 0xFFFF
                    else -> v and 0xFF
                }
            }
            (ins and 0xFF00) == 0xBE00 -> { // BKPT
                halted = true
                haltReason = "BKPT di PC 0x${curPc.toString(16)}"
            }
            (ins and 0xFF00) == 0xBF00 -> { /* NOP / hints / IT blocks: ignore */ }
            else -> noteUnsupported(ins, curPc)
        }
    }

    private fun execThumbBlock(ins: Int) {
        val load = (ins ushr 11) and 1 == 1
        val rn = (ins ushr 8) and 7
        val list = ins and 0xFF
        val base = regRead(rn)
        var addr = base
        var count = 0
        if (load) {
            var i = 0
            while (i < 8) {
                if ((list ushr i) and 1 == 1) { r[i] = memory.read32(addr); addr += 4; count++ }
                i++
            }
            if ((list ushr rn) and 1 == 0) r[rn] = base + count * 4
        } else {
            val startAddr = base
            addr = startAddr
            var i = 0
            while (i < 8) {
                if ((list ushr i) and 1 == 1) { memory.write32(addr, r[i]); addr += 4; count++ }
                i++
            }
            r[rn] = base + count * 4
        }
    }

    // ---------- Thumb-2 (subset) ----------

    private fun execThumb2(ins: Int, ins2: Int) {
        // BL / BLX (immediate)
        if ((ins and 0xF800) == 0xF000 && (ins2 and 0x8000) != 0 && ((ins2 ushr 14) and 1) == 1 &&
            ((ins2 ushr 12) and 1) == 1
        ) {
            execThumbBl(ins, ins2, blx = false)
            return
        }
        if ((ins and 0xF800) == 0xF000 && (ins2 and 0x8000) != 0 && ((ins2 ushr 14) and 1) == 1 &&
            ((ins2 ushr 12) and 1) == 0
        ) {
            execThumbBl(ins, ins2, blx = true)
            return
        }
        // Unconditional branch B.W T4: 11110 S imm10 / 10 J1 1 J2 imm11
        if ((ins and 0xF800) == 0xF000 && (ins2 and 0xD000) == 0x9000) {
            execThumbBl(ins, ins2, blx = false, link = false)
            return
        }
        // Conditional branch T3: 1111 0 cond imm6 / 10 J1 0 J2 imm11
        if ((ins and 0xF800) == 0xF000 && (ins2 and 0xD000) == 0x8000) {
            val cond = (ins ushr 6) and 0xF
            if (condMet(cond)) {
                val s = (ins ushr 10) and 1
                val j1 = (ins2 ushr 13) and 1
                val j2 = (ins2 ushr 11) and 1
                val i1 = if (j1 == s) 1 else 0
                val i2 = if (j2 == s) 1 else 0
                var off = (s shl 20) or (i1 shl 19) or (i2 shl 18) or (((ins and 0x3F)) shl 12) or (((ins2 and 0x7FF)) shl 1)
                off = (off shl 11) shr 11
                branchDirect(curPc + 4 + off)
            }
            return
        }
        // MOVW / MOVT
        if ((ins and 0xFBF0) == 0xF240 || (ins and 0xFBF0) == 0xF2C0) {
            val iBit = (ins ushr 10) and 1
            val imm4 = ins and 0xF
            val imm3 = (ins2 ushr 12) and 7
            val rd = (ins2 ushr 8) and 0xF
            val imm8 = ins2 and 0xFF
            val imm16 = (imm4 shl 12) or (iBit shl 11) or (imm3 shl 8) or imm8
            if ((ins and 0xFBF0) == 0xF240) {
                r[rd] = imm16
            } else {
                r[rd] = (regRead(rd) and 0xFFFF) or (imm16 shl 16)
            }
            setNZ(r[rd])
            return
        }
        // Modified-immediate data processing (ADD/SUB/AND/ORR/EOR/MOV/CMP...)
        if ((ins and 0xF800) == 0xF000 && ((ins ushr 9) and 1) == 0) {
            execThumb2ModImm(ins, ins2)
            return
        }
        noteUnsupported(ins, curPc)
    }

    private fun execThumbBl(ins: Int, ins2: Int, blx: Boolean, link: Boolean = true) {
        val s = (ins ushr 10) and 1
        val j1 = (ins2 ushr 13) and 1
        val j2 = (ins2 ushr 11) and 1
        val i1 = if (j1 == s) 1 else 0
        val i2 = if (j2 == s) 1 else 0
        var off = (s shl 24) or (i1 shl 23) or (i2 shl 22) or (((ins and 0x3FF)) shl 12) or (((ins2 and 0x7FF)) shl 1)
        off = (off shl 7) shr 7
        if (link) r[14] = (curPc + 4) or 1
        val target = (curPc + 4 + off) and if (blx) 0xFFFFFFFC.toInt() else 0xFFFFFFFE.toInt()
        if (blx) regWrite(15, target) else branchDirect(target)
    }

    private fun thumbExpandImm(ins: Int, ins2: Int): Int {
        val i = (ins ushr 10) and 1
        val imm3 = (ins2 ushr 12) and 7
        val imm8 = ins2 and 0xFF
        val imm12 = (i shl 11) or (imm3 shl 8) or imm8
        if (((imm12 ushr 10) and 3) == 0) {
            return when ((imm12 ushr 8) and 3) {
                0 -> imm12 and 0xFF
                1 -> {
                    val v = imm12 and 0xFF
                    (v shl 16) or v
                }
                2 -> {
                    val v = imm12 and 0xFF
                    (v shl 24) or (v shl 8)
                }
                else -> {
                    val v = imm12 and 0xFF
                    (v shl 24) or (v shl 16) or (v shl 8) or v
                }
            }
        }
        val unrot = 0x80 or (imm12 and 0x7F)
        val rot = (imm12 ushr 7) and 0x1F
        if (rot == 0) return unrot
        return (unrot ushr rot) or (unrot shl (32 - rot))
    }

    private fun execThumb2ModImm(ins: Int, ins2: Int) {
        val opcode = (ins ushr 5) and 0xF
        val setFlags = ((ins ushr 4) and 1) == 1
        val rn = ins and 0xF
        val rd = (ins2 ushr 8) and 0xF
        val imm = thumbExpandImm(ins, ins2)
        val a = if (rn == 15) 0 else regRead(rn)
        when (opcode) {
            0 -> { // AND / TST (Rd=15 is the flag-only test form)
                val v = a and imm
                if (rd != 15) r[rd] = v
                if (setFlags) setNZ(v)
            }
            1 -> { // BIC
                val v = a and imm.inv()
                if (rd != 15) r[rd] = v
                if (setFlags) setNZ(v)
            }
            2 -> { // ORR / MOV (Rn=15); MOV to PC branches
                val v = a or imm
                if (rd == 15 && rn == 15) regWrite(15, v) else if (rd != 15) r[rd] = v
                if (setFlags) setNZ(v)
            }
            4 -> { // EOR / TEQ (Rd=15 is flag-only)
                val v = a xor imm
                if (rd != 15) r[rd] = v
                if (setFlags) setNZ(v)
            }
            8 -> { // ADD / CMN (Rd=15 with S=1 is CMN: flags only, no branch)
                val v = addOp(a, imm, 0, setFlags)
                if (rd == 15) { if (!setFlags) branchDirect(v) } else r[rd] = v
            }
            10 -> { // ADC
                val v = addOp(a, imm, flagC.toInt(), setFlags)
                if (rd != 15) r[rd] = v
            }
            13 -> { // SUB / CMP (Rd=15 with S=1 is CMP: flags only)
                val v = subOp(a, imm, 0, setFlags)
                if (rd == 15) { if (!setFlags) regWrite(15, v) } else r[rd] = v
            }
            11 -> { // SBC
                val v = subOp(a, imm, if (flagC) 0 else 1, setFlags)
                if (rd != 15) r[rd] = v
            }
            14 -> { // RSB
                val v = subOp(imm, a, 0, setFlags)
                if (rd != 15) r[rd] = v
            }
            else -> noteUnsupported(ins, curPc)
        }
    }

    // ---------- ARM ----------

    private fun condMet(cond: Int): Boolean = when (cond) {
        0 -> flagZ
        1 -> !flagZ
        2 -> flagC
        3 -> !flagC
        4 -> flagN
        5 -> !flagN
        6 -> flagV
        7 -> !flagV
        8 -> flagC && !flagZ
        9 -> !flagC || flagZ
        10 -> flagN == flagV
        11 -> flagN != flagV
        12 -> !flagZ && (flagN == flagV)
        13 -> flagZ || (flagN != flagV)
        else -> true // 14 AL, 15 handled by caller
    }

    private fun execArm(ins: Int) {
        val cond = ins ushr 28
        if (cond == 15) {
            // BLX immediate (bits27-25 = 101)
            if ((ins ushr 25) and 7 == 5) {
                // BLX immediate: always switches to Thumb state.
                val h = (ins ushr 24) and 1
                var off = ins and 0xFFFFFF
                if (off and 0x800000 != 0) off -= 0x1000000
                r[14] = curPc + 4
                thumb = true
                r[15] = curPc + 8 + (off shl 2) + (h shl 1)
            }
            return
        }
        if (!condMet(cond)) return

        // BX / BLX register
        if ((ins and 0x0FFFFFF0.toInt()) == 0x012FFF10 || (ins and 0x0FFFFFF0.toInt()) == 0x012FFF30) {
            val rm = ins and 0xF
            val target = regRead(rm)
            if ((ins and 0x0FFFFFF0.toInt()) == 0x012FFF30) r[14] = curPc + 4
            regWrite(15, target)
            return
        }

        val bits27_25 = (ins ushr 25) and 7
        val b7 = (ins ushr 7) and 1
        val b4 = (ins ushr 4) and 1

        // Multiply family (bits7-4 == 1001)
        if (bits27_25 == 0 && b7 == 1 && b4 == 1) {
            if ((ins and 0x0FC000F0) == 0x00000090) { execMul(ins); return }
            if ((ins and 0x0F8000F0) == 0x00800090) { execMulLong(ins); return }
            if ((ins and 0x0FB00FF0) == 0x01000090) { execSwap(ins); return }
        }

        when (bits27_25) {
            0, 1 -> {
                if (bits27_25 == 0 && b7 == 1 && b4 == 1 && ((ins ushr 5) and 3) != 0) {
                    execExtraLoadStore(ins)
                } else {
                    execArmDataProc(ins)
                }
            }
            2, 3 -> execArmLoadStore(ins)
            4 -> execArmBlock(ins)
            5 -> { // B / BL
                val link = (ins ushr 24) and 1 == 1
                var off = ins and 0xFFFFFF
                if (off and 0x800000 != 0) off -= 0x1000000
                if (link) r[14] = curPc + 4
                branchDirect(curPc + 8 + (off shl 2))
            }
            6 -> noteUnsupported(ins, curPc) // coprocessor load/store: skip
            else -> {
                // 1110x: coprocessor / SVC
                if ((ins ushr 24) and 0xF == 0xF) {
                    halted = true
                    haltReason = "SVC ${ins and 0xFFFFFF} di PC 0x${curPc.toString(16)}"
                } else {
                    noteUnsupported(ins, curPc)
                }
            }
        }
    }

    private fun execArmDataProc(ins: Int) {
        val immFlag = (ins ushr 25) and 1 == 1
        val opcode = (ins ushr 21) and 0xF
        val setFlags = (ins ushr 20) and 1 == 1
        val rn = (ins ushr 16) and 0xF
        val rd = (ins ushr 12) and 0xF
        val operand2: Int
        var shifterCarry = flagC
        if (immFlag) {
            val imm8 = ins and 0xFF
            val rot = ((ins ushr 8) and 0xF) shl 1
            operand2 = if (rot == 0) imm8 else (imm8 ushr rot) or (imm8 shl (32 - rot))
            if (rot != 0) shifterCarry = operand2 < 0
        } else if ((ins ushr 4) and 1 == 1) {
            val rm = ins and 0xF
            val rs = (ins ushr 8) and 0xF
            val type = (ins ushr 5) and 3
            val s = shiftReg(regRead(rm), type, regRead(rs))
            operand2 = s.toInt()
            shifterCarry = (s ushr 32) != 0L
        } else {
            val rm = ins and 0xF
            val type = (ins ushr 5) and 3
            val amount = (ins ushr 7) and 0x1F
            if (type == 3 && amount == 0) {
                val s = rrx(regRead(rm))
                operand2 = s.toInt()
                shifterCarry = (s ushr 32) != 0L
            } else {
                val s = shiftImm(regRead(rm), type, amount)
                operand2 = s.toInt()
                shifterCarry = (s ushr 32) != 0L
            }
        }
        val a = regRead(rn)
        val isTest = opcode == 8 || opcode == 9 || opcode == 10 || opcode == 11
        val doFlags = setFlags || isTest
        var result = 0
        when (opcode) {
            0 -> result = a and operand2
            1 -> result = a xor operand2
            2 -> result = subOp(a, operand2, 0, false)
            3 -> result = subOp(operand2, a, 0, false)
            4 -> result = addOp(a, operand2, 0, false)
            5 -> result = addOp(a, operand2, flagC.toInt(), false)
            6 -> result = subOp(a, operand2, if (flagC) 0 else 1, false)
            7 -> result = subOp(operand2, a, if (flagC) 0 else 1, false)
            8 -> result = a and operand2
            9 -> result = a xor operand2
            10 -> result = subOp(a, operand2, 0, false)
            11 -> result = addOp(a, operand2, 0, false)
            12 -> result = a or operand2
            13 -> result = operand2
            14 -> result = a and operand2.inv()
            15 -> result = operand2.inv()
        }
        if (isTest) {
            // TST/TEQ: logical flags + shifter carry; CMP/CMN: arithmetic flags
            if (opcode == 8 || opcode == 9) {
                setNZ(result)
                flagC = shifterCarry
            } else if (opcode == 10) {
                subOp(a, operand2, 0, true)
            } else {
                addOp(a, operand2, 0, true)
            }
            return
        }
        if (rd == 15) {
            // MOVS-to-PC style writes restore flags in real hardware; we have no
            // SPSR model, so just branch without touching flags when S is set.
            regWrite(15, result)
            return
        }
        r[rd] = result
        if (setFlags) {
            when (opcode) {
                2 -> subOp(a, operand2, 0, true)
                3 -> subOp(operand2, a, 0, true)
                4 -> addOp(a, operand2, 0, true)
                5 -> addOp(a, operand2, flagC.toInt(), true)
                6 -> subOp(a, operand2, if (flagC) 0 else 1, true)
                7 -> subOp(operand2, a, if (flagC) 0 else 1, true)
                11 -> addOp(a, operand2, 0, true)
                else -> {
                    setNZ(result)
                    flagC = shifterCarry
                }
            }
        }
    }

    private fun execArmLoadStore(ins: Int) {
        val regOffset = (ins ushr 25) and 1 == 1
        val pre = (ins ushr 24) and 1 == 1
        val up = (ins ushr 23) and 1 == 1
        val byte = (ins ushr 22) and 1 == 1
        val writeback = (ins ushr 21) and 1 == 1
        val load = (ins ushr 20) and 1 == 1
        val rn = (ins ushr 16) and 0xF
        val rd = (ins ushr 12) and 0xF
        val offset = if (regOffset) {
            // Register offset with an immediate shift (bit 4 is 0 in valid
            // encodings). The shift must be applied — using the raw register
            // value loads from the wrong address for `ldr r0, [r1, r2, lsl #2]`.
            val shiftType = (ins ushr 5) and 3
            val shiftAmt = (ins ushr 7) and 0x1F
            shiftImm(regRead(ins and 0xF), shiftType, shiftAmt).toInt()
        } else {
            ins and 0xFFF
        }
        val base = regRead(rn)
        val addr = if (pre) {
            if (up) base + offset else base - offset
        } else {
            base
        }
        if (load) {
            val v = if (byte) memory.read8(addr) else memory.read32(addr)
            regWrite(rd, v)
        } else {
            val v = regRead(rd)
            if (byte) memory.write8(addr, v) else memory.write32(addr, v)
        }
        if (writeback || !pre) {
            val newBase = if (up) base + offset else base - offset
            if (rn == 15) regWrite(15, newBase) else if (!(load && rd == rn)) r[rn] = newBase
        }
    }

    private fun execExtraLoadStore(ins: Int) {
        val pre = (ins ushr 24) and 1 == 1
        val up = (ins ushr 23) and 1 == 1
        val immOffset = (ins ushr 22) and 1 == 1
        val writeback = (ins ushr 21) and 1 == 1
        val load = (ins ushr 20) and 1 == 1
        val rn = (ins ushr 16) and 0xF
        val rd = (ins ushr 12) and 0xF
        val sh = (ins ushr 5) and 3
        val offset = if (immOffset) {
            (((ins ushr 8) and 0xF) shl 4) or (ins and 0xF)
        } else {
            regRead(ins and 0xF)
        }
        val base = regRead(rn)
        val addr = if (pre) (if (up) base + offset else base - offset) else base
        when (sh) {
            1 -> { // halfword
                if (load) regWrite(rd, memory.read16(addr)) else memory.write16(addr, regRead(rd))
            }
            2 -> { // LDRSB / LDRD
                if (load) {
                    regWrite(rd, loadByteSigned(addr))
                } else {
                    val lo = rd and 0xE
                    memory.write32(addr, regRead(lo))
                    memory.write32(addr + 4, regRead(lo + 1))
                }
            }
            else -> { // 3: LDRSH / STRD
                if (load) {
                    regWrite(rd, loadHalfSigned(addr))
                } else {
                    val lo = rd and 0xE
                    memory.write32(addr, regRead(lo))
                    memory.write32(addr + 4, regRead(lo + 1))
                }
            }
        }
        if (writeback || !pre) {
            val newBase = if (up) base + offset else base - offset
            if (rn == 15) regWrite(15, newBase) else if (!(load && rd == rn)) r[rn] = newBase
        }
    }

    private fun execArmBlock(ins: Int) {
        val pre = (ins ushr 24) and 1 == 1
        val up = (ins ushr 23) and 1 == 1
        val writeback = (ins ushr 21) and 1 == 1
        val load = (ins ushr 20) and 1 == 1
        val rn = (ins ushr 16) and 0xF
        val list = ins and 0xFFFF
        var count = 0
        var i = 0
        while (i < 16) {
            if ((list ushr i) and 1 == 1) count++
            i++
        }
        if (count == 0) return
        val base = regRead(rn)
        val startAddr = when {
            up && !pre -> base
            up && pre -> base + 4
            !up && !pre -> base - count * 4 + 4
            else -> base - count * 4
        }
        var addr = startAddr
        var pcValue = 0
        var hasPc = false
        i = 0
        if (load) {
            while (i < 16) {
                if ((list ushr i) and 1 == 1) {
                    val v = memory.read32(addr)
                    if (i == 15) { pcValue = v; hasPc = true } else r[i] = v
                    addr += 4
                }
                i++
            }
        } else {
            while (i < 16) {
                if ((list ushr i) and 1 == 1) {
                    memory.write32(addr, r[i])
                    addr += 4
                }
                i++
            }
        }
        // Writeback always applies on stores (the stored value of Rn is the
        // original); on loads a loaded Rn wins over the writeback value.
        if (writeback && rn != 15 && (!load || ((list ushr rn) and 1) == 0)) {
            r[rn] = if (up) base + count * 4 else base - count * 4
        }
        if (hasPc) regWrite(15, pcValue)
    }

    private fun execMul(ins: Int) {
        val accumulate = (ins ushr 21) and 1 == 1
        val setFlags = (ins ushr 20) and 1 == 1
        val rd = (ins ushr 16) and 0xF
        val rn = (ins ushr 12) and 0xF
        val rs = (ins ushr 8) and 0xF
        val rm = ins and 0xF
        var v = regRead(rm) * regRead(rs)
        if (accumulate) v += regRead(rn)
        regWrite(rd, v)
        if (setFlags) setNZ(v)
    }

    private fun execMulLong(ins: Int) {
        val unsigned = (ins ushr 22) and 1 == 0
        val accumulate = (ins ushr 21) and 1 == 1
        val setFlags = (ins ushr 20) and 1 == 1
        val rdHi = (ins ushr 16) and 0xF
        val rdLo = (ins ushr 12) and 0xF
        val rs = (ins ushr 8) and 0xF
        val rm = ins and 0xF
        val a = regRead(rm).toLong()
        val b = regRead(rs).toLong()
        var product: Long = if (unsigned) {
            (a and 0xFFFFFFFFL) * (b and 0xFFFFFFFFL)
        } else {
            a * b
        }
        if (accumulate) {
            val lo = regRead(rdLo).toLong() and 0xFFFFFFFFL
            val hi = regRead(rdHi).toLong() and 0xFFFFFFFFL
            product += (hi shl 32) or lo
        }
        // Write low first so overlapping register pairs behave sanely.
        regWrite(rdLo, product.toInt())
        regWrite(rdHi, (product ushr 32).toInt())
        if (setFlags) {
            flagN = product < 0
            flagZ = product == 0L
        }
    }

    private fun execSwap(ins: Int) {
        val byte = (ins ushr 22) and 1 == 1
        val rn = (ins ushr 16) and 0xF
        val rd = (ins ushr 12) and 0xF
        val rm = ins and 0xF
        val addr = regRead(rn)
        val value = regRead(rm)
        val old = if (byte) memory.read8(addr) else memory.read32(addr)
        if (byte) memory.write8(addr, value) else memory.write32(addr, value)
        regWrite(rd, old)
    }

    companion object {
        /** Magic slot region: slot i lives at API_BASE + i*4 (vm_get_sym_entry is slot 0). */
        val API_BASE: Int = 0xF0000000.toInt()
        val API_END: Int = 0xF0010000.toInt()
        /** Firmware idle marker: fetching here means the guest returned. */
        val IDLE_ADDR: Int = 0xFFFF0000.toInt()

        /** Backwards-compatible alias for the idle marker. */
        val EXIT_ADDR: Int = IDLE_ADDR
    }
}
