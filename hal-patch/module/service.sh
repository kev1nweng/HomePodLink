#!/system/bin/sh
# 确认音频服务稳定，并在本次开机期间监视：10 分钟内重启 3 次就换回原库并停用。
MODDIR=${0%/*}
. $MODDIR/common.sh
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 2; done
[ -f $STATE/pending ] || exit 0
revert() {
    touch $STATE/disable; rm -f $STATE/pending; sync
    /system/bin/umount -l $TARGET;  # 库正被占用，必须延迟卸载
    setprop ctl.restart $SVC
    log "$1: reverted and disabled"; exit 0
}
pid=$(hal); sleep 20
[ -n "$pid" ] && [ "$(hal)" = "$pid" ] && [ -n "$(pidof audioserver)" ] || revert "audio service unstable"
rm -f $STATE/pending; sync; log "confirmed, hal $pid"
count=0; since=$(date +%s)
while sleep 15; do
    now=$(hal); [ "$now" = "$pid" ] && continue
    t=$(date +%s); [ $((t - since)) -gt 600 ] && { count=0; since=$t; }
    count=$((count + 1)); log "hal restarted ($pid -> $now) #$count"; pid=$now
    [ $count -ge 3 ] && revert "audio service keeps restarting"
done
