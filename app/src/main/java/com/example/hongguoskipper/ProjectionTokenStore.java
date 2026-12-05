package com.example.hongguoskipper;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * MediaProjection（录屏）授权令牌缓存 —— 实现「OCR 关闭后全自动静默恢复」的关键。
 *
 * 背景 / 为什么这样设计：
 *  - 每次开启 OCR 都需要用户弹一次系统录屏授权框，这是 Android 安全限制，无法真正绕过；
 *  - 但授权通过后拿到的 (resultCode, data) 里的 data 含有一个 IBinder token，
 *    只要「系统没有主动终止这次录屏」，这个 token 在**同一个进程内**可以反复用来
 *    重建 MediaProjection，无需用户再次点授权；
 *  - 本 App 的无障碍服务 SkipAccessibilityService 是系统常驻服务，与 OCR **同进程**，
 *    只要无障碍服务活着，本进程几乎不会被系统回收 → token 长期有效。
 *
 * 结论：把授权成功后的 token 缓存在进程内（静态字段）即可覆盖绝大多数「OCR 频繁关闭」——
 * 服务被 stopSelf / 被系统停掉组件时，看门狗用缓存 token 直接 startForegroundService 静默拉起，
 * 用户全程无感知。只有真正「系统终止录屏 / 进程被杀 / 重启手机」时 token 才失效，
 * 此时才降级到通知 + 授权页。
 *
 * 注意：token 里的 IBinder **不能**可靠地落盘跨进程复用（binder 引用进程相关，且系统会在
 * 进程死亡时销毁 projection），所以这里只做进程内缓存，不做磁盘持久化，避免误导。
 */
public final class ProjectionTokenStore {
    private static final String TAG = "HGSkipper";
    private static final String PREF = "hg_skip_prefs";
    private static final String KEY_AUTO_SWITCH = "ocr_auto_switch_hongguo";
    /** 恢复/启动后切回的目标：字符串值 "auto" / "com.phoenix.read"(短剧) / "com.kylin.read"(漫剧) */
    private static final String KEY_SWITCH_TARGET = "ocr_switch_target";
    /** 控制台是否滚动显示 OCR 全文（展开/最小化都生效），默认开 */
    private static final String KEY_CONSOLE_SCROLL = "console_scroll_info";
    public static final String TARGET_AUTO = "auto";
    public static final String TARGET_SHORT_DRAMA = "com.phoenix.read";
    public static final String TARGET_COMIC = "com.kylin.read";

    private static volatile int sCode = -1;
    private static volatile Intent sData = null;
    /** 最近一次成功保存/使用的时间（uptime），仅用于诊断日志 */
    private static volatile long sSavedAt = 0L;

    private ProjectionTokenStore() { }

    /** 用户授权成功后调用，缓存 token 供后续静默恢复 */
    public static void save(int code, Intent data) {
        if (data == null) return;
        sCode = code;
        sData = data;
        sSavedAt = android.os.SystemClock.uptimeMillis();
        Log.i(TAG, "录屏授权 token 已缓存，后续 OCR 关闭可静默恢复（无需重新授权）");
    }

    /** 是否有可用缓存 token */
    public static boolean hasToken() {
        return sData != null && sCode != -1;
    }

    public static int code() { return sCode; }
    public static Intent data() { return sData; }

    /** 系统真正终止录屏时调用：token 已失效，必须清掉，否则静默恢复会失败 */
    public static void clearToken() {
        sCode = -1;
        sData = null;
        Log.i(TAG, "录屏 token 已失效并清除（系统终止录屏），下次需重新授权");
    }

    /**
     * 构造一个带缓存 token 的 OCR 启动 Intent（供看门狗 / 恢复助手静默拉起）。
     * @return 无缓存返回 null，调用方据此决定是否降级到通知授权。
     */
    public static Intent buildOcrStartIntent(Context ctx) {
        Intent d = sData;
        int c = sCode;
        if (d == null || c == -1) return null;
        Intent svc = new Intent(ctx, OcrSkipService.class);
        svc.putExtra("code", c);
        svc.putExtra("data", d);
        return svc;
    }

    /**
     * 「OCR 恢复成功后自动切到红果漫剧」开关（默认开）。用户可在主界面关掉。
     */
    public static void setAutoSwitchEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_AUTO_SWITCH, on).apply();
    }

    public static boolean isAutoSwitchEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_SWITCH, true);
    }

    /** 设置切回目标包名（TARGET_AUTO / TARGET_SHORT_DRAMA / TARGET_COMIC） */
    public static void setSwitchTarget(Context ctx, String pkg) {
        if (pkg == null) pkg = TARGET_AUTO;
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_SWITCH_TARGET, pkg).apply();
    }

    /** 读取切回目标；默认 "auto"（跟随最近观看） */
    public static String getSwitchTarget(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getString(KEY_SWITCH_TARGET, TARGET_AUTO);
    }

    /** 控制台是否滚动显示 OCR 全文（默认开） */
    public static void setConsoleScroll(Context ctx, boolean on) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_CONSOLE_SCROLL, on).apply();
    }

    public static boolean isConsoleScroll(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getBoolean(KEY_CONSOLE_SCROLL, true);
    }
}
