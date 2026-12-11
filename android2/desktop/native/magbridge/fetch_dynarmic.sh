#!/bin/sh
# Dynarmic (0BSD) at a pinned commit, with its bundled externals, into third_party/.
set -e
cd "$(dirname "$0")"
rev=a46601580d5512d324104f985b5f0209dc980ddc
[ -d third_party/dynarmic/.git ] || git clone -q https://github.com/azahar-emu/dynarmic.git third_party/dynarmic
cd third_party/dynarmic
git checkout -q $rev
git submodule update --init --depth 1 externals/fmt externals/mcl externals/robin-map \
    externals/xbyak externals/zycore externals/zydis
