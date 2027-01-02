cmake_minimum_required(VERSION 3.22.1)
project(akhm_llm_host_test LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LTO OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON ON CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(LLAMA_HTTPLIB OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)

set(LLAMA_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../main/cpp/llama.cpp")

add_subdirectory("${LLAMA_DIR}" llama_host_build)
add_subdirectory("${LLAMA_DIR}/tools/mtmd" mtmd_host_build)

add_executable(test_llm_engine
    test_llm_engine.cpp
    "${CMAKE_CURRENT_SOURCE_DIR}/../../main/cpp/llm_engine.cpp"
)

target_include_directories(test_llm_engine PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/../../main/cpp"
    "${LLAMA_DIR}/include"
    "${LLAMA_DIR}/ggml/include"
    "${LLAMA_DIR}/common"
    "${LLAMA_DIR}/tools/mtmd"
)

target_link_libraries(test_llm_engine PRIVATE
    llama
    mtmd
    llama-common
)
