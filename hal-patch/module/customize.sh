# 安装时运行：复制手机上的原库，打上补丁并核对。任何一步不符都会中止，不改动系统。
. $MODPATH/common.sh
LIB=$MODPATH/lib.so

# edit <2=原字节 | 3=新字节>：按补丁表写入
edit() {
    while read -r at old new; do
        [ $1 = 2 ] && bytes=$old || bytes=$new
        printf "$(echo $bytes | sed 's/../\\x&/g')" | dd of=$LIB bs=1 seek=$at conv=notrunc 2>/dev/null || return 1
    done < $MODPATH/patch.txt
}

[ "$ARCH" = arm64 ] || abort "! 只支持 arm64 | arm64 only"
[ -f $TARGET ] || abort "! 系统里没有这个音频库，不支持这台手机 | Unsupported phone"
cp $TARGET $LIB || abort "! 复制失败 | Copy failed"
# 已装过本模块时，取到的是打过补丁的库，先还原再核对。
[ "$(sha $LIB)" = "$(cat $MODPATH/stock.sha256)" ] || edit 2
[ "$(sha $LIB)" = "$(cat $MODPATH/stock.sha256)" ] ||
    abort "! 音频库版本不受支持，没有安装 | Unsupported audio library version, nothing installed"
ui_print "- 音频库版本相符，正在打补丁 | Library matches, patching"
edit 3 || abort "! 写入失败 | Patching failed"
if [ -f $MODPATH/patched.sha256 ]; then
    [ "$(sha $LIB)" = "$(cat $MODPATH/patched.sha256)" ] || abort "! 补丁结果不正确，没有安装 | Bad result, nothing installed"
else
    sha $LIB > $MODPATH/patched.sha256 # 自定义延迟时没有预期值
fi
rm -f $STATE/disable $STATE/pending
ui_print "- 完成，重启后生效 | Done, reboot to apply"
