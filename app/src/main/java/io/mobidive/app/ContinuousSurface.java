package io.mobidive.app;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * One sampler per session and one replaceable observation. No FIFO of images.
 * Screen I/O is serialized with dispatch, never with audio or inference.
 */
final class ContinuousSurface implements Surface, AutoCloseable {
    private static final long MAX_AGE_MS = 1500, FIRST_FRAME_MS = 2600;
    private final Surface device;
    private final Thread worker;
    private final Object io = new Object();
    private final long periodMs;
    private volatile boolean closed;
    private Scene latest;
    private long recorded, images, unavailable, consumed, replaced, previousRead;
    private long started = System.nanoTime();

    ContinuousSurface(Surface device) { this(device, 650); }

    ContinuousSurface(Surface device, long periodMs) {
        if (periodMs <= 0) throw new IllegalArgumentException();
        this.device = device;
        this.periodMs = periodMs;
        worker = new Thread(this::sample, "Dive-screen");
        worker.start();
    }

    private void sample() {
        while (!closed) {
            long start = System.nanoTime();
            try {
                synchronized (io) {
                    if (closed) return;
                    Scene scene;
                    try {
                        scene = device.observe();
                    } catch (InterruptedException stop) {
                        return;
                    } catch (Exception denied) {
                        // A failed read invalidates the previous view immediately.
                        scene = null;
                    }
                    synchronized (this) {
                        if (closed) return;
                        if (latest != null && previousRead != recorded) replaced++;
                        latest = fresh(scene) ? scene : null;
                        if (latest == null) unavailable++;
                        else {
                            recorded++;
                            if (latest.jpeg != null) images++;
                        }
                        notifyAll();
                    }
                }
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                Thread.sleep(Math.max(20, periodMs - elapsed));
            } catch (InterruptedException stop) {
                return;
            }
        }
    }

    private static boolean fresh(Scene s) {
        if (s == null) return false;
        long age = System.nanoTime() - s.capturedNanos;
        return age >= 0 && age < TimeUnit.MILLISECONDS.toNanos(MAX_AGE_MS);
    }

    @Override public synchronized Scene observe() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FIRST_FRAME_MS);
        while (!closed) {
            if (fresh(latest)) {
                previousRead = recorded;
                consumed++;
                return latest;
            }
            long left = deadline - System.nanoTime();
            if (left <= 0) break;
            TimeUnit.NANOSECONDS.timedWait(this, left);
        }
        throw new IllegalStateException("No fresh foreground frame");
    }

    @Override public synchronized boolean current(Scene expected) {
        return !closed && fresh(latest) && expected.sameSurface(latest);
    }

    @Override public boolean perform(Scene expected, Action action, BooleanSupplier valid)
            throws Exception {
        synchronized (io) {
            if (!current(expected) || !valid.getAsBoolean()) return false;
            try {
                // The device also reads the live window and checks the permit at the last moment.
                return device.perform(expected, action, () -> !closed && valid.getAsBoolean());
            } finally {
                // The next plan must use a capture started after this attempt.
                synchronized (this) { latest = null; }
            }
        }
    }

    synchronized String stats() {
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        return "screen ms=" + ms + " frames=" + recorded + " images=" + images
                + " replaced=" + replaced + " reads=" + consumed + " unavailable=" + unavailable;
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        latest = null;
        notifyAll();
        worker.interrupt();
    }
}
