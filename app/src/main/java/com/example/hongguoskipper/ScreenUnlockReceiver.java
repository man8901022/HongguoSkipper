package com.example.hongguoskipper;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 解锁后自动恢复 OCR。
 *
 * 背景：MIUI/HyperOS 在锁屏/息屏时常掐断 MediaProjection（系统录屏授权），
 * 触发 OcrSkipService 的 onStop -> stopSelf()。RecoveryHelper 用的是「一次性门闩」sArmed，
 * 锁屏时消耗掉门闩并试图后台拉起主界面弹录屏授权——但锁屏下系统权限弹窗无法显示，
 * 于是解锁后 sArmed 仍为 false，无障碍看门狗再检测到 OCR 没跑也不会再恢复，
 * 最终只能手动回 App 重开。这就是「OCR 老是自己关闭、又没人提醒」的根因。
 *
 * 本接收器在用户「解锁」(ACTION_USER_PRESENT，仅解锁后触发，锁屏时不响) 时：
 *   1) RecoveryHelper.rearm() 重新武装门闩，解除「一次后不再恢复」的卡死；
 *   2) 若 OCR 未运行且用户仍想自动跳广告，立即触发恢复
 *      （弹高优通知 + 拉起主界面自动弹录屏授权，用户点一次「立即开始」即可）。
 *
 * 挂载在持久运行的无障碍服务里（OcrSkipService 在 MediaProjection 被收时已经死了，
 * 不能挂它身上），由 AccessibilityService 动态注册/反注册。
 */
public class ScreenUnlockReceiver extends BroadcastReceiver {
    private static final String TAG = "HGSkipper";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        if (!Intent.ACTION_USER_PRESENT.equals(intent.getAction())) return;

        // OCR 还在跑，无需恢复（避免解锁瞬间误触发）
        if (OcrSkipService.isRunning()) return;
        // 用户已主动关闭自动跳广告，不要骚扰
        if (!NotifyHelper.isAutoSkipWanted(context)) return;

        // 重新武装：解锁意味着上次锁屏消耗的「一次性」门闩应当重置
        RecoveryHelper.rearm();
        Log.i(TAG, "解锁检测到 OCR 未运行，触发自动恢复");
        RecoveryHelper.autoRecover(context,
                "红果跳广告：录屏已停止",
                "点此恢复自动跳广告（弹授权后点「立即开始」）");
    }
}
