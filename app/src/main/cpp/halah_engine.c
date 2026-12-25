/*
 * Halah guest engine: sparse paged memory + ARMv5TE/Thumb-1 interpreter.
 *
 * This is a faithful C port of the previous Kotlin implementation
 * (core/GuestMemory.kt + core/ArmCpu.kt), including its documented quirks
 * (pipeline PC reads, interworking writes, load/store writeback rules,
 * masked register-shift amounts). The guest-visible ABI is unchanged:
 * API slot region 0xF0000000..0xF0010000 traps to the host, fetching
 * 0xFFFF0000..0xFFFF1000 means "guest returned".
 */

#include "halah_engine.h"

#include <string.h>

#define PAGE_SIZE 4096u
#define PAGE_MASK (PAGE_SIZE - 1u)
#define INIT_CAP 1024u
#define CACHE_SLOTS 4u
#define EMPTY_KEY (-1)

#define API_BASE 0xF0000000u
#define API_END 0xF0010000u
#define IDLE_ADDR 0xFFFF0000u
#define IDLE_END 0xFFFF1000u

struct Engine {
    /* guest memory */
    int32_t *keys;
    uint8_t **vals;
    uint32_t mask;
    uint32_t count;
    int32_t cache_tags[CACHE_SLOTS];
    uint8_t *cache_pages[CACHE_SLOTS];
    uint32_t protected_addr;
    int has_protected;

    /* cpu */
    uint32_t r[16];
    int thumb;
    int flag_n, flag_z, flag_c, flag_v;
    int halted;
    int halt_reason;
    uint32_t halt_imm;
    uint32_t halt_pc;
    uint32_t cur_pc;
    uint64_t instructions;
    uint32_t unsup_kind;
    uint32_t unsup_pc;
    uint64_t unsup_total;

    ApiTrapFn trap;
    void *trap_ctx;
};

/* ================= guest memory ================= */

static uint32_t slot_of(const Engine *e, int32_t index) {
    uint32_t slot = (uint32_t)(index * 2654435761u) & e->mask;
    while (e->keys[slot] != EMPTY_KEY && e->keys[slot] != index) {
        slot = (slot + 1) & e->mask;
    }
    return slot;
}

static uint8_t *page_for_read(Engine *e, int32_t index) {
    uint32_t cs = (uint32_t)index & (CACHE_SLOTS - 1u);
    if (e->cache_tags[cs] == index) return e->cache_pages[cs];
    uint32_t slot = slot_of(e, index);
    if (e->keys[slot] != index) return NULL;
    uint8_t *p = e->vals[slot];
    if (p != NULL) {
        e->cache_tags[cs] = index;
        e->cache_pages[cs] = p;
    }
    return p;
}

static void mem_grow(Engine *e) {
    uint32_t old_cap = e->mask + 1u;
    int32_t *old_keys = e->keys;
    uint8_t **old_vals = e->vals;
    uint32_t new_cap = old_cap * 2u;
    e->keys = (int32_t *)malloc(new_cap * sizeof(int32_t));
    e->vals = (uint8_t **)calloc(new_cap, sizeof(uint8_t *));
    memset(e->keys, 0xFF, new_cap * sizeof(int32_t));
    e->mask = new_cap - 1u;
    e->count = 0;
    for (uint32_t i = 0; i < old_cap; i++) {
        if (old_keys[i] != EMPTY_KEY) {
            uint32_t s = slot_of(e, old_keys[i]);
            e->keys[s] = old_keys[i];
            e->vals[s] = old_vals[i];
            e->count++;
        }
    }
    free(old_keys);
    free(old_vals);
    memset(e->cache_tags, 0xFF, sizeof(e->cache_tags));
    memset(e->cache_pages, 0, sizeof(e->cache_pages));
}

static uint8_t *page_for_write(Engine *e, int32_t index) {
    uint32_t cs = (uint32_t)index & (CACHE_SLOTS - 1u);
    if (e->cache_tags[cs] == index && e->cache_pages[cs] != NULL) {
        return e->cache_pages[cs];
    }
    if (e->count + 1u > (e->mask + 1u) * 7u / 10u) mem_grow(e);
    uint32_t slot = slot_of(e, index);
    uint8_t *p = e->vals[slot];
    if (p == NULL) {
        p = (uint8_t *)calloc(PAGE_SIZE, 1);
        e->keys[slot] = index;
        e->vals[slot] = p;
        e->count++;
    }
    e->cache_tags[cs] = index;
    e->cache_pages[cs] = p;
    return p;
}

uint32_t engine_mem_read8(Engine *e, uint32_t addr) {
    uint8_t *p = page_for_read(e, (int32_t)(addr >> 12));
    return p != NULL ? p[addr & PAGE_MASK] : 0u;
}

static void write8_unchecked(Engine *e, uint32_t addr, uint32_t value) {
    page_for_write(e, (int32_t)(addr >> 12))[addr & PAGE_MASK] = (uint8_t)value;
}

void engine_mem_write8(Engine *e, uint32_t addr, uint32_t value) {
    if (e->has_protected && addr == e->protected_addr) return;
    write8_unchecked(e, addr, value);
}

uint32_t engine_mem_read16(Engine *e, uint32_t addr) {
    uint32_t off = addr & PAGE_MASK;
    if (off < 0xFFFu) {
        uint8_t *p = page_for_read(e, (int32_t)(addr >> 12));
        if (p == NULL) return 0u;
        return (uint32_t)p[off] | ((uint32_t)p[off + 1u] << 8);
    }
    return engine_mem_read8(e, addr) | (engine_mem_read8(e, addr + 1u) << 8);
}

void engine_mem_write16(Engine *e, uint32_t addr, uint32_t value) {
    if (e->has_protected &&
        (addr == e->protected_addr || addr + 1u == e->protected_addr)) return;
    uint32_t off = addr & PAGE_MASK;
    if (off < 0xFFFu) {
        uint8_t *p = page_for_write(e, (int32_t)(addr >> 12));
        p[off] = (uint8_t)value;
        p[off + 1u] = (uint8_t)(value >> 8);
        return;
    }
    write8_unchecked(e, addr, value);
    write8_unchecked(e, addr + 1u, value >> 8);
}

uint32_t engine_mem_read32(Engine *e, uint32_t addr) {
    uint32_t off = addr & PAGE_MASK;
    if (off <= 0xFFCu) {
        uint8_t *p = page_for_read(e, (int32_t)(addr >> 12));
        if (p == NULL) return 0u;
        return (uint32_t)p[off] | ((uint32_t)p[off + 1u] << 8) |
               ((uint32_t)p[off + 2u] << 16) | ((uint32_t)p[off + 3u] << 24);
    }
    return engine_mem_read8(e, addr) | (engine_mem_read8(e, addr + 1u) << 8) |
           (engine_mem_read8(e, addr + 2u) << 16) | (engine_mem_read8(e, addr + 3u) << 24);
}

static void write32_unchecked(Engine *e, uint32_t addr, uint32_t value) {
    uint32_t off = addr & PAGE_MASK;
    if (off <= 0xFFCu) {
        uint8_t *p = page_for_write(e, (int32_t)(addr >> 12));
        p[off] = (uint8_t)value;
        p[off + 1u] = (uint8_t)(value >> 8);
        p[off + 2u] = (uint8_t)(value >> 16);
        p[off + 3u] = (uint8_t)(value >> 24);
        return;
    }
    write8_unchecked(e, addr, value);
    write8_unchecked(e, addr + 1u, value >> 8);
    write8_unchecked(e, addr + 2u, value >> 16);
    write8_unchecked(e, addr + 3u, value >> 24);
}

void engine_mem_write32(Engine *e, uint32_t addr, uint32_t value) {
    if (e->has_protected && addr <= e->protected_addr &&
        e->protected_addr < addr + 4u) return;
    write32_unchecked(e, addr, value);
}

void engine_mem_protect_word(Engine *e, uint32_t addr, uint32_t value) {
    e->protected_addr = addr;
    e->has_protected = 1;
    write32_unchecked(e, addr, value);
}

void engine_mem_read_bytes(Engine *e, uint32_t addr, uint8_t *dst, uint32_t len) {
    uint32_t done = 0;
    while (done < len) {
        uint32_t cur = addr + done;
        uint32_t off = cur & PAGE_MASK;
        uint32_t chunk = len - done;
        uint32_t room = PAGE_SIZE - off;
        if (chunk > room) chunk = room;
        uint8_t *p = page_for_read(e, (int32_t)(cur >> 12));
        if (p != NULL) memcpy(dst + done, p + off, chunk);
        else memset(dst + done, 0, chunk);
        done += chunk;
    }
}

void engine_mem_write_bytes(Engine *e, uint32_t addr, const uint8_t *src, uint32_t len) {
    uint32_t done = 0;
    while (done < len) {
        uint32_t cur = addr + done;
        uint32_t off = cur & PAGE_MASK;
        uint32_t chunk = len - done;
        uint32_t room = PAGE_SIZE - off;
        if (chunk > room) chunk = room;
        memcpy(page_for_write(e, (int32_t)(cur >> 12)) + off, src + done, chunk);
        done += chunk;
    }
}

void engine_mem_fill_zero(Engine *e, uint32_t addr, uint32_t len) {
    uint32_t done = 0;
    while (done < len) {
        uint32_t cur = addr + done;
        uint32_t off = cur & PAGE_MASK;
        uint32_t chunk = len - done;
        uint32_t room = PAGE_SIZE - off;
        if (chunk > room) chunk = room;
        memset(page_for_write(e, (int32_t)(cur >> 12)) + off, 0, chunk);
        done += chunk;
    }
}

void engine_mem_read_shorts(Engine *e, uint32_t addr, int16_t *dst, uint32_t count) {
    uint32_t i = 0;
    while (i < count) {
        uint32_t cur = addr + i * 2u;
        uint32_t off = cur & PAGE_MASK;
        if (off < 0xFFEu) {
            uint8_t *p = page_for_read(e, (int32_t)(cur >> 12));
            if (p == NULL) {
                dst[i++] = 0;
                continue;
            }
            uint32_t j = off;
            while (j < 0xFFEu && i < count) {
                dst[i++] = (int16_t)((uint32_t)p[j] | ((uint32_t)p[j + 1u] << 8));
                j += 2u;
            }
        } else {
            dst[i++] = (int16_t)engine_mem_read16(e, cur);
        }
    }
}

void engine_mem_write_shorts(Engine *e, uint32_t addr, const int16_t *src, uint32_t count) {
    if (e->has_protected && addr <= e->protected_addr &&
        (uint64_t)e->protected_addr < (uint64_t)addr + (uint64_t)count * 2u) {
        for (uint32_t i = 0; i < count; i++) {
            engine_mem_write16(e, addr + i * 2u, (uint32_t)(uint16_t)src[i]);
        }
        return;
    }
    uint32_t i = 0;
    while (i < count) {
        uint32_t cur = addr + i * 2u;
        uint32_t off = cur & PAGE_MASK;
        if (off < 0xFFEu) {
            uint8_t *pg = page_for_write(e, (int32_t)(cur >> 12));
            uint32_t j = off;
            while (j < 0xFFEu && i < count) {
                uint32_t v = (uint32_t)(uint16_t)src[i++];
                pg[j] = (uint8_t)v;
                pg[j + 1u] = (uint8_t)(v >> 8);
                j += 2u;
            }
        } else {
            engine_mem_write16(e, cur, (uint32_t)(uint16_t)src[i]);
            i++;
        }
    }
}

void engine_mem_clear(Engine *e) {
    for (uint32_t i = 0; i <= e->mask; i++) free(e->vals[i]);
    memset(e->keys, 0xFF, (e->mask + 1u) * sizeof(int32_t));
    memset(e->vals, 0, (e->mask + 1u) * sizeof(uint8_t *));
    e->count = 0;
    memset(e->cache_tags, 0xFF, sizeof(e->cache_tags));
    memset(e->cache_pages, 0, sizeof(e->cache_pages));
    e->has_protected = 0;
}

/* ================= CPU helpers ================= */

static uint32_t reg_read(Engine *e, int n) {
    if (n == 15) return e->thumb ? e->cur_pc + 4u : e->cur_pc + 8u;
    return e->r[n];
}

static void reg_write(Engine *e, int n, uint32_t value) {
    if (n == 15) {
        e->thumb = (value & 1u) != 0u;
        e->r[15] = e->thumb ? (value & ~1u) : (value & ~3u);
    } else {
        e->r[n] = value;
    }
}

static void branch_direct(Engine *e, uint32_t target) {
    e->r[15] = e->thumb ? (target & ~1u) : (target & ~3u);
}

static void set_nz(Engine *e, uint32_t v) {
    e->flag_n = (v & 0x80000000u) != 0u;
    e->flag_z = (v == 0u);
}

static uint32_t add_op(Engine *e, uint32_t a, uint32_t b, uint32_t carry_in, int flags) {
    uint64_t res_u = (uint64_t)a + (uint64_t)b + carry_in;
    uint32_t res = (uint32_t)res_u;
    if (flags) {
        set_nz(e, res);
        e->flag_c = res_u > 0xFFFFFFFFull;
        e->flag_v = (((a ^ res) & (b ^ res)) & 0x80000000u) != 0u;
    }
    return res;
}

static uint32_t sub_op(Engine *e, uint32_t a, uint32_t b, uint32_t borrow_in, int flags) {
    uint64_t res_u = (uint64_t)a - (uint64_t)b - borrow_in;
    uint32_t res = (uint32_t)res_u;
    if (flags) {
        set_nz(e, res);
        e->flag_c = res_u <= 0xFFFFFFFFull; /* no borrow out of bit 31 */
        e->flag_v = (((a ^ b) & (a ^ res)) & 0x80000000u) != 0u;
    }
    return res;
}

typedef struct {
    uint32_t value;
    int carry;
} ShiftRes;

static ShiftRes shift_imm(Engine *e, uint32_t v, int type, int amount) {
    ShiftRes r;
    if (amount == 0) {
        if (type == 3) {
            r.value = ((uint32_t)e->flag_c << 31) | (v >> 1);
            r.carry = e->flag_c;
        } else {
            r.value = v;
            r.carry = e->flag_c;
        }
        return r;
    }
    switch (type) {
        case 0:
            r.value = v << (amount & 31);
            r.carry = amount >= 32 ? 0 : (int)((v >> (32 - amount)) & 1u);
            break;
        case 1:
            if (amount >= 32) {
                r.value = v >> (amount & 31);
                r.carry = (int)(v >> 31);
            } else {
                r.value = v >> amount;
                r.carry = (int)((v >> (amount - 1)) & 1u);
            }
            break;
        case 2:
            if (amount >= 32) {
                r.value = (uint32_t)((int32_t)v >> (amount & 31));
                r.carry = (int)(v >> 31);
            } else {
                r.value = (uint32_t)((int32_t)v >> amount);
                r.carry = (int)((v >> (amount - 1)) & 1u);
            }
            break;
        default: { /* ROR */
            int a = amount & 31;
            if (a == 0) {
                r.value = v;
                r.carry = (int)(v >> 31);
            } else {
                r.value = (v >> a) | (v << (32 - a));
                r.carry = (int)(r.value >> 31);
            }
            break;
        }
    }
    return r;
}

static ShiftRes shift_reg(Engine *e, uint32_t v, int type, int amount_raw) {
    int amount = amount_raw & 0xFF;
    ShiftRes r;
    if (amount == 0) {
        r.value = v;
        r.carry = e->flag_c;
        return r;
    }
    switch (type) {
        case 0:
            if (amount >= 32) {
                r.value = v << (amount & 31);
                r.carry = 0;
            } else {
                r.value = v << amount;
                r.carry = (int)((v >> (32 - amount)) & 1u);
            }
            break;
        case 1:
            if (amount >= 32) {
                r.value = v >> (amount & 31);
                r.carry = (int)(v >> 31);
            } else {
                r.value = v >> amount;
                r.carry = (int)((v >> (amount - 1)) & 1u);
            }
            break;
        case 2:
            if (amount >= 32) {
                r.value = (uint32_t)((int32_t)v >> (amount & 31));
                r.carry = (int)(v >> 31);
            } else {
                r.value = (uint32_t)((int32_t)v >> amount);
                r.carry = (int)((v >> (amount - 1)) & 1u);
            }
            break;
        default: {
            int a = amount & 31;
            if (a == 0) {
                r.value = v;
                r.carry = (int)(v >> 31);
            } else {
                r.value = (v >> a) | (v << (32 - a));
                r.carry = (int)(r.value >> 31);
            }
            break;
        }
    }
    return r;
}

static ShiftRes rrx_shift(Engine *e, uint32_t v) {
    ShiftRes r;
    r.value = ((uint32_t)e->flag_c << 31) | (v >> 1);
    r.carry = (int)(v & 1u);
    return r;
}

static int32_t load_byte_signed(Engine *e, uint32_t addr) {
    return (int32_t)(int8_t)engine_mem_read8(e, addr);
}

static int32_t load_half_signed(Engine *e, uint32_t addr) {
    return (int32_t)(int16_t)engine_mem_read16(e, addr);
}

static void note_unsupported(Engine *e, uint32_t kind) {
    e->unsup_kind = kind;
    e->unsup_pc = e->cur_pc;
    e->unsup_total++;
}

static int cond_met(Engine *e, int cond) {
    switch (cond) {
        case 0: return e->flag_z;
        case 1: return !e->flag_z;
        case 2: return e->flag_c;
        case 3: return !e->flag_c;
        case 4: return e->flag_n;
        case 5: return !e->flag_n;
        case 6: return e->flag_v;
        case 7: return !e->flag_v;
        case 8: return e->flag_c && !e->flag_z;
        case 9: return !e->flag_c || e->flag_z;
        case 10: return e->flag_n == e->flag_v;
        case 11: return e->flag_n != e->flag_v;
        case 12: return !e->flag_z && (e->flag_n == e->flag_v);
        case 13: return e->flag_z || (e->flag_n != e->flag_v);
        default: return 1;
    }
}

/* ================= Thumb-1 ================= */

static void exec_thumb_data_proc(Engine *e, uint32_t ins) {
    int op = (int)((ins >> 6) & 0xFu);
    int rm = (int)((ins >> 3) & 7u);
    int rd = (int)(ins & 7u);
    uint32_t a = reg_read(e, rd);
    uint32_t b = reg_read(e, rm);
    switch (op) {
        case 0: { uint32_t v = a & b; e->r[rd] = v; set_nz(e, v); break; }
        case 1: { uint32_t v = a ^ b; e->r[rd] = v; set_nz(e, v); break; }
        case 2: { ShiftRes s = shift_reg(e, a, 0, (int)b); e->r[rd] = s.value; set_nz(e, s.value); e->flag_c = s.carry; break; }
        case 3: { ShiftRes s = shift_reg(e, a, 1, (int)b); e->r[rd] = s.value; set_nz(e, s.value); e->flag_c = s.carry; break; }
        case 4: { ShiftRes s = shift_reg(e, a, 2, (int)b); e->r[rd] = s.value; set_nz(e, s.value); e->flag_c = s.carry; break; }
        case 5: e->r[rd] = add_op(e, a, b, (uint32_t)e->flag_c, 1); break;
        case 6: e->r[rd] = sub_op(e, a, b, e->flag_c ? 0u : 1u, 1); break;
        case 7: { ShiftRes s = shift_reg(e, a, 3, (int)b); e->r[rd] = s.value; set_nz(e, s.value); e->flag_c = s.carry; break; }
        case 8: set_nz(e, a & b); break; /* TST */
        case 9: { uint32_t v = sub_op(e, 0u, b, 0u, 0); e->r[rd] = v; set_nz(e, v); e->flag_c = (b == 0u); break; }
        case 10: (void)sub_op(e, a, b, 0u, 1); break; /* CMP */
        case 11: (void)add_op(e, a, b, 0u, 1); break; /* CMN */
        case 12: { uint32_t v = a | b; e->r[rd] = v; set_nz(e, v); break; }
        case 13: { uint32_t v = a * b; e->r[rd] = v; set_nz(e, v); break; }
        case 14: { uint32_t v = a & ~b; e->r[rd] = v; set_nz(e, v); break; }
        default: { uint32_t v = ~b; e->r[rd] = v; set_nz(e, v); break; }
    }
}

static void exec_thumb_high_reg(Engine *e, uint32_t ins) {
    int op = (int)((ins >> 8) & 3u);
    int h1 = (int)((ins >> 7) & 1u);
    int h2 = (int)((ins >> 6) & 1u);
    int rm = (int)(((ins >> 3) & 7u) | ((uint32_t)h2 << 3));
    int rd = (int)((ins & 7u) | ((uint32_t)h1 << 3));
    switch (op) {
        case 0: { /* ADD; to PC is a direct in-mode branch */
            uint32_t v = reg_read(e, rd) + reg_read(e, rm);
            if (rd == 15) branch_direct(e, v);
            else e->r[rd] = v;
            break;
        }
        case 1: /* CMP */
            if (rd == 15 || rm == 15) note_unsupported(e, ins);
            else (void)sub_op(e, reg_read(e, rd), reg_read(e, rm), 0u, 1);
            break;
        case 2: { /* MOV */
            uint32_t v = reg_read(e, rm);
            if (rd == 15) reg_write(e, 15, v);
            else e->r[rd] = v;
            break;
        }
        default:
            note_unsupported(e, ins);
            break;
    }
}

static void exec_thumb_ls_reg(Engine *e, uint32_t ins) {
    int op = (int)((ins >> 9) & 7u);
    int rm = (int)((ins >> 6) & 7u);
    int rn = (int)((ins >> 3) & 7u);
    int rd = (int)(ins & 7u);
    uint32_t addr = reg_read(e, rn) + reg_read(e, rm);
    switch (op) {
        case 0: engine_mem_write32(e, addr, reg_read(e, rd)); break;
        case 1: engine_mem_write16(e, addr, reg_read(e, rd)); break;
        case 2: engine_mem_write8(e, addr, reg_read(e, rd)); break;
        case 3: e->r[rd] = (uint32_t)load_byte_signed(e, addr); break;
        case 4: e->r[rd] = engine_mem_read32(e, addr); break;
        case 5: e->r[rd] = engine_mem_read16(e, addr); break;
        case 6: e->r[rd] = engine_mem_read8(e, addr); break;
        default: e->r[rd] = (uint32_t)load_half_signed(e, addr); break;
    }
}

static void exec_thumb_ls_imm(Engine *e, uint32_t ins, int half) {
    int load = (int)((ins >> 11) & 1u);
    int rn = (int)((ins >> 3) & 7u);
    int rd = (int)(ins & 7u);
    if (half) {
        uint32_t addr = reg_read(e, rn) + (((ins >> 6) & 0x1Fu) << 1);
        if (load) e->r[rd] = engine_mem_read16(e, addr);
        else engine_mem_write16(e, addr, reg_read(e, rd));
    } else {
        int byte_op = (int)((ins >> 12) & 1u);
        uint32_t imm = (ins >> 6) & 0x1Fu;
        uint32_t addr = reg_read(e, rn) + (byte_op ? imm : (imm << 2));
        if (load) {
            e->r[rd] = byte_op ? engine_mem_read8(e, addr) : engine_mem_read32(e, addr);
        } else {
            if (byte_op) engine_mem_write8(e, addr, reg_read(e, rd));
            else engine_mem_write32(e, addr, reg_read(e, rd));
        }
    }
}

static void exec_thumb_misc(Engine *e, uint32_t ins) {
    if ((ins & 0xFE00u) == 0xB000u) { /* ADD/SUB SP, imm7*4 */
        uint32_t imm = (ins & 0x7Fu) << 2;
        if (((ins >> 7) & 1u) != 0u) e->r[13] -= imm;
        else e->r[13] += imm;
        return;
    }
    if ((ins & 0xFE00u) == 0xB400u) { /* PUSH (bit8 = LR) */
        uint32_t list = ins & 0xFFu;
        if (((ins >> 8) & 1u) != 0u) list |= (1u << 14);
        uint32_t addr = e->r[13];
        for (int i = 0; i < 16; i++) {
            if ((list >> i) & 1u) {
                addr -= 4u;
                engine_mem_write32(e, addr, e->r[i]);
                if (i == 15) reg_write(e, 15, e->r[i]);
            }
        }
        e->r[13] = addr;
        return;
    }
    if ((ins & 0xFE00u) == 0xBC00u) { /* POP (bit8 = PC) */
        uint32_t list = ins & 0xFFu;
        if (((ins >> 8) & 1u) != 0u) list |= (1u << 15);
        uint32_t addr = e->r[13];
        uint32_t pc_value = 0;
        int has_pc = 0;
        for (int i = 0; i < 16; i++) {
            if ((list >> i) & 1u) {
                uint32_t v = engine_mem_read32(e, addr);
                if (i == 15) { pc_value = v; has_pc = 1; }
                else e->r[i] = v;
                addr += 4u;
            }
        }
        e->r[13] = addr;
        if (has_pc) reg_write(e, 15, pc_value);
        return;
    }
    if ((ins & 0xFF00u) == 0xB200u) { /* SXTH/SXTB/UXTH/UXTB */
        int op = (int)((ins >> 6) & 3u);
        int rm = (int)((ins >> 3) & 7u);
        int rd = (int)(ins & 7u);
        uint32_t v = reg_read(e, rm);
        switch (op) {
            case 0: e->r[rd] = (uint32_t)(int32_t)(int16_t)v; break;
            case 1: e->r[rd] = (uint32_t)(int32_t)(int8_t)v; break;
            case 2: e->r[rd] = v & 0xFFFFu; break;
            default: e->r[rd] = v & 0xFFu; break;
        }
        return;
    }
    if ((ins & 0xFF00u) == 0xBE00u) { /* BKPT */
        e->halted = 1;
        e->halt_reason = HALT_BKPT;
        e->halt_pc = e->cur_pc;
        return;
    }
    if ((ins & 0xFF00u) == 0xBF00u) return; /* NOP / hints */
    note_unsupported(e, ins);
}

static void exec_thumb_block(Engine *e, uint32_t ins) {
    int load = (int)((ins >> 11) & 1u);
    int rn = (int)((ins >> 8) & 7u);
    uint32_t list = ins & 0xFFu;
    uint32_t base = reg_read(e, rn);
    uint32_t addr = base;
    uint32_t count = 0;
    if (load) {
        for (int i = 0; i < 8; i++) {
            if ((list >> i) & 1u) {
                e->r[i] = engine_mem_read32(e, addr);
                addr += 4u;
                count++;
            }
        }
        if (((list >> rn) & 1u) == 0u) e->r[rn] = base + count * 4u;
    } else {
        for (int i = 0; i < 8; i++) {
            if ((list >> i) & 1u) {
                engine_mem_write32(e, addr, e->r[i]);
                addr += 4u;
                count++;
            }
        }
        e->r[rn] = base + count * 4u;
    }
}

static void exec_thumb_bl(Engine *e, uint32_t ins, uint32_t ins2, int blx, int link) {
    int s = (int)((ins >> 10) & 1u);
    int j1 = (int)((ins2 >> 13) & 1u);
    int j2 = (int)((ins2 >> 11) & 1u);
    int i1 = (j1 == s) ? 1 : 0;
    int i2 = (j2 == s) ? 1 : 0;
    uint32_t off_bits = ((uint32_t)s << 24) | ((uint32_t)i1 << 23) | ((uint32_t)i2 << 22) |
                        ((ins & 0x3FFu) << 12) | ((ins2 & 0x7FFu) << 1);
    int32_t off = (int32_t)(off_bits << 7) >> 7;
    if (link) e->r[14] = (e->cur_pc + 4u) | 1u;
    uint32_t target = (e->cur_pc + 4u + (uint32_t)off) & (blx ? ~3u : ~1u);
    if (blx) reg_write(e, 15, target);
    else branch_direct(e, target);
}

static uint32_t thumb_expand_imm(uint32_t ins, uint32_t ins2) {
    uint32_t i = (ins >> 10) & 1u;
    uint32_t imm3 = (ins2 >> 12) & 7u;
    uint32_t imm8 = ins2 & 0xFFu;
    uint32_t imm12 = (i << 11) | (imm3 << 8) | imm8;
    if (((imm12 >> 10) & 3u) == 0u) {
        uint32_t v = imm12 & 0xFFu;
        switch ((imm12 >> 8) & 3u) {
            case 0: return v;
            case 1: return (v << 16) | v;
            case 2: return (v << 24) | (v << 8);
            default: return (v << 24) | (v << 16) | (v << 8) | v;
        }
    }
    uint32_t unrot = 0x80u | (imm12 & 0x7Fu);
    uint32_t rot = (imm12 >> 7) & 0x1Fu;
    if (rot == 0u) return unrot;
    return (unrot >> rot) | (unrot << (32u - rot));
}

static void exec_thumb2_modimm(Engine *e, uint32_t ins, uint32_t ins2) {
    int opcode = (int)((ins >> 5) & 0xFu);
    int set_flags = (int)((ins >> 4) & 1u);
    int rn = (int)(ins & 0xFu);
    int rd = (int)((ins2 >> 8) & 0xFu);
    uint32_t imm = thumb_expand_imm(ins, ins2);
    uint32_t a = (rn == 15) ? 0u : reg_read(e, rn);
    switch (opcode) {
        case 0: { /* AND / TST */
            uint32_t v = a & imm;
            if (rd != 15) e->r[rd] = v;
            if (set_flags) set_nz(e, v);
            break;
        }
        case 1: { /* BIC */
            uint32_t v = a & ~imm;
            if (rd != 15) e->r[rd] = v;
            if (set_flags) set_nz(e, v);
            break;
        }
        case 2: { /* ORR / MOV (Rn=15); MOV to PC branches */
            uint32_t v = a | imm;
            if (rd == 15 && rn == 15) reg_write(e, 15, v);
            else if (rd != 15) e->r[rd] = v;
            if (set_flags) set_nz(e, v);
            break;
        }
        case 4: { /* EOR / TEQ */
            uint32_t v = a ^ imm;
            if (rd != 15) e->r[rd] = v;
            if (set_flags) set_nz(e, v);
            break;
        }
        case 8: { /* ADD / CMN */
            uint32_t v = add_op(e, a, imm, 0u, set_flags);
            if (rd == 15) {
                if (!set_flags) branch_direct(e, v);
            } else e->r[rd] = v;
            break;
        }
        case 10: { /* ADC */
            uint32_t v = add_op(e, a, imm, (uint32_t)e->flag_c, set_flags);
            if (rd != 15) e->r[rd] = v;
            break;
        }
        case 13: { /* SUB / CMP */
            uint32_t v = sub_op(e, a, imm, 0u, set_flags);
            if (rd == 15) {
                if (!set_flags) reg_write(e, 15, v);
            } else e->r[rd] = v;
            break;
        }
        case 11: { /* SBC */
            uint32_t v = sub_op(e, a, imm, e->flag_c ? 0u : 1u, set_flags);
            if (rd != 15) e->r[rd] = v;
            break;
        }
        case 14: { /* RSB */
            uint32_t v = sub_op(e, imm, a, 0u, set_flags);
            if (rd != 15) e->r[rd] = v;
            break;
        }
        default:
            note_unsupported(e, ins);
            break;
    }
}

static void exec_thumb2(Engine *e, uint32_t ins, uint32_t ins2) {
    if ((ins & 0xF800u) == 0xF000u && (ins2 & 0x8000u) != 0u &&
        ((ins2 >> 14) & 1u) == 1u && ((ins2 >> 12) & 1u) == 1u) {
        exec_thumb_bl(e, ins, ins2, 0, 1);
        return;
    }
    if ((ins & 0xF800u) == 0xF000u && (ins2 & 0x8000u) != 0u &&
        ((ins2 >> 14) & 1u) == 1u && ((ins2 >> 12) & 1u) == 0u) {
        exec_thumb_bl(e, ins, ins2, 1, 1);
        return;
    }
    if ((ins & 0xF800u) == 0xF000u && (ins2 & 0xD000u) == 0x9000u) {
        exec_thumb_bl(e, ins, ins2, 0, 0);
        return;
    }
    if ((ins & 0xF800u) == 0xF000u && (ins2 & 0xD000u) == 0x8000u) {
        int cond = (int)((ins >> 6) & 0xFu);
        if (cond_met(e, cond)) {
            int s = (int)((ins >> 10) & 1u);
            int j1 = (int)((ins2 >> 13) & 1u);
            int j2 = (int)((ins2 >> 11) & 1u);
            int i1 = (j1 == s) ? 1 : 0;
            int i2 = (j2 == s) ? 1 : 0;
            uint32_t off_bits = ((uint32_t)s << 20) | ((uint32_t)i1 << 19) |
                                ((uint32_t)i2 << 18) | ((ins & 0x3Fu) << 12) |
                                ((ins2 & 0x7FFu) << 1);
            int32_t off = (int32_t)(off_bits << 11) >> 11;
            branch_direct(e, e->cur_pc + 4u + (uint32_t)off);
        }
        return;
    }
    if ((ins & 0xFBF0u) == 0xF240u || (ins & 0xFBF0u) == 0xF2C0u) {
        uint32_t i_bit = (ins >> 10) & 1u;
        uint32_t imm4 = ins & 0xFu;
        uint32_t imm3 = (ins2 >> 12) & 7u;
        int rd = (int)((ins2 >> 8) & 0xFu);
        uint32_t imm8 = ins2 & 0xFFu;
        uint32_t imm16 = (imm4 << 12) | (i_bit << 11) | (imm3 << 8) | imm8;
        if ((ins & 0xFBF0u) == 0xF240u) {
            e->r[rd] = imm16;
        } else {
            e->r[rd] = (reg_read(e, rd) & 0xFFFFu) | (imm16 << 16);
        }
        set_nz(e, e->r[rd]);
        return;
    }
    if ((ins & 0xF800u) == 0xF000u && ((ins >> 9) & 1u) == 0u) {
        exec_thumb2_modimm(e, ins, ins2);
        return;
    }
    note_unsupported(e, ins);
}

static void exec_thumb(Engine *e, uint32_t ins) {
    uint32_t top = ins >> 13;
    if (top == 0u && ((ins >> 11) & 3u) != 3u) { /* shift by imm / MOVS */
        int op = (int)((ins >> 11) & 3u);
        int imm = (int)((ins >> 6) & 0x1Fu);
        int rm = (int)((ins >> 3) & 7u);
        int rd = (int)(ins & 7u);
        uint32_t v = reg_read(e, rm);
        ShiftRes res = shift_imm(e, v, op, imm);
        e->r[rd] = res.value;
        set_nz(e, res.value);
        e->flag_c = res.carry;
    } else if (top == 0u) { /* add/subtract */
        int is_imm = (int)((ins >> 10) & 1u);
        int sub = (int)((ins >> 9) & 1u);
        int rn = (int)((ins >> 6) & 7u);
        int rm = (int)((ins >> 3) & 7u);
        int rd = (int)(ins & 7u);
        uint32_t operand2 = is_imm ? (uint32_t)rn : reg_read(e, rn);
        uint32_t operand1 = reg_read(e, rm);
        e->r[rd] = sub ? sub_op(e, operand1, operand2, 0u, 1)
                       : add_op(e, operand1, operand2, 0u, 1);
    } else if (top == 1u) { /* immediate mov/cmp/add/sub */
        int op = (int)((ins >> 11) & 3u);
        int rdn = (int)((ins >> 8) & 7u);
        uint32_t imm = ins & 0xFFu;
        switch (op) {
            case 0:
                e->r[rdn] = imm;
                set_nz(e, imm);
                e->flag_c = 0;
                break;
            case 1:
                (void)sub_op(e, reg_read(e, rdn), imm, 0u, 1);
                break;
            case 2:
                e->r[rdn] = add_op(e, reg_read(e, rdn), imm, 0u, 1);
                break;
            default:
                e->r[rdn] = sub_op(e, reg_read(e, rdn), imm, 0u, 1);
                break;
        }
    } else if ((ins & 0xFC00u) == 0x4000u) {
        exec_thumb_data_proc(e, ins);
    } else if ((ins & 0xFF00u) == 0x4700u) { /* BX / BLX register */
        int rm = (int)((ins >> 3) & 0xFu);
        uint32_t target = reg_read(e, rm);
        if (((ins >> 7) & 1u) == 1u) e->r[14] = e->r[15];
        reg_write(e, 15, target);
    } else if ((ins & 0xFC00u) == 0x4400u) {
        exec_thumb_high_reg(e, ins);
    } else if ((ins & 0xF800u) == 0x4800u) { /* LDR literal */
        int rt = (int)((ins >> 8) & 7u);
        uint32_t addr = ((e->cur_pc + 4u) & ~3u) + ((ins & 0xFFu) << 2);
        e->r[rt] = engine_mem_read32(e, addr);
    } else if ((ins & 0xF000u) == 0x5000u) {
        exec_thumb_ls_reg(e, ins);
    } else if ((ins & 0xE000u) == 0x6000u) {
        exec_thumb_ls_imm(e, ins, 0);
    } else if ((ins & 0xF000u) == 0x8000u) {
        exec_thumb_ls_imm(e, ins, 1);
    } else if ((ins & 0xF000u) == 0x9000u) { /* SP-relative */
        int load = (int)((ins >> 11) & 1u);
        int rt = (int)((ins >> 8) & 7u);
        uint32_t addr = reg_read(e, 13) + ((ins & 0xFFu) << 2);
        if (load) e->r[rt] = engine_mem_read32(e, addr);
        else engine_mem_write32(e, addr, reg_read(e, rt));
    } else if ((ins & 0xF000u) == 0xA000u) { /* ADR / ADD Rd, SP */
        int rd = (int)((ins >> 8) & 7u);
        uint32_t imm = (ins & 0xFFu) << 2;
        uint32_t base = (((ins >> 11) & 1u) == 0u)
                             ? ((e->cur_pc + 4u) & ~3u)
                             : reg_read(e, 13);
        e->r[rd] = base + imm;
    } else if ((ins & 0xF000u) == 0xB000u) {
        exec_thumb_misc(e, ins);
    } else if ((ins & 0xF000u) == 0xC000u) {
        exec_thumb_block(e, ins);
    } else if ((ins & 0xF000u) == 0xD000u) { /* conditional branch / SVC */
        int cond = (int)((ins >> 8) & 0xFu);
        if (cond == 15) {
            e->halted = 1;
            e->halt_reason = HALT_SVC;
            e->halt_imm = ins & 0xFFu;
            e->halt_pc = e->cur_pc;
        } else if (cond != 14 && cond_met(e, cond)) {
            int32_t off = (int32_t)(ins & 0xFFu);
            if ((off & 0x80) != 0) off -= 0x100;
            branch_direct(e, e->cur_pc + 4u + ((uint32_t)(off << 1)));
        }
    } else if (top == 7u) { /* unconditional branch */
        int32_t off = (int32_t)(ins & 0x7FFu);
        if ((off & 0x400) != 0) off -= 0x800;
        branch_direct(e, e->cur_pc + 4u + ((uint32_t)(off << 1)));
    } else {
        note_unsupported(e, ins);
    }
}

/* ================= ARM ================= */

static void exec_mul(Engine *e, uint32_t ins) {
    int accumulate = (int)((ins >> 21) & 1u);
    int set_flags = (int)((ins >> 20) & 1u);
    int rd = (int)((ins >> 16) & 0xFu);
    int rn = (int)((ins >> 12) & 0xFu);
    int rs = (int)((ins >> 8) & 0xFu);
    int rm = (int)(ins & 0xFu);
    uint32_t v = reg_read(e, rm) * reg_read(e, rs);
    if (accumulate) v += reg_read(e, rn);
    reg_write(e, rd, v);
    if (set_flags) set_nz(e, v);
}

static void exec_mul_long(Engine *e, uint32_t ins) {
    int is_unsigned = ((ins >> 22) & 1u) == 0u;
    int accumulate = (int)((ins >> 21) & 1u);
    int set_flags = (int)((ins >> 20) & 1u);
    int rd_hi = (int)((ins >> 16) & 0xFu);
    int rd_lo = (int)((ins >> 12) & 0xFu);
    int rs = (int)((ins >> 8) & 0xFu);
    int rm = (int)(ins & 0xFu);
    uint64_t product;
    if (is_unsigned) {
        product = (uint64_t)reg_read(e, rm) * (uint64_t)reg_read(e, rs);
    } else {
        product = (uint64_t)((int64_t)(int32_t)reg_read(e, rm) *
                             (int64_t)(int32_t)reg_read(e, rs));
    }
    if (accumulate) {
        uint64_t lo = (uint64_t)reg_read(e, rd_lo);
        uint64_t hi = (uint64_t)reg_read(e, rd_hi);
        product += (hi << 32) | lo;
    }
    reg_write(e, rd_lo, (uint32_t)product);
    reg_write(e, rd_hi, (uint32_t)(product >> 32));
    if (set_flags) {
        e->flag_n = (product & 0x8000000000000000ull) != 0u;
        e->flag_z = (product == 0u);
    }
}

static void exec_swap(Engine *e, uint32_t ins) {
    int byte_op = (int)((ins >> 22) & 1u);
    int rn = (int)((ins >> 16) & 0xFu);
    int rd = (int)((ins >> 12) & 0xFu);
    int rm = (int)(ins & 0xFu);
    uint32_t addr = reg_read(e, rn);
    uint32_t value = reg_read(e, rm);
    uint32_t old = byte_op ? engine_mem_read8(e, addr) : engine_mem_read32(e, addr);
    if (byte_op) engine_mem_write8(e, addr, value);
    else engine_mem_write32(e, addr, value);
    reg_write(e, rd, old);
}

static void exec_arm_data_proc(Engine *e, uint32_t ins) {
    int imm_flag = (int)((ins >> 25) & 1u);
    int opcode = (int)((ins >> 21) & 0xFu);
    int set_flags = (int)((ins >> 20) & 1u);
    int rn = (int)((ins >> 16) & 0xFu);
    int rd = (int)((ins >> 12) & 0xFu);
    uint32_t operand2;
    int shifter_carry = e->flag_c;
    if (imm_flag) {
        uint32_t imm8 = ins & 0xFFu;
        uint32_t rot = ((ins >> 8) & 0xFu) << 1;
        operand2 = (rot == 0u) ? imm8 : ((imm8 >> rot) | (imm8 << (32u - rot)));
        if (rot != 0u) shifter_carry = (int)(operand2 >> 31);
    } else if ((ins & 0x10u) != 0u) {
        int rm = (int)(ins & 0xFu);
        int rs = (int)((ins >> 8) & 0xFu);
        int type = (int)((ins >> 5) & 3u);
        ShiftRes s = shift_reg(e, reg_read(e, rm), type, (int)reg_read(e, rs));
        operand2 = s.value;
        shifter_carry = s.carry;
    } else {
        int rm = (int)(ins & 0xFu);
        int type = (int)((ins >> 5) & 3u);
        int amount = (int)((ins >> 7) & 0x1Fu);
        ShiftRes s = (type == 3 && amount == 0)
                         ? rrx_shift(e, reg_read(e, rm))
                         : shift_imm(e, reg_read(e, rm), type, amount);
        operand2 = s.value;
        shifter_carry = s.carry;
    }
    uint32_t a = reg_read(e, rn);
    int is_test = (opcode >= 8 && opcode <= 11);
    int do_flags = set_flags || is_test;
    (void)do_flags;
    uint32_t result = 0;
    switch (opcode) {
        case 0: result = a & operand2; break;
        case 1: result = a ^ operand2; break;
        case 2: result = sub_op(e, a, operand2, 0u, 0); break;
        case 3: result = sub_op(e, operand2, a, 0u, 0); break;
        case 4: result = add_op(e, a, operand2, 0u, 0); break;
        case 5: result = add_op(e, a, operand2, (uint32_t)e->flag_c, 0); break;
        case 6: result = sub_op(e, a, operand2, e->flag_c ? 0u : 1u, 0); break;
        case 7: result = sub_op(e, operand2, a, e->flag_c ? 0u : 1u, 0); break;
        case 8: result = a & operand2; break;
        case 9: result = a ^ operand2; break;
        case 10: result = sub_op(e, a, operand2, 0u, 0); break;
        case 11: result = add_op(e, a, operand2, 0u, 0); break;
        case 12: result = a | operand2; break;
        case 13: result = operand2; break;
        case 14: result = a & ~operand2; break;
        default: result = ~operand2; break;
    }
    if (is_test) {
        if (opcode == 8 || opcode == 9) {
            set_nz(e, result);
            e->flag_c = shifter_carry;
        } else if (opcode == 10) {
            (void)sub_op(e, a, operand2, 0u, 1);
        } else {
            (void)add_op(e, a, operand2, 0u, 1);
        }
        return;
    }
    if (rd == 15) {
        reg_write(e, 15, result);
        return;
    }
    e->r[rd] = result;
    if (set_flags) {
        switch (opcode) {
            case 2: (void)sub_op(e, a, operand2, 0u, 1); break;
            case 3: (void)sub_op(e, operand2, a, 0u, 1); break;
            case 4: (void)add_op(e, a, operand2, 0u, 1); break;
            case 5: (void)add_op(e, a, operand2, (uint32_t)e->flag_c, 1); break;
            case 6: (void)sub_op(e, a, operand2, e->flag_c ? 0u : 1u, 1); break;
            case 7: (void)sub_op(e, operand2, a, e->flag_c ? 0u : 1u, 1); break;
            case 11: (void)add_op(e, a, operand2, 0u, 1); break;
            default:
                set_nz(e, result);
                e->flag_c = shifter_carry;
                break;
        }
    }
}

static void exec_arm_load_store(Engine *e, uint32_t ins) {
    int reg_offset = (int)((ins >> 25) & 1u);
    int pre = (int)((ins >> 24) & 1u);
    int up = (int)((ins >> 23) & 1u);
    int byte_op = (int)((ins >> 22) & 1u);
    int writeback = (int)((ins >> 21) & 1u);
    int load = (int)((ins >> 20) & 1u);
    int rn = (int)((ins >> 16) & 0xFu);
    int rd = (int)((ins >> 12) & 0xFu);
    uint32_t offset;
    if (reg_offset) {
        int shift_type = (int)((ins >> 5) & 3u);
        int shift_amt = (int)((ins >> 7) & 0x1Fu);
        offset = shift_imm(e, reg_read(e, (int)(ins & 0xFu)), shift_type, shift_amt).value;
    } else {
        offset = ins & 0xFFFu;
    }
    uint32_t base = reg_read(e, rn);
    uint32_t addr = pre ? (up ? base + offset : base - offset) : base;
    if (load) {
        uint32_t v = byte_op ? engine_mem_read8(e, addr) : engine_mem_read32(e, addr);
        reg_write(e, rd, v);
    } else {
        uint32_t v = reg_read(e, rd);
        if (byte_op) engine_mem_write8(e, addr, v);
        else engine_mem_write32(e, addr, v);
    }
    if (writeback || !pre) {
        uint32_t new_base = up ? base + offset : base - offset;
        if (rn == 15) reg_write(e, 15, new_base);
        else if (!(load && rd == rn)) e->r[rn] = new_base;
    }
}

static void exec_extra_load_store(Engine *e, uint32_t ins) {
    int pre = (int)((ins >> 24) & 1u);
    int up = (int)((ins >> 23) & 1u);
    int imm_offset = (int)((ins >> 22) & 1u);
    int writeback = (int)((ins >> 21) & 1u);
    int load = (int)((ins >> 20) & 1u);
    int rn = (int)((ins >> 16) & 0xFu);
    int rd = (int)((ins >> 12) & 0xFu);
    int sh = (int)((ins >> 5) & 3u);
    uint32_t offset = imm_offset
                          ? ((((ins >> 8) & 0xFu) << 4) | (ins & 0xFu))
                          : reg_read(e, (int)(ins & 0xFu));
    uint32_t base = reg_read(e, rn);
    uint32_t addr = pre ? (up ? base + offset : base - offset) : base;
    if (sh == 1) { /* halfword */
        if (load) reg_write(e, rd, engine_mem_read16(e, addr));
        else engine_mem_write16(e, addr, reg_read(e, rd));
    } else if (sh == 2) { /* LDRSB / LDRD */
        if (load) {
            reg_write(e, rd, (uint32_t)load_byte_signed(e, addr));
        } else {
            int lo = rd & 0xE;
            engine_mem_write32(e, addr, reg_read(e, lo));
            engine_mem_write32(e, addr + 4u, reg_read(e, lo + 1));
        }
    } else { /* LDRSH / STRD */
        if (load) {
            reg_write(e, rd, (uint32_t)load_half_signed(e, addr));
        } else {
            int lo = rd & 0xE;
            engine_mem_write32(e, addr, reg_read(e, lo));
            engine_mem_write32(e, addr + 4u, reg_read(e, lo + 1));
        }
    }
    if (writeback || !pre) {
        uint32_t new_base = up ? base + offset : base - offset;
        if (rn == 15) reg_write(e, 15, new_base);
        else if (!(load && rd == rn)) e->r[rn] = new_base;
    }
}

static void exec_arm_block(Engine *e, uint32_t ins) {
    int pre = (int)((ins >> 24) & 1u);
    int up = (int)((ins >> 23) & 1u);
    int writeback = (int)((ins >> 21) & 1u);
    int load = (int)((ins >> 20) & 1u);
    int rn = (int)((ins >> 16) & 0xFu);
    uint32_t list = ins & 0xFFFFu;
    uint32_t count = 0;
    for (int i = 0; i < 16; i++) {
        if ((list >> i) & 1u) count++;
    }
    if (count == 0u) return;
    uint32_t base = reg_read(e, rn);
    uint32_t start_addr;
    if (up && !pre) start_addr = base;
    else if (up && pre) start_addr = base + 4u;
    else if (!up && !pre) start_addr = base - count * 4u + 4u;
    else start_addr = base - count * 4u;
    uint32_t addr = start_addr;
    uint32_t pc_value = 0;
    int has_pc = 0;
    if (load) {
        for (int i = 0; i < 16; i++) {
            if ((list >> i) & 1u) {
                uint32_t v = engine_mem_read32(e, addr);
                if (i == 15) { pc_value = v; has_pc = 1; }
                else e->r[i] = v;
                addr += 4u;
            }
        }
    } else {
        for (int i = 0; i < 16; i++) {
            if ((list >> i) & 1u) {
                engine_mem_write32(e, addr, e->r[i]);
                addr += 4u;
            }
        }
    }
    if (writeback && rn != 15 && (!load || ((list >> rn) & 1u) == 0u)) {
        e->r[rn] = up ? base + count * 4u : base - count * 4u;
    }
    if (has_pc) reg_write(e, 15, pc_value);
}

static void exec_arm(Engine *e, uint32_t ins) {
    uint32_t cond = ins >> 28;
    if (cond == 15u) {
        if (((ins >> 25) & 7u) == 5u) { /* BLX immediate */
            uint32_t h = (ins >> 24) & 1u;
            int32_t off = (int32_t)(ins & 0xFFFFFFu);
            if ((off & 0x800000) != 0) off -= 0x1000000;
            e->r[14] = e->cur_pc + 4u;
            e->thumb = 1;
            e->r[15] = e->cur_pc + 8u + ((uint32_t)(off << 2)) + (h << 1);
        }
        return;
    }
    if (!cond_met(e, (int)cond)) return;

    if ((ins & 0x0FFFFFF0u) == 0x012FFF10u || (ins & 0x0FFFFFF0u) == 0x012FFF30u) {
        int rm = (int)(ins & 0xFu);
        uint32_t target = reg_read(e, rm);
        if ((ins & 0x0FFFFFF0u) == 0x012FFF30u) e->r[14] = e->cur_pc + 4u;
        reg_write(e, 15, target);
        return;
    }

    uint32_t bits27_25 = (ins >> 25) & 7u;
    uint32_t b7 = (ins >> 7) & 1u;
    uint32_t b4 = (ins >> 4) & 1u;

    if (bits27_25 == 0u && b7 == 1u && b4 == 1u) {
        if ((ins & 0x0FC000F0u) == 0x00000090u) { exec_mul(e, ins); return; }
        if ((ins & 0x0F8000F0u) == 0x00800090u) { exec_mul_long(e, ins); return; }
        if ((ins & 0x0FB00FF0u) == 0x01000090u) { exec_swap(e, ins); return; }
    }

    switch (bits27_25) {
        case 0:
        case 1:
            if (bits27_25 == 0u && b7 == 1u && b4 == 1u && ((ins >> 5) & 3u) != 0u) {
                exec_extra_load_store(e, ins);
            } else {
                exec_arm_data_proc(e, ins);
            }
            break;
        case 2:
        case 3:
            exec_arm_load_store(e, ins);
            break;
        case 4:
            exec_arm_block(e, ins);
            break;
        case 5: { /* B / BL */
            int link = (int)((ins >> 24) & 1u);
            int32_t off = (int32_t)(ins & 0xFFFFFFu);
            if ((off & 0x800000) != 0) off -= 0x1000000;
            if (link) e->r[14] = e->cur_pc + 4u;
            branch_direct(e, e->cur_pc + 8u + ((uint32_t)(off << 2)));
            break;
        }
        case 6:
            note_unsupported(e, ins);
            break;
        default:
            if (((ins >> 24) & 0xFu) == 0xFu) {
                e->halted = 1;
                e->halt_reason = HALT_SVC;
                e->halt_imm = ins & 0xFFFFFFu;
                e->halt_pc = e->cur_pc;
            } else {
                note_unsupported(e, ins);
            }
            break;
    }
}

/* ================= step / run ================= */

static void engine_step(Engine *e) {
    e->instructions++;
    uint32_t pc = e->r[15] & ~1u;
    e->cur_pc = pc;
    if (pc >= IDLE_ADDR && pc < IDLE_END) {
        e->halted = 1;
        e->halt_reason = HALT_GUEST_RETURNED;
        return;
    }
    if (pc >= API_BASE && pc < API_END) {
        if (e->trap != NULL) e->trap(e->trap_ctx, e, pc - API_BASE);
        return;
    }
    if (pc == 0u) {
        e->halted = 1;
        e->halt_reason = HALT_PC0;
        return;
    }
    if (e->thumb) {
        uint32_t ins = engine_mem_read16(e, pc);
        int is32 = (ins & 0xF800u) == 0xE800u || (ins & 0xF800u) == 0xF000u ||
                   (ins & 0xF800u) == 0xF800u;
        if (is32) {
            uint32_t ins2 = engine_mem_read16(e, pc + 2u);
            e->r[15] = pc + 4u;
            exec_thumb2(e, ins, ins2);
        } else {
            e->r[15] = pc + 2u;
            exec_thumb(e, ins);
        }
    } else {
        e->r[15] = pc + 4u;
        exec_arm(e, engine_mem_read32(e, pc));
    }
}

int engine_run_slice(Engine *e, int max_instructions) {
    int n = 0;
    while (n < max_instructions && !e->halted) {
        engine_step(e);
        n++;
    }
    return n;
}

/* ================= lifecycle / state ================= */

Engine *engine_create(void) {
    Engine *e = (Engine *)calloc(1, sizeof(Engine));
    if (e == NULL) return NULL;
    e->keys = (int32_t *)malloc(INIT_CAP * sizeof(int32_t));
    e->vals = (uint8_t **)calloc(INIT_CAP, sizeof(uint8_t *));
    memset(e->keys, 0xFF, INIT_CAP * sizeof(int32_t));
    e->mask = INIT_CAP - 1u;
    memset(e->cache_tags, 0xFF, sizeof(e->cache_tags));
    return e;
}

void engine_destroy(Engine *e) {
    if (e == NULL) return;
    for (uint32_t i = 0; i <= e->mask; i++) free(e->vals[i]);
    free(e->keys);
    free(e->vals);
    free(e);
}

void engine_set_api_trap(Engine *e, ApiTrapFn fn, void *ctx) {
    e->trap = fn;
    e->trap_ctx = ctx;
}

void engine_cpu_get(Engine *e, CpuState *out) {
    memcpy(out->r, e->r, sizeof(out->r));
    out->thumb = e->thumb;
    out->flag_n = e->flag_n;
    out->flag_z = e->flag_z;
    out->flag_c = e->flag_c;
    out->flag_v = e->flag_v;
    out->halted = e->halted;
    out->halt_reason = e->halt_reason;
    out->halt_imm = e->halt_imm;
    out->halt_pc = e->halt_pc;
    out->instructions = e->instructions;
    out->unsupported_kind = e->unsup_kind;
    out->unsupported_pc = e->unsup_pc;
    out->unsupported_total = e->unsup_total;
}

void engine_cpu_set(Engine *e, const CpuState *in) {
    memcpy(e->r, in->r, sizeof(e->r));
    e->thumb = in->thumb;
    e->flag_n = in->flag_n;
    e->flag_z = in->flag_z;
    e->flag_c = in->flag_c;
    e->flag_v = in->flag_v;
    e->halted = in->halted;
    e->halt_reason = in->halt_reason;
    e->halt_imm = in->halt_imm;
    e->halt_pc = in->halt_pc;
    /* instructions / unsupported counters stay owned by the engine */
}

void engine_cpu_reset(Engine *e) {
    memset(e->r, 0, sizeof(e->r));
    e->thumb = 0;
    e->flag_n = e->flag_z = e->flag_c = e->flag_v = 0;
    e->halted = 0;
    e->halt_reason = HALT_NONE;
    e->halt_imm = 0;
    e->halt_pc = 0;
    e->cur_pc = 0;
}
