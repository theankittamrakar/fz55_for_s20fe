cmake_minimum_required(VERSION 3.22.1)
project(fzlook CXX)
set(CMAKE_CXX_STANDARD 17)
add_library(fzlook SHARED fzengine.cpp merge.cpp jni.cpp)
# Optimised even in debug builds: a photo takes far too long otherwise.
target_compile_options(fzlook PRIVATE -O3 -ffast-math -Wall -Wextra)
