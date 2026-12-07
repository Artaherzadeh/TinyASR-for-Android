cmake_minimum_required(VERSION 3.22.1)
project(tinyasr_android C)

set(TINYASR_BUNDLE_LIB "${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/${ANDROID_ABI}/libtinyasr_bundle.a")

if(NOT EXISTS "${TINYASR_BUNDLE_LIB}")
    message(FATAL_ERROR "Prebuilt Rust archive missing for ABI ${ANDROID_ABI}: ${TINYASR_BUNDLE_LIB}. Run scripts/build_rust_android.ps1 first.")
endif()

add_library(tinyasr_bundle STATIC IMPORTED)
set_target_properties(tinyasr_bundle PROPERTIES
    IMPORTED_LOCATION "${TINYASR_BUNDLE_LIB}"
)

add_library(tinyasr_android SHARED
    tinyasr_jni.c
    tinylid_jni.c
)

target_include_directories(tinyasr_android PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/include"
)

target_compile_options(tinyasr_android PRIVATE
    -O3
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_options(tinyasr_android PRIVATE
    -Wl,-z,max-page-size=16384
)

target_link_libraries(tinyasr_android PRIVATE
    tinyasr_bundle
    log
    m
    dl
)
