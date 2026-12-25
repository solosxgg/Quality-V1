cmake_minimum_required(VERSION 3.22.1)
project(topaz_upscaler LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Path to ncnn-android-vulkan-shared
set(NCNN_ROOT "${CMAKE_SOURCE_DIR}/../../../../third_party/ncnn-android-vulkan")
set(ncnn_DIR "${NCNN_ROOT}/${ANDROID_ABI}/lib/cmake/ncnn")

find_package(ncnn REQUIRED)

if(DEFINED NCNN_VULKAN AND NOT NCNN_VULKAN)
    message(FATAL_ERROR "NCNN_VULKAN must be enabled in linked ncnn package")
endif()

add_library(topaz_upscaler SHARED
    upscaler.cpp
    rife_interpolator.cpp
    face_restore.cpp
    topaz_polish.cpp
    jni_bridge.cpp
)

target_link_libraries(topaz_upscaler
    ncnn
    jnigraphics
    android
    log
)
