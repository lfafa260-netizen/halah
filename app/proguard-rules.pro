# Halah VXP Emulator
# Keep the LZMA/XZ decoder intact (used for compressed .vxp packages).
-keep class org.tukaani.xz.** { *; }
-dontwarn org.tukaani.xz.**
# JNI: native method names are looked up by symbol in libhalah_engine.so.
-keepclasseswithmembernames class * {
    native <methods>;
}
