package com.example.hongguoskipper;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 悬浮窗控制台：在任意界面上方显示无障碍 / OCR / 红果前台 / 最近命中 / 最近动作等实时状态。
 * - 可拖动（拖动表头移动）；点表头切换「展开 ↔ 最小化」；「打开App」跳回主界面、「关闭浮窗」停止本服务。
 *   · 展开：显示全部详情（包名 / 最近OCR / 最近动作）+ 透明度滑杆 + 「最小化滚动显示」开关 + 按钮；
 *   · 最小化：收起为一行关键状态（无障碍✓ OCR✓ 红果✓），并可选把「最近OCR / 最近动作」长文本
 *            以横向滚动方式显示在最小化窗口里（不撑宽、不换行）。
 * - 透明度可调：拖动滑杆改变整个浮窗不透明度（20%~100%），偏好持久化，下次自动沿用。
 * - 表头右侧显示当前系统时间（HH:mm:ss），展开 / 最小化都可见，秒级刷新。
 * - 重新打开 App：一律回到「最小化 + 固定在屏幕顶部」。MainActivity 每次 onResume 都会带
 *   {@link #EXTRA_DOCK_TOP} 发一次启动指令，本服务收到后立即收起为最小化，并把浮窗停靠到
 *   状态栏下方的顶部位置（水平居左留 12dp，避开 OCR 右上角「广告」标签识别区）。
 *   拖动表头仍可临时移动并保存坐标（服务被系统重启时按上次坐标恢复），点表头切换展开/最小化照旧保存。
 * - 前台服务（API 34 需声明 foregroundServiceType，manifest 用 specialUse）。
 */
public class FloatingConsoleService extends Service {
    private static final String TAG = "HGSkipper";
    private static final String CHANNEL_ID = "hg_skipper_float";
    private static final int NOTIF_ID = 3001;
    private static final String PREFS = "hg_skip_prefs";
    private static final String PREF_ALPHA = "float_alpha_p";        // SeekBar 进度 0..80
    /** 是否滚动显示 OCR 全文（展开/最小化都生效），与主界面开关共用同一偏好 key */
    private static final String PREF_SCROLL_INFO = "console_scroll_info";
    private static final String PREF_X = "float_x";                    // 浮窗 x 坐标(dp)
    private static final String PREF_Y = "float_y";                    // 浮窗 y 坐标(dp)
    private static final String PREF_EXPANDED = "float_expanded";      // 展开(true)/最小化(false)
    private static final int ALPHA_SEEK_MAX = 80;                    // 0 -> 20%  80 -> 100%
    /** 启动指令：重新打开 App 时把控制台收成最小化并停靠到屏幕顶部 */
    public static final String EXTRA_DOCK_TOP = "dock_top";
    /** 顶部停靠时的左边距 / 与状态栏的间距（dp） */
    private static final int DOCK_LEFT_DP = 12;
    private static final int DOCK_TOP_GAP_DP = 6;
    /** 滚动窗口字符数：能显示一段完整短语，开关打开时逐字推进展示整段 OCR 文本 */
    private static final int MINI_WINDOW = 22;
    /** 滚动步进间隔 */
    private static final long TICK_MS = 300;

    private static volatile boolean sRunning = false;
    public static boolean isRunning() { return sRunning; }

    private WindowManager wm;
    private WindowManager.LayoutParams params;
    private View rootView;
    private LinearLayout bodyContainer;
    private LinearLayout miniContainer;
    private LinearLayout miniRow;
    private TextView tvToggle;
    private TextView tvClock;
    private TextView tvAcc, tvOcr, tvFg, tvPkg, tvOcrLast, tvAction;
    private TextView tvMiniAcc, tvMiniOcr, tvMiniFg;
    private TextView tvMiniOcrScroll, tvMiniActionScroll;
    private TextView tvAlphaLabel;
    private SeekBar sbAlpha;
    private Switch swMiniDetail;
    private View dotOverall;
    private boolean expanded = true;

    /** 浮窗整体不透明度（0.2~1.0），由滑杆控制并持久化 */
    private float alphaLevel = 1.0f;
    /** 是否滚动显示「最近OCR / 最近动作」（展开/最小化都生效），由主界面开关控制 */
    private boolean showScrollInfo = true;

    /** 滚动显示用的完整文本 + 当前偏移 */
    private String miniOcrFull = "最近OCR：—";
    private String miniActionFull = "最近动作：—";
    private int tickOffset = 0;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private Runnable refreshRunnable;
    private Runnable tickerRunnable;
    private int initialX, initialY;
    private float initialTouchX, initialTouchY;
    private boolean dragging = false;
    private static final int DRAG_THRESHOLD = 8;
    /** 表头时钟格式化器（仅 UI 线程使用） */
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    @Override
    public void onCreate() {
        super.onCreate();
        startForeground(NOTIF_ID, buildNotification());
        sRunning = true;
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        buildView();
        startRefreshLoop();
        startTickerLoop();
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "悬浮窗控制台", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        return b.setContentTitle("红果跳广告 · 控制台运行中")
                .setContentText("实时显示无障碍/OCR/红果前台状态")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true).build();
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private Drawable dotShape(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private TextView makeLine() {
        TextView t = new TextView(this);
        t.setTextSize(12);
        t.setTextColor(0xFFBDBDBD);
        t.setPadding(0, dp(2), 0, dp(2));
        return t;
    }

    private TextView makeMiniToken() {
        TextView t = new TextView(this);
        t.setTextSize(11);
        t.setTextColor(0xFFBDBDBD);
        t.setPadding(0, dp(1), dp(6), dp(1));
        return t;
    }

    /** 单行不换行的滚动文本（由 ticker 逐字推进显示窗口） */
    private TextView makeScrollLine() {
        TextView t = new TextView(this);
        t.setTextSize(11);
        t.setTextColor(0xFFBDBDBD);
        t.setSingleLine(true);
        t.setHorizontallyScrolling(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setPadding(0, dp(1), 0, dp(1));
        return t;
    }

    private void buildView() {
        Context ctx = this;
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xEA000000);
        bg.setCornerRadius(dp(12));
        root.setBackground(bg);
        root.setPadding(dp(8), dp(6), dp(8), dp(6));

        // 滚动文本宽度：收窄到屏幕宽 42% 与 175dp 取小，控制台更紧凑、少遮挡画面；
        // 仍足够让长文本触发横向滚动（滚动窗口 MINI_WINDOW 已同步缩到 15 字符）。
        int scrollW = Math.min((int) (getResources().getDisplayMetrics().widthPixels * 0.42f), dp(175));

        // ===== 表头：拖动手柄 + 标题 + 折叠指示 =====
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(4));

        dotOverall = new View(ctx);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotLp.setMargins(0, 0, dp(6), 0);
        dotOverall.setLayoutParams(dotLp);
        dotOverall.setBackground(dotShape(0xFF9E9E9E));
        header.addView(dotOverall);

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText("🍒 控制台");
        tvTitle.setTextColor(0xFFFFFFFF);
        tvTitle.setTextSize(13);
        tvTitle.setTypeface(null, Typeface.BOLD);
        header.addView(tvTitle);

        // 用固定间距代替权重 1f 的弹性 spacer：旧版 weight 会把 wrap_content 的表头
        // （进而整个浮窗）撑满全屏宽（Requested w=1080），控制台变成横贯屏幕的长条。
        // 改成固定间距后窗口宽度由内容（滚动区/表头文字）决定，明显收窄变紧凑。
        View spacer = new View(ctx);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(dp(10), 1));
        header.addView(spacer);

        // 表头右侧：当前系统时间（HH:mm:ss），展开/最小化都可见
        tvClock = new TextView(ctx);
        tvClock.setTextSize(12);
        tvClock.setTextColor(0xFFCFCFCF);
        tvClock.setTypeface(Typeface.MONOSPACE); // 等宽，避免秒数跳动时宽度抖动
        tvClock.setPadding(0, 0, dp(6), 0);
        tvClock.setText(clockFmt.format(new Date()));
        header.addView(tvClock);

        tvToggle = new TextView(ctx);
        tvToggle.setText(" ▾ ");
        tvToggle.setTextColor(0xFFFFFFFF);
        tvToggle.setTextSize(16);
        header.addView(tvToggle);

        header.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    initialX = params.x;
                    initialY = params.y;
                    initialTouchX = event.getRawX();
                    initialTouchY = event.getRawY();
                    dragging = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int dx = (int) (event.getRawX() - initialTouchX);
                    int dy = (int) (event.getRawY() - initialTouchY);
                    if (Math.abs(dx) > DRAG_THRESHOLD || Math.abs(dy) > DRAG_THRESHOLD) dragging = true;
                    if (dragging) {
                        params.x = initialX + dx;
                        params.y = initialY + dy;
                        try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) { }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!dragging) {
                        toggleExpanded();
                    } else {
                        persistPosition();
                    }
                    dragging = false;
                    return true;
                default:
                    return false;
            }
        });
        root.addView(header);

        // ===== 最小化容器：一行关键状态 + 可选滚动详情 =====
        miniContainer = new LinearLayout(ctx);
        miniContainer.setOrientation(LinearLayout.VERTICAL);
        miniContainer.setPadding(0, dp(2), 0, dp(2));

        miniRow = new LinearLayout(ctx);
        miniRow.setOrientation(LinearLayout.HORIZONTAL);
        miniRow.setGravity(Gravity.CENTER_VERTICAL);
        tvMiniAcc = makeMiniToken();
        tvMiniOcr = makeMiniToken();
        tvMiniFg = makeMiniToken();
        miniRow.addView(tvMiniAcc);
        miniRow.addView(tvMiniOcr);
        miniRow.addView(tvMiniFg);
        miniContainer.addView(miniRow);

        tvMiniOcrScroll = makeScrollLine();
        tvMiniOcrScroll.setLayoutParams(new LinearLayout.LayoutParams(scrollW, LinearLayout.LayoutParams.WRAP_CONTENT));
        tvMiniActionScroll = makeScrollLine();
        tvMiniActionScroll.setLayoutParams(new LinearLayout.LayoutParams(scrollW, LinearLayout.LayoutParams.WRAP_CONTENT));
        miniContainer.addView(tvMiniOcrScroll);
        miniContainer.addView(tvMiniActionScroll);

        miniContainer.setVisibility(View.GONE); // 默认展开，最小化后显示
        root.addView(miniContainer);

        // ===== 展开时的详情区 =====
        bodyContainer = new LinearLayout(ctx);
        bodyContainer.setOrientation(LinearLayout.VERTICAL);
        bodyContainer.setPadding(0, dp(4), 0, 0);
        tvAcc = makeLine();
        tvOcr = makeLine();
        tvFg = makeLine();
        tvPkg = makeLine();
        // 展开态的 OCR/动作行用单行滚动 TextView：开关打开时由 ticker 喂入固定宽度滚动窗口，
        // 开关关闭时 safeSetSingleLine 退化为单行省略。二者都是 setSingleLine(true)，互不冲突。
        tvOcrLast = makeScrollLine();
        tvAction = makeScrollLine();
        LinearLayout.LayoutParams ocrRowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tvOcrLast.setLayoutParams(ocrRowLp);
        tvAction.setLayoutParams(ocrRowLp);
        bodyContainer.addView(tvAcc);
        bodyContainer.addView(tvOcr);
        bodyContainer.addView(tvFg);
        bodyContainer.addView(tvPkg);
        bodyContainer.addView(tvOcrLast);
        bodyContainer.addView(tvAction);

        // 「滚动显示 OCR 全文」开关（与主界面开关双向同步同一偏好）
        swMiniDetail = new Switch(ctx);
        swMiniDetail.setText("滚动显示 OCR 全文");
        swMiniDetail.setTextSize(11);
        swMiniDetail.setTextColor(0xFFBDBDBD);
        swMiniDetail.setPadding(0, dp(4), 0, 0);
        // 先关监听再 setChecked，避免初始化时把偏好写回
        swMiniDetail.setOnCheckedChangeListener(null);
        swMiniDetail.setOnCheckedChangeListener((v, checked) -> {
            showScrollInfo = checked;
            getPrefs().edit().putBoolean(PREF_SCROLL_INFO, checked).apply();
            applyScrollVisibility();
            updateUI();
        });
        bodyContainer.addView(swMiniDetail);

        // 透明度滑杆
        LinearLayout alphaRow = new LinearLayout(ctx);
        alphaRow.setOrientation(LinearLayout.HORIZONTAL);
        alphaRow.setGravity(Gravity.CENTER_VERTICAL);
        alphaRow.setPadding(0, dp(6), 0, 0);
        tvAlphaLabel = new TextView(ctx);
        tvAlphaLabel.setTextSize(12);
        tvAlphaLabel.setTextColor(0xFFBDBDBD);
        alphaRow.addView(tvAlphaLabel);
        sbAlpha = new SeekBar(ctx);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        sbLp.setMargins(dp(8), 0, 0, 0);
        sbAlpha.setLayoutParams(sbLp);
        sbAlpha.setMax(ALPHA_SEEK_MAX);
        alphaRow.addView(sbAlpha);
        bodyContainer.addView(alphaRow);

        // 底部按钮区
        LinearLayout btnRow = new LinearLayout(ctx);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, dp(6), 0, 0);
        Button btnOpen = new Button(ctx);
        btnOpen.setText("打开App");
        btnOpen.setTextSize(12);
        btnOpen.setAllCaps(false);
        btnOpen.setOnClickListener(v -> openApp());
        Button btnClose = new Button(ctx);
        btnClose.setText("关闭浮窗");
        btnClose.setTextSize(12);
        btnClose.setAllCaps(false);
        btnClose.setOnClickListener(v -> stopSelf());
        btnRow.addView(btnOpen);
        btnRow.addView(btnClose);
        bodyContainer.addView(btnRow);

        root.addView(bodyContainer);
        rootView = root;

        // 读取持久化偏好：透明度 + 滚动信息开关
        initAlpha();
        initScrollInfo();

        params = new WindowManager.LayoutParams();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            params.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        } else {
            params.type = WindowManager.LayoutParams.TYPE_PHONE;
        }
        params.format = PixelFormat.TRANSLUCENT;
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
        params.gravity = Gravity.TOP | Gravity.START;
        params.width = WindowManager.LayoutParams.WRAP_CONTENT;
        params.height = WindowManager.LayoutParams.WRAP_CONTENT;
        params.alpha = alphaLevel;
        // 读取上次保存的位置与展开状态：服务被系统重建时沿用上次布局；
        // 重新打开 App 时会由 onStartCommand 的 EXTRA_DOCK_TOP 强制回到「最小化 + 顶部」
        params.x = getPrefs().getInt(PREF_X, dp(DOCK_LEFT_DP));
        params.y = getPrefs().getInt(PREF_Y, topDockY());
        expanded = getPrefs().getBoolean(PREF_EXPANDED, false);
        applyExpanded();

        if (Settings.canDrawOverlays(this)) {
            try { wm.addView(rootView, params); } catch (Exception e) { Log.w(TAG, "addView failed", e); }
        } else {
            Log.w(TAG, "无悬浮窗权限，无法显示控制台");
        }
    }

    /** 读取持久化的透明度，初始化滑杆与标签 */
    private void initAlpha() {
        int progress = getPrefs().getInt(PREF_ALPHA, ALPHA_SEEK_MAX);
        if (progress < 0) progress = 0;
        if (progress > ALPHA_SEEK_MAX) progress = ALPHA_SEEK_MAX;
        alphaLevel = progressToAlpha(progress);
        if (sbAlpha != null) {
            sbAlpha.setProgress(progress);
            sbAlpha.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int p, boolean fromUser) {
                    alphaLevel = progressToAlpha(p);
                    tvAlphaLabel.setText("透明度 " + Math.round(alphaLevel * 100) + "%");
                    if (params != null && rootView != null) {
                        params.alpha = alphaLevel;
                        try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) { }
                    }
                    if (fromUser) {
                        getPrefs().edit().putInt(PREF_ALPHA, p).apply();
                    }
                }
                @Override public void onStartTrackingTouch(SeekBar seekBar) { }
                @Override public void onStopTrackingTouch(SeekBar seekBar) { }
            });
        }
        if (tvAlphaLabel != null) {
            tvAlphaLabel.setText("透明度 " + Math.round(alphaLevel * 100) + "%");
        }
    }

    /** 读取持久化的「滚动信息」开关并应用 */
    private void initScrollInfo() {
        showScrollInfo = getPrefs().getBoolean(PREF_SCROLL_INFO, true);
        if (swMiniDetail != null) swMiniDetail.setChecked(showScrollInfo);
        applyScrollVisibility();
    }

    private void applyScrollVisibility() {
        int vis = showScrollInfo ? View.VISIBLE : View.GONE;
        if (tvMiniOcrScroll != null) tvMiniOcrScroll.setVisibility(vis);
        if (tvMiniActionScroll != null) tvMiniActionScroll.setVisibility(vis);
    }

    /** 滑杆进度(0..80) -> 不透明度(0.2..1.0) */
    private static float progressToAlpha(int p) {
        return 0.2f + (p / (float) ALPHA_SEEK_MAX) * 0.8f;
    }

    private SharedPreferences getPrefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void applyExpanded() {
        if (bodyContainer != null) bodyContainer.setVisibility(expanded ? View.VISIBLE : View.GONE);
        if (miniContainer != null) miniContainer.setVisibility(expanded ? View.GONE : View.VISIBLE);
        if (tvToggle != null) tvToggle.setText(expanded ? " ▾ " : " ▸ ");
    }

    private void toggleExpanded() {
        expanded = !expanded;
        applyExpanded();
        getPrefs().edit().putBoolean(PREF_EXPANDED, expanded).apply();
        updateUI();
    }

    /** 拖拽结束后持久化当前浮窗位置（x/y） */
    private void persistPosition() {
        if (params == null) return;
        getPrefs().edit().putInt(PREF_X, params.x).putInt(PREF_Y, params.y).apply();
    }

    /** 顶部停靠的 y 坐标：状态栏高度 + 一点间距，避免压住状态栏 */
    private int topDockY() {
        return statusBarHeight() + dp(DOCK_TOP_GAP_DP);
    }

    /** 取系统状态栏高度；取不到时退回 24dp */
    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) {
            try {
                return getResources().getDimensionPixelSize(id);
            } catch (Exception ignored) { }
        }
        return dp(24);
    }

    /**
     * 收起为最小化并停靠到屏幕顶部（重新打开 App 时调用）。
     * 左边距固定 12dp：最小化窗口较宽（含滚动详情），靠左可避开 OCR 识别的右上角「广告」标签区。
     */
    private void dockToTopMinimized() {
        if (expanded) {
            expanded = false;
            applyExpanded();
        }
        getPrefs().edit().putBoolean(PREF_EXPANDED, false).apply();
        updateUI();
        if (rootView == null || params == null) return;
        // 等一帧再定位：此时最小化后的窗口尺寸已生效，避免用展开态尺寸算位置
        uiHandler.post(() -> {
            if (rootView == null || params == null) return;
            params.x = dp(DOCK_LEFT_DP);
            params.y = topDockY();
            try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) { }
            persistPosition();
        });
    }

    private void openApp() {
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(i);
        } catch (Exception ignored) { }
    }

    private void startRefreshLoop() {
        refreshRunnable = new Runnable() {
            @Override
            public void run() {
                updateUI();
                uiHandler.postDelayed(this, 800);
            }
        };
        uiHandler.postDelayed(refreshRunnable, 300);
    }

    /**
     * 滚动 ticker：刷新表头时钟；滚动信息开启时逐字推进「最近OCR / 最近动作」横向窗口。
     * 展开态与最小化态都会滚动——由 updateUI 按当前形态把同一个文本喂给对应 TextView。
     */
    private void startTickerLoop() {
        tickerRunnable = new Runnable() {
            @Override
            public void run() {
                updateClock();
                if (showScrollInfo && rootView != null) {
                    tickOffset = (tickOffset + 1) % 100000;
                    String ocrWin = windowText(miniOcrFull, tickOffset);
                    String actWin = windowText(miniActionFull, tickOffset);
                    boolean miniVisible = miniContainer != null && miniContainer.getVisibility() == View.VISIBLE;
                    boolean bodyVisible = bodyContainer != null && bodyContainer.getVisibility() == View.VISIBLE;
                    if (miniVisible) {
                        if (tvMiniOcrScroll != null) tvMiniOcrScroll.setText(ocrWin);
                        if (tvMiniActionScroll != null) tvMiniActionScroll.setText(actWin);
                    } else if (bodyVisible) {
                        if (tvOcrLast != null) tvOcrLast.setText(ocrWin);
                        if (tvAction != null) tvAction.setText(actWin);
                    }
                }
                uiHandler.postDelayed(this, TICK_MS);
            }
        };
        uiHandler.postDelayed(tickerRunnable, 400);
    }

    /** 刷新表头时钟（HH:mm:ss）；文本未变则不重设，避免无谓的布局 */
    private void updateClock() {
        if (tvClock == null) return;
        String now = clockFmt.format(new Date());
        if (!now.contentEquals(tvClock.getText())) tvClock.setText(now);
    }

    /** 取 full 的滚动窗口（尾部循环，用空格分隔，形成连续跑马灯效果） */
    private static String windowText(String full, int offset) {
        if (full == null) return "";
        int n = full.length();
        if (n <= MINI_WINDOW) return full;
        String s = full + "　　";
        int m = s.length();
        StringBuilder sb = new StringBuilder(MINI_WINDOW);
        for (int i = 0; i < MINI_WINDOW; i++) {
            sb.append(s.charAt((offset + i) % m));
        }
        return sb.toString();
    }

    private String fmt(long t) {
        if (t <= 0) return "—";
        return new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date(t));
    }

    private static String safeSub(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max));
    }

    /** 单行显示、超长省略号，避免长文本把浮窗撑成文字墙 */
    private static void safeSetSingleLine(TextView tv, String text) {
        if (tv == null) return;
        tv.setSingleLine(true);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tv.setText(text == null ? "" : text);
    }

    private void updateUI() {
        if (rootView == null) return;
        boolean acc = StatusBus.accessibilityConnected;
        boolean ocr = StatusBus.ocrRunning;
        boolean fg = StatusBus.hongguoForeground;
        // 识别停滞：服务在跑、红果在前台，但「最近 OCR 结果」已超过 8 秒没更新。
        // 旧版这种状态会一直显示上一次的「未命中」，看起来像识别了没匹配，其实是截帧停了。
        boolean stalled = acc && ocr && fg && StatusBus.lastOcrTime > 0
                && (System.currentTimeMillis() - StatusBus.lastOcrTime) > 8000;
        int color = stalled ? 0xFFFB8C00
                : (acc && ocr) ? 0xFF43A047 : (acc || ocr) ? 0xFFFB8C00 : 0xFFE53935;
        if (dotOverall != null) dotOverall.setBackground(dotShape(color));

        // 展开态：逐行详情
        tvAcc.setText("无障碍：" + (acc ? "已连接" : "未连接"));
        tvAcc.setTextColor(acc ? 0xFFA5D6A7 : 0xFFEF9A9A);
        tvOcr.setText("OCR识别：" + (stalled ? "⚠ 识别停滞" : (ocr ? "运行中" : "已停止")));
        tvOcr.setTextColor(stalled ? 0xFFFFB74D : (ocr ? 0xFFA5D6A7 : 0xFFEF9A9A));
        tvFg.setText("红果前台：" + (fg ? "是" : "否"));
        tvFg.setTextColor(fg ? 0xFFA5D6A7 : 0xFFBDBDBD);
        String pkg = StatusBus.foregroundPkg.isEmpty() ? "<空>" : StatusBus.foregroundPkg;
        tvPkg.setText("前台包名：" + pkg);
        tvPkg.setTextColor(0xFFBDBDBD);
        String ocrR = StatusBus.lastOcrResult.isEmpty() ? "—" : StatusBus.lastOcrResult;
        String adTag = StatusBus.lastOcrAdLabel ? "广告✅" : "广告✕";
        String actionSimple = "最近动作：" + (StatusBus.lastAction.isEmpty() ? "—" : StatusBus.lastAction);

        // 滚动信息开关：
        //  - 开：把整段 OCR 识别文本（lastOcrText）喂给 ticker，展开/最小化都以固定宽度窗口逐字滚动，
        //        既能看全文又不会撑宽窗口（不再是文字墙，因为 TextView 固定单行 + 窗口切片）。
        //  - 关：只显示识别「结论」+ 单行省略，无滚动。
        if (showScrollInfo) {
            String ocrBody = StatusBus.lastOcrText.isEmpty() ? ocrR : StatusBus.lastOcrText;
            miniOcrFull = "最近OCR：" + ocrBody + " " + adTag;
            miniActionFull = actionSimple;
        } else {
            String ocrSimple = "最近OCR：" + ocrR + " " + adTag;
            miniOcrFull = ocrSimple;
            miniActionFull = actionSimple;
            safeSetSingleLine(tvOcrLast, ocrSimple);
            safeSetSingleLine(tvAction, actionSimple);
        }

        // 最小化态：一行关键状态
        if (tvMiniAcc != null) {
            tvMiniAcc.setText(acc ? "无障碍 ✓" : "无障碍 ✗");
            tvMiniAcc.setTextColor(acc ? 0xFFA5D6A7 : 0xFFEF9A9A);
        }
        if (tvMiniOcr != null) {
            tvMiniOcr.setText(stalled ? "OCR ⚠停滞" : (ocr ? "OCR ✓" : "OCR ✗"));
            tvMiniOcr.setTextColor(stalled ? 0xFFFFB74D : (ocr ? 0xFFA5D6A7 : 0xFFEF9A9A));
        }
        if (tvMiniFg != null) {
            tvMiniFg.setText(fg ? "红果 ✓" : "红果 ✗");
            tvMiniFg.setTextColor(fg ? 0xFFA5D6A7 : 0xFFBDBDBD);
        }
        // 立即刷新一次滚动内容，避免等下一个 tick（展开/最小化各自喂给对应的 TextView）
        if (showScrollInfo) {
            String ocrWin = windowText(miniOcrFull, tickOffset);
            String actWin = windowText(miniActionFull, tickOffset);
            if (miniContainer != null && miniContainer.getVisibility() == View.VISIBLE) {
                if (tvMiniOcrScroll != null) tvMiniOcrScroll.setText(ocrWin);
                if (tvMiniActionScroll != null) tvMiniActionScroll.setText(actWin);
            } else if (bodyContainer != null && bodyContainer.getVisibility() == View.VISIBLE) {
                if (tvOcrLast != null) tvOcrLast.setText(ocrWin);
                if (tvAction != null) tvAction.setText(actWin);
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 重新打开 App：控制台回到「最小化 + 屏幕顶部」
        if (intent != null && intent.getBooleanExtra(EXTRA_DOCK_TOP, false)) {
            dockToTopMinimized();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        uiHandler.removeCallbacks(refreshRunnable);
        uiHandler.removeCallbacks(tickerRunnable);
        if (wm != null && rootView != null) {
            try { wm.removeView(rootView); } catch (Exception ignored) { }
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
