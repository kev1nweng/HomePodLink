package io.github.kev1nweng.homepodlink.vector;

import android.app.Application;
import android.app.Instrumentation;
import android.app.PendingIntent;
import android.os.Bundle;
import android.os.Parcel;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import io.github.libxposed.api.XposedModule;

/**
 * SystemUI 会用三个标准字段显示远程播放设备，但系统会清除普通应用设置的值。
 * 这里在 SystemUI 收到 HomePodLink 自己的通知时，把它的私有字段补成标准字段。
 * 只涉及框架公开类，不依赖任何 SystemUI 内部实现；其他应用的通知不受影响。
 * 投放手机声音所需的采集见 {@link Capture}。
 */
public final class Module extends XposedModule {
    private static final String TAG = "HomePodLinkVector";
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String APP = "io.github.kev1nweng.homepodlink";

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        if (!SYSTEM_UI.equals(param.getProcessName())) return;
        try {
            var constructor = StatusBarNotification.class.getDeclaredConstructor(Parcel.class);
            // 构造函数可能被内联进 CREATOR，需要先取消其编译优化。
            deoptimize(StatusBarNotification.CREATOR.getClass().getDeclaredMethod("createFromParcel", Parcel.class));
            hook(constructor).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    if (chain.getThisObject() instanceof StatusBarNotification sbn) addRemoteDevice(sbn);
                } catch (Throwable error) {
                    log(Log.WARN, TAG, "skipped", error);
                }
                return result;
            });
            hook(Instrumentation.class.getDeclaredMethod("callApplicationOnCreate", Application.class)).intercept(chain -> {
                Object result = chain.proceed();
                // 先准备好接收设备列表，再由 Capture 绑定应用。
                try {
                    Application app = (Application) chain.getArg(0);
                    Routes.install(this, app, app.getClassLoader());
                } catch (Throwable error) {
                    log(Log.ERROR, TAG, "media output unavailable", error);
                }
                try {
                    Capture.install((Application) chain.getArg(0));
                } catch (Throwable error) {
                    log(Log.ERROR, TAG, "capture unavailable", error);
                }
                return result;
            });
            log(Log.INFO, TAG, "installed");
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "not installed", error);
        }
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        try {
            VpnBypass.install(this, param.getClassLoader());
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "vpn bypass not installed", error);
        }
        VolumeKeys keys;
        try {
            keys = VolumeKeys.install(this, param.getClassLoader());
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "volume keys not installed", error);
            return;
        }
        try {
            Ducking.install(this, param.getClassLoader(), keys);
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "ducking not installed", error);
        }
    }

    private static void addRemoteDevice(StatusBarNotification sbn) {
        if (!APP.equals(sbn.getPackageName())) return;
        Bundle extras = sbn.getNotification().extras;
        String name = extras.getString(APP + ".DEVICE");
        int icon = extras.getInt(APP + ".DEVICE_ICON", 0);
        if (name == null || icon == 0) return;
        extras.putCharSequence("android.mediaRemoteDevice", name);
        extras.putInt("android.mediaRemoteIcon", icon);
        extras.putParcelable("android.mediaRemoteIntent",
                extras.getParcelable(APP + ".DEVICE_INTENT", PendingIntent.class));
    }
}
