#!/bin/sh
# 用你自己手机上的原库生成 root 模块：./build.sh <原库路径> [毫秒，默认 670]
set -eu
[ $# -ge 1 ] || { echo "用法：$0 <libaudioserviceexampleimpl.so> [毫秒]" >&2; exit 1; }
here=$(cd "$(dirname "$0")" && pwd)
stock=$1; ms=${2:-670}
sha() { shasum -a 256 "$1" | cut -d' ' -f1; }
[ "$(sha "$stock")" = "$(cat "$here/module/stock.sha256")" ] || {
    echo "这个库不是补丁支持的版本，不能使用。" >&2; exit 1; }
out=$here/build; rm -rf "$out"; mkdir -p "$out"
cp -R "$here/module" "$out/module"
python3 "$here/patch.py" "$stock" "$out/module/lib.so" "$ms"
sha "$out/module/lib.so" > "$out/module/patched.sha256"
(cd "$out/module" && zip -qr ../homepodlink-avsync.zip .)
echo "已生成 $out/homepodlink-avsync.zip"
