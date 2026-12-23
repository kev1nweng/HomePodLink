package io.github.kev1nweng.homepodlink.vector;

import android.media.AudioManager;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedModule;

/**
 * 运行在 system_server 中。投放期间，手机应用的声音其实在 HomePod 上，因此把音量键交给 HomePodLink 的会话。
 * 系统有两条会改到本机媒体音量的路径，都要处理：
 * 1. 有应用正在播放时，按键被固定给媒体音量流（dispatchAdjustVolumeLocked）；
 * 2. 前台应用用 Activity.setMediaController 指定了自己的本地会话，例如 YouTube（MediaSessionRecord.adjustVolume）。
 * 只在投放时介入；通话、响铃，以及任何意外情况都走系统原来的逻辑。
 */
final class VolumeKeys {
    private static final String TAG = "HomePodLinkVolume";
    private static final String APP = "io.github.kev1nweng.homepodlink";

    private final Class<?> record;
    private final Method adjust;
    private final Method packageName;
    private final Field audio, user, stack, sessions, state;

    private VolumeKeys(Class<?> service, Class<?> record) throws ReflectiveOperationException {
        this.record = record;
        adjust = record.getDeclaredMethod("adjustVolume", String.class, String.class,
                int.class, int.class, boolean.class, int.class, int.class, boolean.class);
        packageName = record.getMethod("getPackageName");
        audio = field(service, "mAudioManager");
        user = field(service, "mCurrentFullUserRecord");
        stack = field(user.getType(), "mPriorityStack");
        sessions = field(stack.getType(), "mSessions");
        state = field(record, "mPlaybackState");
    }

    static VolumeKeys install(XposedModule module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> service = loader.loadClass("com.android.server.media.MediaSessionService");
        Class<?> manager = loader.loadClass("com.android.server.media.MediaSessionService$SessionManagerImpl");
        Class<?> record = loader.loadClass("com.android.server.media.MediaSessionRecord");
        VolumeKeys keys = new VolumeKeys(service, record);
        Field outer = field(manager, "this$0");
        Field owner = field(record, "mService");
        Method dispatch = manager.getDeclaredMethod("dispatchAdjustVolumeLocked", String.class, String.class,
                int.class, int.class, boolean.class, int.class, int.class, int.class, boolean.class);

        module.hook(dispatch).intercept(chain -> {
            Object target = null;
            try {
                int stream = (int) chain.getArg(5);
                if (stream == AudioManager.STREAM_MUSIC || stream == AudioManager.USE_DEFAULT_STREAM_TYPE) {
                    target = keys.castSession(outer.get(chain.getThisObject()));
                }
                if (target != null) {
                    keys.adjust.invoke(target, chain.getArg(0), chain.getArg(1), chain.getArg(2), chain.getArg(3),
                            chain.getArg(4), chain.getArg(6), chain.getArg(7), true);
                    return null;
                }
            } catch (Throwable error) {
                Log.w(TAG, "fell back to system behavior", error);
            }
            return chain.proceed();
        });
        module.hook(keys.adjust).intercept(chain -> {
            try {
                Object self = chain.getThisObject();
                Object target = APP.equals(keys.packageName.invoke(self)) ? null : keys.castSession(owner.get(self));
                if (target != null) {
                    keys.adjust.invoke(target, chain.getArgs().toArray());
                    return null;
                }
            } catch (Throwable error) {
                Log.w(TAG, "fell back to system behavior", error);
            }
            return chain.proceed();
        });
        Log.i(TAG, "installed");
        return keys;
    }

    /** 正在投放的 HomePodLink 会话；没有投放或正在通话时返回 null。 */
    private Object castSession(Object service) throws ReflectiveOperationException {
        Object r = flagged(service, ".CASTING");
        return r != null && ((AudioManager) audio.get(service)).getMode() == AudioManager.MODE_NORMAL ? r : null;
    }

    /** 手机声音是否正在投放，与“音量键”设置无关。不获取媒体会话的锁，可在音频焦点的锁内调用。 */
    boolean capturing(Object service) throws ReflectiveOperationException {
        return flagged(service, ".CAPTURING") != null;
    }

    private Object flagged(Object service, String flag) throws ReflectiveOperationException {
        // 先复制再遍历：调用方不一定持有会话列表的锁。
        for (Object r : ((List<?>) sessions.get(stack.get(user.get(service)))).toArray()) {
            if (!record.isInstance(r) || !APP.equals(packageName.invoke(r))) continue;
            PlaybackState playback = (PlaybackState) state.get(r);
            Bundle extras = playback == null ? null : playback.getExtras();
            if (extras != null && extras.getBoolean(APP + flag)) return r;
        }
        return null;
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
}
