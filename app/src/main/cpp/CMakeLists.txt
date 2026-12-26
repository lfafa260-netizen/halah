cmake_minimum_required(VERSION 3.22.1)

# Statically link the C++ runtime so libhalah_engine.so is self-contained:
# v1.7.0's .so depended on the shared STL, which may be missing on some
# devices (UnsatisfiedLinkError -> force close when opening a game).
# The Android toolchain reads ANDROID_STL during project(), so set it here.
set(ANDROID_STL c++_static CACHE STRING "STL variant" FORCE)

project(halah_engine C CXX)

# Native guest engine: sparse paged memory + ARMv5TE/Thumb interpreter
# (halah_engine.c / halah_jni.c, pure C11), plus the MREmu graphics core
# in C++ (mremu/: Canvas + Blt/master_blt ported from XimikBoda/MREmu,
# used for every format-converting blit via halah_mremu_jni.cpp).
# halah_engine.c is also compiled standalone on the host for unit tests
# (see tests/engine_test.c and tests/mremu_host_test.cpp).
add_library(halah_engine SHARED
    halah_engine.c
    halah_jni.c
    mremu/Canvas.cpp
    mremu/Blt.cpp
    mremu/halah_mremu_jni.cpp)

target_compile_options(halah_engine PRIVATE -O3
    $<$<COMPILE_LANGUAGE:C>:-std=c11>)
set_target_properties(halah_engine PROPERTIES
    CXX_STANDARD 17
    CXX_STANDARD_REQUIRED ON)
target_include_directories(halah_engine PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/mremu)
