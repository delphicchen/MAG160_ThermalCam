#!/bin/sh
# ncnn (BSD-3-Clause) at the phone app's version, with glslang, into third_party/.
set -e
cd "$(dirname "$0")"
tag=20260526
[ -d third_party/ncnn/.git ] || git clone -q --depth 1 --branch $tag https://github.com/Tencent/ncnn.git third_party/ncnn
cd third_party/ncnn
git submodule update --init --depth 1 glslang
