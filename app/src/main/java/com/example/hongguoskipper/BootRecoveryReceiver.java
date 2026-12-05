package com.example.hongguoskipper;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机完成 / 应用更新后，若用户此前开启过自动跳广告，弹一条恢复通知，
 * 提醒重新打开 App 恢复（系统会收回无障碍与录屏授权，无法自动重开）。
 */
public class BootRecoveryReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if ((Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action))
                && NotifyHelper.isAutoSkipWanted(context)) {
            NotifyHelper.showRecovery(context, "红果跳广告：需重新开启",
                    "开机/更新后请打开 App 恢复自动跳广告");
        }
    }
}
