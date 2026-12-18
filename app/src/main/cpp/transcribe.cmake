# Builds transcribe.cpp (the speech-to-text library that runs Cohere Transcribe GGUF models) as
# the static library `transcribe`, against the ggml that llama.cpp builds: the process holds a
# single ggml, so the CPU backend libraries (one per instruction-set level, picked at runtime)
# are loaded once and serve both the speech model and the post-processing LLM.
#
# transcribe.cpp's own CMakeLists always builds its vendored (patched) ggml, so it is not added
# with add_subdirectory: the source list is read from its src/CMakeLists.txt instead, so a
# submodule update picks up new files. Its vendored ggml carries two API additions that
# llama.cpp's ggml lacks; transcribe.cpp uses them in one file (src/transcribe.cpp), which is
# compiled from a copy with these two uses replaced:
#   - ggml_backend_set_reg_filter: the allowed-backend mask (we only ever load the CPU backend);
#   - ggml_backend_dev_props.device_uuid: reported as "no UUID" (NULL).
# The build stops when a replacement no longer matches, i.e. after a transcribe.cpp update that
# needs another look here.
#
# Expects the ggml target (add_subdirectory(llama.cpp) before including this file).

if(NOT TRANSCRIBE_DIR)
    set(TRANSCRIBE_DIR "${CMAKE_CURRENT_LIST_DIR}/transcribe.cpp")
endif()
set(_tc_src "${TRANSCRIBE_DIR}/src")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
        "${_tc_src}/CMakeLists.txt" "${_tc_src}/transcribe.cpp")

# Source files of the transcribe library (the add_library(transcribe …) call, comments removed).
file(READ "${_tc_src}/CMakeLists.txt" _tc_cmake)
string(REGEX REPLACE "#[^\n]*" "" _tc_cmake "${_tc_cmake}")
if(NOT _tc_cmake MATCHES "add_library\\(transcribe([^)]*)\\)")
    message(FATAL_ERROR "transcribe.cmake: no add_library(transcribe …) in ${_tc_src}/CMakeLists.txt")
endif()
string(REGEX MATCHALL "[A-Za-z0-9_./-]+\\.(cpp|c)" _tc_files "${CMAKE_MATCH_1}")

# src/transcribe.cpp with the two ggml API differences replaced.
file(READ "${_tc_src}/transcribe.cpp" _tc_main)
foreach(_pair
        "ggml_backend_set_reg_filter(&backend_reg_filter);|(void) &backend_reg_filter;"
        "staged.device_uuid  = props.device_uuid;|staged.device_uuid  = nullptr;")
    string(REPLACE "|" ";" _pair "${_pair}")
    list(GET _pair 0 _from)
    list(GET _pair 1 _to)
    string(FIND "${_tc_main}" "${_from}" _at)
    if(_at EQUAL -1)
        message(FATAL_ERROR "transcribe.cmake: '${_from}' not found in transcribe.cpp - check the ggml compatibility notes")
    endif()
    string(REPLACE "${_from}" "${_to}" _tc_main "${_tc_main}")
endforeach()
set(_tc_main_copy "${CMAKE_CURRENT_BINARY_DIR}/transcribe-compat/transcribe.cpp")
file(WRITE "${_tc_main_copy}.new" "${_tc_main}")
configure_file("${_tc_main_copy}.new" "${_tc_main_copy}" COPYONLY)  # only touches it when changed

set(_tc_sources "")
foreach(_f IN LISTS _tc_files)
    if(_f STREQUAL "transcribe.cpp")
        list(APPEND _tc_sources "${_tc_main_copy}")
    else()
        list(APPEND _tc_sources "${_tc_src}/${_f}")
    endif()
endforeach()

add_library(transcribe STATIC ${_tc_sources})
target_include_directories(transcribe PUBLIC "${TRANSCRIBE_DIR}/include" PRIVATE "${_tc_src}")
target_compile_definitions(transcribe
        PUBLIC TRANSCRIBE_STATIC
        PRIVATE TRANSCRIBE_BUILD TRANSCRIBE_COMMIT="v0.6.0"
        MINIZ_NO_INFLATE_APIS MINIZ_NO_STDIO MINIZ_NO_TIME MINIZ_NO_ZLIB_COMPATIBLE_NAMES)
set_target_properties(transcribe PROPERTIES
        POSITION_INDEPENDENT_CODE ON
        C_VISIBILITY_PRESET hidden CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
set_source_files_properties("${_tc_src}/third_party/miniz/miniz.c" PROPERTIES COMPILE_OPTIONS "-w")
set_source_files_properties("${_tc_src}/arch/nemotron3_diar/stream.cpp" PROPERTIES COMPILE_OPTIONS "-ffp-contract=off")
target_link_libraries(transcribe PRIVATE ggml)
