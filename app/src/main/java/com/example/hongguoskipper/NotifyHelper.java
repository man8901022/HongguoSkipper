package com.example.hongguoskipper;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * 统一「失效恢复」通知：当无障碍被系统收回、或录屏被系统杀掉时，
 * 弹一条可点击的通知，点一下打开主界面即可重新开启（把「重开无障碍」变成一次点击）。
 *
 * 同时也用 SharedPreferences 记录「用户是否希望自动跳广告」，供各组件判断是否需要唤醒。
 */
public final class NotifyHelper {
    public static final String RECOVERY_CHANNEL_ID = "hg_skipper_recovery";
    public static final int RECOVERY_NOTIF_ID = 2001;

    public static void showRecovery(Context ctx, String title, String text) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = nm.getNotificationChannel(RECOVERY_CHANNEL_ID);
            if (ch == null) {
                ch = new NotificationChannel(RECOVERY_CHANNEL_ID, "跳广告失效恢复",
                        NotificationManager.IMPORTANCE_HIGH);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
        Intent intent = new Intent(ctx, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, intent, flags);

        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(ctx, RECOVERY_CHANNEL_ID)
                : new Notification.Builder(ctx);
        // API 29+ 用全屏意图：OCR 意外停止时可直接横幅/亮屏弹出，点一下即恢复
        if (Build.VERSION.SDK_INT >= 29) {
            b.setFullScreenIntent(pi, true);
        }
        Notification n = b.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setOngoing(false)
                .build();
        try {
            nm.notify(RECOVERY_NOTIF_ID, n);
        } catch (Exception ignored) { }
    }

    public static void cancelRecovery(Context ctx) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            try {
                nm.cancel(RECOVERY_NOTIF_ID);
            } catch (Exception ignored) { }
        }
    }

    public static void setAutoSkipWanted(Context ctx, boolean wanted) {
        SharedPreferences sp = ctx.getSharedPreferences("hg_skip_prefs", Context.MODE_PRIVATE);
        sp.edit().putBoolean("auto_skip", wanted).apply();
    }

    public static boolean isAutoSkipWanted(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("hg_skip_prefs", Context.MODE_PRIVATE);
        return sp.getBoolean("auto_skip", false);
    }
}
