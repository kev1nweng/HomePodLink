package io.github.kev1nweng.homepodlink.vector;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.MediaRoute2Info;
import android.media.RoutingSessionInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;

import io.github.libxposed.api.XposedModule;

/**
 * 把 HomePod 加进系统的“媒体输出”列表和媒体卡片。
 * 系统只显示播放器自己支持的设备，也只允许它们接管播放；而这里投放的是整台手机的声音，与播放器无关，
 * 所以直接在 SystemUI 读取设备列表的地方补上。选中、停止和音量只转告 HomePodLink，不创建系统路由会话。
 * 其他设备的显示和切换仍走系统原来的逻辑。
 */
final class Routes {
    private static final String TAG = "HomePodLinkRoutes";
    private static final String APP = "io.github.kev1nweng.homepodlink";
    private static final String PREFIX = APP + ":";
    private static final int SELECT = 1, STOP = 2, VOLUME = 3;
    private static final int OFF = 0, STARTING = 1, ON = 2;

    private record Speaker(String name, int volume, int cast) {
        String id() { return PREFIX + name; }
    }

    private static volatile List<Speaker> speakers = List.of();
    private static volatile IBinder link;
    private static final Map<Object, Executor> managers = new WeakHashMap<>(); // 自身加锁
    private static final ThreadLocal<Boolean> original = new ThreadLocal<>();

    private static Method refresh, connected, failed, selected;

    static void install(XposedModule module, Context context, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> base = loader.loadClass("com.android.settingslib.media.InfoMediaManager");
        Class<?> router = loader.loadClass("com.android.settingslib.media.RouterInfoMediaManager");
        refresh = method(base, "refreshDevices");
        connected = method(base, "notifyCurrentConnectedDeviceChanged");
        failed = method(base, "dispatchOnRequestFailed", int.class);
        selected = method(router, "getSelectedRoutes", RoutingSessionInfo.class);
        Method available = method(base, "getAvailableRoutes", RoutingSessionInfo.class);
        Method bySession = method(router, "getTransferableRoutes", RoutingSessionInfo.class);
        Method byPackage = method(router, "getTransferableRoutes", String.class);
        Method register = method(router, "registerRouter", Executor.class);
        Method unregister = method(router, "unregisterRouter");
        Method transfer = named(router, "transferToRoute");
        Method routeVolume = method(router, "setRouteVolume", MediaRoute2Info.class, int.class);
        Method sessionVolume = method(router, "setSessionVolume", RoutingSessionInfo.class, int.class);
        // 这些方法会调用上面的方法，可能已被内联，需要先取消其编译优化。
        Set<String> callers = Set.of("refreshDevices", "rebuildDeviceList", "buildAvailableRoutes", "getAvailableRoutes",
                "getDynamicRouteAttributes", "addMediaDeviceLocked", "connectToDevice", "registerCallback", "unregisterCallback",
                "adjustDeviceVolume", "adjustSessionVolume");
        for (Method m : base.getDeclaredMethods()) if (callers.contains(m.getName())) module.deoptimize(m);

        module.hook(register).intercept(chain -> {
            synchronized (managers) { managers.put(chain.getThisObject(), (Executor) chain.getArg(0)); }
            return chain.proceed();
        });
        module.hook(unregister).intercept(chain -> {
            synchronized (managers) { managers.remove(chain.getThisObject()); }
            return chain.proceed();
        });
        module.hook(selected).intercept(chain -> {
            Object result = chain.proceed();
            if (original.get() != null) return result;
            Speaker s = casting();
            return s != null && onPhone((RoutingSessionInfo) chain.getArg(0)) ? new ArrayList<>(List.of(route(s))) : result;
        });
        for (Method m : new Method[]{bySession, byPackage}) {
            module.hook(m).intercept(chain -> {
                Object result = chain.proceed();
                if (speakers.isEmpty()) return result;
                try {
                    List<MediaRoute2Info> out = others((List<?>) result);
                    for (Speaker s : speakers) if (s.cast != ON) out.add(route(s));
                    // 投放时原来的输出（手机或耳机）不再是“已选中”，要让它可以被选回。
                    if (casting() != null && chain.getArg(0) instanceof RoutingSessionInfo session && onPhone(session)) {
                        addMissing(out, realSelection(chain.getThisObject(), session));
                    }
                    return out;
                } catch (Throwable error) {
                    Log.w(TAG, "list unchanged", error);
                    return result;
                }
            });
        }
        module.hook(available).intercept(chain -> {
            Object result = chain.proceed();
            if (speakers.isEmpty()) return result;
            try {
                List<MediaRoute2Info> out = others((List<?>) result);
                RoutingSessionInfo session = (RoutingSessionInfo) chain.getArg(0);
                Speaker active = onPhone(session) ? casting() : null;
                if (active != null) {
                    out.add(0, route(active));
                    addMissing(out, realSelection(chain.getThisObject(), session));
                }
                // 播放器自定义了列表时，系统会丢掉它不认识的设备，这里补回。
                for (Speaker s : speakers) if (s != active) out.add(route(s));
                return out;
            } catch (Throwable error) {
                Log.w(TAG, "list unchanged", error);
                return result;
            }
        });
        module.hook(transfer).intercept(chain -> {
            MediaRoute2Info target = (MediaRoute2Info) chain.getArg(0);
            Speaker s = find(target);
            if (s != null) {
                if (!send(SELECT, s.name, 0)) fail(chain.getThisObject());
                return null;
            }
            if (casting() != null) {
                send(STOP, null, 0);
                // 本来就在用的输出（例如手机扬声器）只需停止投放，不必再切换。
                for (Object o : (List<?>) realSelectionOfCurrent(chain.getThisObject())) {
                    if (((MediaRoute2Info) o).getId().equals(target.getId())) return null;
                }
            }
            return chain.proceed();
        });
        module.hook(routeVolume).intercept(chain -> {
            Speaker s = find((MediaRoute2Info) chain.getArg(0));
            if (s == null) return chain.proceed();
            send(VOLUME, s.name, (int) chain.getArg(1));
            return null;
        });
        module.hook(sessionVolume).intercept(chain -> {
            Speaker s = casting();
            if (s == null || !onPhone((RoutingSessionInfo) chain.getArg(0))) return chain.proceed();
            send(VOLUME, s.name, (int) chain.getArg(1));
            return null;
        });

        HandlerThread thread = new HandlerThread("homepod-routes");
        thread.start();
        Handler worker = new Handler(thread.getLooper());
        context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                try {
                    if (Capture.trusted(context, getSentFromUid(), getSentFromPackage())) update(intent.getExtras(), worker);
                } catch (Throwable error) {
                    Log.w(TAG, "update ignored", error);
                }
            }
        }, new IntentFilter(APP + ".ROUTES"), null, worker, Context.RECEIVER_EXPORTED);
        Log.i(TAG, "installed");
    }

    // ---- 与应用同步，都在 worker 线程 ----

    private static void update(Bundle data, Handler worker) throws Exception {
        IBinder sender = data.getBinder("link");
        if (sender == null) return;
        if (!sender.equals(link)) {
            // 应用意外退出时立即从列表中移除。
            sender.linkToDeath(() -> worker.post(() -> { if (sender.equals(link)) { link = null; apply(List.of()); } }), 0);
            link = sender;
        }
        String[] names = data.getStringArray("names");
        int[] volumes = data.getIntArray("volumes"), casts = data.getIntArray("casts");
        List<Speaker> next = new ArrayList<>();
        for (int i = 0; i < names.length; i++) next.add(new Speaker(names[i], volumes[i], casts[i]));
        apply(List.copyOf(next));
    }

    private static void apply(List<Speaker> next) {
        List<Speaker> before = speakers;
        if (before.equals(next)) return;
        Speaker old = casting();
        speakers = next;
        Speaker now = casting();
        boolean switched = !(old == null ? "" : old.name).equals(now == null ? "" : now.name);
        // 正在连接的设备回到关闭，说明没有投放成功。
        boolean failure = now == null && before.stream().anyMatch(b -> b.cast == STARTING
                && next.stream().noneMatch(n -> n.name.equals(b.name) && n.cast != OFF));
        Map<Object, Executor> targets;
        synchronized (managers) { targets = new java.util.HashMap<>(managers); }
        targets.forEach((manager, executor) -> {
            try {
                executor.execute(() -> {
                    try {
                        refresh.invoke(manager);
                        if (switched) connected.invoke(manager);
                        if (failure) failed.invoke(manager, 0);
                    } catch (Throwable error) { Log.w(TAG, "refresh failed", error); }
                });
            } catch (RuntimeException ignored) { /* 面板刚刚关闭 */ }
        });
    }

    private static boolean send(int code, String name, int value) {
        IBinder target = link;
        if (target == null) return false;
        Parcel data = Parcel.obtain();
        try {
            data.writeString(name);
            data.writeInt(value);
            return target.transact(code, data, null, IBinder.FLAG_ONEWAY);
        } catch (Exception error) {
            Log.w(TAG, "app unavailable", error);
            return false;
        } finally {
            data.recycle();
        }
    }

    private static void fail(Object manager) {
        try { failed.invoke(manager, 0); } catch (ReflectiveOperationException error) { Log.w(TAG, "failure not shown", error); }
    }

    // ---- 列表 ----

    private static Speaker casting() {
        for (Speaker s : speakers) if (s.cast == ON) return s;
        return null;
    }

    private static Speaker find(MediaRoute2Info route) {
        for (Speaker s : speakers) if (s.id().equals(route.getId())) return s;
        return null;
    }

    private static MediaRoute2Info route(Speaker s) {
        return new MediaRoute2Info.Builder(s.id(), s.name)
                .addFeature(MediaRoute2Info.FEATURE_LIVE_AUDIO)
                .setType(MediaRoute2Info.TYPE_REMOTE_SPEAKER)
                .setConnectionState(s.cast == ON ? MediaRoute2Info.CONNECTION_STATE_CONNECTED
                        : s.cast == STARTING ? MediaRoute2Info.CONNECTION_STATE_CONNECTING
                        : MediaRoute2Info.CONNECTION_STATE_DISCONNECTED)
                .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
                .setVolumeMax(100).setVolume(s.volume)
                .build();
    }

    /** 播放器正投到别的设备（例如 Chromecast）时，声音不在手机上，不能当成在 HomePod 上播放。 */
    private static boolean onPhone(RoutingSessionInfo session) {
        return session != null && (session.getId().contains("SYSTEM_SESSION") || ours(session.getId()));
    }

    /** HomePodLink 自己注册、供应用内投放列表使用的设备；这里由模块统一显示，避免重复。 */
    private static boolean ours(String id) { return id.startsWith(APP + "/") || id.startsWith(PREFIX); }

    private static List<MediaRoute2Info> others(List<?> routes) {
        List<MediaRoute2Info> out = new ArrayList<>();
        for (Object o : routes) if (o instanceof MediaRoute2Info r && !ours(r.getId())) out.add(r);
        return out;
    }

    private static void addMissing(List<MediaRoute2Info> out, List<?> routes) {
        Set<String> ids = new HashSet<>();
        for (MediaRoute2Info r : out) ids.add(r.getId());
        for (MediaRoute2Info r : others(routes)) if (ids.add(r.getId())) out.add(r);
    }

    private static List<?> realSelection(Object manager, RoutingSessionInfo session) throws ReflectiveOperationException {
        original.set(true);
        try { return (List<?>) selected.invoke(manager, session); } finally { original.remove(); }
    }

    private static List<?> realSelectionOfCurrent(Object manager) throws ReflectiveOperationException {
        List<?> sessions = (List<?>) method(manager.getClass(), "getRoutingSessionsForPackage").invoke(manager);
        return sessions.isEmpty() ? List.of() : realSelection(manager, (RoutingSessionInfo) sessions.get(sessions.size() - 1));
    }

    private static Method method(Class<?> type, String name, Class<?>... args) throws NoSuchMethodException {
        Method m = type.getDeclaredMethod(name, args);
        m.setAccessible(true);
        return m;
    }

    private static Method named(Class<?> type, String name) throws NoSuchMethodException {
        for (Method m : type.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() > 0 && m.getParameterTypes()[0] == MediaRoute2Info.class) return m;
        }
        throw new NoSuchMethodException(name);
    }
}
