package io.mobidive.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/** Session control surface. Credentials live only in memory, never in saved instance state. */
public final class MainActivity extends Activity {
    private static final int BG = 0xfff1f5f6, NAVY = 0xff102f42, PAPER = 0xffffffff;
    private static final int TEAL = 0xff006b60, MINT = 0xff6be8d0, FAINT = 0xffdff4ed;
    private static final int MUTED = 0xff536977, RED = 0xffa23629, BLUSH = 0xffffe2dd;
    private static final int FULL = -1, WRAP = -2, PERMISSIONS = 41;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 500);
        }
    };
    private ChatBackend.Endpoint audio, decision;
    private TextView state, headline, hint, backends, privacy, log;
    private Button primary, demo, access, media, configure, written, spoken, replace;
    private LinearLayout inputModes;
    private EditText goal;
    private Switch execute, vision;
    private boolean textMode = true, preparing;
    private long awaitingStart;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ChatBackend.Endpoint[] restored = (ChatBackend.Endpoint[]) getLastNonConfigurationInstance();
        if (saved != null) textMode = saved.getBoolean("textMode", true);
        audio = restored == null ? local(48780, "audio") : restored[0];
        decision = restored == null ? local(48778, "intent") : restored[1];
        ChatBackend.Endpoint[] lab = LabEndpoints.local(this);
        if (restored == null && lab != null) {
            audio = lab[0];
            decision = lab[1];
        }
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().setBackgroundDrawable(surface(BG, 0));
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        FrameLayout frame = new FrameLayout(this);
        scroll.addView(frame);
        LinearLayout page = column(18);
        page.setFocusableInTouchMode(true);
        int width = getResources().getConfiguration().screenWidthDp > 580 ? px(580) : FULL;
        frame.addView(page, new FrameLayout.LayoutParams(width, WRAP, Gravity.CENTER_HORIZONTAL));

        LinearLayout header = row();
        ImageView mark = new ImageView(this);
        mark.setImageResource(getApplicationInfo().icon);
        header.addView(mark, new LinearLayout.LayoutParams(px(40), px(40)));
        cell(header, text(getString(R.string.app_name), 25, NAVY, true), 1, 9);
        state = text("", 13, TEAL, true);
        state.setPadding(px(12), px(6), px(12), px(6));
        cell(header, state, 0, 4);
        add(page, header, 0);

        LinearLayout hero = column(19);
        hero.setBackground(surface(NAVY, 23));
        add(page, hero, 18);
        inputModes = row();
        inputModes.setBackground(surface(0xff23475a, 16));
        inputModes.setPadding(px(4), px(4), px(4), px(4));
        written = button("静音文字", NAVY, MINT, v -> selectInput(true));
        spoken = button("语音", PAPER, 0, v -> selectInput(false));
        cell(inputModes, written, 1, 0);
        cell(inputModes, spoken, 1, 4);
        add(hero, inputModes, 0);
        headline = text("", 23, PAPER, true);
        headline.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(hero, headline, 12);
        hint = text("", 14, 0xffc6dbe4, false);
        add(hero, hint, 5);
        goal = new EditText(this);
        goal.setSaveEnabled(false);
        goal.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        goal.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        goal.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        goal.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        goal.setMaxLines(3);
        goal.setHorizontallyScrolling(false);
        goal.setMinHeight(px(52));
        goal.setBackground(surface(PAPER, 13));
        goal.setTextSize(16);
        goal.setTextColor(NAVY);
        goal.setHintTextColor(MUTED);
        goal.setPadding(px(14), px(11), px(14), px(11));
        goal.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEND) return false;
            if (DiveService.textMode()) replaceGoal();
            else if (!DiveService.running() && awaitingStart == 0 && textMode) prepare();
            return true;
        });
        add(hero, goal, 13);
        replace = button("替换目标", NAVY, MINT, v -> replaceGoal());
        add(hero, replace, 10);
        primary = button("", NAVY, MINT, v -> {
            if (DiveService.running() || awaitingStart != 0) {
                awaitingStart = 0;
                DiveService.stop(this);
            } else {
                prepare();
            }
            refresh();
        });
        add(hero, primary, 10);
        execute = new Switch(this);
        execute.setText("允许执行低风险操作");
        execute.setTextColor(PAPER);
        execute.setTextSize(15);
        execute.setMinHeight(px(48));
        execute.setThumbTintList(ColorStateList.valueOf(PAPER));
        execute.setTrackTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}}, new int[]{0xff1aab93, 0xff557383}));
        execute.setSaveEnabled(false);
        execute.setOnCheckedChangeListener((v, checked) -> refresh());
        add(hero, execute, 5);

        LinearLayout setup = card(page, "会话设置");
        vision = new Switch(this);
        vision.setText(Build.VERSION.SDK_INT >= 34 ? "持续观察窗口截图与控件" : "持续读取控件 · 截图需 Android 14");
        vision.setChecked(Build.VERSION.SDK_INT >= 34 && !decision.remote());
        vision.setTextSize(15);
        vision.setTextColor(NAVY);
        vision.setMinHeight(px(48));
        vision.setSaveEnabled(false);
        add(setup, vision, 4);
        access = button("", TEAL, FAINT, v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        media = button("", TEAL, FAINT, v -> requestMedia(false));
        add(setup, access, 10);
        add(setup, media, 7);
        LinearLayout connection = row();
        backends = text("", 14, NAVY, true);
        cell(connection, backends, 1, 0);
        configure = button("配置模型", TEAL, PAPER, v -> configure());
        cell(connection, configure, 0, 9);
        add(setup, connection, 6);
        privacy = text("", 13, MUTED, false);
        add(setup, privacy, 2);

        LinearLayout diagnostics = card(page, "会话记录");
        log = text("", 13, MUTED, false);
        log.setTypeface(Typeface.MONOSPACE);
        add(diagnostics, log, 10);
        demo = button("运行离线模拟", TEAL, FAINT, v -> {
            DiveService.demo();
            refresh();
        });
        add(diagnostics, demo, 12);
        add(diagnostics, text("模拟输入与动作，不录音、不调用模型、不操作手机。", 13, MUTED, false), 8);
        setContentView(scroll);
        page.requestFocus();
        refresh();
    }

    private ChatBackend.Endpoint local(int port, String model) {
        return new ChatBackend.Endpoint("http://127.0.0.1:" + port + "/v1/chat/completions", model, "");
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return new ChatBackend.Endpoint[]{audio, decision};
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("textMode", textMode);
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(poll);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(poll);
        super.onPause();
    }

    private void selectInput(boolean text) {
        if (DiveService.running() || awaitingStart != 0 || textMode == text) return;
        dismissKeyboard();
        textMode = text;
        refresh();
    }

    private void dismissKeyboard() {
        goal.clearFocus();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(goal.getWindowToken(), 0);
    }

    private String readGoal() {
        String value = goal.getText().toString().trim();
        if (!value.isEmpty() && value.length() <= 2048) return value;
        goal.requestFocus();
        goal.setError(value.isEmpty() ? "请输入操作目标" : "目标请控制在 2048 个字符以内");
        return null;
    }

    private void replaceGoal() {
        String value = readGoal();
        if (value == null) return;
        if (DiveService.submitText(value)) {
            goal.getText().clear();
            dismissKeyboard();
            moveTaskToBack(true);
        } else {
            toast("未能替换目标，请检查文字会话是否仍在运行");
        }
        refresh();
    }

    private void refresh() {
        boolean running = DiveService.running();
        if (awaitingStart != 0 && running) {
            awaitingStart = 0;
            moveTaskToBack(true);
        } else if (SystemClock.elapsedRealtime() >= awaitingStart) {
            awaitingStart = 0;
        }
        boolean busy = running || awaitingStart != 0;
        boolean live = execute.isChecked();
        boolean canRead = ScreenService.current() != null;
        String mode = DiveService.mode();
        boolean simulation = running && "demo".equals(mode);
        boolean acting = running && "live".equals(mode);
        if (running && !simulation) textMode = DiveService.textMode();
        boolean ready = mediaReady();
        boolean editing = running && !simulation && textMode;
        inputModes.setVisibility(busy ? View.GONE : View.VISIBLE);
        if (written.isSelected() != textMode || spoken.isSelected() == textMode) {
            written.setSelected(textMode);
            spoken.setSelected(!textMode);
            written.setTextColor(textMode ? NAVY : PAPER);
            spoken.setTextColor(textMode ? PAPER : NAVY);
            paint(written, textMode ? MINT : 0);
            paint(spoken, textMode ? 0 : MINT);
        }
        goal.setVisibility(textMode && (!busy || editing) ? View.VISIBLE : View.GONE);
        String placeholder = editing ? "输入完整的新目标" : "输入要完成的操作";
        if (!placeholder.equals(goal.getHint())) goal.setHint(placeholder);
        replace.setVisibility(editing ? View.VISIBLE : View.GONE);
        String tag = simulation ? "离线模拟" : acting ? "执行中" : running ? "预览中"
                : busy ? "启动中" : canRead && ready ? "已授权" : "待授权";
        if (!tag.contentEquals(state.getText())) {
            state.setText(tag);
            state.setTextColor(busy ? TEAL : MUTED);
            state.setBackground(surface(busy ? FAINT : 0xffe3eaee, 18));
        }
        update(headline, simulation ? "正在模拟语音操作"
                : editing ? (acting ? "文字操作中" : "文字预览中")
                : acting ? "语音操作中" : running ? "语音预览中" : busy ? "正在启动会话"
                : textMode ? (live ? "输入操作目标" : "预览下一步")
                : live ? "持续听取，自动操作" : "先预览模型的决定");
        update(hint, simulation ? "本次只使用模拟数据。请查看下方会话记录。"
                : editing ? "在这里或通过通知回复替换目标。新目标会取代待执行的操作，已完成的操作会保留。"
                : busy && textMode ? "即将返回上一应用。可从通知栏替换目标或停止。"
                : busy ? "切换到目标应用后再说话。可随时从通知栏停止，请避开敏感页面。"
                : textMode ? "先从目标应用切到这里。开始后自动退到后台，"
                        + (live ? "模型将持续操作界面。" : "只生成建议，不执行。")
                : live ? "切换到目标应用后说出目标。中途可改口，已执行的操作会保留。"
                : "开始后打开目标应用并说话。预览期间持续听音和观察界面，只生成动作建议。");
        execute.setVisibility(busy ? View.GONE : View.VISIBLE);
        vision.setEnabled(!busy && Build.VERSION.SDK_INT >= 34);
        String title = simulation ? "停止模拟" : busy ? "停止会话"
                : "开始" + (textMode ? "文字" : "语音") + (live ? "操作" : "预览");
        if (!title.contentEquals(primary.getText())) {
            primary.setText(title);
            primary.setTextColor(busy ? RED : NAVY);
            paint(primary, busy ? BLUSH : MINT);
        }
        update(access, canRead ? "无障碍已开启   ·   管理"
                : getString(R.string.enable_accessibility, getString(R.string.app_name)));
        String permissions = textMode ? "通知" : "麦克风与通知";
        update(media, ready ? permissions + "已开启   ·   管理" : "授权" + permissions);
        boolean loaded = !decision.remote() && !decision.apiKey.isEmpty()
                && (textMode || !audio.remote() && !audio.apiKey.isEmpty());
        update(backends, (textMode ? "" : "语音 " + (audio.remote() ? "远端" : "本机") + "  /  ")
                + "决策 " + (decision.remote() ? "远端" : "本机") + (loaded ? "\n本机密钥已载入" : ""));
        update(privacy, (textMode ? "静音文字不录音、不播报。文字目标" : "录音片段")
                + "和界面信息会交给所选模型。关闭截图后只读取控件，请避开敏感页面。");
        String lines = DiveService.logs();
        String status = DiveService.status();
        String sampling = DiveService.sampling();
        update(log, (status == null || status.isEmpty() ? "等待开始" : status)
                + (sampling.isEmpty() ? "" : "\n" + sampling)
                + (lines == null || lines.isEmpty() ? "" : "\n" + lines));
        for (View control : new View[]{execute, configure, media, access, demo}) {
            if (control.isEnabled() == busy) {
                control.setEnabled(!busy);
                control.setAlpha(busy ? .48f : 1f);
            }
        }
    }

    private void prepare() {
        String initial = textMode ? readGoal() : null;
        if (textMode && initial == null) return;
        dismissKeyboard();
        if (!mediaReady()) { requestMedia(true); return; }
        if (ScreenService.current() == null) {
            new AlertDialog.Builder(this).setTitle("开启无障碍服务")
                    .setMessage(getString(R.string.accessibility_prompt, getString(R.string.app_name)))
                    .setNegativeButton("取消", null)
                    .setPositiveButton("打开设置", (d, i) -> access.performClick()).show();
            return;
        }
        boolean live = execute.isChecked();
        boolean images = vision.isChecked();
        StringBuilder note = new StringBuilder(textMode
                ? "静音文字会话最长 150 秒，不使用麦克风，不播报。可通过通知回复替换目标。\n\n"
                : "语音会话期间持续使用麦克风，录音片段和当前任务会交给语音模型。\n\n");
        if (!textMode && audio.remote()) {
            note.append("录音片段和当前任务将发送至 ").append(audio.url).append("\n\n");
        }
        note.append(images ? "会话持续截取前台应用窗口并读取控件。" : "会话持续读取前台控件，不截图。")
                .append("决策模型将收到文字目标、操作历史、控件文字")
                .append(images ? "和最新截图。\n\n" : "。\n\n");
        if (decision.remote()) note.append("这些信息将发送至 ").append(decision.url).append("\n\n");
        note.append(live ? "模型可连续操作其他应用，可能误触。此前的动作不会撤销。"
                : "仅预览模型建议，不执行动作。");
        note.append("可以从通知栏停止会话。");
        new AlertDialog.Builder(this).setTitle(live ? "允许本次自动操作？" : "开始本次预览？")
                .setMessage(note).setNegativeButton("取消", null)
                .setPositiveButton(live ? "允许并开始" : "允许并预览", (d, i) -> begin(live, initial)).show();
    }

    private void begin(boolean live, String initial) {
        if (DiveService.running() || !mediaReady() || ScreenService.current() == null) return;
        try {
            awaitingStart = SystemClock.elapsedRealtime() + 5000;
            DiveService.start(this, audio, decision, live, vision.isChecked(), initial);
            goal.getText().clear();
            execute.setChecked(false); // Consent covers one session.
            refresh();
        } catch (RuntimeException ex) {
            awaitingStart = 0;
            toast(textMode ? "启动失败，请检查通知和无障碍权限" : "启动失败，请检查麦克风、通知和无障碍权限");
        }
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }
    private boolean mediaReady() {
        return (textMode || granted(Manifest.permission.RECORD_AUDIO))
                && granted(Manifest.permission.POST_NOTIFICATIONS)
                && getSystemService(NotificationManager.class).areNotificationsEnabled();
    }
    private void requestMedia(boolean resumePrepare) {
        if ((textMode || granted(Manifest.permission.RECORD_AUDIO)) && granted(Manifest.permission.POST_NOTIFICATIONS)) {
            appSettings();
            return;
        }
        preparing = resumePrepare;
        requestPermissions(textMode ? new String[]{Manifest.permission.POST_NOTIFICATIONS}
                : new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}, PERMISSIONS);
    }
    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        super.onRequestPermissionsResult(request, names, results);
        if (request != PERMISSIONS) return;
        boolean resume = preparing;
        preparing = false;
        if (!mediaReady()) {
            new AlertDialog.Builder(this).setTitle(textMode ? "需要通知权限" : "需要麦克风与通知")
                    .setMessage(textMode ? "通过通知可以替换文字目标或停止后台会话。也可直接运行离线模拟。"
                            : "麦克风用于听取指令，通知栏提供后台停止入口。也可直接运行离线模拟。")
                    .setNegativeButton("稍后", null)
                    .setPositiveButton("应用设置", (d, i) -> appSettings()).show();
        } else if (resume && !DiveService.running()) {
            prepare();
        }
    }
    private void appSettings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
    }

    private void configure() {
        LinearLayout body = column(21);
        add(body, text("填写兼容 Chat Completions 的服务地址。可用本机 127.0.0.1 或远端 HTTPS。需先启动模型服务。", 14, MUTED, false), 0);
        EndpointFields speech = textMode ? null : new EndpointFields(body, "语音模型", audio);
        EndpointFields plan = new EndpointFields(body, "决策模型", decision);
        add(body, text("手动填写的密钥只留在内存中。更改地址会清空对应密钥。实验版还可读取应用私有目录中的本机配置。", 13, MUTED, false), 12);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("配置模型").setView(scroll)
                .setNegativeButton("取消", null).setPositiveButton("应用", null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                ChatBackend.Endpoint a = speech == null ? audio : speech.read(), b = plan.read();
                audio = a;
                if (!decision.url.equals(b.url) && b.remote()) vision.setChecked(false);
                decision = b;
                dialog.dismiss();
                refresh();
            } catch (IllegalArgumentException bad) {
                toast("请检查模型名称和地址，远端仅支持 HTTPS");
            }
        });
    }

    private final class EndpointFields {
        final EditText url, model, key;
        EndpointFields(LinearLayout parent, String title, ChatBackend.Endpoint e) {
            add(parent, text(title, 17, NAVY, true), 19);
            url = field(parent, "服务地址", e.url, false);
            model = field(parent, "模型 ID", e.model, false);
            key = field(parent, "API 密钥（可选）", e.apiKey, true);
            url.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) { key.getText().clear(); }
            });
        }
        ChatBackend.Endpoint read() {
            return new ChatBackend.Endpoint(url.getText().toString().trim(),
                    model.getText().toString().trim(), key.getText().toString().trim());
        }
    }

    private EditText field(LinearLayout parent, String name, String value, boolean secret) {
        TextView label = text(name, 13, MUTED, false);
        add(parent, label, 8);
        EditText f = new EditText(this);
        f.setId(View.generateViewId());
        label.setLabelFor(f.getId());
        f.setSingleLine(true);
        f.setTextSize(15);
        f.setTextColor(NAVY);
        f.setMinHeight(px(48));
        f.setSaveEnabled(false);
        f.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        f.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        f.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        f.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_VARIATION_URI));
        f.setText(value);
        add(parent, f, 2);
        return f;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
    private int px(int dp) { return Math.round(dp * getResources().getDisplayMetrics().density); }
    private void update(TextView view, String value) {
        if (!value.contentEquals(view.getText())) view.setText(value);
    }
    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }
    private LinearLayout column(int inset) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int p = px(inset);
        panel.setPadding(p, p, p, p);
        return panel;
    }
    private LinearLayout card(LinearLayout parent, String title) {
        LinearLayout panel = column(16);
        panel.setBackground(surface(PAPER, 20));
        add(panel, text(title, 17, NAVY, true), 0);
        add(parent, panel, 14);
        return panel;
    }
    private void add(LinearLayout parent, View child, int gap) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(FULL, WRAP);
        p.topMargin = px(gap);
        parent.addView(child, p);
    }
    private void cell(LinearLayout parent, View child, int weight, int gap) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(weight > 0 ? 0 : WRAP, WRAP, weight);
        p.setMarginStart(px(gap));
        parent.addView(child, p);
    }
    private GradientDrawable surface(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(px(radius));
        return g;
    }
    private TextView text(String value, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        t.setTextColor(color);
        t.setLineSpacing(px(2), 1);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }
    private void paint(Button button, int color) {
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x25002f32),
                surface(color, 13), null));
    }
    private Button button(String title, int ink, int background, View.OnClickListener action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(title);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(ink);
        button.setTextSize(15);
        button.setMinHeight(px(48));
        button.setPadding(px(11), px(8), px(11), px(8));
        button.setStateListAnimator(null);
        button.setElevation(0);
        button.setBackgroundTintList(null);
        paint(button, background);
        button.setOnClickListener(action);
        return button;
    }
}
