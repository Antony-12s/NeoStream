cmake_minimum_required(VERSION 3.22)
project(neostream_shim C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS ON)

# NOTE: libneostream_shim.so is an LD_PRELOAD library injected into the glibc-based
# ARM64 Micro-Firefox process via $NEOSTREAM_LD_SO.
# Therefore, it MUST be compiled against an aarch64-linux-gnu (glibc) sysroot —
# NOT Android Bionic NDK — to match glibc struct stat layout and symbol versions.
add_library(neostream_shim SHARED neostream_shim.c)
target_compile_definitions(neostream_shim PRIVATE _GNU_SOURCE)
target_compile_options(neostream_shim PRIVATE -Wall -Wextra -O2 -fPIC)
target_link_libraries(neostream_shim PRIVATE dl)
set_target_properties(neostream_shim PROPERTIES
    OUTPUT_NAME "neostream_shim"
    PREFIX "lib"
)
