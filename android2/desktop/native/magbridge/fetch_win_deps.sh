#!/bin/sh
# For the Windows magbridge.exe: libusb's own Windows release (its MinGW64 static library)
# and the zlib source, into third_party/win-deps/.
set -e
cd "$(dirname "$0")"
d=third_party/win-deps
mkdir -p $d/libusb $d/zlib
[ -f $d/libusb/MinGW64/static/libusb-1.0.a ] || {
    curl -sL -o $d/libusb/libusb-1.0.30.7z https://github.com/libusb/libusb/releases/download/v1.0.30/libusb-1.0.30.7z
    (cd $d/libusb && 7z x -y -bd libusb-1.0.30.7z > /dev/null)
}
[ -d $d/zlib/zlib-1.3.1 ] || {
    curl -sL -o $d/zlib/zlib-1.3.1.tar.gz https://github.com/madler/zlib/releases/download/v1.3.1/zlib-1.3.1.tar.gz
    (cd $d/zlib && tar xzf zlib-1.3.1.tar.gz)
}
