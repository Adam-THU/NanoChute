package io.mobidive.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityService.ScreenshotResult;
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Called under ScreenService's read lock. No persistent listener, disk cache or display capture. */
final class AndroidFrames {
    static final class Frame {
        final byte[] jpeg;
        final int width, height;
        final long capturedNanos;

        Frame(byte[] jpeg, int width, int height, long capturedNanos) {
            this.jpeg = jpeg;
            this.width = width;
            this.height = height;
            this.capturedNanos = capturedNanos;
        }
    }

    private long nextRequest;

    // Space calls before reading the tree, so rate limiting cannot age a snapshot.
    void awaitSlot() throws InterruptedException {
        if (Build.VERSION.SDK_INT < 34 || Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("窗口截图需要 Android 14 及后台工作线程");
        }
        long delay = nextRequest - SystemClock.uptimeMillis();
        if (delay > 0) Thread.sleep(delay);
    }

    Frame capture(AccessibilityService service, int window, Rect bounds, List<Rect> masks)
            throws Exception {
        CompletableFuture<ScreenshotResult> pending = new CompletableFuture<>();
        long requested = SystemClock.uptimeMillis();
        nextRequest = requested + 360;
        // Only the selected application's surface is eligible. In particular, never
        // retry with a display screenshot if Android refuses a secure window.
        try {
            service.takeScreenshotOfWindow(window, Runnable::run, new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult shot) {
                    // A late callback after timeout or session close still owns its buffer.
                    if (!pending.complete(shot)) shot.getHardwareBuffer().close();
                }

                @Override public void onFailure(int error) {
                    pending.complete(null);
                }
            });
            ScreenshotResult shot = pending.get(750, TimeUnit.MILLISECONDS);
            long now = SystemClock.uptimeMillis();
            if (shot == null || shot.getTimestamp() < requested || shot.getTimestamp() > now) {
                throw new IllegalStateException("窗口拒绝截图或画面已过期");
            }
            long capturedNanos = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(now - shot.getTimestamp());
            if (shot.getHardwareBuffer().getWidth() != bounds.width()
                    || shot.getHardwareBuffer().getHeight() != bounds.height()) {
                throw new IllegalStateException("无法对齐窗口与截图");
            }
            Bitmap source = Bitmap.wrapHardwareBuffer(shot.getHardwareBuffer(), shot.getColorSpace());
            if (source == null) throw new IllegalStateException("无法读取截图");
            Bitmap pixels = null;
            try {
                pixels = source.copy(Bitmap.Config.ARGB_8888, true);
                if (pixels == null) throw new IllegalStateException("无法复制截图");
                return encode(pixels, bounds, masks, capturedNanos);
            } finally {
                if (pixels != null) pixels.recycle();
                source.recycle();
            }
        } catch (TimeoutException timeout) {
            throw new IllegalStateException("窗口截图超时", timeout);
        } finally {
            // Atomic hand-off even if the callback races an interrupted get().
            if (!pending.cancel(false)) {
                ScreenshotResult received = pending.getNow(null);
                if (received != null) received.getHardwareBuffer().close();
            }
        }
    }

    /** Redacts in place. The caller retains ownership of the mutable app-window bitmap. */
    static Frame encode(Bitmap pixels, Rect bounds, List<Rect> masks) {
        return encode(pixels, bounds, masks, System.nanoTime());
    }

    static Frame encode(Bitmap pixels, Rect bounds, List<Rect> masks, long capturedNanos) {
        int w = bounds.width(), h = bounds.height();
        if (w <= 0 || h <= 0 || pixels.getWidth() != w || pixels.getHeight() != h) {
            throw new IllegalStateException("无法对齐窗口与截图");
        }
        Bitmap scaled = null;
        try {
            if (!masks.isEmpty()) {
                Canvas canvas = new Canvas(pixels);
                canvas.translate(-bounds.left, -bounds.top);
                Paint paint = new Paint();
                paint.setColor(Color.BLACK);
                for (Rect mask : masks) canvas.drawRect(mask, paint);
            }
            float scale = Math.min(1f, Math.min(416f / Math.min(w, h), 840f / Math.max(w, h)));
            scaled = Bitmap.createScaledBitmap(pixels, Math.max(1, Math.round(w * scale)),
                    Math.max(1, Math.round(h * scale)), true);
            ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)) {
                throw new IllegalStateException("无法编码截图");
            }
            return new Frame(out.toByteArray(), scaled.getWidth(), scaled.getHeight(), capturedNanos);
        } finally {
            if (scaled != null && scaled != pixels) scaled.recycle();
        }
    }
}
