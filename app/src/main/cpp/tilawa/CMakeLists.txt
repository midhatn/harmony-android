# SPDX-License-Identifier: Apache-2.0
# Builds libtilawa.so: Bellard QuickJS 2026-06-04 (MIT) + Harmony Tilawa JNI shim + native C Kaldi
# 80-dim log-mel Fbank + native C DP local alignment column (local_step.c, MIT).
# Strictly compiled for arm64-v8a with Android 15/16 16 KB PT_LOAD alignment (-Wl,-z,max-page-size=16384).
cmake_minimum_required(VERSION 3.22)
project(harmony_tilawa C)

set(QJS ${CMAKE_CURRENT_SOURCE_DIR}/quickjs)
file(STRINGS ${QJS}/VERSION QJS_VERSION)

add_library(tilawa SHARED
    tilawa_jni.c
    ${QJS}/quickjs.c
    ${QJS}/libregexp.c
    ${QJS}/libunicode.c
    ${QJS}/cutils.c
    ${QJS}/dtoa.c
)

target_compile_definitions(tilawa PRIVATE
    _GNU_SOURCE
    CONFIG_VERSION="${QJS_VERSION}"
)

# -O2 in all build types so debug builds run real-time recitation smoothly; -fwrapv matches QuickJS Makefile.
target_compile_options(tilawa PRIVATE
    -O2
    -fwrapv
    -Wno-sign-compare
    -Wno-unused-parameter
)

option(TILAWA_NATIVE_SEARCH "Enable QuickJS native C DP alignment column (__tilawaLocalStepV1)" ON)
if(TILAWA_NATIVE_SEARCH)
    target_sources(tilawa PRIVATE local_step.c)
    target_compile_definitions(tilawa PRIVATE TILAWA_NATIVE_SEARCH=1)
    # Preserve exact IEEE-754 binary64 tie semantics matching JS local search.
    set_source_files_properties(local_step.c PROPERTIES
        COMPILE_OPTIONS "-fno-fast-math;-ffp-contract=off"
    )
endif()

if(ANDROID)
    target_link_libraries(tilawa m)
    target_link_options(tilawa PRIVATE -Wl,-z,max-page-size=16384)
endif()
