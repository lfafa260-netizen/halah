#pragma once
// Ported from MREmu (XimikBoda/MREmu), MREngine/MREApi/Blt.h, GPL-2.0.

#include <cstdint>

struct ColorRGBA { uint8_t r, g, b, a; };

typedef ColorRGBA(*read_color_t)(const void* buf, int idx, int trans_color);
typedef void (*write_color_t)(void* buf, int idx, int trans_color, ColorRGBA c);

// Rectangular blit with MREmu's master_blt/blend_rgba semantics
// (see Blt.cpp). Formats are vm_graphic_color_famat values
// (0=RGB565, 1=RGB888, 2=ARGB, 3=PARGB); a negative trans_color means
// "no transparent colour". Used by halah_mremu_jni.cpp for every
// non-565<->565 blit, replacing the old per-pixel Kotlin loop.
void mremu_blit_rect(
	void* dst_buf, int dst_w, int dst_h, int dst_fmt, int dst_tc,
	const void* src_buf, int src_w, int src_h, int src_fmt, int src_tc,
	int dst_x, int dst_y, int src_x, int src_y, int w, int h,
	int global_alpha, int has_global_alpha);
