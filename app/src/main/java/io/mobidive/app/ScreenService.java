package io.mobidive.app;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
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
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Inspect a window on demand. Only freshly resolved, numbered nodes may receive actions. */
public final class ScreenService extends AccessibilityService implements Surface {
    private static final Pattern PRIVATE_WINDOW = Pattern.compile(
            "permissioncontroller|permissionmanager|packageinstaller|securitycenter|securitycore"
            + "|credentialmanager|credentialselector|keyguard|biometric|intentresolver"
            + "|(?:^|\\.)(?:settings|systemui|permission|permissions|installer|permcenter)(?:\\.|$)",
            Pattern.CASE_INSENSITIVE);
    private static final AtomicLong windowEpoch = new AtomicLong();
    private static volatile ScreenService live;
    private final AtomicLong contentRevision = new AtomicLong();
    // Only the session's worker uses this lock. Service callbacks never wait for it.
    private final Object reads = new Object();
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

    /** Call from the session worker. No framework node references escape the snapshot. */
    @Override public Scene observe() throws Exception {
        synchronized (reads) { return capture().scene; }
    }

    /** True means Android accepted a request. Task success requires another observation. */
    @Override public boolean perform(Scene expected, Action action, BooleanSupplier valid)
            throws Exception {
        if (expected == null || action == null || !action.executable()) return false;
        synchronized (reads) {
            return commit(expected, action, valid);
        }
    }

    private boolean commit(Scene expected, Action action, BooleanSupplier valid) throws Exception {
        if (!valid.getAsBoolean()) return false;
        Snapshot fresh = capture();
        if (!fresh.scene.sameSurface(expected)
                || !fresh.scene.text.equals(expected.text)) return false;

        boolean global = "home".equals(action.op) || "back".equals(action.op);
        AccessibilityNodeInfo node = null;
        Bundle args = null;
        int code;
        if (global) {
            code = "home".equals(action.op) ? GLOBAL_ACTION_HOME : GLOBAL_ACTION_BACK;
        } else {
            if (action.target < 1 || action.target > fresh.targets.size()) return false;
            Target selected = fresh.targets.get(action.target - 1);
            node = selected.node;
            // The app may have recycled a row while the rest of the tree was read.
            if (!node.refresh() || !node.isVisibleToUser() || !node.isEnabled()
                    || protectedNode(node) || !fresh.matches(node)) return false;
            Target updated = new Target(node);
            if (!updated.identity.equals(selected.identity)
                    || !updated.label.equals(selected.label)) return false;
            switch (action.op) {
                case "tap": code = updated.tap; break;
                case "scroll_up": code = updated.up; break;
                case "scroll_down": code = updated.down; break;
                // The current Action policy blocks type. Keep editor checks here as
                // a second boundary for any future explicit approval flow.
                case "type":
                    code = updated.type;
                    if (action.text == null || action.text.trim().isEmpty()
                            || action.text.length() > 256
                            || action.text.codePoints().anyMatch(Character::isISOControl)) return false;
                    args = new Bundle();
                    args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                            action.text);
                    break;
                default: return false;
            }
            if (code == 0) return false;
        }

        // No model calls or tree traversal between the cancellation check and dispatch.
        if (!unlocked() || !fresh.current() || !valid.getAsBoolean()) return false;
        return global ? performGlobalAction(code) : node.performAction(code, args);
    }

    private boolean unlocked() {
        PowerManager power = getSystemService(PowerManager.class);
        KeyguardManager lock = getSystemService(KeyguardManager.class);
        return this == live && power != null && power.isInteractive()
                && lock != null && !lock.isKeyguardLocked() && !lock.isDeviceLocked();
    }

    private Snapshot capture() throws Exception {
        if (!unlocked() || !clearCache()) throw new IllegalStateException("屏幕未解锁或服务未就绪");
        long epoch = windowEpoch.get(), revision = contentRevision.get();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        AccessibilityWindowInfo w = root == null ? null : root.getWindow();
        if (w == null || w.getDisplayId() != Display.DEFAULT_DISPLAY || !w.isActive()
                || !w.isFocused() || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION
                || w.isInPictureInPictureMode() || root.getPackageName() == null) {
            throw new IllegalStateException("请切换至前台应用");
        }
        String pkg = root.getPackageName().toString();
        if (pkg.isEmpty() || pkg.equals(getPackageName()) || PRIVATE_WINDOW.matcher(pkg).find()) {
            throw new IllegalStateException("当前窗口不允许自动操作");
        }

        observedWindow = w.getId();
        Snapshot snapshot = new Snapshot(pkg, observedWindow, epoch, revision);
        snapshot.visit(root, 0, null);
        snapshot.finish();
        if (!unlocked() || !snapshot.current()) throw new IllegalStateException("界面已变化");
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

    private static final class Target {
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
            boolean editor = n.isEditable() || n.getInputType() != 0
                    || String.valueOf(n.getClassName()).endsWith("EditText");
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

    /** Only this ephemeral object owns live node handles. */
    private final class Snapshot {
        final String pkg;
        final int window;
        final long epoch, revision;
        final MessageDigest digest;
        final List<Target> targets = new ArrayList<>();
        final StringBuilder visibleText = new StringBuilder();
        int remaining = 512;
        Scene scene;

        Snapshot(String pkg, int window, long epoch, long revision) throws Exception {
            this.pkg = pkg;
            this.window = window;
            this.epoch = epoch;
            this.revision = revision;
            digest = MessageDigest.getInstance("SHA-256");
            include(pkg + "/" + window + "/" + epoch);
        }

        boolean current() {
            return epoch == windowEpoch.get() && revision == contentRevision.get();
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
            if (node == null) return;
            if (node.isVisibleToUser()) {
                if (protectedNode(node)) {
                    throw new IllegalStateException("已跳过受保护的界面");
                }
                // A launcher may embed remote widgets. Do not expose or control them.
                if (!matches(node)) return;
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
