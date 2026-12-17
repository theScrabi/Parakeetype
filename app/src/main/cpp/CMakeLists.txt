# JNI wrapper around llama.cpp for the post-processing LLM (GGUF models).
#
# Built for arm64-v8a (phones) and x86_64 (emulator) as shared libraries, with every CPU variant
# of ggml as its own library and the best one for the device's CPU loaded at runtime (dotprod /
# i8mm / SVE …), as upstream's Android example does.
cmake_minimum_required(VERSION 3.22)
project(parakeetype_llm C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# The llama library only: no tools, tests, server or UI, nothing that downloads at build time.
foreach(opt LLAMA_BUILD_COMMON LLAMA_BUILD_TESTS LLAMA_BUILD_TOOLS LLAMA_BUILD_EXAMPLES
        LLAMA_BUILD_SERVER LLAMA_BUILD_APP LLAMA_BUILD_UI LLAMA_BUILD_HTML LLAMA_USE_PREBUILT_UI
        LLAMA_CONNECT LLAMA_OPENSSL GGML_OPENMP GGML_CPU_KLEIDIAI GGML_LLAMAFILE)
    set(${opt} OFF CACHE BOOL "" FORCE)
endforeach()

set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL ON CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS ON CACHE BOOL "" FORCE)

add_subdirectory(llama.cpp)

add_library(parakeetype_llm SHARED llm_jni.cpp)
target_link_libraries(parakeetype_llm PRIVATE llama ggml log)
