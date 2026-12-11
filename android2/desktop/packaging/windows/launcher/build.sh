#!/bin/sh
# LibreTherm.exe, the Windows launcher (launcher.c), with MinGW-w64 in Docker (../../../native/Dockerfile.mingw).
#   build.sh <out dir> <version, e.g. 0.1.0>
set -e
cd "$(dirname "$0")"
out=$(realpath "$1"); ver=$2
mkdir -p "$out"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
num=$(echo "$ver" | awk -F. '{printf "%d,%d,%d,0", $1, $2, $3}')
printf '#define MV_VERSION_NUM %s\n#define MV_VERSION_STR "%s"\n' "$num" "$ver" > "$tmp/version.h"
docker build -q -t magviewer-mingw:1 - < ../../../native/Dockerfile.mingw > /dev/null
docker run --rm -u "$(id -u):$(id -g)" -v "$PWD:/src:ro" -v "$tmp:/gen:ro" -v "$out:/out" magviewer-mingw:1 sh -c '
  set -e
  x86_64-w64-mingw32-windres -I/gen -I/src /src/launcher.rc -O coff -o /out/launcher_res.o
  x86_64-w64-mingw32-gcc -O2 -Wall -municode -mwindows -static -s -I/src/third_party/miniz \
      -DMINIZ_NO_ZLIB_COMPATIBLE_NAMES /src/launcher.c /src/third_party/miniz/miniz.c /out/launcher_res.o \
      -o /out/LibreTherm.exe
  rm /out/launcher_res.o'
