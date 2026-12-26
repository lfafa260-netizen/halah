// Ported from MREmu (XimikBoda/MREmu), MREngine/MREApi/Canvas.cpp, GPL-2.0.
//
// Kept verbatim: find_canvas_signature, get_canvas_frame_by_ind,
// color_format_size and the *_FIX canvas factory/query helpers (with
// vm_calloc/vm_free mapped to host allocation by mremu_compat.h).
// Dropped: canvas_to_texture() and the ImGui debug window (SFML/ImGui only).

#include "Canvas.h"
#include <cstring>

MREApi::canvas_signature* find_canvas_signature(VMUINT8* buf) {
	if (!buf)
		return 0;

	MREApi::canvas_signature* cs = (MREApi::canvas_signature*)buf;
	if (memcmp(cs->magic, CANVAS_MAGIC, 9) == 0)
		return cs;
	cs = (MREApi::canvas_signature*)(buf - VM_CANVAS_DATA_OFFSET);
	if (memcmp(cs->magic, CANVAS_MAGIC, 9) == 0)
		return cs;
	return 0;
}

MREApi::canvas_frame_property* get_canvas_frame_by_ind(MREApi::canvas_signature* cs, int frame_index) {
	if (frame_index > 0)
		frame_index--;
	if (frame_index < 0 || frame_index >= cs->frame_count)
		return 0;

	size_t offset = sizeof(MREApi::canvas_signature);
	for (int i = 0; i < frame_index; ++i) {
		MREApi::canvas_frame_property* cfp_src = (MREApi::canvas_frame_property*)((uint8_t*)cs + offset);
		offset += sizeof(MREApi::canvas_frame_property) + cfp_src->offset;
	}

	return (MREApi::canvas_frame_property*)((uint8_t*)cs + offset);
}

int color_format_size(vm_graphic_color_famat cf) {
	switch (cf) {
	case VM_GRAPHIC_COLOR_FORMAT_16:
		return 2;
	case VM_GRAPHIC_COLOR_FORMAT_24:
		return 3;
	case VM_GRAPHIC_COLOR_FORMAT_32:
	case VM_GRAPHIC_COLOR_FORMAT_32_PARGB:
		return 4;
	default:
		return 0;
	}
}

//MRE API
void* vm_graphic_create_canvas_cf_FIX(vm_graphic_color_famat cf, VMINT width, VMINT height) {
	int image_size = width * height * color_format_size(cf);
	void* canvas_buf = vm_calloc(VM_CANVAS_DATA_OFFSET + image_size);

	if (canvas_buf == 0)
		return 0;

	MREApi::canvas_signature* cs = (MREApi::canvas_signature*)canvas_buf;

	*cs = MREApi::canvas_signature();
	memcpy(cs->magic, CANVAS_MAGIC, 9);
	cs->color_format = cf;

	MREApi::canvas_frame_property* cfp = (MREApi::canvas_frame_property*)(cs + 1);

	*cfp = MREApi::canvas_frame_property();
	cfp->width = width;
	cfp->height = height;

	cfp->offset = image_size;

	return canvas_buf;
}

void vm_graphic_release_canvas_FIX(void* hcanvas) {
	if (!hcanvas)
		return;

	vm_free(hcanvas);
}

VMINT vm_graphic_get_canvas_buffer_size_FIX(void* hcanvas) { // actually, the full size of all frames with the signature
	MREApi::canvas_signature* cs = (MREApi::canvas_signature*)(hcanvas);
	if (!hcanvas || memcmp(cs->magic, CANVAS_MAGIC, 9))
		return VM_GDI_FAILED;

	size_t offset = sizeof(MREApi::canvas_signature);
	for (int i = 0; i < cs->frame_count; ++i) {
		MREApi::canvas_frame_property* cfp = (MREApi::canvas_frame_property*)((uint8_t*)hcanvas + offset);
		offset += sizeof(MREApi::canvas_frame_property) + cfp->offset;
	}

	return offset;
}

VMUINT8* vm_graphic_get_img_buffer_FIX(void* hcanvas, VMUINT8 frame_index) {
	MREApi::canvas_signature* cs = (MREApi::canvas_signature*)(hcanvas);
	if (!hcanvas || memcmp(cs->magic, CANVAS_MAGIC, 9))
		return 0;

	MREApi::canvas_frame_property* cfp_src = get_canvas_frame_by_ind(cs, frame_index);

	if (!cfp_src)
		return 0;

	return (VMUINT8*)(cfp_src + 1);
}


VMINT vm_graphic_get_frame_number_FIX(void* hcanvas) {
	MREApi::canvas_signature* cs = (MREApi::canvas_signature*)(hcanvas);
	if (!hcanvas || memcmp(cs->magic, CANVAS_MAGIC, 9))
		return 0;

	return cs->frame_count;
}

VMINT vm_graphic_canvas_set_trans_color_FIX(void* hcanvas, VMINT trans_color) {
	MREApi::canvas_signature* cs = (MREApi::canvas_signature*)(hcanvas);
	if (!hcanvas || memcmp(cs->magic, CANVAS_MAGIC, 9))
		return VM_GDI_FAILED;
	MREApi::canvas_frame_property* cfp_dst = (MREApi::canvas_frame_property*)(cs + 1);

	//TODO frame index
	cfp_dst->flag = 1;
	cfp_dst->trans_color = trans_color;
	return VM_GDI_SUCCEED;
}
