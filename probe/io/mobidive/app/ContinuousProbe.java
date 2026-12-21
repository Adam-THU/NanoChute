package io.mobidive.app;

import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/** WAV fixture or UTF-8 goals on stdin, live device models and UI. For adb shell only. */
public final class ContinuousProbe {
    private static long start;
    private static final AtomicLong finished = new AtomicLong();

    private static void event(String tag) {
        System.out.println("+" + (SystemClock.elapsedRealtime() - start) + "ms " + tag);
        if (tag.contains(" task.") || tag.contains("failed") || tag.contains("action.")
                || tag.contains("preview.") || tag.contains("ui.rejected") || tag.contains("ui.unavailable")
                || tag.contains("step.limit")) finished.set(SystemClock.elapsedRealtime());
        if (tag.contains("voice.onset")) finished.set(0);
    }

    private static byte[] read(String path, int max) throws Exception {
        File f = new File(path);
        if (!f.isFile() || f.length() < 1 || f.length() > max) throw new IllegalArgumentException();
        return Files.readAllBytes(f.toPath());
    }

    private static ChatBackend.Endpoint endpoint(int port, String model, String keyPath) throws Exception {
        return new ChatBackend.Endpoint("http://127.0.0.1:" + port + "/v1", model,
                "-".equals(keyPath) ? "" : new String(read(keyPath, 4096), StandardCharsets.US_ASCII).trim());
    }

    private static void play(Harness h, byte[] wav) throws Exception {
        byte[] pcm = Arrays.copyOfRange(wav, 44, wav.length);
        if (!Arrays.equals(wav, ChatProtocol.wav(pcm))) throw new IllegalArgumentException();
        AudioPump pump = new AudioPump(h);
        byte[] block = new byte[AudioPump.FRAME];
        long t = SystemClock.elapsedRealtime();
        event("pcm.start duration=" + pcm.length / 32 + "ms");
        for (int i = 0; i < pcm.length + 16 * block.length; i += block.length) {
            Arrays.fill(block, (byte)0);
            if (i < pcm.length) System.arraycopy(pcm, i, block, 0, Math.min(block.length, pcm.length - i));
            long due = t + (i + block.length) / 32;
            if (due > SystemClock.elapsedRealtime()) SystemClock.sleep(due - SystemClock.elapsedRealtime());
            pump.accept(block);
        }
        event("pcm.end");
    }

    /** A new line interrupts any pending decision. EOF leaves the final goal running. */
    private static void readGoals(Harness h) throws Exception {
        BufferedReader input = new BufferedReader(new InputStreamReader(
                System.in, StandardCharsets.UTF_8.newDecoder()));
        boolean submitted = false;
        for (String line; (line = input.readLine()) != null;) {
            // Terminal events are emitted under the same lock. An old result cannot
            // mark this goal finished between resetting the latch and replacing it.
            synchronized (h) {
                finished.set(0);
                if (!h.text(line)) throw new IllegalArgumentException();
            }
            submitted = true;
        }
        if (!submitted) throw new IllegalArgumentException();
    }

    private static void run(String[] args) throws Exception {
        if ((args.length != 5 && args.length != 6)
                || !("preview".equals(args[0]) || "execute".equals(args[0]))) {
            throw new IllegalArgumentException();
        }
        // preview|execute <package> (--text - | <wav> <audio-key>) <plan-key> [x1,y1,x2,y2]
        boolean text = "--text".equals(args[2]);
        if (text && !"-".equals(args[3])) throw new IllegalArgumentException();
        byte[] wav = text ? null : read(args[2], 30 * 32000 + 44);
        String scope = args.length == 6 ? args[5] : null;
        try (PhoneSurface phone = new PhoneSurface(args[1], scope, ContinuousProbe::event)) {
            SystemClock.sleep(400);
            start = SystemClock.elapsedRealtime();
            Scene first = null;
            for (int i = 0; i < 6; i++) {
                try { first = phone.observe(); break; }
                catch (IllegalStateException changing) {
                    if (i == 5) throw changing;
                    SystemClock.sleep(220);
                }
            }
            event("ready jpeg=" + first.width + "x" + first.height + " bytes=" + first.jpeg.length
                    + " chars=" + first.text.length());
            ChatBackend.Endpoint audio = text ? null : endpoint(48780, "audio", args[3]);
            ChatBackend.Endpoint plan = endpoint(48778, "intent", args[4]);
            try (ContinuousSurface screen = new ContinuousSurface(phone);
                 Harness h = new Harness(new ChatBackend(audio, plan), screen,
                         "execute".equals(args[0]), ContinuousProbe::event)) {
                if (text) readGoals(h);
                else play(h, wav);
                long deadline = SystemClock.elapsedRealtime() + (text ? 35000 : 40000);
                while (finished.get() == 0) {
                    long left = deadline - SystemClock.elapsedRealtime();
                    if (left <= 0) break;
                    SystemClock.sleep(Math.min(100, left));
                }
                if (!text) SystemClock.sleep(800);
                event(screen.stats());
                if (finished.get() == 0) event("probe.timeout");
            }
        }
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Throwable failure) {
            // Do not print server messages, screen contents, audio, arguments or credential paths.
            System.err.println("probe.error " + failure.getClass().getSimpleName());
            for (StackTraceElement frame : failure.getStackTrace()) {
                if (frame.getClassName().startsWith("io.mobidive.app.")) System.err.println(frame);
            }
            System.exit(1);
        }
        System.exit(0);
    }
}
