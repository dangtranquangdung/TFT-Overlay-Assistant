cmake_minimum_required(VERSION 3.22.1)

project(tft_llama_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Ép biên dịch Release (-O3 -DNDEBUG) cho toàn bộ llama.cpp & ggml ngay cả khi chạy assembleDebug
# (tránh lỗi ggml bị compile -O0 chỉ chạy ~9 tok/s, giúp tăng tốc gấp 4x-6x trên Android arm64-v8a)
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
add_compile_options(-O3 -DNDEBUG)

include(FetchContent)

# Biên dịch thư viện tĩnh llama, tắt hoàn toàn ví dụ/test/server/curl để rút gọn APK & thời gian build
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(LLAMA_HTTPLIB OFF CACHE BOOL "" FORCE)

# Cấu hình tối ưu cross-compile an toàn trên mọi thiết bị Android arm64-v8a
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_METAL OFF CACHE BOOL "" FORCE)

FetchContent_Declare(
    llama_cpp
    GIT_REPOSITORY https://github.com/ggerganov/llama.cpp.git
    GIT_TAG master
    GIT_SHALLOW TRUE
    GIT_PROGRESS TRUE
)

FetchContent_MakeAvailable(llama_cpp)

add_library(
    llama_jni
    SHARED
    ${CMAKE_CURRENT_SOURCE_DIR}/llama_jni.cpp
)

target_include_directories(
    llama_jni
    PRIVATE
    ${llama_cpp_SOURCE_DIR}/include
    ${llama_cpp_SOURCE_DIR}/ggml/include
)

target_compile_options(
    llama_jni
    PRIVATE
    -O3
    -DNDEBUG
    -ffast-math
    -funroll-loops
    -fexceptions
    -fvisibility=hidden
)

find_library(log-lib log)
find_library(android-lib android)

target_link_libraries(
    llama_jni
    PRIVATE
    llama
    ${log-lib}
    ${android-lib}
)
