# SPDX-License-Identifier: MIT
# FDK is not GPL-compatible; packaging its notices does not grant a linking exception.
include_guard(GLOBAL)

function(eld_add_private_owned_fdk)
    option(LIBREPODS_PRIVATE_WIDE_PCM "Private Pixel PCM32/Q31 experiment" OFF)
    if(TARGET fdk-aac OR TARGET eld_owned_fdk)
        message(FATAL_ERROR "The private owned encoder must build its own pinned FDK target")
    endif()
    set(FDK_REVISION cac04476081a23c870fed05c36228cd02c5e7c3d)
    set(FDK_SOURCE_SHA256 1b572fcb5e2a81aa0447a92ca95bfe4979f3edfc09918e0627b726bcd0165ff1)
    set(LIBREPODS_FDK_ARCHIVE "" CACHE FILEPATH "Optional offline copy of the pinned private FDK source archive")
    if(LIBREPODS_FDK_ARCHIVE)
        if(NOT EXISTS "${LIBREPODS_FDK_ARCHIVE}" OR IS_DIRECTORY "${LIBREPODS_FDK_ARCHIVE}")
            message(FATAL_ERROR "LIBREPODS_FDK_ARCHIVE must name the pinned source archive file")
        endif()
        file(SHA256 "${LIBREPODS_FDK_ARCHIVE}" FDK_ARCHIVE_SHA256)
        if(NOT FDK_ARCHIVE_SHA256 STREQUAL FDK_SOURCE_SHA256)
            message(FATAL_ERROR "FDK source archive SHA-256 mismatch")
        endif()
        set(FDK_SOURCE_URL "${LIBREPODS_FDK_ARCHIVE}")
    else()
        set(FDK_SOURCE_URL "https://codeload.github.com/mstorsjo/fdk-aac/zip/${FDK_REVISION}")
    endif()
    # Keep upstream options local to this function rather than changing the app's cache.
    set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)
    set(BUILD_SHARED_LIBS OFF)
    set(BUILD_PROGRAMS OFF)
    set(FDK_AAC_INSTALL_CMAKE_CONFIG_MODULE OFF)
    set(FDK_AAC_INSTALL_PKGCONFIG_MODULE OFF)
    include(FetchContent)
    if(POLICY CMP0135)
        cmake_policy(SET CMP0135 NEW)
    endif()
    # FetchContent repeats the name in nested paths that Ninja opens on Windows.
    FetchContent_Declare(fdk
        URL "${FDK_SOURCE_URL}" URL_HASH "SHA256=${FDK_SOURCE_SHA256}"
        SOURCE_SUBDIR librepods_not_a_build_directory)
    FetchContent_MakeAvailable(fdk)
    set(FDK_BUILD_SOURCE "${fdk_SOURCE_DIR}")
    set(OWNED_PCM_BITS 16)
    if(LIBREPODS_PRIVATE_WIDE_PCM)
        # Never modify a shared FetchContent cache or an existing S16 build.
        set(FDK_BUILD_SOURCE "${CMAKE_CURRENT_BINARY_DIR}/fdk-q31-source")
        file(COPY "${fdk_SOURCE_DIR}/" DESTINATION "${FDK_BUILD_SOURCE}")
        set(PCM_HEADER "${FDK_BUILD_SOURCE}/libSYS/include/machine_type.h")
        # COPY can skip a generated file with the same timestamp as upstream.
        file(READ "${fdk_SOURCE_DIR}/libSYS/include/machine_type.h" PCM_SOURCE)
        string(REPLACE "\r\n" "\n" PCM_SOURCE "${PCM_SOURCE}")
        set(PCM_S16 "typedef SHORT INT_PCM;\n#define MAXVAL_PCM MAXVAL_SGL\n#define MINVAL_PCM MINVAL_SGL\n#define WAV_BITS 16\n#define SAMPLE_BITS 16")
        set(PCM_Q31 "typedef LONG INT_PCM;\n#define MAXVAL_PCM MAXVAL_DBL\n#define MINVAL_PCM MINVAL_DBL\n#define WAV_BITS 32\n#define SAMPLE_BITS 32")
        string(FIND "${PCM_SOURCE}" "${PCM_S16}" PCM_POSITION)
        if(PCM_POSITION LESS 0)
            message(FATAL_ERROR "The pinned FDK S16 PCM definition changed; refusing a mixed-width build")
        endif()
        string(REPLACE "${PCM_S16}" "${PCM_Q31}" PCM_SOURCE "${PCM_SOURCE}")
        string(CONCAT PCM_NOTICE
            "Third-Party Modified Version of the Fraunhofer FDK AAC Codec Library for Android. "
            "LibrePods private experiment, 2026-10-26: enabled existing 32-bit PCM paths. "
            "2026-12-13: optional per-encoder quantization floor for test tones. "
            "2026-12-14: preserve quiet stereo bands in sparse 256 kb/s AAC-ELD frames. "
            "On 2026-12-15 LibrePods extended the stereo adjustment to weak tones beside broadband sound.")
        file(WRITE "${PCM_HEADER}" "/* ${PCM_NOTICE} */\n${PCM_SOURCE}")
        # Only the private translation unit knows FDK's opaque handle layout.
        # Always read the unmodified file, including on repeated configuration.
        set(AAC_UNIT "libAACenc/src/aacenc_lib.cpp")
        file(READ "${fdk_SOURCE_DIR}/${AAC_UNIT}" AAC_SOURCE)
        configure_file("${CMAKE_CURRENT_FUNCTION_LIST_DIR}/owned_fdk_hearing.inc"
            "${FDK_BUILD_SOURCE}/libAACenc/src/owned_fdk_hearing.inc" COPYONLY)
        file(WRITE "${FDK_BUILD_SOURCE}/${AAC_UNIT}"
            "/* ${PCM_NOTICE} */\n${AAC_SOURCE}\n#include \"owned_fdk_hearing.inc\"\n")
        # Scope the extra headroom to the measured preset. The decision belongs
        # to each encoder, including during simultaneous music and bench runs.
        set(PSY_DIR "libAACenc/src")
        foreach(UNIT psy_configuration.h psy_main.cpp)
            file(READ "${fdk_SOURCE_DIR}/${PSY_DIR}/${UNIT}" SOURCE)
            string(REPLACE "\r\n" "\n" SOURCE "${SOURCE}")
            if(UNIT STREQUAL "psy_configuration.h")
                string(REPLACE "} PSY_CONFIGURATION;" "  bool sparseStereo;\n} PSY_CONFIGURATION;" SOURCE "${SOURCE}")
            else()
                set(INIT "useIS, useMS, &(hPsy->psyConf[0]), filterBank);")
                string(REPLACE "${INIT}"
                    "${INIT}\n  hPsy->psyConf[0].sparseStereo = filterBank == FB_ELD && channelsEff == 2 &&\n      sampleRate == 48000 && granuleLength == 480 && bitRate == 256000;"
                    SOURCE "${SOURCE}")
                set(CLAMP [=[      for (i = 0; i < psyData[ch]->sfbActive; i++) {
        psyOutChannel[ch]->sfbThresholdLdData[i] =
            fixMax(psyOutChannel[ch]->sfbThresholdLdData[i],
                   FL2FXCONST_DBL(-0.515625f));
      }]=])
                string(REPLACE "${CLAMP}" "#include \"owned_fdk_stereo.inc\"" SOURCE "${SOURCE}")
                if(NOT SOURCE MATCHES "owned_fdk_stereo.inc")
                    message(FATAL_ERROR "Pinned FDK long-window clamp changed")
                endif()
            endif()
            if(NOT SOURCE MATCHES "sparseStereo")
                message(FATAL_ERROR "Pinned FDK psychoacoustic configuration changed")
            endif()
            file(WRITE "${FDK_BUILD_SOURCE}/${PSY_DIR}/${UNIT}" "/* ${PCM_NOTICE} */\n${SOURCE}")
        endforeach()
        configure_file("${CMAKE_CURRENT_FUNCTION_LIST_DIR}/owned_fdk_stereo.inc"
            "${FDK_BUILD_SOURCE}/${PSY_DIR}/owned_fdk_stereo.inc" COPYONLY)
        file(WRITE "${FDK_BUILD_SOURCE}/LIBREPODS-MODIFICATIONS.txt" "${PCM_NOTICE}\n")
        set(OWNED_PCM_BITS 32)
    endif()
    add_subdirectory("${FDK_BUILD_SOURCE}" "${fdk_BINARY_DIR}" EXCLUDE_FROM_ALL)
    get_target_property(FDK_TARGET_TYPE fdk-aac TYPE)
    if(NOT FDK_TARGET_TYPE STREQUAL "STATIC_LIBRARY")
        message(FATAL_ERROR "The private owned FDK target must remain static and hidden")
    endif()
    set_target_properties(fdk-aac PROPERTIES POSITION_INDEPENDENT_CODE ON
        C_VISIBILITY_PRESET hidden CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON
        CXX_STANDARD 17 CXX_STANDARD_REQUIRED ON)
    set(ELD_ROOT "${CMAKE_CURRENT_FUNCTION_LIST_DIR}")
    set(OWNED_TEST_ROOT "${ELD_ROOT}/../../../../../tools/native-owned-fdk-tests")
    if(ANDROID)
        target_include_directories(fdk-aac PRIVATE "${OWNED_TEST_ROOT}/compat")
    endif()
    add_library(eld_owned_fdk STATIC "${ELD_ROOT}/owned_fdk_encoder.cpp")
    target_include_directories(eld_owned_fdk PUBLIC "${ELD_ROOT}")
    target_compile_definitions(eld_owned_fdk PUBLIC ELD_OWNED_PCM_BITS=${OWNED_PCM_BITS}
        PRIVATE ELD_OWNED_FDK_REVISION="${FDK_REVISION}")
    target_link_libraries(eld_owned_fdk PRIVATE fdk-aac)
    set_target_properties(eld_owned_fdk PROPERTIES POSITION_INDEPENDENT_CODE ON
        CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
    if(ANDROID)
        target_link_libraries(eld_owned_fdk PUBLIC log)
    endif()
    file(MAKE_DIRECTORY "${CMAKE_BINARY_DIR}/licenses")
    configure_file("${fdk_SOURCE_DIR}/NOTICE" "${CMAKE_BINARY_DIR}/licenses/NOTICE-FDK.txt" COPYONLY)
    configure_file("${OWNED_TEST_ROOT}/LICENSE" "${CMAKE_BINARY_DIR}/licenses/NOTICE-owned-fdk-MIT.txt" COPYONLY)
    if(LIBREPODS_PRIVATE_WIDE_PCM)
        configure_file("${FDK_BUILD_SOURCE}/LIBREPODS-MODIFICATIONS.txt"
            "${CMAKE_BINARY_DIR}/licenses/NOTICE-FDK-modifications.txt" COPYONLY)
    endif()
    if(ANDROID AND LIBREPODS_ELD_ASSETS_DIR)
        if(NOT LIBREPODS_PRIVATE_WIDE_PCM)
            message(FATAL_ERROR "The app's bundled AAC-ELD assets require the PCM32/Q31 encoder")
        endif()
        set(ASSET_NOTICES "${LIBREPODS_ELD_ASSETS_DIR}/aac-eld")
        file(MAKE_DIRECTORY "${ASSET_NOTICES}")
        # ABI configure tasks share these identical notices; serialize their atomic copies.
        file(LOCK "${LIBREPODS_ELD_ASSETS_DIR}/.notices.lock" GUARD FUNCTION TIMEOUT 60)
        foreach(NOTICE_NAME NOTICE-FDK.txt NOTICE-owned-fdk-MIT.txt NOTICE-FDK-modifications.txt)
            configure_file("${CMAKE_BINARY_DIR}/licenses/${NOTICE_NAME}" "${ASSET_NOTICES}/${NOTICE_NAME}" COPYONLY)
        endforeach()
    endif()
endfunction()
