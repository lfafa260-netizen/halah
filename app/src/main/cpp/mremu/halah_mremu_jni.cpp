// JNI bridge for the vendored MREmu blit core (Blt.cpp).
//
// Halah's guest memory is sparse and offset-based, while MREmu's
// master_blt works on contiguous host buffers.  This native therefore
// stages the source/destination rectangles through host buffers (row by
// row, honouring the guest strides), runs MREmu's master_blt via
// mremu_blit_rect(), and writes the destination rows back.  Returns false
// (so the Kotlin host falls back to its own loop) for unusable requests.

#include <jni.h>
#include <cstdint>
#include <cstdlib>
#include "halah_engine.h"
#include "Canvas.h"
#include "Blt.h"

extern "C" JNIEXPORT jboolean JNICALL
Java_com_halah_vxpemu_core_GuestMemory_nativeBltRgba(
    JNIEnv* env, jobject thiz, jlong handle,
    jint dst, jint dst_stride, jint dst_h, jint dst_fmt, jint dst_trans,
    jint src, jint src_stride, jint src_h, jint src_fmt, jint src_trans,
    jint dx, jint dy, jint sx, jint sy, jint w, jint h,
    jint alpha, jint has_alpha) {
    (void)env;
    (void)thiz;

    if (w <= 0 || h <= 0 || dst_stride <= 0 || src_stride <= 0)
        return JNI_FALSE;
    if (dst_fmt < 0 || dst_fmt > 3 || src_fmt < 0 || src_fmt > 3)
        return JNI_FALSE;
    // Cap the staging buffers (16M pixels is far beyond any MRE canvas).
    if ((int64_t)w * (int64_t)h > 16 * 1024 * 1024)
        return JNI_FALSE;
    // Full rect validation against the surface extents (defence in
    // depth; the Kotlin caller checks too, but a bad rect must never
    // reach the staging loops — on device it would allocate wild
    // guest pages and could OOM-kill the process).
    if (dx < 0 || dy < 0 || sx < 0 || sy < 0)
        return JNI_FALSE;
    if ((int64_t)dx + w > dst_stride || (int64_t)sx + w > src_stride)
        return JNI_FALSE;
    if ((int64_t)dy + h > (int64_t)dst_h || (int64_t)sy + h > (int64_t)src_h)
        return JNI_FALSE;

    const int sbpp = color_format_size((vm_graphic_color_famat)src_fmt);
    const int dbpp = color_format_size((vm_graphic_color_famat)dst_fmt);
    if (sbpp <= 0 || dbpp <= 0)
        return JNI_FALSE;

    Engine* eng = (Engine*)(uintptr_t)handle;
    const size_t src_bytes = (size_t)w * (size_t)h * (size_t)sbpp;
    const size_t dst_bytes = (size_t)w * (size_t)h * (size_t)dbpp;
    uint8_t* src_rect = (uint8_t*)malloc(src_bytes);
    uint8_t* dst_rect = (uint8_t*)malloc(dst_bytes);
    if (!src_rect || !dst_rect) {
        free(src_rect);
        free(dst_rect);
        return JNI_FALSE;
    }

    const size_t src_row = (size_t)w * (size_t)sbpp;
    const size_t dst_row = (size_t)w * (size_t)dbpp;
    for (int row = 0; row < h; ++row) {
        uint32_t saddr = (uint32_t)src
            + (uint32_t)(((int64_t)(sy + row) * src_stride + sx) * sbpp);
        uint32_t daddr = (uint32_t)dst
            + (uint32_t)(((int64_t)(dy + row) * dst_stride + dx) * dbpp);
        engine_mem_read_bytes(eng, saddr, src_rect + (size_t)row * src_row, (uint32_t)src_row);
        engine_mem_read_bytes(eng, daddr, dst_rect + (size_t)row * dst_row, (uint32_t)dst_row);
    }

    mremu_blit_rect(
        dst_rect, w, h, dst_fmt, dst_trans,
        src_rect, w, h, src_fmt, src_trans,
        0, 0, 0, 0, w, h,
        alpha, has_alpha);

    for (int row = 0; row < h; ++row) {
        uint32_t daddr = (uint32_t)dst
            + (uint32_t)(((int64_t)(dy + row) * dst_stride + dx) * dbpp);
        engine_mem_write_bytes(eng, daddr, dst_rect + (size_t)row * dst_row, (uint32_t)dst_row);
    }

    free(src_rect);
    free(dst_rect);
    return JNI_TRUE;
}
