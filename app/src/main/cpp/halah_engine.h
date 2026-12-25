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

/* ---- 2D operations on RGB565 guest surfaces (rendering fast paths) ---- */

/* One layer for engine_compose: 565 pixels live in guest RAM at addr. */
typedef struct {
    int32_t x;
    int32_t y;
    uint32_t w;
    uint32_t h;
    uint32_t addr;
    int32_t key;   /* transparent 565 color, or -1 for fully opaque */
    uint32_t alpha; /* opacity scale 1..255 (255 = none) */
} ComposeLayer;

/* Composite layers (in order) over the ARGB8888 buffer argb[sw*sh].
 * full_clear != 0 first fills the buffer opaque black. Pixels equal to a
 * layer's key color are skipped (underlying content shows through); key=-1
 * layers are fully opaque, including 0x0000 pixels. Partial flushes pass
 * full_clear=0 so previously composed layers stay visible.
 * prev (may be NULL) is the previously presented frame: change detection
 * compares the newly composed pixels against it, so an unchanged frame
 * reports no change even after a full clear+repaint. Without prev, changes
 * are tracked against the buffer's own evolving content.
 * Returns 1 if any pixel changed; first_row and last_row then bound the
 * changed rows (untouched when nothing changed). */
int engine_compose(Engine *eng, int32_t *argb, const int32_t *prev,
                   uint32_t sw, uint32_t sh,
                   int full_clear, const ComposeLayer *layers, uint32_t count,
                   uint32_t *first_row, uint32_t *last_row);

/* Copy/blend a rectangle between 565 surfaces in guest RAM (already
 * clipped by the caller). key=-1 disables keying; alpha=255 copies/blends
 * fully. Row copies bypass the protected word unless the destination
 * overlaps it, in which case pixels go through the guarded write path. */
void engine_blit565(Engine *eng, uint32_t dst, uint32_t dst_stride,
                    uint32_t src, uint32_t src_stride,
                    uint32_t dx, uint32_t dy, uint32_t sx, uint32_t sy,
                    uint32_t w, uint32_t h, int32_t key, uint32_t alpha);

/* Fill a rectangle of a 565 surface with a solid color (already clipped). */
void engine_fill565(Engine *eng, uint32_t addr, uint32_t stride,
                    uint32_t x, uint32_t y, uint32_t w, uint32_t h,
                    uint32_t color565);

/* Copy a rectangle of a host-side 565 buffer into guest RAM (used to push
 * host-drawn layer pixels). src is the full host buffer with src_stride
 * pixels per row. */
void engine_push_shorts_rect(Engine *eng, uint32_t addr, uint32_t dst_stride,
                             const int16_t *src, uint32_t src_stride,
                             uint32_t x, uint32_t y, uint32_t w, uint32_t h);

/* Horizontally mirrored blit: dst(dx+i, dy+j) = src(sx+w-1-i, sy+j).
 * Already clipped by the caller. */
void engine_mirror565(Engine *eng, uint32_t dst, uint32_t dst_stride,
                      uint32_t src, uint32_t src_stride,
                      uint32_t dx, uint32_t dy, uint32_t sx, uint32_t sy,
                      uint32_t w, uint32_t h);

#ifdef __cplusplus
}
#endif
