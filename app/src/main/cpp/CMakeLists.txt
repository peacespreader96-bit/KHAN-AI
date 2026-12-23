cmake_minimum_required(VERSION 3.22.1)
project(akhm LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)

# --- Shared minimal flags for fast Android arm64-v8a builds ---
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)

# --- 1. llama.cpp + libmtmd (Vision) isolated inside libakhm_llm.so ---
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(MTMD_VIDEO OFF CACHE BOOL "" FORCE)

add_subdirectory(llama.cpp llama_build EXCLUDE_FROM_ALL)
add_subdirectory(llama.cpp/tools/mtmd mtmd_build EXCLUDE_FROM_ALL)

add_library(akhm_llm SHARED akhm_native.cpp)
target_compile_definitions(akhm_llm PRIVATE AKHM_BUILD_LLM=1)
target_include_directories(akhm_llm PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/include
    ${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/ggml/include
    ${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/tools/mtmd
)
target_link_libraries(akhm_llm PRIVATE
    llama
    mtmd
    ggml
    log
    android
)
target_compile_options(akhm_llm PRIVATE -O3 -fno-rtti -fexceptions)
target_link_options(akhm_llm PRIVATE -Wl,--exclude-libs,ALL)

# --- 2. stable-diffusion.cpp isolated inside libakhm_sd.so (upstream ggml compat) ---
if (EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/stable-diffusion.cpp/CMakeLists.txt")
    set(SD_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(SD_BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
    set(SD_USE_UPSTREAM_GGML ON CACHE BOOL "" FORCE)
    set(SD_GGML_SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/ggml" CACHE PATH "" FORCE)
    add_subdirectory(stable-diffusion.cpp sd_build EXCLUDE_FROM_ALL)

    add_library(akhm_sd SHARED akhm_native.cpp)
    target_compile_definitions(akhm_sd PRIVATE AKHM_BUILD_SD=1)
    target_include_directories(akhm_sd PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/stable-diffusion.cpp/include
    )
    target_link_libraries(akhm_sd PRIVATE
        stable-diffusion
        log
        android
    )
    target_compile_options(akhm_sd PRIVATE -O3 -fno-rtti -fexceptions)
    target_link_options(akhm_sd PRIVATE -Wl,--exclude-libs,ALL)
endif()
