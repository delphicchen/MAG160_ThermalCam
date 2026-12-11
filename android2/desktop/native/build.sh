#!/bin/sh
# uvcraw for Linux (the host's g++) and Windows (MinGW-w64 in Docker) → $OUT/{linux,windows}-x64/.
#   build.sh linux|windows <jdk dir with include/> <out dir>
set -e
cd "$(dirname "$0")"
what=$1; jdk=$2; out=$3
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
    cp "$bdir/magbridge" "$out/linux-x64/magbridge" ;;
windows)
    mkdir -p "$out/windows-x64"
    docker build -q -t magviewer-mingw:1 - < Dockerfile.mingw > /dev/null
    docker run --rm -u "$(id -u):$(id -g)" -v "$PWD:/src:ro" -v "$(realpath "$out"):/out" \
        -v "$jdk/include:/jni:ro" magviewer-mingw:1 \
        x86_64-w64-mingw32-g++-posix -O2 -std=c++17 -shared -static -Wall -I/jni -I/jni/win32 \
        /src/uvcraw_mf.cpp /src/uvcraw_jni.cpp -o /out/windows-x64/uvcraw.dll \
        -lmfplat -lmf -lmfreadwrite -lmfuuid -lole32 ;;
*) echo "usage: build.sh linux|windows <jdk> <out>" >&2; exit 2 ;;
esac
