package io.mobidive.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.Locale;

/** Foreground-only voice sessions. No binding, disk logs or keys in Intents. */
public final class DiveService extends Service {
    private static final String STOP = "io.mobidive.app.STOP";
    private static final String UPDATE = "io.mobidive.app.UPDATE";
    private static final String GOAL = "goal";
    private static final String CHANNEL = "listening";
    private static final int NOTIFICATION = 72;
    private static final ArrayDeque<String> trace = new ArrayDeque<>();
    private static volatile String mode = "idle", status = "尚未启动";
    private static volatile Thread replay;
    private static volatile DiveService active;
    private static volatile Config pending;
    private static long started;
    private static final class Config {
        final ChatBackend.Endpoint audio, plan;
        final boolean execute, vision;
        final String text;
        Config(ChatBackend.Endpoint audio, ChatBackend.Endpoint plan, boolean execute, boolean vision, String text) {
            this.audio = audio;
            this.plan = plan;
            this.execute = execute;
            this.vision = vision;
            this.text = text;
        }
    }

    static boolean running() { return !"idle".equals(mode); }
    static String mode() { return mode; }
    static boolean textMode() {
        DiveService s = active;
        return s != null && s.typed;
    }
    static boolean submitText(String goal) {
        DiveService s = active;
        return s != null && s.typed && !s.stopped && s.harness.text(goal);
    }
    static String status() { return status; }
    static String sampling() {
        DiveService live = active;
        return live == null ? "" : live.screen.stats();
    }
    static synchronized String logs() { return String.join("\n", trace); }

    private static synchronized void clearTrace() {
        trace.clear();
        started = SystemClock.elapsedRealtime();
    }
    private static synchronized void log(String event) {
        if (trace.size() == 32) trace.removeFirst();
        trace.addLast(String.format(Locale.ROOT, "+%dms  %s",
                SystemClock.elapsedRealtime() - started, event));
    }

    static void start(Context ctx, ChatBackend.Endpoint voice, ChatBackend.Endpoint plan,
                      boolean execute, boolean vision, String text) {
        if (pending != null || running()) throw new IllegalStateException();
        pending = new Config(voice, plan, execute, vision, text);
        try {
            ctx.startForegroundService(new Intent(ctx, DiveService.class));
        } catch (RuntimeException e) {
            pending = null;
            throw e;
        }
    }

    static void stop(Context ctx) {
        pending = null;
        Thread simulation = replay;
        if (simulation != null) simulation.interrupt();
        DiveService service = active;
        if (service != null) service.finish("会话已停止");
        else ctx.stopService(new Intent(ctx, DiveService.class));
    }

    static void demo() {
        if (pending != null || running()) return;
        clearTrace();
        mode = "demo";
        status = "离线模拟";
        replay = new Thread(() -> {
            try {
                Replay.run(DiveService::log);
                status = "模拟通过 · 未调用真实模型";
            } catch (InterruptedException stopped) {
                status = "模拟已停止";
            } catch (Exception | AssertionError failed) {
                status = "模拟未通过";
            } finally {
                replay = null;
                mode = "idle";
            }
        }, "Dive-simulation");
        replay.start();
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { finish("锁屏已停止"); }
    };
    private boolean registered;
    private volatile boolean stopped;
    private Harness harness;
    private ContinuousSurface screen;
    private boolean typed;
    private Notification notification;
    private final String sessionId = java.util.UUID.randomUUID().toString();
    private Thread recorder;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && UPDATE.equals(intent.getAction())) {
            if (active == this && typed && sessionId.equals(intent.getIdentifier())) {
                Bundle fields = RemoteInput.getResultsFromIntent(intent);
                CharSequence goal = fields == null ? null : fields.getCharSequence(GOAL);
                if (goal != null) submitText(goal.toString());
                getSystemService(NotificationManager.class).notify(NOTIFICATION, notification);
            } else if (active == null) stopSelf();
            return START_NOT_STICKY;
        }
        if (intent == null || STOP.equals(intent.getAction())) {
            finish("会话已停止");
            return START_NOT_STICKY;
        }
        if (active != null) return START_NOT_STICKY;
        Config session = pending;
        pending = null;
        clearTrace();
        try {
            if (session == null || stopped || ScreenService.current() == null
                    || (session.text == null && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                    || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                throw new IllegalStateException();
            typed = session.text != null;
            foreground(session.execute, session.vision);
            registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED);
            registered = true;
            Surface source = ScreenService.current().session(session.vision, () -> !stopped);
            screen = new ContinuousSurface(source);
            harness = new Harness(new ChatBackend(session.audio, session.plan), screen,
                    session.execute, this::event);
            active = this;
            status = typed ? "文字会话 · 通知栏可改口" : "正在听音、观察前台窗口 · 5 分钟自动停止";
            mode = session.execute ? "live" : "preview";
            if (typed) {
                if (!harness.text(session.text)) throw new IllegalStateException();
            } else {
                recorder = new Thread(this::capture, "Dive-microphone");
                recorder.start();
            }
            main.postDelayed(() -> finish("会话已到时"), typed ? 150_000 : 300_000);
        } catch (RuntimeException e) {
            finish("启动失败，请检查麦克风、通知与无障碍服务");
        }
        return START_NOT_STICKY;
    }

    private void foreground(boolean execute, boolean vision) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "语音会话",
                NotificationManager.IMPORTANCE_LOW));
        if (!manager.areNotificationsEnabled()
                || manager.getNotificationChannel(CHANNEL).getImportance() == NotificationManager.IMPORTANCE_NONE)
            throw new IllegalStateException();
        int immutable = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 1, new Intent(this, MainActivity.class), immutable);
        PendingIntent stop = PendingIntent.getService(this, 2,
                new Intent(this, DiveService.class).setAction(STOP), immutable);
        String observing = vision ? "截取前台窗口并读取控件" : "读取前台控件";
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(typed ? getString(R.string.app_name) + (execute ? " · 文字操作" : " · 文字预览")
                        : getString(execute ? R.string.notification_live : R.string.notification_preview,
                                getString(R.string.app_name)))
                .setContentText((typed ? "麦克风关闭 · " : "正在听音 · ") + observing)
                .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open);
        if (typed) {
            PendingIntent reply = PendingIntent.getService(this, 3, new Intent(this, DiveService.class)
                    .setAction(UPDATE).setIdentifier(sessionId), PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_CANCEL_CURRENT);
            builder.addAction(new Notification.Action.Builder(null, "替换目标", reply)
                    .addRemoteInput(new RemoteInput.Builder(GOAL).setLabel("新的完整目标").build())
                    .setAuthenticationRequired(true).build());
        }
        notification = builder.addAction(new Notification.Action.Builder(null, "停止", stop).build()).build();
        int type = typed ? (Build.VERSION.SDK_INT >= 34 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
                : ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE) : ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        startForeground(NOTIFICATION, notification, type);
    }

    @Override public void onTimeout(int startId) { finish("会话已到时"); }

    private void event(String label) {
        if (stopped) return;
        log(label);
        if (label.contains("failed")) status = "模型调用失败，请检查端点、密钥与返回格式";
        else if (label.contains("ui.unavailable")) status = "无法读取当前窗口，请切换普通应用后再说话";
        else if (label.contains("ui.rejected")) status = "界面已变化，已暂停操作";
        else if (label.contains("action.blocked")) status = "此操作需要人工处理";
        else if (label.contains("voice.onset")) status = "听到语音 · 已暂停待发操作";
        else if (label.contains("text.onset")) status = "文字目标已更新 · 等待前台画面";
        else if (label.contains("task.done")) status = "模型判断任务已完成";
        else if (label.contains("task.submitted")) status = "已提交指定操作 · 请核对界面结果";
        else if (label.contains("task.wait")) status = "已暂停 · 等待更明确的目标";
        else if (label.contains("task.cancelled")) status = "已取消目标，继续聆听";
        else if (label.contains("preview.")) status = "已生成建议，预览模式不会触发操作";
        else if (label.contains("voice.")) status = "会话中 · 可随时停止";
    }

    @SuppressLint("MissingPermission") // Checked in the foreground activity and again at service start.
    private void capture() {
        AudioRecord mic = null;
        try {
            int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) throw new IllegalStateException();
            mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(4 * min, 8 * AudioPump.FRAME));
            if (stopped) return;
            mic.startRecording();
            if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new IllegalStateException();
            AudioPump pump = new AudioPump(harness);
            byte[] block = new byte[AudioPump.FRAME];
            int used = 0;
            while (!stopped && !Thread.currentThread().isInterrupted()) {
                int n = mic.read(block, used, block.length - used, AudioRecord.READ_BLOCKING);
                if (n <= 0 || ScreenService.current() == null) throw new IllegalStateException();
                used += n;
                if (used == block.length && !stopped) {
                    pump.accept(block);
                    used = 0;
                }
            }
        } catch (RuntimeException error) {
            if (!stopped) main.post(() -> finish("录音或无障碍服务不可用，已停止"));
        } finally {
            if (mic != null) mic.release();
        }
    }

    private void finish(String reason) {
        if (stopped) return;
        stopped = true;
        main.removeCallbacksAndMessages(null);
        if (harness != null) harness.close();
        if (screen != null) {
            screen.close();
            log(screen.stats());
        }
        if (recorder != null) recorder.interrupt();
        if (registered) unregisterReceiver(screenOff);
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (active == this || active == null && replay == null) {
            status = reason;
            active = null;
            mode = "idle";
        }
        stopSelf();
    }

    @Override public void onDestroy() {
        finish("会话已结束");
        super.onDestroy();
    }
}
