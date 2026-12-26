# MREmu graphics core (vendored C++)

Sources in this directory are ported from [XimikBoda/MREmu](https://github.com/XimikBoda/MREmu)
(`MREngine/MREApi/`), distributed under the GPL-2.0 license. MREmu is a
MediaTek MRE (VXP) emulator built on Unicorn + SFML; Halah reuses its
graphics implementation, which is the part that decides how games look.

| File | Origin | Status in Halah |
| --- | --- | --- |
| `Canvas.h/.cpp` | `Canvas.h/.cpp` | Compiled. `find_canvas_signature`, `get_canvas_frame_by_ind`, `color_format_size` and the `*_FIX` canvas factory/query helpers, verbatim except for the SDK-include shim. The SFML texture conversion and ImGui debug window were dropped. |
| `Blt.h/.cpp` | `Blt.h/.cpp` | Compiled **and used**. `read/write_*_color`, `blend_rgba` and `master_blt` are MREmu's code unchanged; `mremu_blit_rect()` wraps them for the JNI staging blit in `halah_mremu_jni.cpp`, which now performs every non-565↔565 guest blit. |
| `mremu_compat.h` | new | The subset of the MediaTek SDK headers (`vmgraph.h` etc.) that the ported files need; values match the real SDK. |
| `halah_mremu_jni.cpp` | new | JNI bridge: stages guest rects through host buffers (Halah guest memory is sparse/offset-based, MREmu's is host pointers), calls `mremu_blit_rect`, writes back. Falls back to the Kotlin loop on failure. |

The remaining MREmu graphics logic — layer management, flush/flatten
compositing, the `vm_graphic_*` primitive entry points, GraphicOld
lock/screen-buffer APIs and text rendering — is ported 1:1 into
`MreMachine.kt`'s host dispatch (`resolveSurface`, `clipBox`,
`fillRectTwoColors`, `lineSurface`, `fillEllipseSurface`, …), because it
is expressed in terms of MREmu's `AppContext`/`Graphic` singletons and
host-pointer guest memory, which do not exist in Halah's offset-based
engine. The pixel-level decisions (clip boxes, blend math, transparent
colour handling, canvas frame walking) follow the MREmu sources.

Host-side verification: `../tests/mremu_host_test.cpp` exercises the
canvas factory/frame walk and the blit's format conversion, transparency
and alpha blending without Android.
