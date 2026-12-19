package io.github.kev1nweng.homepodlink.vector;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.util.Log;

/**
 * SystemUI 是系统常驻进程：由它绑定 HomePodLink 的服务，应用就能保持前台级优先级，不再需要常驻通知。
 * 用的是标准的服务绑定，不改动系统的进程管理；用户强行停止应用时绑定随之失效。
 */
final class KeepAlive implements ServiceConnection {
    private static final String TAG = "HomePodLinkKeepAlive";
    private static final String APP = "io.github.kev1nweng.homepodlink";

    private final Context context;
    private boolean bound; // 仅 worker 线程访问

    private KeepAlive(Context context) { this.context = context; }

    static void install(Context context, Handler worker) {
        KeepAlive self = new KeepAlive(context);
        context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                try {
                    if (!Capture.trusted(context, getSentFromUid(), getSentFromPackage())) return;
                    self.release();
                    if (intent.getBooleanExtra("on", false)) self.bind();
                } catch (Throwable error) {
                    Log.w(TAG, "request ignored", error);
                }
            }
        }, new IntentFilter(APP + ".KEEP"), null, worker, Context.RECEIVER_EXPORTED);
        // SystemUI 重启后主动恢复；首次解锁前会失败，届时由应用开机后发来请求。
        worker.post(() -> {
            try { if (Capture.signed(context)) self.bind(); } catch (Throwable error) { Log.w(TAG, "not restored", error); }
        });
    }

    @SuppressLint("WrongConstant") // BIND_FOREGROUND_SERVICE 是系统接口常量
    private void bind() {
        Intent service = new Intent().setClassName(APP, APP + ".LinkService");
        int flags = Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT | 0x04000000 /* BIND_FOREGROUND_SERVICE */;
        // 即使返回 false 也要解绑，否则连接会泄漏。
        bound = true;
        if (!context.bindService(service, flags, context.getMainExecutor(), this)) release();
        Log.i(TAG, bound ? "bound" : "unavailable");
    }

    private void release() {
        if (!bound) return;
        bound = false;
        try { context.unbindService(this); } catch (RuntimeException ignored) { }
    }

    @Override public void onServiceConnected(ComponentName name, IBinder service) { }
    @Override public void onServiceDisconnected(ComponentName name) { }
}
