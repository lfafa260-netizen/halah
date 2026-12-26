// Ported from MREmu (XimikBoda/MREmu), MREngine/MREApi/Blt.cpp, GPL-2.0.
//
// The pixel pipeline below (read_*_color / write_*_color / blend_rgba /
// master_blt) is MREmu's code unchanged.  The parts that need MREmu's
// AppContext/SFML host (vm_graphic_flush_layer pacing, flush/flatten over
// AppGraphic layers, and the guest-pointer vm_graphic_blt/blt_ex/rotate/
// mirror entry points) are not compiled here: in Halah those semantics
// live in MreMachine.kt (guest memory is offset-based, not host pointers),
// and the pixel work itself is reached through mremu_blit_rect(), called
// from halah_mremu_jni.cpp for every format-converting blit.

#include "Blt.h"
#include "mremu_compat.h"
#include <utility>

ColorRGBA read_16_color(const void* buf, int idx, int trans_color) {
	uint16_t c = ((const uint16_t*)buf)[idx];
	if ((int)c == trans_color)
		return { 0, 0, 0, 0 };
	else
		return { (uint8_t)VM_COLOR_GET_RED(c), (uint8_t)VM_COLOR_GET_GREEN(c),
			(uint8_t)VM_COLOR_GET_BLUE(c), 255 };
}

ColorRGBA read_24_color(const void* buf, int idx, int trans_color) {
	const uint8_t* c = ((const uint8_t*)buf) + idx * 3;

	uint32_t color_val = c[0] | (c[1] << 8) | (c[2] << 16);

	if ((int)color_val == trans_color)
		return { 0, 0, 0, 0 };
	else
		return { c[0], c[1], c[2], 255 };
}

ColorRGBA read_32_color(const void* buf, int idx, int trans_color) {
	(void)trans_color;
	return ((const ColorRGBA*)buf)[idx];
}

void write_16_color(void* buf, int idx, int trans_color, ColorRGBA c) {
	uint16_t* d_c = ((uint16_t*)buf) + idx;

	if (c.a == 0 && trans_color != VM_NO_TRANS_COLOR)
		*d_c = trans_color;
	else
		*d_c = VM_COLOR_888_TO_565(c.r, c.g, c.b);
}

void write_24_color(void* buf, int idx, int trans_color, ColorRGBA c) {
	uint8_t* p = (uint8_t*)buf + (idx * 3);

	if (c.a == 0 && trans_color != VM_NO_TRANS_COLOR) {
		p[0] = trans_color & 0xFF;
		p[1] = (trans_color >> 8) & 0xFF;
		p[2] = (trans_color >> 16) & 0xFF;
	}
	else {
		p[0] = c.r, p[1] = c.g, p[2] = c.b;
	}
}

void write_32_color(void* buf, int idx, int trans_color, ColorRGBA c) {
	(void)trans_color;
	((ColorRGBA*)buf)[idx] = c;
}

read_color_t read_color_funcs[4] = { read_16_color, read_24_color, read_32_color, read_32_color };
write_color_t write_color_funcs[4] = { write_16_color, write_24_color, write_32_color, write_32_color };

template <bool HasGlobalAlpha, bool IsSrcPARGB>
ColorRGBA blend_rgba(ColorRGBA src, ColorRGBA dst, uint8_t global_alpha) {
	if constexpr (HasGlobalAlpha) {
		src.a = (src.a * global_alpha) / 255;

		if constexpr (IsSrcPARGB) {
			src.r = (src.r * global_alpha) / 255;
			src.g = (src.g * global_alpha) / 255;
			src.b = (src.b * global_alpha) / 255;
		}
	}

	if (src.a == 0) return dst;
	if (src.a == 255) return src;

	ColorRGBA out;
	uint8_t src_r_pre = src.r;
	uint8_t src_g_pre = src.g;
	uint8_t src_b_pre = src.b;

	if constexpr (!IsSrcPARGB) {
		src_r_pre = (src.r * src.a) / 255;
		src_g_pre = (src.g * src.a) / 255;
		src_b_pre = (src.b * src.a) / 255;
	}

	if (dst.a == 255) {
		out.a = 255;
		out.r = src_r_pre + (dst.r * (255 - src.a)) / 255;
		out.g = src_g_pre + (dst.g * (255 - src.a)) / 255;
		out.b = src_b_pre + (dst.b * (255 - src.a)) / 255;
		return out;
	}

	out.a = src.a + (dst.a * (255 - src.a)) / 255;
	out.r = (src_r_pre * 255 + dst.r * dst.a * (255 - src.a) / 255) / out.a;
	out.g = (src_g_pre * 255 + dst.g * dst.a * (255 - src.a) / 255) / out.a;
	out.b = (src_b_pre * 255 + dst.b * dst.a * (255 - src.a) / 255) / out.a;
	return out;
}

template <bool HasGlobalAlpha, bool IsSrcPARGB = false, typename CoordMapper>
void master_blt(
	void* dst_buf, int dst_w, int dst_h, vm_graphic_color_famat dst_fmt, int dst_tc,
	const void* src_buf, int src_w, int src_h, vm_graphic_color_famat src_fmt, int src_tc,
	int st_x, int st_y, int end_x, int end_y,
	uint8_t global_alpha, CoordMapper map_coords)
{
	(void)dst_h;
	(void)src_h;

	if (dst_fmt >= VM_GRAPHIC_COLOR_FORMAT_END || src_fmt >= VM_GRAPHIC_COLOR_FORMAT_END)
		return;

	if constexpr (!IsSrcPARGB) {
		if (src_fmt == VM_GRAPHIC_COLOR_FORMAT_32_PARGB) {
			master_blt<HasGlobalAlpha, true>(
				dst_buf, dst_w, dst_h, dst_fmt, dst_tc,
				src_buf, src_w, src_h, src_fmt, src_tc,
				st_x, st_y, end_x, end_y, global_alpha, map_coords);
			return;
		}
	}

	if (dst_fmt == VM_GRAPHIC_COLOR_FORMAT_16 &&
		src_fmt == VM_GRAPHIC_COLOR_FORMAT_16 &&
		!HasGlobalAlpha)
	{
		uint16_t* buf16_dst = (uint16_t*)dst_buf;
		const uint16_t* buf16_src = (const uint16_t*)src_buf;

		bool flag = src_tc != -1;
		uint16_t trans_color = src_tc;

		for (int sy = st_y; sy < end_y; ++sy)
			for (int sx = st_x; sx < end_x; ++sx) {
				auto im_c = map_coords(sx, sy);

				uint16_t scr_color = buf16_src[im_c.second * src_w + im_c.first];
				if (!flag || scr_color != trans_color)
					buf16_dst[sy * dst_w + sx] = scr_color;
			}
	}
	else
	{
		auto dst_read_func = read_color_funcs[dst_fmt];
		auto src_read_func = read_color_funcs[src_fmt];
		auto dst_write_func = write_color_funcs[dst_fmt];

		for (int sy = st_y; sy < end_y; ++sy)
			for (int sx = st_x; sx < end_x; ++sx) {
				auto im_c = map_coords(sx, sy);

				int dst_ind = sy * dst_w + sx;
				int src_ind = im_c.second * src_w + im_c.first;

				auto dst_color = dst_read_func(dst_buf, dst_ind, dst_tc);
				auto src_color = src_read_func(src_buf, src_ind, src_tc);

				auto blended_color = blend_rgba<HasGlobalAlpha, IsSrcPARGB>(
					src_color, dst_color, global_alpha);

				dst_write_func(dst_buf, dst_ind, dst_tc, blended_color);
			}

	}
}

// Non-template entry point used by the JNI staging blit: copies the
// (src_x, src_y, w, h) rectangle of src into the (dst_x, dst_y) rectangle
// of dst with MREmu's blend semantics. Buffers are tightly packed images
// of the given widths/heights.
void mremu_blit_rect(
	void* dst_buf, int dst_w, int dst_h, int dst_fmt, int dst_tc,
	const void* src_buf, int src_w, int src_h, int src_fmt, int src_tc,
	int dst_x, int dst_y, int src_x, int src_y, int w, int h,
	int global_alpha, int has_global_alpha)
{
	if (!dst_buf || !src_buf || w <= 0 || h <= 0)
		return;

	auto mapper = [dst_x, dst_y, src_x, src_y](int sx, int sy) -> std::pair<int, int> {
		return { sx - dst_x + src_x, sy - dst_y + src_y };
	};

	if (has_global_alpha) {
		master_blt<true>(
			dst_buf, dst_w, dst_h, (vm_graphic_color_famat)dst_fmt, dst_tc,
			src_buf, src_w, src_h, (vm_graphic_color_famat)src_fmt, src_tc,
			dst_x, dst_y, dst_x + w, dst_y + h,
			(uint8_t)global_alpha, mapper);
	} else {
		master_blt<false>(
			dst_buf, dst_w, dst_h, (vm_graphic_color_famat)dst_fmt, dst_tc,
			src_buf, src_w, src_h, (vm_graphic_color_famat)src_fmt, src_tc,
			dst_x, dst_y, dst_x + w, dst_y + h,
			255, mapper);
	}
}
