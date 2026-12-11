# magbridge: the MAG160 vendor coresdk (Android arm64) on a PC, under Dynarmic.
# Dynarmic is not vendored: fetch_dynarmic.sh puts a pinned copy in third_party/.
cmake_minimum_required(VERSION 3.16)
project(magbridge CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if (NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

set(DYNARMIC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/dynarmic CACHE PATH "Dynarmic source")
set(DYNARMIC_FRONTENDS A64 CACHE STRING "" FORCE)
set(DYNARMIC_TESTS OFF CACHE BOOL "" FORCE)
set(DYNARMIC_WARNINGS_AS_ERRORS OFF CACHE BOOL "" FORCE)
set(DYNARMIC_USE_BUNDLED_EXTERNALS ON CACHE BOOL "" FORCE)
set(DYNARMIC_USE_PRECOMPILED_HEADERS OFF CACHE BOOL "" FORCE)
add_subdirectory(${DYNARMIC_DIR} dynarmic EXCLUDE_FROM_ALL)

find_package(ZLIB REQUIRED)
find_path(LIBUSB_INCLUDE_DIR libusb-1.0/libusb.h REQUIRED)
find_library(LIBUSB_LIBRARY NAMES usb-1.0 REQUIRED)

add_library(magbridge_core STATIC
    memory.cpp cpu.cpp loader.cpp format.cpp
    shims_libc.cpp shims_stdio.cpp shims_pthread.cpp shims_misc.cpp shims_zlib.cpp usb_bridge.cpp)
target_link_libraries(magbridge_core PUBLIC dynarmic ZLIB::ZLIB ${LIBUSB_LIBRARY})
target_include_directories(magbridge_core PRIVATE ${LIBUSB_INCLUDE_DIR})
target_compile_options(magbridge_core PRIVATE -Wall -fno-strict-aliasing -mcx16)
set_target_properties(magbridge_core PROPERTIES POSITION_INDEPENDENT_CODE ON)

add_executable(magbridge_probe probe.cpp)
target_link_libraries(magbridge_probe PRIVATE magbridge_core)

# the desktop app's MAG160 helper (host.cpp): one file to ship, glibc and libusb from the system
add_executable(magbridge host.cpp)
target_link_libraries(magbridge PRIVATE magbridge_core)
target_include_directories(magbridge PRIVATE ${LIBUSB_INCLUDE_DIR})
target_link_options(magbridge PRIVATE -static-libstdc++ -static-libgcc)
