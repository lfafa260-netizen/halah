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

/* ================= 2D surface operations ================= */

static int protected_overlaps(Engine *e, uint64_t addr, uint64_t bytes) {
    return e->has_protected && (uint64_t)e->protected_addr >= addr &&
           (uint64_t)e->protected_addr < addr + bytes;
}

static const uint8_t *page_ptr_read(Engine *e, uint32_t addr, uint32_t n) {
    uint32_t off = addr & PAGE_MASK;
    if (off + n > PAGE_SIZE) return NULL;
    uint8_t *p = page_for_read(e, (int32_t)(addr >> 12));
    return p != NULL ? p + off : NULL;
}

static uint8_t *page_ptr_write(Engine *e, uint32_t addr, uint32_t n) {
    uint32_t off = addr & PAGE_MASK;
    if (off + n > PAGE_SIZE) return NULL;
    return page_for_write(e, (int32_t)(addr >> 12)) + off;
}

/* Guest-to-guest byte copy across pages (destination already verified not
 * to overlap the protected word). */
static void mem_copy_guest(Engine *e, uint32_t dst, uint32_t src, uint32_t n) {
    while (n > 0u) {
        uint32_t soff = src & PAGE_MASK;
        uint32_t doff = dst & PAGE_MASK;
        uint32_t chunk = PAGE_SIZE - (soff > doff ? soff : doff);
        if (chunk > n) chunk = n;
        const uint8_t *sp = page_ptr_read(e, src, chunk);
        uint8_t *dp = page_ptr_write(e, dst, chunk);
        if (dp != NULL) {
            if (sp != NULL) memcpy(dp, sp, chunk);
            else memset(dp, 0, chunk);
        }
        src += chunk;
        dst += chunk;
        n -= chunk;
    }
}

static void fill_row16(Engine *e, uint32_t addr, uint32_t pixels, uint32_t color) {
    while (pixels > 0u) {
        uint32_t off = addr & PAGE_MASK;
        uint32_t room = (PAGE_SIZE - off) / 2u;
        uint32_t chunk = pixels < room ? pixels : room;
        uint8_t *p = page_for_write(e, (int32_t)(addr >> 12)) + off;
        if ((off & 1u) == 0u) {
            uint16_t *p16 = (uint16_t *)p;
            uint16_t c = (uint16_t)color;
            for (uint32_t i = 0; i < chunk; i++) p16[i] = c;
        } else {
            uint8_t lo = (uint8_t)color;
            uint8_t hi = (uint8_t)(color >> 8);
            for (uint32_t i = 0; i < chunk; i++) {
                p[i * 2u] = lo;
                p[i * 2u + 1u] = hi;
            }
        }
        addr += chunk * 2u;
        pixels -= chunk;
    }
}

void engine_fill565(Engine *e, uint32_t addr, uint32_t stride,
                    uint32_t x, uint32_t y, uint32_t w, uint32_t h,
                    uint32_t color565) {
    if (w == 0u || h == 0u || stride == 0u) return;
    uint32_t base = addr + (y * stride + x) * 2u;
    uint64_t span = (uint64_t)(h - 1u) * stride * 2u + (uint64_t)w * 2u;
    if (protected_overlaps(e, base, span)) {
        for (uint32_t row = 0; row < h; row++) {
            uint32_t a = base + row * stride * 2u;
            for (uint32_t col = 0; col < w; col++) {
                engine_mem_write16(e, a + col * 2u, color565);
            }
        }
        return;
    }
    for (uint32_t row = 0; row < h; row++) {
        fill_row16(e, base + row * stride * 2u, w, color565);
    }
}

void engine_push_shorts_rect(Engine *e, uint32_t addr, uint32_t dst_stride,
                             const int16_t *src, uint32_t src_stride,
                             uint32_t x, uint32_t y, uint32_t w, uint32_t h) {
    if (w == 0u || h == 0u || src == NULL) return;
    uint32_t base = addr + (y * dst_stride + x) * 2u;
    uint64_t span = (uint64_t)(h - 1u) * dst_stride * 2u + (uint64_t)w * 2u;
    if (protected_overlaps(e, base, span)) {
        for (uint32_t row = 0; row < h; row++) {
            uint32_t a = base + row * dst_stride * 2u;
            const int16_t *srow = src + (y + row) * src_stride + x;
            for (uint32_t col = 0; col < w; col++) {
                engine_mem_write16(e, a + col * 2u, (uint32_t)(uint16_t)srow[col]);
            }
        }
        return;
    }
    for (uint32_t row = 0; row < h; row++) {
        uint32_t dst_row = base + row * dst_stride * 2u;
        const uint8_t *srow = (const uint8_t *)(src + (y + row) * src_stride + x);
        uint32_t remaining = w * 2u;
        while (remaining > 0u) {
            uint32_t off = dst_row & PAGE_MASK;
            uint32_t chunk = PAGE_SIZE - off;
            if (chunk > remaining) chunk = remaining;
            uint8_t *dp = page_ptr_write(e, dst_row, chunk);
            if (dp != NULL) memcpy(dp, srow, chunk);
            dst_row += chunk;
            srow += chunk;
            remaining -= chunk;
        }
    }
}

static void read_guest_into(Engine *e, uint8_t *dst, uint32_t src, uint32_t n) {
    while (n > 0u) {
        uint32_t off = src & PAGE_MASK;
        uint32_t chunk = PAGE_SIZE - off;
        if (chunk > n) chunk = n;
        const uint8_t *sp = page_ptr_read(e, src, chunk);
        if (sp != NULL) memcpy(dst, sp, chunk);
        else memset(dst, 0, chunk);
        dst += chunk;
        src += chunk;
        n -= chunk;
    }
}

static void write_guest_from(Engine *e, uint32_t dst, const uint8_t *src, uint32_t n) {
    while (n > 0u) {
        uint32_t off = dst & PAGE_MASK;
        uint32_t chunk = PAGE_SIZE - off;
        if (chunk > n) chunk = n;
        uint8_t *dp = page_ptr_write(e, dst, chunk);
        if (dp != NULL) memcpy(dp, src, chunk);
        dst += chunk;
        src += chunk;
        n -= chunk;
    }
}

void engine_mirror565(Engine *e, uint32_t dst, uint32_t dst_stride,
                      uint32_t src, uint32_t src_stride,
                      uint32_t dx, uint32_t dy, uint32_t sx, uint32_t sy,
                      uint32_t w, uint32_t h) {
    if (w == 0u || h == 0u) return;
    uint32_t dst_base = dst + (dy * dst_stride + dx) * 2u;
    uint64_t dst_span = (uint64_t)(h - 1u) * dst_stride * 2u + (uint64_t)w * 2u;
    if (protected_overlaps(e, dst_base, dst_span)) {
        for (uint32_t row = 0; row < h; row++) {
            for (uint32_t col = 0; col < w; col++) {
                uint32_t v = engine_mem_read16(
                    e, src + ((sy + row) * src_stride + (sx + w - 1u - col)) * 2u);
                engine_mem_write16(e, dst_base + (row * dst_stride + col) * 2u, v);
            }
        }
        return;
    }
    uint8_t *buf = (uint8_t *)malloc((size_t)w * 2u);
    if (buf == NULL) return;
    for (uint32_t row = 0; row < h; row++) {
        read_guest_into(e, buf, src + ((sy + row) * src_stride + sx) * 2u, w * 2u);
        /* reverse the 16-bit pixels in place */
        for (uint32_t i = 0; i < w / 2u; i++) {
            uint32_t a = i * 2u;
            uint32_t b = (w - 1u - i) * 2u;
            uint8_t t0 = buf[a];
            uint8_t t1 = buf[a + 1u];
            buf[a] = buf[b];
            buf[a + 1u] = buf[b + 1u];
            buf[b] = t0;
            buf[b + 1u] = t1;
        }
        write_guest_from(e, dst_base + row * dst_stride * 2u, buf, w * 2u);
    }
    free(buf);
}

static uint32_t mix565(uint32_t a, uint32_t b, uint32_t alpha, uint32_t max_v) {
    uint32_t v = (a * alpha + b * (255u - alpha)) / 255u;
    return v > max_v ? max_v : v;
}

void engine_blit565(Engine *e, uint32_t dst, uint32_t dst_stride,
                    uint32_t src, uint32_t src_stride,
                    uint32_t dx, uint32_t dy, uint32_t sx, uint32_t sy,
                    uint32_t w, uint32_t h, int32_t key, uint32_t alpha) {
    if (w == 0u || h == 0u) return;
    uint32_t dst_base = dst + (dy * dst_stride + dx) * 2u;
    uint32_t src_base = src + (sy * src_stride + sx) * 2u;
    uint64_t dst_span = (uint64_t)(h - 1u) * dst_stride * 2u + (uint64_t)w * 2u;
    int guarded = protected_overlaps(e, dst_base, dst_span);
    if (key < 0 && alpha >= 255u && !guarded) {
        for (uint32_t row = 0; row < h; row++) {
            mem_copy_guest(e, dst_base + row * dst_stride * 2u,
                           src_base + row * src_stride * 2u, w * 2u);
        }
        return;
    }
    for (uint32_t row = 0; row < h; row++) {
        uint32_t srow = src_base + row * src_stride * 2u;
        uint32_t drow = dst_base + row * dst_stride * 2u;
        const uint8_t *sp = page_ptr_read(e, srow, w * 2u);
        for (uint32_t col = 0; col < w; col++) {
            uint32_t over = sp != NULL
                                ? ((uint32_t)sp[col * 2u] | ((uint32_t)sp[col * 2u + 1u] << 8))
                                : engine_mem_read16(e, srow + col * 2u);
            if (key >= 0 && (int32_t)over == key) continue;
            uint32_t value = over;
            if (alpha < 255u) {
                uint32_t under = engine_mem_read16(e, drow + col * 2u);
                uint32_t r = mix565((over >> 11) & 31u, (under >> 11) & 31u, alpha, 31u);
                uint32_t g = mix565((over >> 5) & 63u, (under >> 5) & 63u, alpha, 63u);
                uint32_t b = mix565(over & 31u, under & 31u, alpha, 31u);
                value = (r << 11) | (g << 5) | b;
            }
            engine_mem_write16(e, drow + col * 2u, value);
        }
    }
}

static inline uint32_t expand565(uint32_t v, uint32_t alpha) {
    uint32_t r5 = (v >> 11) & 31u;
    uint32_t g6 = (v >> 5) & 63u;
    uint32_t b5 = v & 31u;
    if (alpha != 255u) {
        r5 = r5 * alpha / 255u;
        g6 = g6 * alpha / 255u;
        b5 = b5 * alpha / 255u;
    }
    uint32_t r = (r5 << 3) | (r5 >> 2);
    uint32_t g = (g6 << 2) | (g6 >> 5);
    uint32_t b = (b5 << 3) | (b5 >> 2);
    return 0xFF000000u | (r << 16) | (g << 8) | b;
}

int engine_compose(Engine *e, int32_t *argb, const int32_t *prev,
                   uint32_t sw, uint32_t sh,
                   int full_clear, const ComposeLayer *layers, uint32_t count,
                   uint32_t *first_row, uint32_t *last_row) {
    uint32_t first = 0xFFFFFFFFu;
    uint32_t last = 0;
    int changed = 0;
    if (full_clear) {
        for (uint32_t row = 0; row < sh; row++) {
            uint32_t base = row * sw;
            for (uint32_t col = 0; col < sw; col++) {
                uint32_t idx = base + col;
                uint32_t old = (uint32_t)argb[idx];
                argb[idx] = (int32_t)0xFF000000u;
                if (prev == NULL && old != 0xFF000000u) {
                    changed = 1;
                    if (row < first) first = row;
                    last = row;
                }
            }
        }
    }
    for (uint32_t li = 0; li < count; li++) {
        const ComposeLayer *layer = &layers[li];
        if (layer->w == 0u || layer->h == 0u || layer->addr == 0u) continue;
        int32_t row_start = layer->y < 0 ? -layer->y : 0;
        int32_t row_end = (int32_t)layer->h;
        int32_t bottom = (int32_t)sh - layer->y;
        if (row_end > bottom) row_end = bottom;
        int32_t col_start = layer->x < 0 ? -layer->x : 0;
        int32_t col_end = (int32_t)layer->w;
        int32_t right = (int32_t)sw - layer->x;
        if (col_end > right) col_end = right;
        if (row_start >= row_end || col_start >= col_end) continue;
        for (int32_t row = row_start; row < row_end; row++) {
            uint32_t src_row = layer->addr +
                               ((uint32_t)row * layer->w + (uint32_t)col_start) * 2u;
            uint32_t cols = (uint32_t)(col_end - col_start);
            uint32_t dst_base = (uint32_t)(layer->y + row) * sw +
                                (uint32_t)(layer->x + col_start);
            const uint8_t *sp = page_ptr_read(e, src_row, cols * 2u);
            for (uint32_t col = 0; col < cols; col++) {
                uint32_t v = sp != NULL
                                 ? ((uint32_t)sp[col * 2u] | ((uint32_t)sp[col * 2u + 1u] << 8))
                                 : engine_mem_read16(e, src_row + col * 2u);
                if (layer->key >= 0 && (int32_t)v == layer->key) continue;
                uint32_t nv = expand565(v, layer->alpha);
                uint32_t idx = dst_base + col;
                uint32_t against = (uint32_t)argb[idx];
                argb[idx] = (int32_t)nv;
                if (prev == NULL && against != nv) {
                    changed = 1;
                    uint32_t srow = (uint32_t)(layer->y + row);
                    if (srow < first) first = srow;
                    if (srow > last) last = srow;
                }
            }
        }
    }
    if (prev != NULL) {
        /* Final-frame comparison: intermediate writes overwritten by later
         * layers must not count as changes. */
        first = 0xFFFFFFFFu;
        last = 0;
        changed = 0;
        for (uint32_t row = 0; row < sh; row++) {
            if (memcmp(&argb[row * sw], &prev[row * sw], sw * sizeof(int32_t)) != 0) {
                changed = 1;
                if (row < first) first = row;
                last = row;
            }
        }
    }
    if (changed) {
        *first_row = first;
        *last_row = last;
    }
    return changed;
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

/* Instruction fetch fast paths (in-page direct, slow path reuses the
 * general accessors). */
static inline uint16_t fetch16(Engine *e, uint32_t addr) {
    uint32_t off = addr & PAGE_MASK;
    if (off < 0xFFFu) {
        uint8_t *p = page_for_read(e, (int32_t)(addr >> 12));
        if (p != NULL) return (uint16_t)((uint32_t)p[off] | ((uint32_t)p[off + 1u] << 8));
        return 0;
    }
    return (uint16_t)engine_mem_read16(e, addr);
}

static inline uint32_t fetch32(Engine *e, uint32_t addr) {
    uint32_t off = addr & PAGE_MASK;
    if (off <= 0xFFCu) {
        uint8_t *p = page_for_read(e, (int32_t)(addr >> 12));
        if (p != NULL) {
            return (uint32_t)p[off] | ((uint32_t)p[off + 1u] << 8) |
                   ((uint32_t)p[off + 2u] << 16) | ((uint32_t)p[off + 3u] << 24);
        }
        return 0;
    }
    return engine_mem_read32(e, addr);
}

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
        uint32_t ins = fetch16(e, pc);
        int is32 = (ins & 0xF800u) == 0xE800u || (ins & 0xF800u) == 0xF000u ||
                   (ins & 0xF800u) == 0xF800u;
        if (is32) {
            uint32_t ins2 = fetch16(e, pc + 2u);
            e->r[15] = pc + 4u;
            exec_thumb2(e, ins, ins2);
        } else {
            e->r[15] = pc + 2u;
            exec_thumb(e, ins);
        }
    } else {
        e->r[15] = pc + 4u;
        exec_arm(e, fetch32(e, pc));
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
