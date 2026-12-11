# ltsr: the thermal SR model (ncnn, Vulkan on Intel / AMD / NVIDIA, CPU otherwise) for the
# desktop app (ThermalSr.kt). ncnn is not vendored: fetch_ncnn.sh puts it in third_party/.
cmake_minimum_required(VERSION 3.16)
project(ltsr CXX C)
set(CMAKE_CXX_STANDARD 17)
if (NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(NCNN_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/ncnn CACHE PATH "ncnn source")
set(JNI_INCLUDE "" CACHE PATH "the JDK's include/ (jni.h)")
set(SR_CORE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../app/src/main/cpp CACHE PATH "sr_core.h")

set(NCNN_VULKAN ON CACHE BOOL "" FORCE)
set(NCNN_SIMPLEVK ON CACHE BOOL "" FORCE)     # the Vulkan loader is opened at run time
set(NCNN_OPENMP ON CACHE BOOL "" FORCE)
if (WIN32)   # MinGW's libgomp, linked statically (simpleomp needs pthread_once there)
    set(NCNN_SIMPLEOMP OFF CACHE BOOL "" FORCE)
    set(CMAKE_FIND_LIBRARY_SUFFIXES .a)   # FindOpenMP: libgomp.a, not libgomp.dll.a
else()       # ncnn's own OpenMP runtime: no libgomp.so to ship
    set(NCNN_SIMPLEOMP ON CACHE BOOL "" FORCE)
endif()
set(NCNN_SHARED_LIB OFF CACHE BOOL "" FORCE)
set(NCNN_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(NCNN_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(NCNN_BUILD_BENCHMARK OFF CACHE BOOL "" FORCE)
set(NCNN_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(NCNN_PYTHON OFF CACHE BOOL "" FORCE)
add_subdirectory(${NCNN_DIR} ncnn EXCLUDE_FROM_ALL)

add_library(ltsr SHARED ltsr_jni.cpp ${SR_CORE_DIR}/frame_interp.cpp)   # + the phone's frame interpolation (FrameInterp)
target_include_directories(ltsr PRIVATE ${SR_CORE_DIR} ${JNI_INCLUDE})
if (WIN32)
    target_include_directories(ltsr PRIVATE ${JNI_INCLUDE}/win32)
    set_target_properties(ltsr PROPERTIES PREFIX "")
    target_link_options(ltsr PRIVATE -s -static -static-libgcc -static-libstdc++)
else()
    target_include_directories(ltsr PRIVATE ${JNI_INCLUDE}/linux)
    target_link_options(ltsr PRIVATE -s -static-libgcc -static-libstdc++ -Wl,--exclude-libs,ALL)
endif()
target_link_libraries(ltsr PRIVATE ncnn)
