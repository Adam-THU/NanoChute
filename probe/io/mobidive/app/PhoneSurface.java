package io.mobidive.app;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.Region;
import android.graphics.RegionIterator;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Shell-only test adapter. Never installed or started by the application. */
final class PhoneSurface implements Surface, AutoCloseable {
    private final String targetPackage;
    private final Rect scope;
    private final Consumer<String> evidence;
    private String lastSelection = "";
    private final HandlerThread callback = new HandlerThread("NanoChute-probe");
    private final UiAutomation api;
    private final Method disconnect;
    private final AtomicLong windowEpoch = new AtomicLong(), revision = new AtomicLong();
    private volatile int observedWindow = -1;
    private volatile boolean closed;

    PhoneSurface(String targetPackage) throws Exception {
        this(targetPackage, null, ignored -> {});
    }

    // The CLI supplies inclusive normalized limits. Rect has exclusive right/bottom edges.
    private static Rect parseScope(String value) {
        if (value == null) return null;
        if (!value.matches("[0-9]{1,3}(?:,[0-9]{1,3}){3}")) throw new IllegalArgumentException();
        String[] fields = value.split(",");
        Rect area = new Rect(Integer.parseInt(fields[0]), Integer.parseInt(fields[1]),
                Integer.parseInt(fields[2]) + 1, Integer.parseInt(fields[3]) + 1);
        if (area.isEmpty()) throw new IllegalArgumentException();
        return area;
    }

    PhoneSurface(String targetPackage, String limits, Consumer<String> evidence) throws Exception {
        if (android.os.Process.myUid() != 2000 || targetPackage == null
                || !targetPackage.matches("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+")) {
            throw new IllegalArgumentException("需要 shell 和一个明确的测试包名");
        }
        this.targetPackage = targetPackage;
        this.scope = parseScope(limits);
        this.evidence = evidence;
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        disconnect = UiAutomation.class.getMethod("disconnect");
        callback.start();
        try {
            Object connection = Class.forName("android.app.UiAutomationConnection")
                    .getConstructor().newInstance();
            api = UiAutomation.class.getConstructor(Looper.class,
                    Class.forName("android.app.IUiAutomationConnection"))
                    .newInstance(callback.getLooper(), connection);
            // Never disable existing accessibility services, even as a fallback.
            UiAutomation.class.getMethod("connect", int.class)
                    .invoke(api, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            try {
                AccessibilityServiceInfo info = api.getServiceInfo();
                if (info == null) throw new IllegalStateException("无法连接无障碍服务");
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                        | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
                api.setServiceInfo(info);
                api.setOnAccessibilityEventListener(event -> {
                    int type = event.getEventType();
                    if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                            || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                        windowEpoch.incrementAndGet();
                    } else if (event.getWindowId() == observedWindow) {
                        revision.incrementAndGet();
                    }
                });
            } catch (Exception | Error failure) {
                disconnect.invoke(api);
                throw failure;
            }
        } catch (Exception | Error failure) {
            callback.quitSafely();
            throw failure;
        }
    }

    // An app_process shell has no Activity context for KeyguardManager or PowerManager.
    private static void checkDisplay() throws Exception {
        Class<?> wm = Class.forName("android.view.IWindowManager");
        Object manager = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null);
        boolean locked;
        try {
            locked = (Boolean) wm.getMethod("isKeyguardLocked").invoke(manager);
        } catch (NoSuchMethodException newer) {
            locked = (Boolean) wm.getMethod("isKeyguardLocked", int.class)
                    .invoke(manager, Display.DEFAULT_DISPLAY);
        }
        Class<?> dm = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object display = dm.getMethod("getDisplayInfo", int.class)
                .invoke(dm.getMethod("getInstance").invoke(null), Display.DEFAULT_DISPLAY);
        if (locked || display == null || display.getClass().getField("state").getInt(display)
                != Display.STATE_ON) throw new IllegalStateException("设备已锁定或息屏");
    }

    private ScreenService.Snapshot read(long epoch, BooleanSupplier current) throws Exception {
        if (!current.getAsBoolean() || !api.clearCache()) throw new IllegalStateException("连接已失效");
        checkDisplay();
        AccessibilityNodeInfo root = api.getRootInActiveWindow();
        List<AccessibilityWindowInfo> windows = api.getWindows();
        // A newly attached automation client may lack a cached active root.
        if (root == null) {
            for (AccessibilityWindowInfo w : windows) {
                if (w.getDisplayId() == Display.DEFAULT_DISPLAY && w.isFocused() && w.isActive()
                        && w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    root = w.getRoot();
                    break;
                }
            }
        }
        if (root == null || !targetPackage.equals(String.valueOf(root.getPackageName()))) {
            throw new IllegalStateException("测试应用不在前台");
        }
        observedWindow = root.getWindowId();
        ScreenService.Snapshot s = ScreenService.readTree(root, "io.mobidive.app", epoch, current);
        maskOtherWindows(s, windows);
        return s;
    }

    // UiAutomation supplies a display bitmap. Only the visible portion of the
    // selected app may reach the encoder. Mask system bars and higher windows.
    private static void maskOtherWindows(ScreenService.Snapshot s,
                                         List<AccessibilityWindowInfo> windows) {
        Region hidden = new Region(), region = new Region();
        for (AccessibilityWindowInfo w : windows) {
            if (w.getDisplayId() != Display.DEFAULT_DISPLAY) continue;
            w.getRegionInScreen(region);
            if (w.getId() != s.window) {
                hidden.op(region, Region.Op.UNION);
                continue;
            }
            if (!w.isActive() || !w.isFocused() || w.isInPictureInPictureMode()
                    || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) break;
            region.op(hidden, Region.Op.DIFFERENCE);
            if (!region.op(s.bounds, Region.Op.INTERSECT)) break;
            hidden.set(s.bounds);
            hidden.op(region, Region.Op.DIFFERENCE);
            RegionIterator masks = new RegionIterator(hidden);
            Rect rect = new Rect();
            while (masks.next(rect)) s.masks.add(new Rect(rect));
            return;
        }
        throw new IllegalStateException("测试窗口不可见");
    }

    private ScreenService.Snapshot capture() throws Exception {
        long epoch = windowEpoch.get(), version = revision.get();
        BooleanSupplier current = () -> !closed && !Thread.currentThread().isInterrupted()
                && epoch == windowEpoch.get() && version == revision.get();
        ScreenService.Snapshot before = read(epoch, current);
        long capturedNanos = System.nanoTime();
        Bitmap screen = api.takeScreenshot();
        if (screen == null) throw new IllegalStateException("无法截屏");
        Bitmap crop = null, pixels = null;
        try {
            Rect b = before.bounds;
            if (b.left < 0 || b.top < 0 || b.right > screen.getWidth() || b.bottom > screen.getHeight()) {
                throw new IllegalStateException("测试窗口超出屏幕");
            }
            ScreenService.Snapshot after = read(epoch, current);
            if (!before.scene.sameSurface(after.scene) || !before.scene.text.equals(after.scene.text)
                    || !before.masks.equals(after.masks)) throw new IllegalStateException("截图期间界面已变化");
            crop = Bitmap.createBitmap(screen, b.left, b.top, b.width(), b.height());
            pixels = crop.isMutable() ? crop : crop.copy(Bitmap.Config.ARGB_8888, true);
            if (pixels == null) throw new IllegalStateException("无法读取像素");
            after.scene = after.withFrame(AndroidFrames.encode(pixels, b, after.masks, capturedNanos));
            if (!after.current()) throw new IllegalStateException("界面已变化");
            if (scope != null) reportSelection(after);
            return after;
        } finally {
            if (pixels != null && pixels != crop) pixels.recycle();
            if (crop != null && crop != screen) crop.recycle();
            screen.recycle();
        }
    }

    @Override public synchronized Scene observe() throws Exception {
        return capture().scene;
    }

    private static int normalize(int offset, int size) {
        return Math.round(999f * offset / Math.max(1, size - 1));
    }

    private void reportSelection(ScreenService.Snapshot s) {
        StringBuilder positions = new StringBuilder();
        Rect b = s.bounds;
        for (Rect r : s.selection) {
            if (r.isEmpty() || !s.allowsPoint(r.centerX(), r.centerY())) continue;
            int x = normalize(r.centerX() - b.left, b.width()), y = normalize(r.centerY() - b.top, b.height());
            if (scope.contains(x, y)) positions.append(' ').append(x).append(',').append(y);
        }
        String next = positions.toString();
        if (!next.equals(lastSelection)) {
            lastSelection = next;
            evidence.accept("scope.selected" + next);
        }
    }

    private boolean rejectScope() {
        evidence.accept("scope.reject");
        return false;
    }

    @Override public synchronized boolean perform(Scene expected, Action action, BooleanSupplier valid)
            throws Exception {
        if (closed || expected == null || action == null || !action.executable()
                || !valid.getAsBoolean()) {
            return false;
        }
        boolean xy = "tap_xy".equals(action.op);
        if (scope != null && !(xy ? scope.contains(action.x, action.y) : "tap".equals(action.op))) {
            return rejectScope();
        }
        if ("home".equals(action.op) || "back".equals(action.op)) return false;
        ScreenService.Snapshot fresh = capture();
        if (!fresh.scene.sameSurface(expected) || !fresh.scene.text.equals(expected.text)) return false;
        checkDisplay();
        Rect b = fresh.bounds;
        int x, y;
        AccessibilityNodeInfo node = null;
        if (xy) {
            if (expected.jpeg == null || !Arrays.equals(expected.jpeg, fresh.scene.jpeg)) return false;
            x = b.left + Math.round(action.x * (b.width() - 1) / 999f);
            y = b.top + Math.round(action.y * (b.height() - 1) / 999f);
        } else {
            node = ScreenService.targetNode(fresh, action);
            if (node == null) return false;
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (scope != null && r.isEmpty()) return rejectScope();
            x = r.centerX();
            y = r.centerY();
        }
        int nx = normalize(x - b.left, b.width()), ny = normalize(y - b.top, b.height());
        if (scope != null && !scope.contains(nx, ny)) return rejectScope();
        if ((xy || scope != null) && (!fresh.allowsPoint(x, y)
                || !ScreenService.exposed(api.getWindows(), fresh.window, x, y))) return false;
        boolean sent;
        if (xy) sent = tap(x, y, fresh, valid);
        else {
            int code = fresh.targets.get(action.target - 1).code(action.op);
            sent = fresh.current() && valid.getAsBoolean() && node.performAction(code);
        }
        if (sent && scope != null) evidence.accept("scope.dispatch " + nx + "," + ny);
        return sent;
    }

    private boolean tap(int x, int y, ScreenService.Snapshot fresh, BooleanSupplier valid) {
        long time = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, x, y, 0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            if (!fresh.current() || !valid.getAsBoolean() || !api.injectInputEvent(down, true)) return false;
            // DOWN commits the tap. Always release the same pointer even if the task is cancelled.
            MotionEvent up = MotionEvent.obtain(time, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP,
                    x, y, 0);
            up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try { return api.injectInputEvent(up, true); }
            finally { up.recycle(); }
        } finally { down.recycle(); }
    }

    @Override public synchronized void close() throws Exception {
        if (closed) return;
        closed = true;
        try { disconnect.invoke(api); }
        finally { callback.quitSafely(); }
    }
}
