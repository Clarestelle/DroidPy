cmake_minimum_required(VERSION 3.22.1)
project(droidpy_python_runtime LANGUAGES CXX)

add_library(droidpy_python_runtime SHARED
    official_python_runtime_jni.cpp
)

target_compile_features(droidpy_python_runtime PRIVATE cxx_std_17)
target_compile_options(droidpy_python_runtime PRIVATE
    -Wall
    -Wextra
    -Werror
)

target_link_libraries(droidpy_python_runtime
    android
    log
    dl
)
