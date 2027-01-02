cmake_minimum_required(VERSION 3.22.1)
project(akhm_sd_proj LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

option(AKHM_KLEIDIAI "Enable KleidiAI ARMv8.2-A kernels (switchable for A/B)" ON)

set(CMAKE_C_FLAGS_RELEASE "${CMAKE_C_FLAGS_RELEASE} -O3 -ffunction-sections -fdata-sections -DNDEBUG")
set(CMAKE_CXX_FLAGS_RELEASE "${CMAKE_CXX_FLAGS_RELEASE} -O3 -ffunction-sections -fdata-sections -fvisibility-inlines-hidden -DNDEBUG")

# --- Own static ggml, CPU-only arm64-v8a (armv8.2-a+dotprod+fp16) ---
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SD_BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SD_BUILD_SHARED_GGML_LIB OFF CACHE BOOL "" FORCE)
set(SD_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(SD_WEBP OFF CACHE BOOL "" FORCE)
set(SD_WEBM OFF CACHE BOOL "" FORCE)
set(SD_OPUS OFF CACHE BOOL "" FORCE)
set(SD_OPENSSL OFF CACHE BOOL "" FORCE)
set(SD_BUILD_PCH OFF CACHE BOOL "" FORCE)
set(CMAKE_EXE_LINKER_FLAGS "${CMAKE_EXE_LINKER_FLAGS} -fuse-ld=lld")
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -fuse-ld=lld")
set(SD_BUILD_PCH OFF CACHE BOOL "" FORCE)
set(SD_BUILD_BORINGSSL OFF CACHE BOOL "" FORCE)
set(SD_CUDA OFF CACHE BOOL "" FORCE)
set(SD_HIPBLAS OFF CACHE BOOL "" FORCE)
set(SD_VULKAN OFF CACHE BOOL "" FORCE)
set(SD_METAL OFF CACHE BOOL "" FORCE)
set(SD_OPENCL OFF CACHE BOOL "" FORCE)
set(SD_SYCL OFF CACHE BOOL "" FORCE)
set(SD_MUSA OFF CACHE BOOL "" FORCE)

set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
set(GGML_CPU_KLEIDIAI ${AKHM_KLEIDIAI} CACHE BOOL "" FORCE)
set(GGML_CPU_REPACK ON CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LTO ON CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)

add_subdirectory(stable-diffusion.cpp sd_build EXCLUDE_FROM_ALL)

add_library(akhm_sd SHARED
    sd_engine.cpp
    akhm_sd_jni.cpp
)
target_compile_definitions(akhm_sd PRIVATE
    AKHM_SD_COMMIT="400a53052b71"
)
target_include_directories(akhm_sd PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/stable-diffusion.cpp/include
)
target_link_libraries(akhm_sd PRIVATE
    stable-diffusion
    log
    android
)
target_compile_options(akhm_sd PRIVATE
    -O3
    -frtti
    -fexceptions
    -ffunction-sections
    -fdata-sections
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)
target_link_options(akhm_sd PRIVATE
    -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/akhm_sd.map
    -Wl,--exclude-libs,ALL
    -Wl,--gc-sections
    -Wl,--icf=safe
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
)
if(CMAKE_BUILD_TYPE STREQUAL "Release")
    target_link_options(akhm_sd PRIVATE -Wl,--strip-all)
endif()
