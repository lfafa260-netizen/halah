#pragma once

#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Halt reason codes shared with the Kotlin facade. */
enum {
    HALT_NONE = 0,
    HALT_GUEST_RETURNED = 1, /* fetched IDLE_ADDR */
    HALT_EXIT = 2,           /* host requested exit from an API trap */
    HALT_PC0 = 3,            /* fetched address 0 */
    HALT_SVC = 4,
    HALT_BKPT = 5
};

typedef struct Engine Engine;

/* Called when the guest fetches an address inside the API slot region.
 * The host synchronizes registers in/out around its vm_* dispatch. */
typedef void (*ApiTrapFn)(void *ctx, Engine *eng, uint32_t slot_offset);

Engine *engine_create(void);
void engine_destroy(Engine *eng);

void engine_set_api_trap(Engine *eng, ApiTrapFn fn, void *ctx);

/* ---- guest memory (sparse 4 KiB pages, same semantics as the Kotlin version) ---- */
void engine_mem_clear(Engine *eng);
void engine_mem_protect_word(Engine *eng, uint32_t addr, uint32_t value);
uint32_t engine_mem_read8(Engine *eng, uint32_t addr);
uint32_t engine_mem_read16(Engine *eng, uint32_t addr);
uint32_t engine_mem_read32(Engine *eng, uint32_t addr);
void engine_mem_write8(Engine *eng, uint32_t addr, uint32_t value);
void engine_mem_write16(Engine *eng, uint32_t addr, uint32_t value);
void engine_mem_write32(Engine *eng, uint32_t addr, uint32_t value);
void engine_mem_read_bytes(Engine *eng, uint32_t addr, uint8_t *dst, uint32_t len);
void engine_mem_write_bytes(Engine *eng, uint32_t addr, const uint8_t *src, uint32_t len);
void engine_mem_fill_zero(Engine *eng, uint32_t addr, uint32_t len);
void engine_mem_read_shorts(Engine *eng, uint32_t addr, int16_t *dst, uint32_t count);
void engine_mem_write_shorts(Engine *eng, uint32_t addr, const int16_t *src, uint32_t count);

/* ---- CPU state exchange with the host ---- */
typedef struct {
    uint32_t r[16];
    int thumb;
    int flag_n;
    int flag_z;
    int flag_c;
    int flag_v;
    int halted;
    int halt_reason; /* HALT_* */
    uint32_t halt_imm;
    uint32_t halt_pc;
    uint64_t instructions;
    uint32_t unsupported_kind; /* last unsupported encoding */
    uint32_t unsupported_pc;
    uint64_t unsupported_total;
} CpuState;

void engine_cpu_get(Engine *eng, CpuState *out);
void engine_cpu_set(Engine *eng, const CpuState *in); /* instructions field is ignored on set */
void engine_cpu_reset(Engine *eng); /* does not reset the instruction counter (host parity) */

/* Run up to max_instructions steps. Returns the number executed.
 * Stops early when the guest returns to IDLE, halts, or the host marks
 * halted from an API trap. */
int engine_run_slice(Engine *eng, int max_instructions);

#ifdef __cplusplus
}
#endif
