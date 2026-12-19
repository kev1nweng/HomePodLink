#!/system/bin/sh
# 开机时把补丁库绑定挂载到原库上。pending 在挂载前创建，由 service.sh 确认正常后删除；
# 如果开机时它还在，说明上次带补丁没有正常启动，本模块自动停用。
# 原库哈希不符（例如系统更新后）时不挂载。
MODDIR=${0%/*}
. $MODDIR/common.sh
mkdir -p $STATE
[ -f $STATE/disable ] && { log "skip: disabled"; exit 0; }
if [ -f $STATE/pending ]; then
    rm -f $STATE/pending; touch $STATE/disable; sync
    log "skip: last patched boot did not complete, disabled"; exit 0
fi
[ "$(sha $TARGET)" = "$(cat $MODDIR/stock.sha256)" ] || { log "skip: different system library"; exit 0; }
[ "$(sha $MODDIR/lib.so)" = "$(cat $MODDIR/patched.sha256)" ] || { log "skip: patched library damaged"; exit 0; }
touch $STATE/pending; sync
chown root:root $MODDIR/lib.so; chmod 644 $MODDIR/lib.so; chcon u:object_r:vendor_file:s0 $MODDIR/lib.so
if /system/bin/mount --bind $MODDIR/lib.so $TARGET 2>>$STATE/log; then
    # 对启用了“卸载模块”的应用隐藏这个挂载点
    /data/adb/ksud kernel umount add $TARGET -f 2 2>/dev/null
    log "mounted"
else
    rm -f $STATE/pending; log "mount failed, stock"
fi
