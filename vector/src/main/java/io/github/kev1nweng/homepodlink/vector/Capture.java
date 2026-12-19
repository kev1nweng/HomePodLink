package io.github.kev1nweng.homepodlink.vector;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 在 SystemUI 中代 HomePodLink 采集手机的媒体声音。普通应用没有这个权限。
 * 只匹配媒体、游戏和未标注用途的播放，不碰麦克风和通话；采集期间手机扬声器不再播放这些声音。
 * 协议常量与应用中的 CaptureLink 对应。
 */
final class Capture extends Binder {
    private static final String TAG = "HomePodLinkCapture";
    private static final String APP = "io.github.kev1nweng.homepodlink";
    private static final String ACTION = APP + ".CAPTURE";
    private static final int START = 1, STOP = 2, COMMAND = 3;
    private static final int HELLO = 1, MEDIA = 2, ART = 3;
    private static final int RATE = 44100, CHUNK = 352 * 4, ART_SIZE = 600;

    private static Capture current; // 仅 worker 线程访问

    private final Context context;
    private final int owner;
    private final IBinder link;
    private final Handler worker;
    private final AudioManager audio;
    private final MediaSessionManager sessions;
    private final List<MediaController> watched = new ArrayList<>();
    private final DeathRecipient death = () -> stopLater(true);
    private final MediaSessionManager.OnActiveSessionsChangedListener changed = list -> watch();
    private final MediaController.Callback callback = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState state) { publish(); }
        @Override public void onMetadataChanged(MediaMetadata metadata) { publish(); }
    };
    private MediaController player;
    private Bitmap sentArt;
    private Object policy;
    private AudioRecord record;
    private ParcelFileDescriptor pipe;
    private volatile boolean running;

    static void install(Context context) {
        HandlerThread thread = new HandlerThread("homepod-link");
        thread.start();
        Handler worker = new Handler(thread.getLooper());
        context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                try {
                    int uid = getSentFromUid();
                    Bundle extras = intent.getExtras();
                    IBinder link = extras == null ? null : extras.getBinder("link");
                    if (link == null || !trusted(context, uid, getSentFromPackage())) return;
                    if (current != null) current.stop(false);
                    current = new Capture(context, uid, link, worker);
                    current.hello();
                } catch (Throwable error) {
                    Log.w(TAG, "request ignored", error);
                }
            }
        }, new IntentFilter(ACTION), null, worker, Context.RECEIVER_EXPORTED);
        KeepAlive.install(context, worker);
        Log.i(TAG, "ready");
    }

    /** 只接受与本模块签名相同的 HomePodLink；发送方身份由系统提供，无法伪造。 */
    static boolean trusted(Context context, int uid, String sender) {
        if (uid < Process.FIRST_APPLICATION_UID || !APP.equals(sender)) return false;
        return signed(context);
    }

    static boolean signed(Context context) {
        return context.getPackageManager().checkSignatures(APP, APP + ".vector") == PackageManager.SIGNATURE_MATCH;
    }

    private Capture(Context context, int owner, IBinder link, Handler worker) {
        this.context = context;
        this.owner = owner;
        this.link = link;
        this.worker = worker;
        audio = context.getSystemService(AudioManager.class);
        sessions = context.getSystemService(MediaSessionManager.class);
    }

    private void hello() throws RemoteException {
        link.linkToDeath(death, 0);
        send(HELLO, data -> data.writeStrongBinder(this));
    }

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code < START || code > COMMAND) return super.onTransact(code, data, reply, flags);
        if (Binder.getCallingUid() != owner) throw new SecurityException("not the owner");
        long identity = Binder.clearCallingIdentity();
        try {
            switch (code) {
                case START -> {
                    ParcelFileDescriptor target = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                    try {
                        start(target);
                        reply.writeNoException();
                    } catch (Throwable error) {
                        Log.w(TAG, "start failed", error);
                        stopLater(false);
                        reply.writeException(new IllegalStateException(String.valueOf(error.getMessage())));
                    }
                }
                case STOP -> stopLater(data.readInt() != 0);
                case COMMAND -> {
                    int command = data.readInt();
                    long position = data.readLong();
                    worker.post(() -> command(command, position));
                }
            }
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        return true;
    }

    // ---- 采集 ----

    private synchronized void start(ParcelFileDescriptor target) throws Exception {
        if (running) throw new IllegalStateException("already running");
        pipe = target;
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> ruleBuilder = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Class<?> mixBuilder = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Class<?> policyBuilder = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");

        Object rules = ruleBuilder.getConstructor().newInstance();
        for (int usage : new int[]{AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN}) {
            ruleBuilder.getMethod("addRule", AudioAttributes.class, int.class)
                    .invoke(rules, new AudioAttributes.Builder().setUsage(usage).build(), 1 /* RULE_MATCH_ATTRIBUTE_USAGE */);
        }
        Object mixes = mixBuilder.getConstructor(ruleClass).newInstance(ruleBuilder.getMethod("build").invoke(rules));
        mixBuilder.getMethod("setFormat", AudioFormat.class).invoke(mixes, new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build());
        mixBuilder.getMethod("setRouteFlags", int.class).invoke(mixes, 2 /* ROUTE_FLAG_LOOP_BACK，不在手机上播放 */);
        Object mix = mixBuilder.getMethod("build").invoke(mixes);
        Object policies = policyBuilder.getConstructor(Context.class).newInstance(context);
        policyBuilder.getMethod("setLooper", android.os.Looper.class).invoke(policies, worker.getLooper());
        policyBuilder.getMethod("addMix", mixClass).invoke(policies, mix);
        Object built = policyBuilder.getMethod("build").invoke(policies);
        int result = (int) AudioManager.class.getMethod("registerAudioPolicy", policyClass).invoke(audio, built);
        if (result != 0) throw new IllegalStateException("audio policy rejected: " + result);
        policy = built;
        AudioRecord sink = (AudioRecord) policyClass.getMethod("createAudioRecordSink", mixClass).invoke(built, mix);
        if (sink == null || sink.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("audio sink unavailable");
        record = sink;
        sink.startRecording();
        running = true;
        Thread thread = new Thread(() -> pump(sink, target), "homepod-capture");
        thread.setDaemon(true);
        thread.start();
        worker.post(() -> {
            sessions.addOnActiveSessionsChangedListener(changed, null, worker);
            watch();
        });
        Log.i(TAG, "capturing at " + sink.getSampleRate() + " Hz");
    }

    private void pump(AudioRecord sink, ParcelFileDescriptor target) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        byte[] chunk = new byte[CHUNK];
        try (var out = new ParcelFileDescriptor.AutoCloseOutputStream(target)) {
            while (running) {
                int count = sink.read(chunk, 0, CHUNK, AudioRecord.READ_BLOCKING);
                if (count < 0) throw new IllegalStateException("read error " + count);
                out.write(chunk, 0, count);
            }
        } catch (Throwable error) {
            // 应用崩溃或断线时管道会断开：暂停播放器，避免声音突然从手机外放。
            if (running) { Log.w(TAG, "pipe closed", error); stopLater(true); }
        }
    }

    private void stopLater(boolean pause) { worker.post(() -> stop(pause)); }

    /** worker 线程。 */
    private void stop(boolean pause) {
        boolean was;
        synchronized (this) {
            was = running;
            running = false;
            if (was && pause) command(2, 0);
            if (record != null) { try { record.stop(); } catch (RuntimeException ignored) { } record.release(); record = null; }
            if (policy != null) {
                try {
                    AudioManager.class.getMethod("unregisterAudioPolicy", policy.getClass()).invoke(audio, policy);
                } catch (Throwable error) { Log.e(TAG, "unregister failed", error); }
                policy = null;
            }
            if (pipe != null) { try { pipe.close(); } catch (Exception ignored) { } pipe = null; }
        }
        sessions.removeOnActiveSessionsChangedListener(changed);
        for (MediaController c : watched) c.unregisterCallback(callback);
        watched.clear();
        player = null;
        try { link.unlinkToDeath(death, 0); } catch (RuntimeException ignored) { }
        if (current == this) current = null;
        if (was) Log.i(TAG, "stopped");
    }

    // ---- 手机上正在播放的内容 ----

    private void watch() {
        if (!running) return;
        for (MediaController c : watched) c.unregisterCallback(callback);
        watched.clear();
        for (MediaController c : sessions.getActiveSessions(null)) {
            if (APP.equals(c.getPackageName())) continue;
            c.registerCallback(callback, worker);
            watched.add(c);
        }
        publish();
    }

    private MediaController choose() {
        for (MediaController c : watched) {
            PlaybackState s = c.getPlaybackState();
            if (s != null && s.getState() == PlaybackState.STATE_PLAYING) return c;
        }
        if (player != null) {
            for (MediaController c : watched) if (c.getSessionToken().equals(player.getSessionToken())) return c;
        }
        // 没有曲目信息的空闲会话（例如桌面微件）不算播放器。
        for (MediaController c : watched) {
            PlaybackState s = c.getPlaybackState();
            if (s != null && s.getState() == PlaybackState.STATE_PAUSED && c.getMetadata() != null) return c;
        }
        return null;
    }

    private void publish() {
        if (!running) return;
        try {
            player = choose();
            Bundle out = new Bundle();
            Bitmap art = null;
            if (player != null) {
                MediaMetadata m = player.getMetadata();
                PlaybackState s = player.getPlaybackState();
                if (m != null) {
                    out.putString("title", text(m, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE));
                    out.putString("artist", text(m, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE));
                    out.putString("album", text(m, MediaMetadata.METADATA_KEY_ALBUM));
                    out.putLong("duration", m.getLong(MediaMetadata.METADATA_KEY_DURATION));
                    for (String key : new String[]{MediaMetadata.METADATA_KEY_ALBUM_ART, MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
                        if (art == null) art = m.getBitmap(key);
                    }
                }
                if (s != null) {
                    out.putInt("state", s.getState());
                    out.putLong("position", s.getPosition());
                    out.putLong("age", Math.max(0, SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()));
                    out.putFloat("speed", s.getPlaybackSpeed());
                    out.putLong("actions", s.getActions());
                }
                var info = context.getPackageManager().getApplicationInfo(player.getPackageName(), 0);
                out.putString("app", info.loadLabel(context.getPackageManager()).toString());
            }
            send(MEDIA, data -> data.writeBundle(out));
            if (art != sentArt) {
                sentArt = art;
                byte[] jpeg = art == null ? new byte[0] : jpeg(art);
                send(ART, data -> data.writeByteArray(jpeg));
            }
        } catch (Throwable error) {
            Log.w(TAG, "media info skipped", error);
        }
    }

    private static String text(MediaMetadata m, String... keys) {
        for (String key : keys) {
            CharSequence value = m.getText(key);
            if (value != null && value.length() > 0) return value.toString();
        }
        return null;
    }

    private static byte[] jpeg(Bitmap source) {
        Bitmap soft = source.getConfig() == Bitmap.Config.HARDWARE ? source.copy(Bitmap.Config.ARGB_8888, false) : source;
        float scale = Math.min(1f, (float) ART_SIZE / Math.max(soft.getWidth(), soft.getHeight()));
        if (scale < 1f) {
            soft = Bitmap.createScaledBitmap(soft, Math.max(1, Math.round(soft.getWidth() * scale)),
                    Math.max(1, Math.round(soft.getHeight() * scale)), true);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        soft.compress(Bitmap.CompressFormat.JPEG, 85, out);
        return out.toByteArray();
    }

    private void command(int command, long position) {
        if (player == null) return;
        MediaController.TransportControls controls = player.getTransportControls();
        switch (command) {
            case 1 -> controls.play();
            case 2 -> controls.pause();
            case 5 -> controls.skipToNext();
            case 6 -> controls.skipToPrevious();
            case 45 -> controls.seekTo(position);
            default -> { }
        }
    }

    private interface Writer { void write(Parcel data); }

    private void send(int code, Writer writer) throws RemoteException {
        Parcel data = Parcel.obtain();
        try {
            writer.write(data);
            link.transact(code, data, null, FLAG_ONEWAY);
        } finally {
            data.recycle();
        }
    }
}
