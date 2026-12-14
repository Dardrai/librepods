cmake_minimum_required(VERSION 3.22.1)

project("l2c_fcr_hook")
set(CMAKE_CXX_STANDARD 23)
option(LIBREPODS_HEARING_BENCH "Private, out-of-ear Pixel signal comparison" OFF)
option(LIBREPODS_PRIVATE_OWNED_FDK "Build the bundled AAC-ELD encoder; see AAC-ELD-XPOSED.md licensing notes" ON)
option(LIBREPODS_PRIVATE_WIDE_PCM "Use PCM32/Q31 input for the Pixel AAC-ELD encoder" ON)
if(LIBREPODS_PRIVATE_WIDE_PCM AND NOT LIBREPODS_PRIVATE_OWNED_FDK)
    message(FATAL_ERROR "Wide Pixel PCM requires the matching private owned FDK backend")
endif()
option(ELD_KEEP_GAME_FLUSH_BASELINE "Keep the captured flush timeout even on the supported Game Mode controller" OFF)
option(ELD_KEEP_GAME_PACKET_BASELINE "Keep captured packet permissions even on the supported Game Mode controller" OFF)
option(LIBREPODS_NATIVE_TRACE "Verbose native hook diagnostics" OFF)
option(LIBREPODS_RTP_TRIAL "Enable the Pixel AAC-ELD RTP recovery experiment" OFF)
option(LIBREPODS_PACKET_PAIR_TRIAL "Enable the Pixel AAC-ELD packet grouping comparison" OFF)
if(NOT LIBREPODS_PACKET_PAIR_TRIAL AND NOT LIBREPODS_RTP_TRIAL)
    set(default_short_motion ON)
endif()
option(LIBREPODS_SHORT_MOTION_TRIAL "Advertise short motion reports on the supported Pixel stack" ${default_short_motion})
if(LIBREPODS_PACKET_PAIR_TRIAL AND LIBREPODS_RTP_TRIAL)
    message(FATAL_ERROR "The single-AU RTP recovery experiment cannot run with the packet-pair trial")
endif()
if(LIBREPODS_SHORT_MOTION_TRIAL AND (LIBREPODS_PACKET_PAIR_TRIAL OR LIBREPODS_RTP_TRIAL))
    message(FATAL_ERROR "The short-motion trial requires ordinary single-AU RTP")
endif()

if(ANDROID_ABI STREQUAL "arm64-v8a")
    add_subdirectory(spatial)
endif()

add_library(dongle_hid SHARED dongle_hid.cpp)
target_compile_options(dongle_hid PRIVATE -O2 -fvisibility=hidden -Wall -Wextra -Werror)
target_link_options(dongle_hid PRIVATE -Wl,--strip-all -Wl,--gc-sections -Wl,-z,max-page-size=16384)

add_library(hiddenapi SHARED
        hiddenapi.cpp
)

target_compile_options(hiddenapi PRIVATE
        -O2
        -fvisibility=hidden
)

target_link_options(hiddenapi PRIVATE
        -Wl,--strip-all
        -Wl,--gc-sections
)

target_link_libraries(hiddenapi
        android
        log
)


set(XPOSED_SRC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../xposed/cpp)

add_library(fluoride_hooks SHARED
        fluoride_hooks.cpp
        eld/wire.cpp
        eld/fdk_encoder.cpp
        eld/encoder_interface.cpp
        eld/note8_adapter.cpp
        eld/game_host.cpp
        eld/hal_adapter.cpp
        eld/runtime.cpp
        eld/pixel17_codec.cpp
        eld/pixel17_registry.cpp
        eld/pixel17_wire_hooks.cpp
        eld/pixel17_cohort.cpp
        eld/symbol_image.cpp
        eld/pixel17_runtime.cpp
        eld/pixel17_contract.cpp
        eld/pixel17_vtable_contract.cpp
        eld/pixel17_wire_contract.cpp
        eld/pixel17_hci.cpp
        eld/pixel17_hci_contract.cpp
        eld/pixel17_game_host.cpp
        eld/pixel17_game_memory.cpp
        eld/pixel17_game_host_contract.cpp
        eld/pixel17_game_runtime.cpp
        eld/pixel17_packet_policy.cpp
        eld/pixel17_packet_contract.cpp
        eld/hook_transaction.cpp

        xz/xz_crc32.c
        xz/xz_crc64.c
        xz/xz_sha256.c
        xz/xz_dec_stream.c
        xz/xz_dec_lzma2.c
        xz/xz_dec_bcj.c
)

target_include_directories(fluoride_hooks PRIVATE
        xz
)

target_compile_definitions(fluoride_hooks PRIVATE
        LIBREPODS_NATIVE_TRACE=$<BOOL:${LIBREPODS_NATIVE_TRACE}>
        ELD_PRIVATE_WIDE_PCM=$<BOOL:${LIBREPODS_PRIVATE_WIDE_PCM}>
        ELD_KEEP_GAME_FLUSH_BASELINE=$<BOOL:${ELD_KEEP_GAME_FLUSH_BASELINE}>
        ELD_KEEP_GAME_PACKET_BASELINE=$<BOOL:${ELD_KEEP_GAME_PACKET_BASELINE}>
        LIBREPODS_PACKET_PAIR_TRIAL=$<BOOL:${LIBREPODS_PACKET_PAIR_TRIAL}>
        LIBREPODS_SHORT_MOTION_TRIAL=$<BOOL:${LIBREPODS_SHORT_MOTION_TRIAL}>
        XZ_DEC_X86
        XZ_DEC_ARM
        XZ_DEC_ARMTHUMB
        XZ_DEC_ARM64
        XZ_DEC_ANY_CHECK
        XZ_USE_CRC64
        XZ_USE_SHA256
        XZ_DEC_CONCATENATED
)
if(LIBREPODS_RTP_TRIAL AND ANDROID_ABI STREQUAL "arm64-v8a")
    target_compile_definitions(fluoride_hooks PRIVATE LIBREPODS_RTP_TRIAL=1)
endif()

target_link_libraries(fluoride_hooks
        PRIVATE
        android
        log
        dl
)

if(LIBREPODS_PRIVATE_OWNED_FDK)
    message(WARNING "Bundled FDK-AAC is not GPL-compatible; see AAC-ELD-XPOSED.md licensing notes")
    include(eld/owned_fdk.cmake)
    eld_add_private_owned_fdk()
    target_link_libraries(fluoride_hooks PRIVATE eld_owned_fdk)
    if(LIBREPODS_HEARING_BENCH AND LIBREPODS_PRIVATE_WIDE_PCM AND ANDROID_ABI STREQUAL "arm64-v8a")
        set(HEARING_TOOLS "${CMAKE_CURRENT_SOURCE_DIR}/../../../../tools/hearing-audio-check")
        target_sources(fluoride_hooks PRIVATE "${HEARING_TOOLS}/seal_observer.cpp")
        target_link_libraries(fluoride_hooks PRIVATE fdk-aac)
        target_include_directories(fluoride_hooks PRIVATE "${HEARING_TOOLS}")
        target_compile_definitions(fluoride_hooks PRIVATE LIBREPODS_HEARING_BENCH=1)
    endif()
    target_compile_definitions(fluoride_hooks PRIVATE ELD_PRIVATE_OWNED_FDK=1)
    target_link_options(fluoride_hooks PRIVATE -Wl,--exclude-libs,ALL)
endif()
