// Host-side unit test for the vendored MREmu graphics core
// (Canvas.cpp / Blt.cpp). Build and run:
//   g++ -std=c++17 -O2 -I../mremu ../mremu/Canvas.cpp ../mremu/Blt.cpp
//       mremu_host_test.cpp -o mremu_host_test && ./mremu_host_test

#include "Canvas.h"
#include "Blt.h"
#include <cstdio>
#include <cstdint>
#include <cstring>

static int checks = 0;
static int failures = 0;

#define CHECK(cond)                                                     \
    do {                                                                \
        ++checks;                                                       \
        if (!(cond)) {                                                  \
            ++failures;                                                 \
            std::printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        }                                                               \
    } while (0)

int main() {
    // color_format_size
    CHECK(color_format_size(VM_GRAPHIC_COLOR_FORMAT_16) == 2);
    CHECK(color_format_size(VM_GRAPHIC_COLOR_FORMAT_24) == 3);
    CHECK(color_format_size(VM_GRAPHIC_COLOR_FORMAT_32) == 4);
    CHECK(color_format_size(VM_GRAPHIC_COLOR_FORMAT_32_PARGB) == 4);

    // Canvas factory + signature/frame walk (MREmu layout).
    void* canvas = vm_graphic_create_canvas_cf_FIX(VM_GRAPHIC_COLOR_FORMAT_16, 4, 3);
    CHECK(canvas != nullptr);
    uint8_t* buf = (uint8_t*)canvas;
    CHECK(vm_graphic_get_canvas_buffer_size_FIX(canvas) == 56); // 32 hdr + 4*3*2
    CHECK(vm_graphic_get_frame_number_FIX(canvas) == 1);
    MREApi::canvas_signature* cs = find_canvas_signature(buf);
    CHECK(cs == (MREApi::canvas_signature*)buf);
    CHECK(find_canvas_signature(buf + VM_CANVAS_DATA_OFFSET) == cs);
    CHECK(cs->frame_count == 1);
    CHECK(cs->color_format == VM_GRAPHIC_COLOR_FORMAT_16);
    MREApi::canvas_frame_property* cfp = get_canvas_frame_by_ind(cs, 0);
    CHECK(cfp != nullptr);
    CHECK(cfp->width == 4 && cfp->height == 3 && cfp->offset == 24);
    CHECK((uint8_t*)(cfp + 1) == buf + VM_CANVAS_DATA_OFFSET);
    // MREmu's 1-based quirk: index 1 maps back to frame 0.
    CHECK(get_canvas_frame_by_ind(cs, 1) == cfp);
    CHECK(get_canvas_frame_by_ind(cs, 2) == nullptr);
    CHECK(get_canvas_frame_by_ind(cs, -1) == nullptr);
    CHECK(vm_graphic_get_img_buffer_FIX(canvas, 0) == buf + VM_CANVAS_DATA_OFFSET);
    CHECK(vm_graphic_canvas_set_trans_color_FIX(canvas, 0xF81F) == VM_GDI_SUCCEED);
    CHECK(cfp->flag == 1 && cfp->trans_color == 0xF81F);
    vm_graphic_release_canvas_FIX(canvas);

    // 565 -> 888 with a transparent source pixel (dst untouched there).
    {
        uint16_t src[2] = { 0xF800, 0xF81F };
        uint8_t dst[6] = { 0x11, 0x22, 0x33, 0x11, 0x22, 0x33 };
        mremu_blit_rect(dst, 2, 1, VM_GRAPHIC_COLOR_FORMAT_24, -1,
                        src, 2, 1, VM_GRAPHIC_COLOR_FORMAT_16, 0xF81F,
                        0, 0, 0, 0, 2, 1, 255, 0);
        CHECK(dst[0] == 0xFF && dst[1] == 0x00 && dst[2] == 0x00);
        CHECK(dst[3] == 0x11 && dst[4] == 0x22 && dst[5] == 0x33);
    }

    // 888 -> 565 with global alpha 128: white over black -> mid grey 565.
    {
        uint8_t src[3] = { 255, 255, 255 };
        uint16_t dst[1] = { 0x0000 };
        mremu_blit_rect(dst, 1, 1, VM_GRAPHIC_COLOR_FORMAT_16, -1,
                        src, 1, 1, VM_GRAPHIC_COLOR_FORMAT_24, -1,
                        0, 0, 0, 0, 1, 1, 128, 1);
        CHECK(dst[0] == 0x8410);
    }

    // PARGB -> 32: premultiplied source blends without re-premultiplying.
    {
        ColorRGBA src[1] = { { 64, 0, 0, 128 } };
        ColorRGBA dst[1] = { { 0, 0, 0, 255 } };
        mremu_blit_rect(dst, 1, 1, VM_GRAPHIC_COLOR_FORMAT_32, -1,
                        src, 1, 1, VM_GRAPHIC_COLOR_FORMAT_32_PARGB, -1,
                        0, 0, 0, 0, 1, 1, 255, 0);
        CHECK(dst[0].r == 64 && dst[0].g == 0 && dst[0].b == 0 && dst[0].a == 255);
    }

    // 32 -> 16: opaque red converts; fully transparent over a dst pixel
    // that itself reads as transparent leaves the dst trans colour.
    {
        ColorRGBA src[2] = { { 255, 0, 0, 255 }, { 10, 20, 30, 0 } };
        uint16_t dst[2] = { 0x0000, 0xFFFF };
        mremu_blit_rect(dst, 2, 1, VM_GRAPHIC_COLOR_FORMAT_16, 0xFFFF,
                        src, 2, 1, VM_GRAPHIC_COLOR_FORMAT_32, -1,
                        0, 0, 0, 0, 2, 1, 255, 0);
        CHECK(dst[0] == 0xF800);
        CHECK(dst[1] == 0xFFFF);
    }

    std::printf("%d checks, %d failures\n", checks, failures);
    return failures ? 1 : 0;
}
