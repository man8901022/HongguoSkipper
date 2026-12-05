package com.example.hongguoskipper;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * OCR（录屏识别）失效自动恢复 ——「静默优先」。
 *
 * 三级恢复策略（从最优到兜底）：
 *   1) 进程内缓存 token 仍在（最常见：服务被 stopSelf / 组件被系统停，但进程没死）
 *      → 直接用缓存 token startForegroundService 静默拉起 OCR，全程无用户操作；
 *        恢复成功后 OCR 服务内部会自动把红果切回前台。
 *   2) 缓存 token 已失效（系统终止录屏 / 进程被杀 / 重启手机）
 *      → 弹高优先级恢复通知 + 拉起主界面自动弹录屏授权，用户点一次「立即开始」即可。
 *   3) 用户已主动关闭自动跳广告 → 什么都不做。
 *
 * 防循环：同一次停止事件只尝试一次（sArmed 门闩），OCR 成功重启后 rearm() 重新武装，
 * 避免用户取消授权后被反复骚扰。
 */
public final class RecoveryHelper {
    private static final String TAG = "HGSkipper";
    /** 同一次停止事件只尝试一次；OCR 重启成功后 rearm() */
    private static volatile boolean sArmed = true;

    private RecoveryHelper() { }

    /** OCR 服务成功启动后调用，重新允许下一次自动恢复 */
    public static void rearm() {
        sArmed = true;
    }

    /**
     * OCR 意外停止时调用：先尝试静默恢复，失败再降级到通知 + 授权页。
     * @return true 表示本次执行了恢复动作（未武装或用户已关闭自动跳广告则返回 false）
     */
    public static boolean autoRecover(Context ctx, String title, String text) {
        if (!sArmed) return false;
        if (!NotifyHelper.isAutoSkipWanted(ctx)) return false;

        // ── 第 1 级：静默恢复（缓存 token 还在，无需用户操作）──
        Intent silent = ProjectionTokenStore.buildOcrStartIntent(ctx);
        if (silent != null) {
            silent.putExtra(OcrSkipService.EXTRA_SILENT_RECOVER, true);
            sArmed = false;
            Log.i(TAG, "静默恢复 OCR：用缓存 token 直接拉起（无需手动操作）");
            try {
                ctx.startForegroundService(silent);
                NotifyHelper.cancelRecovery(ctx);
                return true;
            } catch (Exception e) {
                Log.w(TAG, "静默恢复失败（后台启动受限？），降级到通知", e);
                // 静默失败也保持 armed=false，避免紧接着的通知恢复重复抖动；
                // 用户点通知恢复成功后由 onStartCommand rearm()。
            }
            NotifyHelper.showRecovery(ctx, title, text);
            launchMainForAuth(ctx);
            return true;
        }

        // ── 第 2 级：缓存失效，只能请用户重新授权 ──
        sArmed = false;
        Log.i(TAG, "缓存 token 已失效，弹通知请求用户重新授权: " + title);
        NotifyHelper.showRecovery(ctx, title, text);
        launchMainForAuth(ctx);
        return true;
    }

    /** 后台拉起主界面，由 onCreate 读到 auto_recover 标记自动弹录屏授权 */
    private static void launchMainForAuth(Context ctx) {
        try {
            Intent i = new Intent(ctx, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            i.putExtra("auto_recover", true);
            ctx.startActivity(i);
        } catch (Exception e) {
            Log.w(TAG, "后台拉起主界面失败（可能被系统限制），用户可点通知恢复", e);
        }
    }
}
