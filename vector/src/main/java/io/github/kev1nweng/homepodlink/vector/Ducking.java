package io.github.kev1nweng.homepodlink.vector;

import android.media.AudioAttributes;
import android.media.AudioManager;
import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;

/**
 * 运行在 system_server 中。通知响起时，系统会把正在播放的媒体压到 20%，而采集到的正是压低后的声音。
 * 投放期间通知在手机上响、媒体在 HomePod 上响，互不遮挡，因此不压低，也不通知播放器自行压低。
 * 抢占方的声音如果同样会被投放（媒体、游戏、未标注用途），仍走系统原来的逻辑；要求暂停的请求不受影响。
 */
final class Ducking {
    private static final String TAG = "HomePodLinkDucking";

    private static volatile Object sessionService;

    static void install(XposedModule module, ClassLoader loader, VolumeKeys sessions) throws ReflectiveOperationException {
        Class<?> requester = loader.loadClass("com.android.server.audio.FocusRequester");
        Method attributes = method(requester, "getAudioAttributes");
        Method uid = method(requester, "getClientUid");
        Method decide = method(requester, "frameworkHandleFocusLoss", int.class, requester, boolean.class);
        // 私有方法可能被内联进调用方，需要先取消调用方的编译优化。
        module.deoptimize(method(requester, "handleFocusLoss", int.class, requester, boolean.class));
        module.deoptimize(method(requester, "handleFocusLossFromGain", int.class, requester, boolean.class));

        for (var constructor : loader.loadClass("com.android.server.media.MediaSessionService").getDeclaredConstructors()) {
            module.hook(constructor).intercept(chain -> {
                Object result = chain.proceed();
                sessionService = chain.getThisObject();
                return result;
            });
        }
        module.hook(decide).intercept(chain -> {
            try {
                Object service = sessionService, winner = chain.getArg(1), loser = chain.getThisObject();
                if (service != null && (int) chain.getArg(0) == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
                        && !uid.invoke(winner).equals(uid.invoke(loser))
                        && !captured((AudioAttributes) attributes.invoke(winner))
                        && captured((AudioAttributes) attributes.invoke(loser))
                        && sessions.capturing(service)) {
                    Log.d(TAG, "kept volume");
                    return true;
                }
            } catch (Throwable error) {
                Log.w(TAG, "fell back to system behavior", error);
            }
            return chain.proceed();
        });
        Log.i(TAG, "installed");
    }

    /** 与 {@link Capture} 的采集规则一致。 */
    private static boolean captured(AudioAttributes attributes) {
        return switch (attributes.getUsage()) {
            case AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN -> true;
            default -> false;
        };
    }

    private static Method method(Class<?> type, String name, Class<?>... parameters) throws NoSuchMethodException {
        Method m = type.getDeclaredMethod(name, parameters);
        m.setAccessible(true);
        return m;
    }
}
