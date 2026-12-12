cmake_minimum_required(VERSION 3.22.1)
project(ycoda_quickjs C)

include(FetchContent)
FetchContent_Declare(quickjs
    URL https://bellard.org/quickjs/quickjs-2026-06-04.tar.xz
    URL_HASH SHA256=b376e839b322978313d929fd20663b11ba58b75df5a46c126dd19ea2fa70ad2a
)
FetchContent_MakeAvailable(quickjs)

add_library(ycoda_quickjs SHARED
    quickjs_jni.c
    ${quickjs_SOURCE_DIR}/quickjs.c
    ${quickjs_SOURCE_DIR}/libregexp.c
    ${quickjs_SOURCE_DIR}/libunicode.c
    ${quickjs_SOURCE_DIR}/cutils.c
    ${quickjs_SOURCE_DIR}/dtoa.c
)
target_include_directories(ycoda_quickjs PRIVATE ${quickjs_SOURCE_DIR})
target_compile_definitions(ycoda_quickjs PRIVATE _GNU_SOURCE CONFIG_VERSION="2026-06-04")
target_compile_options(ycoda_quickjs PRIVATE -fvisibility=hidden)
target_link_libraries(ycoda_quickjs PRIVATE m)
