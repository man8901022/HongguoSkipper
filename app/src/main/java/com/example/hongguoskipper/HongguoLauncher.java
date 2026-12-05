package com.example.hongguoskipper;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.Log;

import java.util.List;

/**
 * 把红果 App 拉到前台的公共工具（从 MainActivity 抽出，供 OCR 服务 / 看门狗在
 * 「静默恢复成功后」自动调用，实现「恢复完成自动切回红果」，用户无需手动切 App）。
 *
 * 选包优先级：
 *   1) 用户设置的目标（ProjectionTokenStore.getSwitchTarget）：红果短剧 / 红果漫剧强制指定；
 *   2) "auto"（默认）：最近看过的主 App（短剧 com.phoenix.read / 漫剧 com.kylin.read）；
 *   3) 固定短剧包 com.phoenix.read；
 *   4) 应用名含「红果」的已安装 App。
 */
public final class HongguoLauncher {
    private static final String TAG = "HGSkipper";

    private HongguoLauncher() { }

    /**
     * 恢复/启动成功后自动切回红果：读取用户设置的目标。
     *  - 设置为具体包（短剧/漫剧）→ 强制拉起该 App；
     *  - 默认 auto → 跟随最近看过的主 App（含漫剧），找不到再兜底。
     */
    public static void bringToFront(Context ctx) {
        String target = ProjectionTokenStore.getSwitchTarget(ctx);
        if (ProjectionTokenStore.TARGET_AUTO.equals(target)) {
            bringToFront(ctx, null);
        } else {
            bringToFront(ctx, target);
        }
    }

    /**
     * @param preferPkg 指定优先拉起的包（可为空）。恢复场景若用户明确要看漫剧，
     *                  传入 "com.kylin.read"；为空则按最近看过的主 App / 默认短剧。
     */
    public static void bringToFront(Context ctx, String preferPkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            String pkg = pickPackage(ctx, pm, preferPkg);
            Log.i(TAG, "bringToFront 目标包=" + pkg + " prefer=" + preferPkg);
            if (pkg == null) {
                Log.w(TAG, "未找到已安装的红果（短剧/漫剧）App");
                return;
            }
            Intent launch = buildLaunch(pm, pkg);
            if (launch == null) {
                Log.w(TAG, "未找到红果的启动入口: " + pkg);
                return;
            }
            // 关键：只用 NEW_TASK，绝不加 FLAG_ACTIVITY_REORDER_TO_FRONT。
            // REORDER_TO_FRONT 若在栈里找不到 SplashActivity（启动后通常已 finish）就会新建它并压到
            // 栈顶 → 红果从启动页重新进主页/观看历史，表现就是「切回后回到历史界面而不是正在播的视频」。
            // 系统 launch intent 指向该 App 的 task 根组件，配 NEW_TASK 会把**已有 task 原样切到前台**，
            // 保留栈顶正在播放的视频页（等同用户点桌面图标恢复 App）。
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(launch);
            Log.i(TAG, "已切回红果前台(保留播放页): " + pkg + " component=" + launch.getComponent());
        } catch (Exception e) {
            Log.w(TAG, "拉起红果失败", e);
        }
    }

    /** 选包：指定 > 最近主App > 固定短剧包 > 名称含「红果」 */
    public static String pickPackage(Context ctx, PackageManager pm, String preferPkg) {
        if (preferPkg != null && !preferPkg.isEmpty() && isInstalled(pm, preferPkg)) {
            return preferPkg;
        }
        String lastMain = SkipAccessibilityService.lastMainPkg();
        if (lastMain != null && !lastMain.isEmpty() && isInstalled(pm, lastMain)) return lastMain;
        String known = SkipAccessibilityService.HONGGUO_LAUNCH_PACKAGE;
        if (known != null && isInstalled(pm, known)) return known;
        try {
            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            for (ApplicationInfo ai : apps) {
                if (ai == null || ai.packageName == null) continue;
                if (ai.packageName.equals(ctx.getPackageName())) continue; // 排除本 App
                CharSequence label = pm.getApplicationLabel(ai);
                if (label != null && label.toString().contains("红果")) return ai.packageName;
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** 供 MainActivity 复用的默认选包（最近主App > 短剧 > 名称含红果） */
    public static String findHongguoPackage(Context ctx) {
        return pickPackage(ctx, ctx.getPackageManager(), null);
    }

    private static Intent buildLaunch(PackageManager pm, String pkg) {
        // 首选系统标准 launch intent：它带 FLAG_ACTIVITY_NEW_TASK + RESET_TASK_IF_NEEDED 语义，
        // 系统会把该 App **已有的 task 原样切到前台**（保留栈顶正在播放的视频页），
        // 而不是走 SplashActivity 重新进主页/观看历史。这才是「切回正在看的视频」的正确方式。
        Intent g = pm.getLaunchIntentForPackage(pkg);
        if (g != null) return g;
        // 系统 launch intent 解析不到时，再找导出的 LAUNCHER Activity
        Intent exported = resolveExportedLauncher(pm, pkg);
        if (exported != null) return exported;
        // 最后兜底：历史硬编码的 SplashActivity（仅上面都失败时用，可能回到主页）
        if (SkipAccessibilityService.HONGGUO_LAUNCH_PACKAGE.equals(pkg)) {
            Intent explicit = explicitLauncher(pkg, "com.dragon.read.pages.splash.SplashActivity");
            if (explicit.resolveActivity(pm) != null) return explicit;
        }
        return null;
    }

    private static Intent explicitLauncher(String pkg, String activity) {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_LAUNCHER);
        i.setClassName(pkg, activity);
        return i;
    }

    private static Intent resolveExportedLauncher(PackageManager pm, String pkg) {
        Intent base = new Intent(Intent.ACTION_MAIN);
        base.addCategory(Intent.CATEGORY_LAUNCHER);
        base.setPackage(pkg);
        List<ResolveInfo> list = pm.queryIntentActivities(base, 0);
        if (list == null) return null;
        for (ResolveInfo ri : list) {
            if (ri.activityInfo != null && ri.activityInfo.exported) {
                return explicitLauncher(ri.activityInfo.packageName, ri.activityInfo.name);
            }
        }
        return null;
    }

    private static boolean isInstalled(PackageManager pm, String pkg) {
        try {
            pm.getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
