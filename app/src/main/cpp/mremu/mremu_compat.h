#pragma once
// Compatibility shim for the MREmu graphics sources vendored in this
// directory (see README.md in this folder for provenance).
//
// MREmu's MREApi/*.cpp files include MediaTek SDK headers (vmgraph.h,
// vmstdlib.h, ...) that are not part of the MREmu repository.  This header
// provides exactly the subset of those declarations the ported Canvas/Blt
// code needs, with the same values as the real SDK (colour-format enum
// order 16/24/32/32_PARGB, 565 expand/contract macros, VM_NO_TRANS_COLOR).
//
// Types use the SDK names so the ported .cpp bodies stay unchanged.

#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>

typedef uint8_t VMUINT8;
typedef uint16_t VMUINT16;
typedef uint32_t VMUINT32;
typedef int32_t VMINT;
typedef uint32_t VMUINT;
typedef uint8_t VMBYTE;
typedef uint16_t VMWSTR_CHAR;

// Colour formats. The enum is deliberately backed by uint8_t: the packed
// canvas_signature below is 12 bytes (9 magic + frame_count + 0xFF +
// format), matching the on-memory MTKCANVAS layout (VM_CANVAS_DATA_OFFSET
// accounts for the 20-byte frame property that follows).
enum vm_graphic_color_famat : uint8_t {
    VM_GRAPHIC_COLOR_FORMAT_16 = 0,
    VM_GRAPHIC_COLOR_FORMAT_24,
    VM_GRAPHIC_COLOR_FORMAT_32,
    VM_GRAPHIC_COLOR_FORMAT_32_PARGB,
    VM_GRAPHIC_COLOR_FORMAT_END
};

#define VM_CANVAS_DATA_OFFSET 32
#define VM_NO_TRANS_COLOR (-1)
#define VM_GDI_SUCCEED 0
#define VM_GDI_FAILED (-1)

// RGB565 <-> 888 helpers (MediaTek vmgraph.h semantics: 5/6-bit fields are
// expanded to 8 bits by bit replication).
#define VM_COLOR_GET_RED(color565) \
    ((VMUINT8)((((VMUINT16)(color565) & 0xF800) >> 8) | (((VMUINT16)(color565) & 0xF800) >> 13)))
#define VM_COLOR_GET_GREEN(color565) \
    ((VMUINT8)((((VMUINT16)(color565) & 0x07E0) >> 3) | (((VMUINT16)(color565) & 0x07E0) >> 8)))
#define VM_COLOR_GET_BLUE(color565) \
    ((VMUINT8)((((VMUINT16)(color565) & 0x001F) << 3) | (((VMUINT16)(color565) & 0x001F) >> 2)))
#define VM_COLOR_888_TO_565(r, g, b) \
    ((VMUINT16)(((VMUINT16)(r) >> 3) << 11 | ((VMUINT16)(g) >> 2) << 5 | ((VMUINT16)(b) >> 3)))

// Host allocation stand-ins for the guest vm_calloc/vm_free pair (MREmu's
// guest memory is host malloc memory; Halah's is not, so the ported canvas
// factory below is only used with host buffers).
static inline void* vm_calloc(size_t size) {
    return std::calloc(1, size ? size : 1);
}
static inline void vm_free(void* ptr) {
    std::free(ptr);
}
