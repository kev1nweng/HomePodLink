STATE=/data/adb/homepodlink_avsync
TARGET=/vendor/lib64/libaudioserviceexampleimpl.so
SVC=vendor.audio-hal-aidl
mkdir -p $STATE
log() { echo "$(date '+%F %T') $*" >> $STATE/log; }
sha() { sha256sum "$1" | cut -d' ' -f1; }
hal() { getprop init.svc_debug_pid.$SVC; }
