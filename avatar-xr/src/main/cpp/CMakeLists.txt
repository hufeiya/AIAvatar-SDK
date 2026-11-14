cmake_minimum_required(VERSION 3.22.1)
project(avatarxr LANGUAGES CXX)

# Khronos 官方 loader AAR 的 prefab 包(AAR 内 OpenXRConfig.cmake 已核实,
# 目标名 OpenXR::openxr_loader + OpenXR::headers)
find_package(OpenXR REQUIRED CONFIG)

add_library(avatarxr SHARED
        xr_instance.cpp
        xr_session.cpp
        xr_swapchain.cpp
        xr_passthrough.cpp
        xr_input.cpp
        xr_frame.cpp
        xr_foveation.cpp
        xr_depth.cpp
        xr_subtitle.cpp
        xr_panel.cpp
        jni_bridge.cpp)

target_link_libraries(avatarxr PRIVATE
        android
        log
        EGL
        GLESv3
        OpenXR::openxr_loader)

target_compile_options(avatarxr PRIVATE -Wall -Wextra)
