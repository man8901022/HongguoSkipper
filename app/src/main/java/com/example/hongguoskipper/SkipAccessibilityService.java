package com.example.hongguoskipper;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * 无障碍服务（精简版）：只做两件事
 *  1. 跟踪前台包名 —— 供 OCR 服务判断红果是否在前台（省电：只在红果里截屏识别）
 *  2. 提供上滑手势 —— OCR 识别到底部「上滑继续看短剧」后，由本服务注入滑动退出广告
 *
 * 不再扫描控件树 / 点击按钮 / 自学习切集（已按需求移除）。
 */
public class SkipAccessibilityService extends AccessibilityService {

    private static final String TAG = "HGSkipper";

    /** 红果短剧 / 漫剧及同厂相关包名 */
    private static final String[] HONGGUO_PACKAGES = {
            "com.phoenix.read",    // 红果免费短剧本体（Logcat 实测确认）
            "com.kylin.read",      // 红果免费漫剧本体（应用名实测「红果免费漫剧」，与短剧同 com.dragon.read 系）
            "com.alibaba.rhino",   // 红果广告/直播间容器（实测：广告页前台包名是它，不是红果本体）
            "com.dragon.read",     // 番茄小说
    };

    /** 红果主 App 的可启动包名（供本 App 一键拉起红果到前台，避免 OCR 对着本 App 屏幕失效） */
    public static final String HONGGUO_LAUNCH_PACKAGE = "com.phoenix.read";

    /** 红果「主 App」包（短剧/漫剧本体，不含广告容器/番茄小说）—— 一键拉起的候选 */
    private static final String[] HONGGUO_MAIN_PACKAGES = {
            "com.phoenix.read",    // 红果免费短剧
            "com.kylin.read",      // 红果免费漫剧
    };

    /** 最近一次处于前台的红果主 App 包（短剧/漫剧），供一键拉起优先选择用户正在看的那个 */
    private static volatile String sLastMainPkg = "";
    /** 持久化「最近看的红果」，进程被杀/重启后仍能知道用户上次看的是短剧还是漫剧 */
    private static final String PREF_LAST_MAIN = "hg_last_main_pkg";
    private static final String KEY_LAST_MAIN = "pkg";
    private static Context sAppContext = null;

    /** 是否红果主 App（短剧/漫剧本体） */
    public static boolean isHongguoMainPkg(String pkg) {
        if (pkg == null || isSelfPkg(pkg)) return false;
        for (String p : HONGGUO_MAIN_PACKAGES) {
            if (p.equals(pkg)) return true;
        }
        return false;
    }

    /** 最近看过的红果主 App 包（可能为空）；一键拉起优先用它。进程重启后从磁盘恢复。 */
    public static String lastMainPkg() {
        String v = sLastMainPkg;
        if ((v == null || v.isEmpty()) && sAppContext != null) {
            try {
                v = sAppContext.getSharedPreferences(PREF_LAST_MAIN, Context.MODE_PRIVATE)
                        .getString(KEY_LAST_MAIN, "");
                if (v != null && !v.isEmpty()) sLastMainPkg = v;
            } catch (Exception ignored) { }
        }
        return sLastMainPkg;
    }

    /**
     * 本 App 包名。注意：它以 "hongguo" 开头，会被下方 isHongguoPkg 的模糊匹配误判为红果，
     * 必须显式排除，否则 OCR 会对着本 App 自己的使用说明「上滑继续看短剧」触发误上滑。
     */
    public static final String SELF_PACKAGE = "com.example.hongguoskipper";

    private static volatile SkipAccessibilityService sInstance;

    /** 最近一次读到的前台包名（通知栏下拉等 systemui 窗口不更新，保持原值） */
    private static volatile String sForegroundPkg = "";

    /** 最近一次确认「红果在前台」的时间戳（用于广告覆盖层宽限期判断） */
    private static volatile long lastHongguoSeenMs = 0L;

    /** 宽限期：红果前台后，若广告覆盖层换成未知包名，仍允许继续 OCR 的时长 */
    private static final long HONGGUO_GRACE_MS = 15000;

    /** 无障碍服务是否已连接（供诊断日志用） */
    public static boolean isConnected() {
        return sInstance != null;
    }

    /**
     * 当前真实前台包名：优先查询无障碍的「活动窗口」（系统实时值，最可靠），
     * 查不到时退回最近一次事件记录的包名。
     * （事件记录不可靠：MIUI 上弹窗/桌面/系统窗口都会发 WINDOW_STATE_CHANGED 覆盖记录）
     */
    public static String currentForegroundPkg() {
        SkipAccessibilityService s = sInstance;
        if (s != null) {
            try {
                AccessibilityNodeInfo root = s.getRootInActiveWindow();
                if (root != null && root.getPackageName() != null
                        && root.getPackageName().length() > 0) {
                    return root.getPackageName().toString();
                }
            } catch (Exception ignored) { }
        }
        return sForegroundPkg;
    }

    /**
     * 红果（含广告容器）是否在前台（供 OcrSkipService 截屏前校验）。
     * 多层兜底，应对红果更新后把广告放进「未知包名」的覆盖层：
     *   0) 本 App 自己（com.example.hongguoskipper）在前台 → 一律 false，禁止 OCR 自识别；
     *   1) 活动窗口包名命中白名单；
     *   2) ActivityManager 取最前台进程包名命中白名单（不依赖无障碍树）；
     *   3) 宽限期：刚见过红果且当前不是桌面/系统包，视为广告覆盖层仍在红果会话内。
     */
    public static boolean isHongguoForeground() {
        String root = currentForegroundPkg();
        if (isSelfPkg(root)) return false;
        if (isHongguoPkg(root)) {
            lastHongguoSeenMs = SystemClock.uptimeMillis();
            return true;
        }
        // 兜底 1：ActivityManager 最前台进程（能识别白名单内但无障碍树读不到的包）
        SkipAccessibilityService s = sInstance;
        if (s != null) {
            String top = s.getTopPackageViaActivityManager();
            if (isHongguoPkg(top)) {
                lastHongguoSeenMs = SystemClock.uptimeMillis();
                return true;
            }
        }
        // 兜底 2：宽限期——红果刚在前台，且当前是「已知红果广告容器包」（如 com.alibaba.rhino），
        // 视为红果广告覆盖层换包，继续 OCR 以免完全失效。
        // 注意：绝不能把本 App（com.example.hongguoskipper）或其它普通 App 当成红果，
        // 否则 OCR 会对着本 App 屏幕误识别/误上滑。
        if (SystemClock.uptimeMillis() - lastHongguoSeenMs < HONGGUO_GRACE_MS
                && isHongguoAdPkg(root)) {
            Log.i(TAG, "前台宽限: 当前包=" + root + "（疑似红果广告覆盖层，继续 OCR）");
            return true;
        }
        return false;
    }

    /** ActivityManager 取 importance=FOREGROUND 的进程包名（无需特殊权限） */
    private String getTopPackageViaActivityManager() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return "";
            java.util.List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            if (procs == null) return "";
            for (ActivityManager.RunningAppProcessInfo p : procs) {
                if (p.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                        && p.processName != null && !p.processName.isEmpty()) {
                    // 本 App 自己跑着前台服务，不能把它当成「红果在前台」，继续找下一个
                    if (isSelfPkg(p.processName)) continue;
                    return p.processName;
                }
            }
        } catch (Exception ignored) { }
        return "";
    }

    /** 是否为桌面 / 系统界面（宽限期兜底时不应把这些当作广告覆盖层） */
    private static boolean isLauncherOrSystem(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        if (pkg.startsWith("com.android.systemui")) return true;
        String[] launchers = {
                "com.miui.home", "com.android.launcher", "com.android.launcher3",
                "com.huawei.android.launcher", "com.oppo.launcher", "com.vivo.launcher",
                "com.sec.android.app.launcher", "net.oneplus.launcher"
        };
        for (String l : launchers) {
            if (l.equals(pkg)) return true;
        }
        return false;
    }

    /**
     * 看门狗：无障碍服务比 OCR 服务更不容易被系统杀，借此定期检测 OCR 是否已停止
     * （录屏被系统收回），若用户仍想自动跳广告则弹恢复通知，把「重开」变成一次点击。
     */
    private final Handler watchdogHandler = new Handler(Looper.getMainLooper());
    /** 解锁后自动恢复 OCR：动态注册，避免挂在不稳定的 OcrSkipService 上 */
    private ScreenUnlockReceiver unlockReceiver;
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            try {
                if (NotifyHelper.isAutoSkipWanted(SkipAccessibilityService.this)
                        && !OcrSkipService.isRunning()) {
                    // OCR 已停止（录屏被收回/服务被杀）：自动恢复 = 全屏通知 + 拉起主界面自动弹授权
                    RecoveryHelper.autoRecover(SkipAccessibilityService.this,
                            "红果跳广告：录屏已停止", "点此恢复自动跳广告（弹授权后点「立即开始」）");
                } else {
                    NotifyHelper.cancelRecovery(SkipAccessibilityService.this);
                }
            } catch (Exception ignored) { }
            watchdogHandler.postDelayed(this, 15000);
        }
    };

    /**
     * 宽限期专用：当前前台包是否为「已知红果广告容器包」。
     * 仅在尚未命中白名单（isHongguoPkg 返回 false）时才会走到这里，
     * 因此只精确覆盖红果把广告放进「非本体」覆盖层的已知包名（如 com.alibaba.rhino）。
     * 严禁把本 App（com.example.hongguoskipper）或任何普通 App 当作红果，
     * 否则 OCR 会对着本 App 屏幕误识别 / 误上滑。
     */
    private static boolean isHongguoAdPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if ("com.alibaba.rhino".equals(pkg)) return true; // 红果广告/直播间容器（实测前台包名是它）
        // 其余已知容器包名在此追加即可，不要放宽到「任意非桌面包」
        return false;
    }

    /** 包名判断（静态，供其他服务复用）：显式排除本 App，避免 "hongguo" 模糊匹配误判自己 */
    static boolean isHongguoPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (isSelfPkg(pkg)) return false;
        if (pkg.toLowerCase().contains("hongguo")) return true;
        for (String candidate : HONGGUO_PACKAGES) {
            if (candidate.equals(pkg)) return true;
        }
        return false;
    }

    /** 是否本 App 的包名（含多进程 ":xxx" 后缀） */
    public static boolean isSelfPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        return pkg.equals(SELF_PACKAGE) || pkg.startsWith(SELF_PACKAGE + ":");
    }

    /** 本 App 是否在前台：OCR 服务据此整帧跳过，杜绝自识别/自滑动 */
    public static boolean isSelfForeground() {
        return isSelfPkg(currentForegroundPkg());
    }

    /**
     * 供 OCR 服务调用：立即执行一次上滑，退出广告。
     * @return false 表示无障碍服务未开启，无法注入手势
     */
    public static boolean swipeUpNow(String reason) {
        SkipAccessibilityService s = sInstance;
        if (s == null) {
            Log.w(TAG, "上滑失败(" + reason + ")：无障碍服务未开启");
            return false;
        }
        Log.i(TAG, "触发上滑(" + reason + ")");
        return s.gestureSwipeUp();
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        sAppContext = getApplicationContext();
        StatusBus.accessibilityConnected = true;
        watchdogHandler.removeCallbacks(watchdog);
        watchdogHandler.postDelayed(watchdog, 15000);
        // 注册「解锁自动恢复 OCR」接收器：锁屏掐断录屏后，解锁即重新武装并触发恢复
        registerUnlockReceiver();
        Log.i(TAG, "跳广告服务已连接（仅手势 + 前台跟踪 + 看门狗）");
    }

    @Override
    public void onDestroy() {
        unregisterUnlockReceiver();
        watchdogHandler.removeCallbacks(watchdog);
        StatusBus.accessibilityConnected = false;
        if (sInstance == this) sInstance = null;
        super.onDestroy();
    }

    /** 动态注册解锁接收器（API 33+ 需显式 NOT_EXPORTED 标志，老版本无此常量） */
    private void registerUnlockReceiver() {
        if (unlockReceiver != null) return; // 防重复注册
        try {
            unlockReceiver = new ScreenUnlockReceiver();
            IntentFilter f = new IntentFilter(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(unlockReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(unlockReceiver, f);
            }
            Log.i(TAG, "已注册解锁自动恢复接收器");
        } catch (Exception e) {
            Log.w(TAG, "注册解锁接收器失败", e);
            unlockReceiver = null;
        }
    }

    private void unregisterUnlockReceiver() {
        if (unlockReceiver != null) {
            try {
                unregisterReceiver(unlockReceiver);
            } catch (Exception ignored) { }
            unlockReceiver = null;
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;

        CharSequence pkgCs = event.getPackageName();
        String pkg = pkgCs == null ? "" : pkgCs.toString();
        if (pkg.isEmpty() || pkg.startsWith("com.android.systemui")) return;

        if (!pkg.equals(sForegroundPkg)) {
            sForegroundPkg = pkg;
            StatusBus.foregroundPkg = pkg;
            StatusBus.hongguoForeground = isHongguoPkg(pkg);
            // 记录最近在主 App（短剧/漫剧）前台，供 OCR 按钮一键拉起优先选用户正在看的那个
            if (isHongguoMainPkg(pkg)) {
                sLastMainPkg = pkg;
                // 持久化：进程被杀/重启后，「跟随最近」仍能拉起用户上次看的短剧/漫剧
                try {
                    Context c = sAppContext != null ? sAppContext : getApplicationContext();
                    c.getSharedPreferences(PREF_LAST_MAIN, Context.MODE_PRIVATE).edit()
                            .putString(KEY_LAST_MAIN, pkg).apply();
                } catch (Exception ignored) { }
                Log.i(TAG, "红果主App前台(短剧/漫剧): " + pkg);
            }
            Log.i(TAG, "前台窗口包名: " + pkg);
        }
    }

    @Override
    public void onInterrupt() {
        Log.i(TAG, "服务被中断");
    }

    /**
     * 供 OCR 服务调用：在屏幕指定坐标点按一次（用于点掉「跳过 / 关闭」按钮类广告）。
     * @return false 表示无障碍服务未开启，无法注入手势
     */
    public static boolean tapNow(float x, float y, String reason) {
        SkipAccessibilityService s = sInstance;
        if (s == null) {
            Log.w(TAG, "点击失败(" + reason + ")：无障碍服务未开启");
            return false;
        }
        Log.i(TAG, "触发点击(" + reason + "): (" + (int) x + "," + (int) y + ")");
        return s.gestureTap(x, y);
    }

    /**
     * 从广告卡片区往上滑，退出"上滑继续看短剧"类广告。
     * 竖屏大屏起点取距底 18%（广告「上滑继续」提示条所在区域），避免落在视频区被播放器吞掉；
     * 同时避开屏幕最底部边缘（否则会被识别为"回到桌面"的全面屏手势）。横屏盒子用 30%。
     */
    private boolean gestureSwipeUp() {
        try {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int w = dm.widthPixels, h = dm.heightPixels;

            int winTop = 0, winBottom = h;
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                Rect winBounds = new Rect();
                root.getBoundsInScreen(winBounds);
                if (winBounds.height() > h / 2) {
                    winTop = winBounds.top;
                    winBottom = winBounds.bottom;
                }
            }

            int winH = winBottom - winTop;
            // 竖屏大屏（如 7 寸手机 1080x2160）：广告「上滑继续看短剧」卡片位于屏幕下部，
            // 起点必须从广告卡片区（距底约 18%）起滑；原来 30% 的起点落在视频/广告交界处，
            // 手势被视频播放器吞掉，表现为「划了但划不过去」。横屏 N1 盒子保持原比例。
            boolean portrait = h > w;
            // 竖屏大屏：起点距底 14%、终点距顶 8%，跨度约屏高 78%（7 寸屏上约 1690px），
            // 保证广告卡片被完整翻过；起点仍避开最底部全面屏返回手势区。
            float startFrac = portrait ? 0.14f : 0.30f;
            float endFrac = portrait ? 0.08f : 0.15f;
            long durationMs = portrait ? 320L : 250L;

            float startX = w / 2f;
            float startY = winBottom - winH * startFrac;
            float endY = winTop + winH * endFrac;

            Log.i(TAG, "上滑手势: (" + (int) startX + "," + (int) startY + ") -> ("
                    + (int) startX + "," + (int) endY + ") 窗口=[" + winTop + "," + winBottom
                    + "] 竖屏=" + portrait + " 时长=" + durationMs + "ms");

            Path path = new Path();
            path.moveTo(startX, startY);
            path.lineTo(startX, endY);
            GestureDescription.Builder builder = new GestureDescription.Builder();
            builder.addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs));
            boolean ok = dispatchGesture(builder.build(), null, null);
            if (ok) Log.i(TAG, "已自动上滑退出广告 ✓");
            return ok;
        } catch (Exception e) {
            Log.w(TAG, "gestureSwipeUp failed", e);
            return false;
        }
    }

    /**
     * 在屏幕坐标 (x, y) 点按一次（用于点掉显式的「跳过 / 关闭」按钮）。
     */
    private boolean gestureTap(float x, float y) {
        try {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            float cx = Math.max(0f, Math.min((float) dm.widthPixels, x));
            float cy = Math.max(0f, Math.min((float) dm.heightPixels, y));
            Path path = new Path();
            path.moveTo(cx, cy);
            GestureDescription.Builder builder = new GestureDescription.Builder();
            builder.addStroke(new GestureDescription.StrokeDescription(path, 0, 50));
            boolean ok = dispatchGesture(builder.build(), null, null);
            if (ok) Log.i(TAG, "已点击 (" + (int) cx + "," + (int) cy + ") ✓");
            return ok;
        } catch (Exception e) {
            Log.w(TAG, "gestureTap failed", e);
            return false;
        }
    }
}
