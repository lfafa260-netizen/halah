#pragma once
// Ported from MREmu (XimikBoda/MREmu), MREngine/MREApi/Canvas.h, GPL-2.0.
// Only the SDK include is replaced by the local compatibility shim.

#include <vector>
#include <cstdint>
#include "mremu_compat.h"

const char* const CANVAS_MAGIC = "MTKCANVAS"; // Do we have an app that checks for this?

int color_format_size(vm_graphic_color_famat cf);

namespace MREApi {
	#pragma pack (push, 1)
	struct canvas_signature {
		char magic[9];
		uint8_t frame_count = 1;
		uint8_t i_dont_know = 0xFF;
		vm_graphic_color_famat color_format = VM_GRAPHIC_COLOR_FORMAT_16;
	};

	struct canvas_frame_property { // see frame_prop
		uint8_t flag = 0; // has transparency?
		uint16_t left = 0;
		uint16_t top = 0;
		uint16_t width = 0;
		uint16_t height = 0;
		uint16_t delay = 0;
		uint8_t trans_color_index = 0;
		uint32_t trans_color = 0;
		uint32_t offset = 0;
	};
	#pragma pack(pop)
}

MREApi::canvas_signature* find_canvas_signature(VMUINT8* buf);
MREApi::canvas_frame_property* get_canvas_frame_by_ind(MREApi::canvas_signature* cs, int frame_index);

// Host-buffer canvas factory/query helpers (MREmu's *_FIX API, minus the
// AppContext bookkeeping). Buffers returned here are plain host allocations
// in MREmu's layout; the emulator's guest-memory canvases are built by the
// Kotlin host (MreMachine.createCanvas/loadGuestImage) with the same bytes.
void* vm_graphic_create_canvas_cf_FIX(vm_graphic_color_famat cf, VMINT width, VMINT height);
void vm_graphic_release_canvas_FIX(void* hcanvas);
VMINT vm_graphic_get_canvas_buffer_size_FIX(void* hcanvas);
VMUINT8* vm_graphic_get_img_buffer_FIX(void* hcanvas, VMUINT8 frame_index);
VMINT vm_graphic_get_frame_number_FIX(void* hcanvas);
VMINT vm_graphic_canvas_set_trans_color_FIX(void* hcanvas, VMINT trans_color);
