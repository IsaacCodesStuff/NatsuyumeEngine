cmake_minimum_required(VERSION 3.20)
project(natsuyume_jni LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

if(NOT ANDROID)
    find_package(JNI REQUIRED)
endif()

# Placeholder interface target for Milestone 0.
# Actual JNI sources and libmpv bindings will be added in a future milestone.
add_library(natsuyume_jni INTERFACE)

if(NOT ANDROID)
    target_include_directories(natsuyume_jni INTERFACE ${JNI_INCLUDE_DIRS})
endif()
