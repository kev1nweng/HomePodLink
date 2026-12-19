#!/bin/sh
# 生成 KernelSU 模块：./build.sh [毫秒，默认 670]。需要 clang 和 python3。
set -eu
here=$(cd "$(dirname "$0")" && pwd)
ms=${1:-670}; out=$here/build
rm -rf "$out"; mkdir -p "$out"
cp -R "$here/module" "$out/module"
python3 "$here/patch.py" "$out/module/patch.txt" "$ms"
[ "$ms" = 670 ] || rm "$out/module/patched.sha256" # 预期哈希只对应默认延迟
(cd "$out/module" && zip -qrX ../HomePodLink-AVSync.zip .)
echo "已生成 $out/HomePodLink-AVSync.zip"
