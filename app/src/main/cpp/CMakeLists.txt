cmake_minimum_required(VERSION 3.22.1)
project(cugui_recovery LANGUAGES C)

set(RECOVERY_DIR "${CMAKE_CURRENT_SOURCE_DIR}/recovery")

add_library(minlzlib STATIC
    "${RECOVERY_DIR}/minlzlib/minlzlib.c"
)
set_target_properties(minlzlib PROPERTIES
    C_STANDARD 11
    C_STANDARD_REQUIRED YES
)
target_compile_options(minlzlib PRIVATE -O3 -fPIC)

add_library(recovery SHARED
    "${CMAKE_CURRENT_SOURCE_DIR}/recovery_jni.c"
    "${RECOVERY_DIR}/recovery.c"
    "${RECOVERY_DIR}/crapto1.c"
    "${RECOVERY_DIR}/crypto1.c"
    "${RECOVERY_DIR}/bucketsort.c"
    "${RECOVERY_DIR}/mfkey.c"
    "${RECOVERY_DIR}/parity.c"
    "${RECOVERY_DIR}/hardnested.c"
    "${RECOVERY_DIR}/pm3/commonutil.c"
    "${RECOVERY_DIR}/pm3/ui.c"
    "${RECOVERY_DIR}/pm3/util_posix.c"
    "${RECOVERY_DIR}/pm3/util.c"
    "${RECOVERY_DIR}/hardnested/tables.c"
    "${RECOVERY_DIR}/hardnested/hardnested_bruteforce.c"
    "${RECOVERY_DIR}/hardnested/hardnested_bitarray_core.c"
    "${RECOVERY_DIR}/hardnested/hardnested_bf_core.c"
)

target_include_directories(recovery PRIVATE
    "${RECOVERY_DIR}"
)

target_compile_options(recovery PRIVATE -O3)
target_compile_definitions(recovery PRIVATE _GNU_SOURCE DART_SHARED_LIB)

set_target_properties(recovery PROPERTIES
    C_STANDARD 11
    C_STANDARD_REQUIRED YES
)

find_package(Threads REQUIRED)
target_link_libraries(recovery PRIVATE minlzlib Threads::Threads m log)
