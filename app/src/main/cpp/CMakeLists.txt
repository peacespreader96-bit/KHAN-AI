cmake_minimum_required(VERSION 3.22.1)
project(akhm_llm_proj LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

option(AKHM_KLEIDIAI "Enable KleidiAI ARMv8.2-A kernels (switchable for A/B)" ON)

set(CMAKE_C_FLAGS_RELEASE "${CMAKE_C_FLAGS_RELEASE} -O3 -ffunction-sections -fdata-sections -DNDEBUG")
set(CMAKE_CXX_FLAGS_RELEASE "${CMAKE_CXX_FLAGS_RELEASE} -O3 -ffunction-sections -fdata-sections -fvisibility-inlines-hidden -DNDEBUG")

# --- CPU-only arm64-v8a build: armv8.2-a+dotprod+fp16 (no i8mm, SVE, SME) ---
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
set(GGML_CPU_KLEIDIAI ${AKHM_KLEIDIAI} CACHE BOOL "" FORCE)
set(GGML_CPU_REPACK ON CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LTO ON CACHE BOOL "" FORCE)
set(CMAKE_EXE_LINKER_FLAGS "${CMAKE_EXE_LINKER_FLAGS} -fuse-ld=lld")
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -fuse-ld=lld")
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)

# --- llama.cpp + Jinja common + libmtmd (Vision) ---
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_SUBPROCESS OFF CACHE BOOL "" FORCE)
set(MTMD_VIDEO OFF CACHE BOOL "" FORCE)

add_subdirectory(llama.cpp llama_build EXCLUDE_FROM_ALL)
add_subdirectory(llama.cpp/tools/mtmd mtmd_build EXCLUDE_FROM_ALL)

if(TARGET llama-common)
    set(AKHM_COMMON_TARGET llama-common)
else()
    set(AKHM_COMMON_TARGET common)
endif()

add_library(akhm_llm SHARED
    llm_engine.cpp
    akhm_llm_jni.cpp
)
target_compile_definitions(akhm_llm PRIVATE
    AKHM_BUILD_LLM=1
    AKHM_LLAMA_COMMIT="e805ea6e4295"
)
target_include_directories(akhm_llm PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/include
    ${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/ggml/include
    ${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/common
    ${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/tools/mtmd
)
target_link_libraries(akhm_llm PRIVATE
    llama
    ${AKHM_COMMON_TARGET}
    mtmd
    ggml
    log
    android
)
target_compile_options(akhm_llm PRIVATE
    -O3
    -frtti
    -fexceptions
    -ffunction-sections
    -fdata-sections
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)
target_link_options(akhm_llm PRIVATE
    -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/akhm_llm.map
    -Wl,--exclude-libs,ALL
    -Wl,--gc-sections
    -Wl,--icf=safe
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
)
if(CMAKE_BUILD_TYPE STREQUAL "Release")
    target_link_options(akhm_llm PRIVATE -Wl,--strip-all)
endif()
