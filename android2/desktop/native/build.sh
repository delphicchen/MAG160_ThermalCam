#!/bin/sh
# The native pieces for Linux and Windows → $OUT/{linux,windows}-x64/: uvcraw (the host's g++ /
# MinGW-w64 in Docker), magbridge (Linux) and ltsr (Thermal SR, both) in containers.
#   build.sh linux|windows <jdk dir with include/> <out dir>
set -e
cd "$(dirname "$0")"
what=$1; jdk=$2; out=$3

# sr <ncnn source> <build dir> <image> <jdk include> [cmake args]: ltsr in a container
sr() {
    src=$1; bd=$2; img=$3; inc=$4; shift 4
    [ -d "$src" ] || sr/fetch_ncnn.sh
    mkdir -p "$bd"; bd=$(realpath "$bd")
    docker run --rm -u "$(id -u):$(id -g)" -v "$PWD/sr:/src:ro" -v "$(realpath ../../app/src/main/cpp):/appcpp:ro" \
        -v "$(realpath "$src"):/ncnn:ro" -v "$inc:/jni:ro" -v "$bd:/b" "$img" sh -c \
        "[ -f /b/build.ninja ] || cmake -G Ninja -S /src -B /b -DNCNN_DIR=/ncnn -DJNI_INCLUDE=/jni -DSR_CORE_DIR=/appcpp $* > /b/cmake.log && ninja -C /b ltsr"
}
case $what in
linux)
    mkdir -p "$out/linux-x64"
    g++ -O2 -std=c++17 -shared -fPIC -Wall -I"$jdk/include" -I"$jdk/include/linux" \
        uvcraw_v4l2.cpp uvcraw_jni.cpp -o "$out/linux-x64/libuvcraw.so"
    # magbridge (the MAG160 helper): Dynarmic + CMake in an Ubuntu 22.04 container, for glibc 2.35
    dyn=${MAGBRIDGE_DYNARMIC:-magbridge/third_party/dynarmic}
    [ -d "$dyn" ] || magbridge/fetch_dynarmic.sh
    bdir="$(realpath "$out")/../../magbridge-linux"
    mkdir -p "$bdir"
    docker build -q -t libretherm-magbridge-linux:1 - < magbridge/Dockerfile.linux > /dev/null
    docker run --rm -u "$(id -u):$(id -g)" -v "$PWD/magbridge:/src:ro" -v "$(realpath "$dyn"):/dyn:ro" \
        -v "$bdir:/b" libretherm-magbridge-linux:1 sh -c \
        '[ -f /b/build.ninja ] || cmake -G Ninja -S /src -B /b -DDYNARMIC_DIR=/dyn > /b/cmake.log && ninja -C /b magbridge'
    cp "$bdir/magbridge" "$out/linux-x64/magbridge"
    # ltsr (Thermal SR, ncnn + Vulkan) in the same container
    sr ${MAGBRIDGE_NCNN:-sr/third_party/ncnn} "$(realpath "$out")/../../sr-linux" libretherm-magbridge-linux:1 "$jdk/include" ""
    cp "$(realpath "$out")/../../sr-linux/libltsr.so" "$out/linux-x64/libltsr.so"
    ubd="$(realpath "$out")/../../usb-linux"; mkdir -p "$ubd"
    docker run --rm -u "$(id -u):$(id -g)" -v "$PWD/usb:/src:ro" -v "$jdk/include:/jni:ro" -v "$ubd:/b" \
        libretherm-magbridge-linux:1 sh -c \
        '[ -f /b/build.ninja ] || cmake -G Ninja -S /src -B /b -DJNI_INCLUDE=/jni > /b/cmake.log && ninja -C /b ltusb'
    cp "$ubd/libltusb.so" "$out/linux-x64/libltusb.so" ;;
windows)
    mkdir -p "$out/windows-x64"
    docker build -q -t magviewer-mingw:1 - < Dockerfile.mingw > /dev/null
    docker run --rm -u "$(id -u):$(id -g)" -v "$PWD:/src:ro" -v "$(realpath "$out"):/out" \
        -v "$jdk/include:/jni:ro" magviewer-mingw:1 \
        x86_64-w64-mingw32-g++-posix -O2 -std=c++17 -shared -static -Wall -I/jni -I/jni/win32 \
        /src/uvcraw_mf.cpp /src/uvcraw_jni.cpp -o /out/windows-x64/uvcraw.dll \
        -lmfplat -lmf -lmfreadwrite -lmfuuid -lole32
    # ltsr.dll (Thermal SR): ncnn with MinGW-w64 in the magbridge image (CMake, posix threads)
    docker build -q -t libretherm-native:1 - < magbridge/Dockerfile > /dev/null
    sr ${MAGBRIDGE_NCNN:-sr/third_party/ncnn} "$(realpath "$out")/../../sr-windows" libretherm-native:1 "$jdk/include" \
        -DCMAKE_TOOLCHAIN_FILE=/src/mingw64.cmake
    cp "$(realpath "$out")/../../sr-windows/ltsr.dll" "$out/windows-x64/ltsr.dll"
    # magbridge.exe (the MAG160 helper): Dynarmic, zlib from source, libusb's own MinGW build
    dyn=${MAGBRIDGE_DYNARMIC:-magbridge/third_party/dynarmic}
    [ -d "$dyn" ] || magbridge/fetch_dynarmic.sh
    deps=${MAGBRIDGE_WINDEPS:-magbridge/third_party/win-deps}
    [ -d "$deps" ] || magbridge/fetch_win_deps.sh
    bdir="$(realpath "$out")/../../magbridge-windows"
    mkdir -p "$bdir"
    docker run --rm -u "$(id -u):$(id -g)" -v "$PWD/magbridge:/src:ro" -v "$(realpath "$dyn"):/dyn:ro" \
        -v "$(realpath "$deps"):/deps:ro" -v "$bdir:/b" libretherm-native:1 sh -c \
        'mkdir -p /tmp/boostroot/include && ln -sf /usr/include/boost /tmp/boostroot/include/boost
         [ -f /b/build.ninja ] || cmake -G Ninja -S /src -B /b -DCMAKE_TOOLCHAIN_FILE=/src/mingw64.cmake -DDYNARMIC_DIR=/dyn \
             -DZLIB_SRC=/deps/zlib/zlib-1.3.1 -DLIBUSB_INCLUDE_DIR=/deps/libusb/include \
             -DLIBUSB_LIBRARY=/deps/libusb/MinGW64/static/libusb-1.0.a -DBoost_INCLUDE_DIR=/tmp/boostroot/include > /b/cmake.log \
         && ninja -C /b magbridge'
    cp "$bdir/magbridge.exe" "$out/windows-x64/magbridge.exe"
    ubd="$(realpath "$out")/../../usb-windows"; mkdir -p "$ubd"
    docker run --rm -u "$(id -u):$(id -g)" -v "$PWD/usb:/src:ro" -v "$jdk/include:/jni:ro" \
        -v "$(realpath "$deps"):/deps:ro" -v "$ubd:/b" libretherm-native:1 sh -c \
        '[ -f /b/build.ninja ] || cmake -G Ninja -S /src -B /b -DCMAKE_TOOLCHAIN_FILE=/src/mingw64.cmake -DJNI_INCLUDE=/jni \
             -DLIBUSB_INCLUDE_DIR=/deps/libusb/include -DLIBUSB_LIBRARY=/deps/libusb/MinGW64/static/libusb-1.0.a > /b/cmake.log \
         && ninja -C /b ltusb'
    cp "$ubd/ltusb.dll" "$out/windows-x64/ltusb.dll" ;;
*) echo "usage: build.sh linux|windows <jdk> <out>" >&2; exit 2 ;;
esac
