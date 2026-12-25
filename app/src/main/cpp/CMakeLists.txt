cmake_minimum_required(VERSION 3.22.1)
project(halah_engine C)

# Native guest engine: sparse paged memory + ARMv5TE/Thumb interpreter.
# Pure C11, no external dependencies (halah_engine.c is also compiled
# standalone on the host for unit tests, see tests/engine_test.c).
add_library(halah_engine SHARED
    halah_engine.c
    halah_jni.c)

target_compile_options(halah_engine PRIVATE -O3 -std=c11)
target_include_directories(halah_engine PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
