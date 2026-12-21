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
    private TextView state, headline, hint, backends, log;
    private Button primary, demo, access, media, configure;
    private Switch execute;
    private long awaitingStart;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ChatBackend.Endpoint[] restored = (ChatBackend.Endpoint[]) getLastNonConfigurationInstance();
        audio = restored == null ? local(48780, "audio") : restored[0];
        decision = restored == null ? local(48778, "intent") : restored[1];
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
        add(hero, text("语音控制   /   Android", 13, MINT, true), 0);
        headline = text("", 23, PAPER, true);
        headline.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(hero, headline, 7);
        hint = text("", 14, 0xffc6dbe4, false);
        add(hero, hint, 5);
        primary = button("", NAVY, MINT, v -> {
            if (DiveService.running() || awaitingStart != 0) {
                awaitingStart = 0;
                DiveService.stop(this);
            } else {
                prepare();
            }
            refresh();
        });
        add(hero, primary, 17);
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
        access = button("", TEAL, FAINT, v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        media = button("", TEAL, FAINT, v -> requestMedia());
        add(setup, access, 10);
        add(setup, media, 7);
        LinearLayout connection = row();
        backends = text("", 14, NAVY, true);
        cell(connection, backends, 1, 0);
        configure = button("配置模型", TEAL, PAPER, v -> configure());
        cell(connection, configure, 0, 9);
        add(setup, connection, 6);
        add(setup, text("语音和控件文本交由所选端点处理。请只在无敏感信息的页面试用。", 13, MUTED, false), 2);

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
    }

    private ChatBackend.Endpoint local(int port, String model) {
        return new ChatBackend.Endpoint("http://127.0.0.1:" + port + "/v1/chat/completions", model, "");
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return new ChatBackend.Endpoint[]{audio, decision};
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(poll);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(poll);
        super.onPause();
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
        boolean ready = mediaReady();
        String mode = DiveService.mode();
        boolean simulation = running && "demo".equals(mode);
        boolean acting = running && "live".equals(mode);
        String tag = simulation ? "离线模拟" : acting ? "执行中" : running ? "预览中"
                : busy ? "启动中" : canRead && ready ? "已授权" : "待授权";
        if (!tag.contentEquals(state.getText())) {
            state.setText(tag);
            state.setTextColor(busy ? TEAL : MUTED);
            state.setBackground(surface(busy ? FAINT : 0xffe3eaee, 18));
        }
        update(headline, simulation ? "正在模拟语音操作" : acting ? "可自动操作界面"
                : running ? "只预览，不执行" : busy ? "正在启动语音会话"
                : live ? "持续听取，自动操作" : "先预览模型的决定");
        update(hint, simulation ? "本次只使用模拟数据。请查看下方会话记录。"
                : busy ? "切换到目标应用后再说话。可随时从通知栏停止，请避开敏感页面。"
                : live ? "切换到目标应用后说出目标。中途可改口，已执行的操作会保留。"
                : "开始后打开目标应用并说话。预览模式会读取控件并生成动作建议，不会点击。");
        execute.setVisibility(busy ? View.GONE : View.VISIBLE);
        String title = simulation ? "停止模拟" : busy ? "停止会话" : live ? "开始语音操作" : "开始语音预览";
        if (!title.contentEquals(primary.getText())) {
            primary.setText(title);
            primary.setTextColor(busy ? RED : NAVY);
            paint(primary, busy ? BLUSH : MINT);
        }
        update(access, canRead ? "无障碍已开启   ·   管理"
                : getString(R.string.enable_accessibility, getString(R.string.app_name)));
        update(media, ready ? "麦克风与通知已开启   ·   管理" : "授权麦克风与通知");
        update(backends, "语音  " + (audio.remote() ? "远端" : "本机")
                + "   /   决策  " + (decision.remote() ? "远端" : "本机"));
        String lines = DiveService.logs();
        String status = DiveService.status();
        update(log, (status == null || status.isEmpty() ? "等待开始" : status)
                + (lines == null || lines.isEmpty() ? "" : "\n" + lines));
        for (View control : new View[]{execute, configure, media, access, demo}) {
            if (control.isEnabled() == busy) {
                control.setEnabled(!busy);
                control.setAlpha(busy ? .48f : 1f);
            }
        }
    }

    private void prepare() {
        if (!mediaReady()) { requestMedia(); return; }
        if (ScreenService.current() == null) {
            new AlertDialog.Builder(this).setTitle("开启无障碍服务")
                    .setMessage(getString(R.string.accessibility_prompt, getString(R.string.app_name)))
                    .setNegativeButton("取消", null)
                    .setPositiveButton("打开设置", (d, i) -> access.performClick()).show();
            return;
        }
        boolean live = execute.isChecked();
        if (!live && !audio.remote() && !decision.remote()) { begin(false); return; }
        StringBuilder note = new StringBuilder();
        if (audio.remote()) note.append("录音片段和当前任务将发送至 ").append(audio.url).append("\n\n");
        if (decision.remote()) note.append("任务、操作历史和前台窗口的控件文本将发送至 ")
                .append(decision.url).append("\n\n");
        note.append(live ? "模型可连续操作其他应用，可能误触。此前的动作不会撤销。"
                : "仅预览模型建议，不执行动作。");
        note.append("可以从通知栏停止会话。");
        new AlertDialog.Builder(this).setTitle(live ? "允许本次自动操作？" : "允许本次远程推理？")
                .setMessage(note).setNegativeButton("取消", null)
                .setPositiveButton(live ? "允许并开始" : "允许并预览", (d, i) -> begin(live)).show();
    }

    private void begin(boolean live) {
        if (DiveService.running() || !mediaReady() || ScreenService.current() == null) return;
        try {
            awaitingStart = SystemClock.elapsedRealtime() + 5000;
            DiveService.start(this, audio, decision, live);
            execute.setChecked(false); // Consent covers one session.
        } catch (RuntimeException ex) {
            awaitingStart = 0;
            toast("启动失败，请检查麦克风、通知和无障碍权限");
        }
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }
    private boolean mediaReady() {
        return granted(Manifest.permission.RECORD_AUDIO) && granted(Manifest.permission.POST_NOTIFICATIONS)
                && getSystemService(NotificationManager.class).areNotificationsEnabled();
    }
    private void requestMedia() {
        if (granted(Manifest.permission.RECORD_AUDIO) && granted(Manifest.permission.POST_NOTIFICATIONS)) {
            appSettings();
            return;
        }
        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS}, PERMISSIONS);
    }
    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        super.onRequestPermissionsResult(request, names, results);
        if (request != PERMISSIONS) return;
        if (!mediaReady()) {
            new AlertDialog.Builder(this).setTitle("需要麦克风与通知")
                    .setMessage("麦克风用于听取指令，通知栏提供后台停止入口。也可直接运行离线模拟。")
                    .setNegativeButton("稍后", null)
                    .setPositiveButton("应用设置", (d, i) -> appSettings()).show();
        }
    }
    private void appSettings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
    }

    private void configure() {
        LinearLayout body = column(21);
        add(body, text("填写兼容 Chat Completions 的服务地址。可用本机 127.0.0.1 或远端 HTTPS。需先启动模型服务。", 14, MUTED, false), 0);
        EndpointFields speech = new EndpointFields(body, "语音模型", audio);
        EndpointFields plan = new EndpointFields(body, "决策模型", decision);
        add(body, text("配置和密钥只留在应用内存中。更改地址会清空对应密钥。", 13, MUTED, false), 12);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("配置模型").setView(scroll)
                .setNegativeButton("取消", null).setPositiveButton("应用", null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                ChatBackend.Endpoint a = speech.read(), b = plan.read();
                audio = a;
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
