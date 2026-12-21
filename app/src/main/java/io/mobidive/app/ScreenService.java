package io.mobidive.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.Build;
import android.os.PowerManager;
import android.text.InputType;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** A session samples the foreground app. Event callbacks only invalidate pending frames. */
public final class ScreenService extends AccessibilityService {
    private static final Pattern PRIVATE_WINDOW = Pattern.compile(
            "permissioncontroller|permissionmanager|packageinstaller|securitycenter|securitycore"
            + "|credentialmanager|credentialselector|keyguard|biometric|intentresolver"
            + "|(?:^|\\.)(?:settings|systemui|permission|permissions|installer|permcenter)(?:\\.|$)",
            Pattern.CASE_INSENSITIVE);
    private static final AtomicLong windowEpoch = new AtomicLong();
    private static volatile ScreenService live;
    private final AtomicLong contentRevision = new AtomicLong();
    // Serialize the sampler and dispatch rechecks. Main-thread callbacks never wait for them.
    private final Object reads = new Object();
    private final AndroidFrames frames = new AndroidFrames();
    private volatile int observedWindow = -1;

    public static ScreenService current() { return live; }

    @Override protected void onServiceConnected() {
        windowEpoch.incrementAndGet();
        live = this;
    }

    @Override public boolean onUnbind(Intent intent) {
        disconnect();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        disconnect();
        super.onDestroy();
    }

    private void disconnect() {
        if (live == this) live = null;
        windowEpoch.incrementAndGet();
    }

    @Override public void onInterrupt() { windowEpoch.incrementAndGet(); }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        // No background collection. Events only invalidate pending observations.
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            windowEpoch.incrementAndGet();
        } else if (event.getWindowId() == observedWindow) {
            contentRevision.incrementAndGet();
        }
    }

    /** Only a live session has a sampler. No framework node references escape to the planner. */
    Surface session(boolean vision, BooleanSupplier active) {
        boolean pixels = vision && Build.VERSION.SDK_INT >= 34;
        return new Surface() {
            @Override public Scene observe() throws Exception {
                synchronized (reads) { return capture(pixels, active).scene; }
            }

            @Override public boolean perform(Scene expected, Action action, BooleanSupplier valid)
                    throws Exception {
                if (expected == null || action == null || !action.executable()) return false;
                synchronized (reads) {
                    if (!active.getAsBoolean() || !valid.getAsBoolean()) return false;
                    Snapshot fresh;
                    try {
                        fresh = capture(pixels, active);
                    } catch (IllegalStateException changed) {
                        // A transition during verification discards this action. The sampler
                        // must provide a new eligible window before any subsequent plan.
                        return false;
                    }
                    return commit(fresh, expected, action, valid);
                }
            }
        };
    }

    /** True means Android accepted a request. Task success requires another observation. */
    private boolean commit(Snapshot fresh, Scene expected, Action action, BooleanSupplier valid) {
        if (!fresh.scene.sameSurface(expected)
                || !fresh.scene.text.equals(expected.text)) return false;

        if ("tap_xy".equals(action.op)) {
            if (expected.jpeg == null || expected.jpeg.length == 0
                    || !Arrays.equals(expected.jpeg, fresh.scene.jpeg) || !action.validPoint()) return false;
            Rect bounds = fresh.bounds;
            int x = bounds.left + Math.round(action.x * (bounds.width() - 1) / 999f);
            int y = bounds.top + Math.round(action.y * (bounds.height() - 1) / 999f);
            if (!fresh.allowsPoint(x, y) || !exposed(getWindows(), fresh.window, x, y)) return false;
            Path path = new Path();
            path.moveTo(x, y);
            GestureDescription tap = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, 60)).build();
            return unlocked() && fresh.current() && valid.getAsBoolean()
                    && dispatchGesture(tap, null, null);
        }
        if ("home".equals(action.op) || "back".equals(action.op)) {
            int code = "home".equals(action.op) ? GLOBAL_ACTION_HOME : GLOBAL_ACTION_BACK;
            return unlocked() && fresh.current() && valid.getAsBoolean() && performGlobalAction(code);
        }
        AccessibilityNodeInfo node = targetNode(fresh, action);
        if (node == null) return false;
        int code = fresh.targets.get(action.target - 1).code(action.op);
        // No model calls or tree traversal between the cancellation check and dispatch.
        return unlocked() && fresh.current() && valid.getAsBoolean() && node.performAction(code);
    }

    static AccessibilityNodeInfo targetNode(Snapshot fresh, Action action) {
        if (!action.executable() || action.target < 1 || action.target > fresh.targets.size()) return null;
        Target selected = fresh.targets.get(action.target - 1);
        AccessibilityNodeInfo node = selected.node;
        // The app may have recycled a row while the rest of the tree was read.
        if (!node.refresh() || !node.isVisibleToUser() || !node.isEnabled()
                || protectedNode(node) || !fresh.matches(node)) return null;
        Target updated = new Target(node);
        if (!updated.identity.equals(selected.identity) || !updated.label.equals(selected.label)
                || updated.code(action.op) == 0 || !fresh.current()) return null;
        return node;
    }

    /** Android lists interactive windows from front to back. Never tap through an overlay. */
    static boolean exposed(List<AccessibilityWindowInfo> windows, int window, int x, int y) {
        Region region = new Region();
        for (AccessibilityWindowInfo w : windows) {
            if (w.getDisplayId() != Display.DEFAULT_DISPLAY) continue;
            w.getRegionInScreen(region);
            if (region.contains(x, y)) {
                return w.getId() == window && w.isActive() && w.isFocused()
                        && w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION;
            }
        }
        return false;
    }

    private boolean unlocked() {
        PowerManager power = getSystemService(PowerManager.class);
        KeyguardManager lock = getSystemService(KeyguardManager.class);
        return this == live && power != null && power.isInteractive()
                && lock != null && !lock.isKeyguardLocked() && !lock.isDeviceLocked();
    }

    private Snapshot capture(boolean pixels, BooleanSupplier active) throws Exception {
        if (pixels) frames.awaitSlot();
        long epoch = windowEpoch.get(), revision = contentRevision.get();
        BooleanSupplier current = () -> epoch == windowEpoch.get() && revision == contentRevision.get()
                && active.getAsBoolean() && !Thread.currentThread().isInterrupted();
        Snapshot before = read(epoch, current);
        if (!pixels) return before;
        AndroidFrames.Frame frame = frames.capture(this, before.window, before.bounds, before.masks);
        // Re-read with a cold framework cache. A late event alone is not sufficient
        // protection against associating a new frame with stale labels or redactions.
        Snapshot after = read(epoch, current);
        if (!before.scene.sameSurface(after.scene) || !before.scene.text.equals(after.scene.text)) {
            throw new IllegalStateException("截图期间窗口已变化");
        }
        after.scene = after.withFrame(frame);
        return after;
    }

    private Snapshot read(long epoch, BooleanSupplier current) throws Exception {
        if (!current.getAsBoolean() || !unlocked() || !clearCache()) {
            throw new IllegalStateException("屏幕未解锁或服务未就绪");
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        observedWindow = root == null ? -1 : root.getWindowId();
        Snapshot snapshot = readTree(root, getPackageName(), epoch, current);
        if (!unlocked() || !snapshot.current()) throw new IllegalStateException("界面已变化");
        return snapshot;
    }

    static Snapshot readTree(AccessibilityNodeInfo root, String appId, long epoch,
                             BooleanSupplier current) throws Exception {
        AccessibilityWindowInfo w = root == null ? null : root.getWindow();
        if (w == null || w.getDisplayId() != Display.DEFAULT_DISPLAY || !w.isActive()
                || !w.isFocused() || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION
                || w.isInPictureInPictureMode() || root.getPackageName() == null
                || root.getWindowId() != w.getId()) {
            throw new IllegalStateException("请切换至前台应用");
        }
        String pkg = root.getPackageName().toString();
        if (pkg.isEmpty() || pkg.equals(appId) || pkg.equals("android")
                || PRIVATE_WINDOW.matcher(pkg).find()) {
            throw new IllegalStateException("当前窗口不允许自动操作");
        }
        Snapshot snapshot = new Snapshot(pkg, w, epoch, current);
        snapshot.visit(root, 0, null);
        snapshot.finish();
        if (!snapshot.current()) throw new IllegalStateException("界面已变化");
        return snapshot;
    }

    private static boolean protectedNode(AccessibilityNodeInfo node) {
        if (node.isPassword() || node.isTextEntryKey()
                || (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive())) return true;
        int input = node.getInputType();
        int variation = input & InputType.TYPE_MASK_VARIATION;
        switch (input & InputType.TYPE_MASK_CLASS) {
            case InputType.TYPE_CLASS_TEXT:
                return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                        || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
            case InputType.TYPE_CLASS_NUMBER:
                return variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
            default: return false;
        }
    }

    private static String shortText(CharSequence text) {
        if (text == null) return "";
        return text.subSequence(0, Math.min(96, text.length())).toString()
                .replaceAll("[\\p{Cntrl}\\p{Cf}\\p{Zl}\\p{Zp}]+", " ").trim();
    }

    static final class Target {
        final AccessibilityNodeInfo node;
        final int tap, type, up, down;
        final String identity, label, status;
        String childText = "";

        Target(AccessibilityNodeInfo n) {
            node = n;
            List<AccessibilityAction> actions = n.getActionList();
            tap = supported(actions, AccessibilityAction.ACTION_CLICK);
            type = n.isEditable() ? supported(actions, AccessibilityAction.ACTION_SET_TEXT) : 0;
            up = supported(actions, AccessibilityAction.ACTION_SCROLL_UP,
                    AccessibilityAction.ACTION_SCROLL_BACKWARD);
            down = supported(actions, AccessibilityAction.ACTION_SCROLL_DOWN,
                    AccessibilityAction.ACTION_SCROLL_FORWARD);
            status = (n.isSelected() ? " selected" : "") + (n.isFocused() ? " focused" : "")
                    + (n.isCheckable() ? n.isChecked() ? " checked" : " unchecked" : "");
            Rect bounds = new Rect();
            n.getBoundsInScreen(bounds);
            boolean editor = editor(n);
            // Do not include existing editor values in the model's context.
            String name = shortText(editor ? n.getHintText() : n.getText());
            if (name.isEmpty() && !editor) name = shortText(n.getContentDescription());
            label = name;
            identity = n.getClassName() + "/" + n.getViewIdResourceName() + "/" + n.getUniqueId()
                    + "/" + n.hashCode() + "/" + bounds.toShortString() + "/" + n.isEnabled()
                    + "/" + tap + "/" + type + "/" + up + "/" + down + status;
        }

        private static int supported(List<AccessibilityAction> list, AccessibilityAction... choices) {
            for (AccessibilityAction a : choices) if (list.contains(a)) return a.getId();
            return 0;
        }

        boolean actionable() { return node.isEnabled() && (tap | type | up | down) != 0; }

        int code(String operation) {
            switch (operation) {
                case "tap": return tap;
                case "scroll_up": return up;
                case "scroll_down": return down;
                default: return 0;
            }
        }

        String describe(int id) {
            String name = label.isEmpty() ? childText : label;
            if (name.isEmpty()) {
                String resource = node.getViewIdResourceName();
                name = resource == null ? String.valueOf(node.getClassName())
                        : resource.substring(resource.lastIndexOf('/') + 1);
            }
            return "#" + id + (tap != 0 ? " tap" : "") + (type != 0 ? " type" : "")
                    + (up != 0 ? " scroll_up" : "") + (down != 0 ? " scroll_down" : "")
                    + status + " " + JSONObject.quote(shortText(name)) + "\n";
        }
    }

    private static boolean editor(AccessibilityNodeInfo node) {
        return node.isEditable() || node.getInputType() != 0
                || String.valueOf(node.getClassName()).endsWith("EditText");
    }

    /** Only this ephemeral object owns live node handles. */
    static final class Snapshot {
        final String pkg;
        final int window;
        final Rect bounds = new Rect();
        final List<Rect> masks = new ArrayList<>();
        final List<Rect> selection = new ArrayList<>();
        final BooleanSupplier valid;
        final MessageDigest digest;
        final List<Target> targets = new ArrayList<>();
        final StringBuilder visibleText = new StringBuilder();
        int remaining = 512;
        Scene scene;

        Snapshot(String pkg, AccessibilityWindowInfo w, long epoch, BooleanSupplier valid)
                throws Exception {
            this.pkg = pkg;
            this.window = w.getId();
            this.valid = valid;
            w.getBoundsInScreen(bounds);
            if (bounds.isEmpty()) throw new IllegalStateException("无法读取窗口区域");
            digest = MessageDigest.getInstance("SHA-256");
            include(pkg + "/" + window + "/" + epoch + "/" + bounds.toShortString());
        }

        boolean current() { return valid.getAsBoolean(); }

        Scene withFrame(AndroidFrames.Frame frame) {
            // Canvas-only UIs can change completely without a single node event.
            String signature = scene.signature;
            if (targets.isEmpty()) {
                signature += "/" + Base64.getEncoder().encodeToString(digest.digest(frame.jpeg));
            }
            return new Scene(scene.window, scene.text, signature, frame.jpeg,
                    frame.width, frame.height, frame.capturedNanos);
        }

        boolean allowsPoint(int x, int y) {
            if (!bounds.contains(x, y)) return false;
            for (Rect mask : masks) if (mask.contains(x, y)) return false;
            return true;
        }

        private void mask(AccessibilityNodeInfo node) {
            Rect rect = new Rect();
            node.getBoundsInScreen(rect);
            if (rect.isEmpty()) throw new IllegalStateException("无法确定遮挡区域");
            rect.inset(-4, -4);
            masks.add(rect);
            include("mask/" + rect.toShortString());
        }

        boolean matches(AccessibilityNodeInfo n) {
            return n.getWindowId() == window && n.getPackageName() != null
                    && pkg.contentEquals(n.getPackageName());
        }

        private void include(String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            digest.update((byte)(bytes.length >>> 24));
            digest.update((byte)(bytes.length >>> 16));
            digest.update((byte)(bytes.length >>> 8));
            digest.update((byte)bytes.length);
            digest.update(bytes);
        }

        void visit(AccessibilityNodeInfo node, int depth, Target owner) {
            if (--remaining < 0 || depth > 40 || !current()) {
                throw new IllegalStateException("界面正在变化或控件过多");
            }
            if (node == null) throw new IllegalStateException("控件已变化");
            if (node.isVisibleToUser()) {
                if (protectedNode(node)) {
                    throw new IllegalStateException("已跳过受保护的界面");
                }
                // A launcher may embed remote widgets. Do not expose or control them.
                if (!matches(node)) {
                    mask(node);
                    return;
                }
                if (editor(node)) mask(node);
                if (node.isSelected() || (node.isCheckable() && node.isChecked())) {
                    Rect rect = new Rect();
                    node.getBoundsInScreen(rect);
                    if (!rect.isEmpty()) selection.add(rect);
                }
                Target item = new Target(node);
                include(depth + "/" + item.identity);
                include(item.label);
                if (item.actionable()) {
                    targets.add(item);
                    owner = item.tap != 0 ? item : null;
                } else if (!item.label.isEmpty()) {
                    if (owner != null && owner.label.isEmpty() && owner.childText.length() < 96) {
                        owner.childText += (owner.childText.isEmpty() ? "" : " ") + item.label;
                    } else if (visibleText.length() < 1280) {
                        visibleText.append("- ").append(JSONObject.quote(item.label)).append('\n');
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) visit(node.getChild(i), depth + 1, owner);
        }

        void finish() {
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < targets.size(); i++) {
                String line = targets.get(i).describe(i + 1);
                if (text.length() + line.length() > 3800) {
                    targets.subList(i, targets.size()).clear();
                    break;
                }
                text.append(line);
            }
            text.append(visibleText);
            scene = new Scene(pkg + "/" + window, text.toString(),
                    Base64.getEncoder().encodeToString(digest.digest()));
        }
    }
}
