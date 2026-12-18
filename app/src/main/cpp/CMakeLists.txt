# Native code: transcribe.cpp for the Cohere Transcribe speech model (GGUF), built against the
# ggml of the llama.cpp submodule, plus its JNI wrappers in one library.
#
# Built for arm64-v8a (phones) and x86_64 (emulator) as shared libraries, with every CPU variant
# of ggml as its own library and the best one for the device's CPU loaded at runtime (dotprod /
# i8mm / SVE …), as upstream's Android example does.
cmake_minimum_required(VERSION 3.22)
project(parakeetype_native C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Only ggml from llama.cpp (not the llama library): no tests or examples, no OpenMP.
foreach(opt GGML_BUILD_TESTS GGML_BUILD_EXAMPLES GGML_OPENMP GGML_CPU_KLEIDIAI GGML_LLAMAFILE)
    set(${opt} OFF CACHE BOOL "" FORCE)
endforeach()

set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL ON CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS ON CACHE BOOL "" FORCE)

add_subdirectory(llama.cpp/ggml)
# The transcribe library, built against that ggml (see transcribe.cmake).
include(transcribe.cmake)

add_library(parakeetype_native SHARED ggml_jni.cpp stt_jni.cpp)
target_link_libraries(parakeetype_native PRIVATE transcribe ggml log)
