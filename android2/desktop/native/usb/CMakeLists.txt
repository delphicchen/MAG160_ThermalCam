# ltusb: libusb for the JVM (com.magnity.desktop.LibUsb). Linux: the system libusb-1.0,
# linked dynamically (the .deb depends on it). Windows (mingw64.cmake): libusb's static
# MinGW64 build, everything static.
cmake_minimum_required(VERSION 3.16)
project(ltusb CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if (NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()
set(JNI_INCLUDE "" CACHE PATH "the JDK's include dir")
# -DLIBUSB_INCLUDE_DIR / -DLIBUSB_LIBRARY (Windows) skip the search
find_path(LIBUSB_INCLUDE_DIR libusb.h PATH_SUFFIXES libusb-1.0 REQUIRED)
find_library(LIBUSB_LIBRARY NAMES usb-1.0 libusb-1.0 REQUIRED)
add_library(ltusb SHARED ltusb_jni.cpp)
if (WIN32)
    target_include_directories(ltusb PRIVATE ${JNI_INCLUDE} ${JNI_INCLUDE}/win32 ${LIBUSB_INCLUDE_DIR})
    set_target_properties(ltusb PROPERTIES PREFIX "")
    target_link_options(ltusb PRIVATE -static -static-libgcc -static-libstdc++ -s)
else()
    target_include_directories(ltusb PRIVATE ${JNI_INCLUDE} ${JNI_INCLUDE}/linux ${LIBUSB_INCLUDE_DIR})
    target_link_options(ltusb PRIVATE -static-libgcc -static-libstdc++ -Wl,--exclude-libs,ALL -s)
endif()
target_link_libraries(ltusb PRIVATE ${LIBUSB_LIBRARY})
