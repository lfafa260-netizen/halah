# Halah VXP Emulator
# Keep the LZMA/XZ decoder intact (used for compressed .vxp packages).
-keep class org.tukaani.xz.** { *; }
-dontwarn org.tukaani.xz.**
