# magbridge build image: Dynarmic needs CMake, Ninja and the Boost headers; the host has
# none of them (and no sudo). Debian 13 like the host, so the Linux binaries run there;
# MinGW-w64 is for the Windows build (step 3).
FROM debian:trixie-slim
RUN apt-get update && apt-get install -y --no-install-recommends \
        g++ cmake ninja-build libboost-dev git ca-certificates zlib1g-dev libusb-1.0-0-dev \
        g++-mingw-w64-x86-64-posix \
    && rm -rf /var/lib/apt/lists/*
