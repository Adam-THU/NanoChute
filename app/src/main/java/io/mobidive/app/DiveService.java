package io.mobidive.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.Locale;

/** Foreground-only voice sessions. No binding, disk logs or keys in Intents. */
public final class DiveService extends Service {
    private static final String STOP = "io.mobidive.app.STOP";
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
        final boolean execute;
        Config(ChatBackend.Endpoint audio, ChatBackend.Endpoint plan, boolean execute) {
            this.audio = audio;
            this.plan = plan;
            this.execute = execute;
        }
    }

    static boolean running() { return !"idle".equals(mode); }
    static String mode() { return mode; }
    static String status() { return status; }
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
                      boolean execute) {
        if (pending != null || running()) throw new IllegalStateException();
        pending = new Config(voice, plan, execute);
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
    private Thread recorder;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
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
                    || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                throw new IllegalStateException();
            foreground(session.execute);
            registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED);
            registered = true;
            harness = new Harness(new ChatBackend(session.audio, session.plan),
                    ScreenService.current(), session.execute, this::event);
            active = this;
            status = "正在听取语音 · 5 分钟自动停止";
            mode = session.execute ? "live" : "preview";
            recorder = new Thread(this::capture, "Dive-microphone");
            recorder.start();
            main.postDelayed(() -> finish("会话已到时"), 300_000);
        } catch (RuntimeException e) {
            finish("启动失败，请检查麦克风、通知与无障碍服务");
        }
        return START_NOT_STICKY;
    }

    private void foreground(boolean execute) {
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
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(getString(execute ? R.string.notification_live : R.string.notification_preview,
                        getString(R.string.app_name)))
                .setContentText("麦克风已开 · 点此查看会话记录")
                .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "停止", stop).build()).build();
        startForeground(NOTIFICATION, n);
    }

    private void event(String label) {
        if (stopped) return;
        log(label);
        if (label.contains("failed")) status = "模型调用失败，请检查端点、密钥与返回格式";
        else if (label.contains("ui.unavailable")) status = "无法读取当前窗口，请切换普通应用后再说话";
        else if (label.contains("action.blocked")) status = "此操作需要人工处理";
        else if (label.contains("voice.onset")) status = "听到语音 · 已暂停待发操作";
        else if (label.contains("task.done")) status = "模型判断任务已完成";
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
