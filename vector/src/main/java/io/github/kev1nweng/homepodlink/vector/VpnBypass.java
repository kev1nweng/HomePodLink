package io.github.kev1nweng.homepodlink.vector;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.ArraySet;
import android.util.Log;
import android.util.Range;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

import io.github.libxposed.api.XposedModule;

/**
 * 运行在 system_server 中。多数 VPN 应用不允许其他应用绕过：VPN 一连上，系统就断开被接管应用的连接，
 * 并拒绝它们直接使用 Wi-Fi，设置了“绕过局域网”也一样。HomePodLink 只访问局域网，因此不让 VPN 接管它，
 * 效果等同于在 VPN 应用中把它设为不走代理。其他应用不受影响。
 * 用户开启“屏蔽未使用 VPN 的所有连接”时不介入。
 */
final class VpnBypass {
    private static final String TAG = "HomePodLinkVpn";
    private static final String APP = "io.github.kev1nweng.homepodlink";

    static void install(XposedModule module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> vpn = loader.loadClass("com.android.server.connectivity.Vpn");
        Method ranges = vpn.getDeclaredMethod("createUserAndRestrictedProfilesRanges", int.class, List.class, List.class);
        Field context = field(vpn, "mContext");
        Field lockdown = field(vpn, "mLockdown");
        module.hook(ranges).intercept(chain -> {
            Object result = chain.proceed();
            try {
                Object self = chain.getThisObject();
                if (lockdown.getBoolean(self)) return result;
                Context system = (Context) context.get(self);
                // 只对与本模块签名相同的 HomePodLink 生效。
                if (!Capture.signed(system)) return result;
                int appId = system.getPackageManager().getPackageUid(APP, PackageManager.PackageInfoFlags.of(0)) % PER_USER;
                return without((Set<?>) result, (int) chain.getArg(0) * PER_USER + appId);
            } catch (Throwable error) {
                Log.w(TAG, "fell back to system behavior", error);
                return result;
            }
        });
        Log.i(TAG, "installed");
    }

    private static final int PER_USER = 100_000;

    /** 从 UID 区间中去掉一个 UID；不包含它时原样返回。 */
    private static Set<?> without(Set<?> ranges, int uid) {
        Set<Range<Integer>> out = new ArraySet<>();
        boolean changed = false;
        for (Object item : ranges) {
            Range<?> range = (Range<?>) item;
            int from = (Integer) range.getLower(), to = (Integer) range.getUpper();
            if (uid < from || uid > to) {
                out.add(new Range<>(from, to));
                continue;
            }
            changed = true;
            if (from < uid) out.add(new Range<>(from, uid - 1));
            if (uid < to) out.add(new Range<>(uid + 1, to));
        }
        if (!changed) return ranges;
        Log.i(TAG, "kept " + uid + " out of the VPN");
        return out;
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
}
