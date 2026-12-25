cmake_minimum_required(VERSION 3.20)
project(natsuyume_jni LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

if(NOT ANDROID)
    find_package(JNI REQUIRED)
    find_package(PkgConfig REQUIRED)
    pkg_check_modules(MPV REQUIRED IMPORTED_TARGET mpv)
endif()

add_library(natsuyume_jni SHARED
    natsuyume_jni.cpp
)

set_target_properties(natsuyume_jni PROPERTIES
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON
)

target_compile_options(natsuyume_jni PRIVATE
    -Wall
    -Wextra
    -Wpedantic
    -Wconversion
    -Wshadow
)

if(NOT ANDROID)
    target_include_directories(natsuyume_jni PRIVATE ${JNI_INCLUDE_DIRS})
    target_link_libraries(natsuyume_jni PRIVATE PkgConfig::MPV)
endif()
