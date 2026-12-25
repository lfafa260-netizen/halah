/* Host-side tests for halah_engine.c (not part of the Android build). */
#include "../halah_engine.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int failures = 0;
static int checks = 0;

#define CHECK(cond, msg)                                        \
    do {                                                        \
        checks++;                                               \
        if (!(cond)) {                                          \
            failures++;                                         \
            printf("FAIL [%s:%d] %s\n", __FILE__, __LINE__, msg); \
        }                                                       \
    } while (0)

static void put32(Engine *e, uint32_t addr, uint32_t v) { engine_mem_write32(e, addr, v); }
static void put16(Engine *e, uint32_t addr, uint16_t v) { engine_mem_write16(e, addr, v); }

static void test_memory(void) {
    Engine *e = engine_create();
    /* same-page + cross-page word access */
    engine_mem_write32(e, 0x1000, 0xDEADBEEF);
    CHECK(engine_mem_read32(e, 0x1000) == 0xDEADBEEF, "word rw");
    engine_mem_write32(e, 0x1FFE, 0x11223344); /* spans pages 1 and 2 */
    CHECK(engine_mem_read32(e, 0x1FFE) == 0x11223344, "cross-page word");
    CHECK(engine_mem_read8(e, 0x1FFE) == 0x44, "cross byte0");
    CHECK(engine_mem_read8(e, 0x2000) == 0x22, "cross byte2");
    CHECK(engine_mem_read8(e, 0x2001) == 0x11, "cross byte3");
    /* missing page reads zero */
    CHECK(engine_mem_read32(e, 0x90000) == 0, "missing page zero");
    /* bulk bytes across pages */
    uint8_t src[5000];
    uint8_t dst[5000];
    for (int i = 0; i < 5000; i++) src[i] = (uint8_t)(i * 7 + 1);
    engine_mem_write_bytes(e, 0x2FF0, src, 5000);
    memset(dst, 0, sizeof(dst));
    engine_mem_read_bytes(e, 0x2FF0, dst, 5000);
    CHECK(memcmp(src, dst, 5000) == 0, "bulk bytes cross-page");
    /* fill zero */
    engine_mem_fill_zero(e, 0x2FF0, 5000);
    memset(dst, 0xFF, sizeof(dst));
    engine_mem_read_bytes(e, 0x2FF0, dst, 5000);
    int allzero = 1;
    for (int i = 0; i < 5000; i++) if (dst[i] != 0) allzero = 0;
    CHECK(allzero, "fillZero");
    /* protected word */
    engine_mem_protect_word(e, 0x2000, 0x0F000000);
    engine_mem_write32(e, 0x2000, 0xDEADBEEF);
    CHECK(engine_mem_read32(e, 0x2000) == 0x0F000000, "protected word survives write32");
    engine_mem_write8(e, 0x2000, 0xFF);
    CHECK(engine_mem_read8(e, 0x2000) == 0x00, "protected byte survives write8");
    /* Kotlin quirk (faithful port): write8 drops only the exact protected
       address; neighbouring bytes of the word stay writable. */
    engine_mem_write8(e, 0x2001, 0x5A);
    CHECK(engine_mem_read8(e, 0x2001) == 0x5A, "write8 neighbouring byte (Kotlin quirk)");
    engine_mem_write8(e, 0x2004, 0x5A);
    CHECK(engine_mem_read8(e, 0x2004) == 0x5A, "neighbour byte writable");
    /* shorts bulk at odd, page-spanning address (clean range, no protected word) */
    int16_t vals[4] = {1, -2, 30000, -12345};
    engine_mem_write_shorts(e, 0x4FFD, vals, 4);
    int16_t back[4] = {0, 0, 0, 0};
    engine_mem_read_shorts(e, 0x4FFD, back, 4);
    CHECK(memcmp(vals, back, sizeof(vals)) == 0, "shorts odd+span");
    /* grow the table: one byte per page, 3000 pages */
    for (int i = 0; i < 3000; i++) {
        engine_mem_write8(e, 0x40000u + (uint32_t)i * 4096u, (uint32_t)(i & 0xFF));
    }
    int ok = 1;
    for (int i = 0; i < 3000; i++) {
        if (engine_mem_read8(e, 0x40000u + (uint32_t)i * 4096u) != (uint32_t)(i & 0xFF)) ok = 0;
    }
    CHECK(ok, "page table growth");
    engine_destroy(e);
}

static CpuState fresh_state(Engine *e) {
    CpuState st;
    memset(&st, 0, sizeof(st));
    engine_cpu_set(e, &st);
    engine_cpu_get(e, &st);
    return st;
}

static void test_arm_dataproc(void) {
    Engine *e = engine_create();
    uint32_t prog[] = {
        0xE3A000FFu, /* mov r0, #255 */
        0xE2800001u, /* add r0, r0, #1 */
        0xE3A01102u, /* mov r1, #0x80000000 */
        0xE0912001u, /* adds r2, r1, r1 -> 0, C=1, V=1, Z=1 */
        0xE2513001u, /* subs r3, r1, #1 -> 0x7FFFFFFF, C=1, V=1 (signed overflow) */
        0xE12FFF1Eu, /* bx lr */
    };
    for (int i = 0; i < 6; i++) put32(e, 0x1000 + i * 4, prog[i]);
    CpuState st = fresh_state(e);
    st.r[15] = 0x1000;
    st.r[14] = 0xFFFF0000u;
    engine_cpu_set(e, &st);
    engine_run_slice(e, 2);
    engine_cpu_get(e, &st);
    CHECK(st.r[0] == 256u, "mov+add");
    engine_run_slice(e, 2);
    engine_cpu_get(e, &st);
    CHECK(st.r[1] == 0x80000000u, "mov rotated imm");
    CHECK(st.r[2] == 0u && st.flag_c == 1 && st.flag_v == 1 && st.flag_z == 1 && st.flag_n == 0,
          "adds flags C/V/Z");
    engine_run_slice(e, 10);
    engine_cpu_get(e, &st);
    CHECK(st.r[3] == 0x7FFFFFFFu && st.flag_c == 1 && st.flag_v == 1, "subs flags");
    CHECK(st.halted && st.halt_reason == HALT_GUEST_RETURNED, "bx lr -> IDLE halt");
    engine_destroy(e);
}

static void test_arm_mem_mul(void) {
    Engine *e = engine_create();
    uint32_t prog[] = {
        0xE3A0002Au, /* mov r0, #42 */
        0xE3A01007u, /* mov r1, #7 */
        0xE3A02006u, /* mov r2, #6 */
        0xE3A03008u, /* mov r3, #8 */
        0xE0000291u, /* mul r0, r1, r2 -> 42 (overwrites) */
        0xE0203291u, /* mla r0, r1, r2, r3 -> 42+8=50 */
        0xE5810004u, /* str r0, [r1, #4]  (addr 11) */
        0xE5912004u, /* ldr r2, [r1, #4] */
        0xE5C13008u, /* strb r3, [r1, #8] */
        0xE5D14008u, /* ldrb r4, [r1, #8] */
        0xE0912001u, /* (scratch overwritten below) */
        0xE12FFF1Eu, /* bx lr */
    };
    /* signed byte load: place 0x80 at 0x20 */
    for (int i = 0; i < 12; i++) put32(e, 0x1000 + i * 4, prog[i]);
    engine_mem_write8(e, 0x20, 0x80);
    /* append: ldrb via r1=0x20 base is r1=7, so use a dedicated sequence instead */
    uint32_t extra[] = {
        0xE3A01020u, /* mov r1, #32 */
        0xE5D15000u, /* ldrb r5, [r1] -> 0x80 */
        0xE6D150F0u, /* ldrsh r5, [r1] -> 0x...80 sign-extended half? byte pair 0x80,0x00 -> 0x80 */
        0xE12FFF1Eu,
    };
    for (int i = 0; i < 4; i++) put32(e, 0x1040 + i * 4, extra[i]);

    CpuState st = fresh_state(e);
    st.r[15] = 0x1000;
    st.r[14] = 0xFFFF0000u;
    engine_cpu_set(e, &st);
    engine_run_slice(e, 10);
    engine_cpu_get(e, &st);
    CHECK(st.r[0] == 50u, "mul+mla");
    CHECK(st.r[2] == 50u, "ldr after str");
    CHECK(st.r[4] == 8u, "ldrb after strb");
    /* jump to extra sequence */
    st.r[15] = 0x1040;
    st.r[14] = 0xFFFF0000u;
    engine_cpu_set(e, &st);
    engine_run_slice(e, 10);
    engine_cpu_get(e, &st);
    CHECK(st.r[5] == 0x80u, "ldrsh of 0x0080");
    engine_destroy(e);
}

static void test_arm_block(void) {
    Engine *e = engine_create();
    uint32_t prog[] = {
        0xE3A00011u, /* mov r0, #0x11 */
        0xE3A02033u, /* mov r2, #0x33 */
        0xE3A01020u, /* mov r1, #32 */
        0xE8A10005u, /* stmia r1!, {r0, r2} -> [32]=0x11 [36]=0x33, r1=40 */
        0xE3A00000u, /* mov r0, #0 */
        0xE3A02000u, /* mov r2, #0 */
        0xE3A01020u, /* mov r1, #32 */
        0xE8910005u, /* ldmia r1, {r0, r2} (no writeback) */
        0xE12FFF1Eu, /* bx lr */
    };
    for (int i = 0; i < 9; i++) put32(e, 0x1000 + i * 4, prog[i]);
    CpuState st = fresh_state(e);
    st.r[15] = 0x1000;
    st.r[14] = 0xFFFF0000u;
    engine_cpu_set(e, &st);
    engine_run_slice(e, 4);
    engine_cpu_get(e, &st);
    CHECK(st.r[1] == 40u, "stmia writeback");
    CHECK(engine_mem_read32(e, 32) == 0x11u && engine_mem_read32(e, 36) == 0x33u, "stmia contents");
    engine_run_slice(e, 10);
    engine_cpu_get(e, &st);
    CHECK(st.r[0] == 0x11u && st.r[2] == 0x33u, "ldmia contents");
    CHECK(st.r[1] == 32u, "ldmia no writeback");
    engine_destroy(e);
}

static void test_thumb(void) {
    Engine *e = engine_create();
    uint16_t prog[] = {
        0x200Au, /* movs r0, #10 */
        0x3005u, /* adds r0, r0, #5 */
        0x380Fu, /* subs r0, r0, #15 -> 0, Z=1, C=1 */
        0x244Du, /* movs r4, #77 */
        0xB410u, /* push {r4} */
        0x2400u, /* movs r4, #0 */
        0xBC10u, /* pop {r4} */
        0x4770u, /* bx lr */
    };
    for (int i = 0; i < 8; i++) put16(e, 0x1000 + i * 2, prog[i]);
    CpuState st = fresh_state(e);
    st.r[15] = 0x1000;
    st.r[13] = 0x8000;
    st.r[14] = 0xFFFF0001u;
    st.thumb = 1;
    engine_cpu_set(e, &st);
    engine_run_slice(e, 3);
    engine_cpu_get(e, &st);
    CHECK(st.r[0] == 0u && st.flag_z == 1 && st.flag_c == 1, "thumb mov/add/sub flags");
    engine_run_slice(e, 20);
    engine_cpu_get(e, &st);
    CHECK(st.r[4] == 77u, "thumb push/pop");
    CHECK(st.r[13] == 0x8000u, "thumb sp restored");
    CHECK(st.halted && st.halt_reason == HALT_GUEST_RETURNED, "thumb bx lr -> IDLE");
    engine_destroy(e);
}

static void test_thumb_loop(void) {
    Engine *e = engine_create();
    uint16_t prog[] = {
        0x2000u, /* movs r0, #0 */
        0x2120u, /* movs r1, #32 */
        0x3001u, /* loop: adds r0, r0, #1 */
        0x2805u, /* cmp r0, #5 */
        0xD1FCu, /* bne loop */
        0x4770u, /* bx lr */
    };
    for (int i = 0; i < 6; i++) put16(e, 0x1000 + i * 2, prog[i]);
    CpuState st = fresh_state(e);
    st.r[15] = 0x1000;
    st.r[14] = 0xFFFF0001u;
    st.thumb = 1;
    engine_cpu_set(e, &st);
    engine_run_slice(e, 100);
    engine_cpu_get(e, &st);
    CHECK(st.r[0] == 5u, "thumb loop counts to 5");
    CHECK(st.instructions > 0, "instruction counter runs");
    engine_destroy(e);
}

static int trap_count = 0;
static void test_trap(void *ctx, Engine *eng, uint32_t slot_offset) {
    (void)ctx;
    trap_count++;
    CpuState st;
    engine_cpu_get(eng, &st);
    if (slot_offset != 8u) {
        failures++;
        printf("FAIL trap slot offset %u\n", slot_offset);
    }
    st.r[0] = 0xABu;
    st.r[15] = st.r[14];
    st.thumb = 0;
    engine_cpu_set(eng, &st);
}

static void test_api_trap(void) {
    Engine *e = engine_create();
    engine_set_api_trap(e, test_trap, NULL);
    trap_count = 0;
    CpuState st = fresh_state(e);
    st.r[15] = 0xF0000008u; /* slot 2 */
    st.r[14] = 0x1004u;
    engine_cpu_set(e, &st);
    int n = engine_run_slice(e, 1);
    engine_cpu_get(e, &st);
    CHECK(n == 1, "trap counts as one instruction");
    CHECK(trap_count == 1, "trap fired once");
    CHECK(st.r[0] == 0xABu, "trap result in r0");
    CHECK(st.r[15] == 0x1004u, "trap returns to LR");
    engine_destroy(e);
}

static void test_compose(void) {
    Engine *e = engine_create();
    const uint32_t SW = 4, SH = 3;
    int32_t argb[12];
    for (int i = 0; i < 12; i++) argb[i] = (int32_t)0xFF000000u;
    /* layer0 (opaque): red, green, blue, black / white x4 / magenta x4 */
    uint16_t l0[12] = {0xF800, 0x07E0, 0x001F, 0x0000,
                       0xFFFF, 0xFFFF, 0xFFFF, 0xFFFF,
                       0xF81F, 0xF81F, 0xF81F, 0xF81F};
    uint16_t l1[2] = {0xF81F, 0x0000}; /* key pixel + black pixel */
    engine_mem_write_shorts(e, 0x10000, (const int16_t *)l0, 12);
    engine_mem_write_shorts(e, 0x10100, (const int16_t *)l1, 2);
    ComposeLayer layers[2] = {
        {0, 0, 4, 3, 0x10000, -1, 255},
        {1, 1, 2, 1, 0x10100, 0xF81F, 255},
    };
    uint32_t first = 99, last = 99;
    int changed = engine_compose(e, argb, NULL, SW, SH, 1, layers, 2, &first, &last);
    CHECK(changed == 1 && first == 0 && last == 2, "compose changed band full");
    CHECK((uint32_t)argb[0] == 0xFFFF0000u, "compose red");
    CHECK((uint32_t)argb[1] == 0xFF00FD00u, "compose green (6-bit expands to 253)");
    CHECK((uint32_t)argb[2] == 0xFF0000FFu, "compose blue");
    CHECK((uint32_t)argb[4] == 0xFFFFFDFFu, "compose white");
    CHECK((uint32_t)argb[5] == 0xFFFFFDFFu, "compose key pixel skipped");
    CHECK((uint32_t)argb[6] == 0xFF000000u, "compose non-key black drawn over white");
    CHECK((uint32_t)argb[8] == 0xFFFF00FFu, "compose opaque layer draws 0xF81F as magenta");
    /* idempotent: repaint into a fresh black buffer, compare against prev */
    int32_t prev[12];
    int32_t out2[12];
    memcpy(prev, argb, sizeof(prev));
    for (int i = 0; i < 12; i++) out2[i] = (int32_t)0xFF000000u;
    changed = engine_compose(e, out2, prev, SW, SH, 0, layers, 2, &first, &last);
    CHECK(changed == 0, "compose unchanged frame reports no change");
    CHECK(memcmp(out2, prev, sizeof(prev)) == 0, "compose repaint identical");
    /* partial flush: only layer1 over a copy of the current frame */
    engine_mem_write16(e, 0x10100, 0x07E0);
    int32_t out3[12];
    memcpy(out3, argb, sizeof(out3));
    changed = engine_compose(e, out3, prev, SW, SH, 0, &layers[1], 1, &first, &last);
    CHECK(changed == 1 && first == 1 && last == 1, "compose partial band");
    CHECK((uint32_t)out3[5] == 0xFF00FD00u, "compose partial writes layer1");
    CHECK((uint32_t)out3[0] == 0xFFFF0000u, "compose partial preserves layer0");
    /* alpha scaling: white at alpha 128 -> r5/b5 31*128/255=15 -> 0x7B, g6 63*128/255=31 -> 0x7C */
    ComposeLayer al = {0, 0, 1, 1, 0x10010, -1, 128}; /* 0x10010 holds 0xFFFF */
    engine_mem_write16(e, 0x10010, 0xFFFF);
    changed = engine_compose(e, argb, NULL, SW, SH, 0, &al, 1, &first, &last);
    CHECK(changed == 1 && (uint32_t)argb[0] == 0xFF7B7C7Bu, "compose alpha scale");
    engine_destroy(e);
}

static void test_blit_fill_push(void) {
    Engine *e = engine_create();
    uint16_t src[8] = {0xFFFF, 0xF81F, 0x0000, 0x07E0, 0x1111, 0x2222, 0x3333, 0x4444};
    engine_mem_write_shorts(e, 0x20000, (const int16_t *)src, 8);
    engine_blit565(e, 0x20100, 4, 0x20000, 4, 0, 0, 0, 0, 4, 2, 0xF81F, 255);
    CHECK(engine_mem_read16(e, 0x20100) == 0xFFFF, "blit raw pixel");
    CHECK(engine_mem_read16(e, 0x20102) == 0x0000, "blit key pixel skipped");
    CHECK(engine_mem_read16(e, 0x20106) == 0x07E0, "blit after key");
    CHECK(engine_mem_read16(e, 0x20108) == 0x1111, "blit row1 copied");
    CHECK(engine_mem_read16(e, 0x2010E) == 0x4444, "blit row1 end");
    /* alpha blend: white over black at 128 -> r5=15,g6=31,b5=15 -> 565 0x7BEF */
    engine_mem_write16(e, 0x20000, 0xFFFF);
    engine_mem_write16(e, 0x20100, 0x0000);
    engine_blit565(e, 0x20100, 4, 0x20000, 4, 0, 0, 0, 0, 1, 1, -1, 128);
    CHECK(engine_mem_read16(e, 0x20100) == 0x7BEF, "blit alpha blend");
    /* fill rect */
    engine_fill565(e, 0x20200, 4, 1, 1, 2, 2, 0x1234);
    CHECK(engine_mem_read16(e, 0x20200 + (1 * 4 + 1) * 2) == 0x1234, "fill inside");
    CHECK(engine_mem_read16(e, 0x20200 + (2 * 4 + 2) * 2) == 0x1234, "fill corner");
    CHECK(engine_mem_read16(e, 0x20200) == 0x0000, "fill outside untouched");
    /* push shorts rect */
    int16_t host[12];
    for (int i = 0; i < 12; i++) host[i] = (int16_t)(1000 + i);
    engine_push_shorts_rect(e, 0x20300, 4, host, 4, 1, 1, 2, 2);
    CHECK(engine_mem_read16(e, 0x20300 + (1 * 4 + 1) * 2) == 1005, "push rect pixel");
    CHECK(engine_mem_read16(e, 0x20300 + (2 * 4 + 2) * 2) == 1010, "push rect corner");
    CHECK(engine_mem_read16(e, 0x20300) == 0, "push outside untouched");
    /* protected word inside fill/push rects survives (guarded fallback) */
    engine_mem_protect_word(e, 0x20200 + (1 * 4 + 1) * 2, 0xABCD);
    engine_fill565(e, 0x20200, 4, 0, 0, 4, 3, 0x5555);
    CHECK(engine_mem_read16(e, 0x20200 + (1 * 4 + 1) * 2) == 0xABCD, "fill respects protected word");
    CHECK(engine_mem_read16(e, 0x20200) == 0x5555, "fill around protected word");
    /* mirrored blit: dst(dx+i) = src(sx+w-1-i) */
    uint16_t msrc[4] = {10, 20, 30, 40};
    engine_mem_write_shorts(e, 0x20400, (const int16_t *)msrc, 4);
    engine_mirror565(e, 0x20500, 4, 0x20400, 4, 0, 0, 0, 0, 4, 1);
    CHECK(engine_mem_read16(e, 0x20500) == 40, "mirror first");
    CHECK(engine_mem_read16(e, 0x20502) == 30, "mirror second");
    CHECK(engine_mem_read16(e, 0x20506) == 10, "mirror last");
    engine_destroy(e);
}

int main(void) {
    test_memory();
    test_arm_dataproc();
    test_arm_mem_mul();
    test_arm_block();
    test_thumb();
    test_thumb_loop();
    test_api_trap();
    test_compose();
    test_blit_fill_push();
    printf("%d checks, %d failures\n", checks, failures);
    return failures != 0;
}
