package com.example.hongguoskipper;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public class MainActivity extends Activity {

    private TextView tvStatus;
    private View dotStatus;
    private Switch swOcr;
    private Switch swFloat;
    private Switch swAutoSwitch;
    private Switch swConsoleScroll;
    private RadioGroup rgSwitchTarget;
    private EditText etKeyword;
    private LinearLayout llKeywords;
    private static final int REQ_MEDIA_PROJECTION = 4001;
    private static final int REQ_OVERLAY = 4002;
    private static final String PREF_FLOAT = "float_console_on";
    /** onResume 同步 swOcr 显示状态时，抑制开关监听器误触发 */
    private boolean suppressOcrSync = false;
    /** onResume 同步 swFloat 显示状态时，抑制开关监听器误触发 */
    private boolean suppressFloatSync = false;
    /** 本次会话只自动弹一次录屏授权（用户拒绝后不再骚扰） */
    private boolean autoStartAttempted = false;

    /** 回到本 App 且 OCR 正常运行时，用户无操作一段时间后自动切回红果的定时器 */
    private final Handler returnHandler = new Handler(Looper.getMainLooper());
    private Runnable returnToHongguoRunnable = null;
    private long lastUserInteractMs = 0L;
    private static final long AUTO_RETURN_IDLE_MS = 6000L; // 无操作 6s 后切回红果

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // 由「OCR 停止自动恢复」拉起时，重置本会话的授权标记，让它再次自动弹录屏授权
        Intent launch = getIntent();
        if (launch != null && launch.getBooleanExtra("auto_recover", false)) {
            autoStartAttempted = false;
        }

        tvStatus = findViewById(R.id.tvStatus);
        dotStatus = findViewById(R.id.dotStatus);
        Button btnOpenSettings = findViewById(R.id.btnOpenSettings);
        swOcr = findViewById(R.id.swOcr);
        swFloat = findViewById(R.id.swFloat);

        // 唯一开关：截屏识别底部「上滑继续看短剧」-> 自动上滑
        swOcr.setOnCheckedChangeListener((b, checked) -> {
            if (suppressOcrSync) return;
            if (!checked) {
                // 用户主动关闭：清掉 token，避免「静默恢复」覆盖用户的关闭意图
                NotifyHelper.setAutoSkipWanted(this, false);
                ProjectionTokenStore.clearToken();
                stopService(new Intent(this, OcrSkipService.class));
                return;
            }
            // 前提 1：无障碍服务要开着（上滑手势由它执行）
            if (!isServiceEnabled()) {
                Toast.makeText(this, "请先开启无障碍服务（负责执行上滑），回来后再打开本开关",
                        Toast.LENGTH_LONG).show();
                swOcr.setChecked(false);
                openAccessibilitySettings();
                return;
            }
            // 前提 2：录屏授权（每次开启都要授权，系统限制）
            requestProjection();
        });

        btnOpenSettings.setOnClickListener(v -> openAccessibilitySettings());

        // OCR 一键开启按钮：不受开关同步状态影响，强制走一遍「检查无障碍 -> 录屏授权 -> 启动服务」
        findViewById(R.id.btnStartOcr).setOnClickListener(v -> startOcrManually());

        // 「恢复后自动切回红果」开关：控制静默恢复成功后是否自动拉起红果到前台
        swAutoSwitch = findViewById(R.id.swAutoSwitch);
        swAutoSwitch.setChecked(ProjectionTokenStore.isAutoSwitchEnabled(this));
        swAutoSwitch.setOnCheckedChangeListener((b, checked) ->
                ProjectionTokenStore.setAutoSwitchEnabled(this, checked));

        // 切回目标：跟随最近 / 红果短剧 / 红果漫剧
        rgSwitchTarget = findViewById(R.id.rgSwitchTarget);
        String target = ProjectionTokenStore.getSwitchTarget(this);
        if (ProjectionTokenStore.TARGET_SHORT_DRAMA.equals(target)) {
            ((RadioButton) findViewById(R.id.rbTargetShort)).setChecked(true);
        } else if (ProjectionTokenStore.TARGET_COMIC.equals(target)) {
            ((RadioButton) findViewById(R.id.rbTargetComic)).setChecked(true);
        } else {
            ((RadioButton) findViewById(R.id.rbTargetAuto)).setChecked(true);
        }
        rgSwitchTarget.setOnCheckedChangeListener((group, checkedId) -> {
            String pkg;
            if (checkedId == R.id.rbTargetShort) pkg = ProjectionTokenStore.TARGET_SHORT_DRAMA;
            else if (checkedId == R.id.rbTargetComic) pkg = ProjectionTokenStore.TARGET_COMIC;
            else pkg = ProjectionTokenStore.TARGET_AUTO;
            ProjectionTokenStore.setSwitchTarget(this, pkg);
            String label = checkedId == R.id.rbTargetShort ? "红果短剧"
                    : (checkedId == R.id.rbTargetComic ? "红果漫剧" : "跟随最近");
            Toast.makeText(this, "恢复后切回：" + label, Toast.LENGTH_SHORT).show();
        });

        // 自定义命中标签：添加 / 删除（✕），保存在 hg_skip_prefs，OCR 每帧实时读取
        etKeyword = findViewById(R.id.etKeyword);
        llKeywords = findViewById(R.id.llKeywords);
        findViewById(R.id.btnAddKeyword).setOnClickListener(v -> addCustomKeywords());
        rebuildKeywordRows();

        // 悬浮窗控制台开关：开启后实时显示运行状态；首次开启需授权「显示悬浮窗」
        swFloat.setOnCheckedChangeListener((b, checked) -> {
            if (suppressFloatSync) return;
            if (!checked) {
                setFloatPref(false);
                stopFloat();
                return;
            }
            setFloatPref(true);
            if (Settings.canDrawOverlays(this)) {
                startFloat();
            } else {
                requestOverlayPermission();
            }
        });

        // 「控制台滚动信息」开关：控制浮窗展开/最小化时是否滚动显示完整 OCR 文字
        swConsoleScroll = findViewById(R.id.swConsoleScroll);
        swConsoleScroll.setChecked(ProjectionTokenStore.isConsoleScroll(this));
        swConsoleScroll.setOnCheckedChangeListener((b, checked) -> {
            ProjectionTokenStore.setConsoleScroll(this, checked);
            Toast.makeText(this, checked ? "控制台已开启滚动信息" : "控制台已关闭滚动信息",
                    Toast.LENGTH_SHORT).show();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
        syncSwitch();
        syncFloat();
        dockFloatIfEnabled();
        maybeAutoStart();
        scheduleReturnToHongguo();
    }

    /**
     * 回到本 App 后自动切回红果：解决「OCR 正常运行、用户切回本 App 查看后一直停留」的问题。
     * 触发条件：OCR 正在运行 + 无障碍已开 + 自动切回开关开 + 有录屏 token + 用户无操作一段时间。
     * 用户正在触摸操作（改设置/加标签）时重置计时，不打断当前操作。
     */
    private void scheduleReturnToHongguo() {
        cancelReturnToHongguo();
        boolean sw = ProjectionTokenStore.isAutoSwitchEnabled(this);
        boolean ocr = OcrSkipService.isRunning();
        boolean acc = isServiceEnabled();
        Log.i("HGSkipper", "调度自动切回检查: 开关=" + sw + " OCR=" + ocr + " 无障碍=" + acc);
        // 注意：不依赖 hasToken —— OCR 服务在运行本身就证明录屏在授权态，
        // token 缓存可能因服务重建时机而短暂为空，不影响「回到 App 自动切回」。
        if (!sw || !ocr || !acc) return;
        lastUserInteractMs = System.currentTimeMillis();
        returnToHongguoRunnable = new Runnable() {
            @Override
            public void run() {
                long idle = System.currentTimeMillis() - lastUserInteractMs;
                if (idle < AUTO_RETURN_IDLE_MS) {
                    // 用户仍在操作，稍后再查
                    returnHandler.postDelayed(this, 1000);
                    return;
                }
                if (!OcrSkipService.isRunning()) return;
                Log.i("HGSkipper", "回到本 App 无操作 " + (idle / 1000) + "s，自动切回红果继续观看");
                HongguoLauncher.bringToFront(MainActivity.this);
                Toast.makeText(MainActivity.this, "已切回红果继续观看", Toast.LENGTH_SHORT).show();
                returnToHongguoRunnable = null;
            }
        };
        returnHandler.postDelayed(returnToHongguoRunnable, AUTO_RETURN_IDLE_MS);
    }

    private void cancelReturnToHongguo() {
        if (returnToHongguoRunnable != null) {
            returnHandler.removeCallbacks(returnToHongguoRunnable);
            returnToHongguoRunnable = null;
        }
    }

    /** 用户触摸屏幕时重置「无操作」计时，避免正在改设置被切走 */
    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        long now = System.currentTimeMillis();
        // 节流日志：距上次交互 >5s 才打印，避免刷屏
        if (now - lastUserInteractMs > 5000) {
            Log.i("HGSkipper", "检测到用户交互，重置自动切回计时");
        }
        lastUserInteractMs = now;
    }

    @Override
    protected void onPause() {
        super.onPause();
        cancelReturnToHongguo(); // 离开本 App（被切到后台）不再计时，避免打扰
    }

    /**
     * 重新打开 App：已开启的控制台一律收成最小化并固定在屏幕顶部。
     * 服务已在运行时 startForegroundService 只会再走一次 onStartCommand，同样生效。
     */
    private void dockFloatIfEnabled() {
        if (!Settings.canDrawOverlays(this)) return;
        if (!isFloatPrefOn() && !FloatingConsoleService.isRunning()) return;
        try {
            startForegroundService(new Intent(this, FloatingConsoleService.class)
                    .putExtra(FloatingConsoleService.EXTRA_DOCK_TOP, true));
        } catch (Exception ignored) { }
    }

    /**
     * 回到 App 时自动恢复 OCR：
     *  1) 有缓存 token（进程没死）→ 静默拉起，不弹授权框、不打断用户；
     *  2) 无缓存（被杀/重启）→ 才弹一次录屏授权。
     * 这样「频繁关闭」后回到 App 也能全自动恢复。
     */
    private void maybeAutoStart() {
        if (autoStartAttempted) return;
        if (OcrSkipService.isRunning()) return;
        if (!isServiceEnabled()) return; // 无障碍未开时先引导手动开启，不弹授权
        autoStartAttempted = true;
        if (ProjectionTokenStore.hasToken()) {
            Intent silent = ProjectionTokenStore.buildOcrStartIntent(this);
            silent.putExtra(OcrSkipService.EXTRA_SILENT_RECOVER, true);
            try {
                startForegroundService(silent);
                Toast.makeText(this, "已自动恢复 OCR（无需重新授权）", Toast.LENGTH_SHORT).show();
                return;
            } catch (Exception e) {
                // 静默失败则继续走授权流程
            }
        }
        requestProjection();
    }

    /**
     * OCR 一键开启：无论当前开关/服务状态如何，强制重新走一遍完整启动流程。
     * 1) 无障碍未开 -> 引导去开；2) 已在跑 -> 先停掉（恢复卡死的 OCR）；3) 弹录屏授权。
     */
    private void startOcrManually() {
        if (!isServiceEnabled()) {
            Toast.makeText(this, "请先开启无障碍服务，再点本按钮", Toast.LENGTH_LONG).show();
            openAccessibilitySettings();
            return;
        }
        if (OcrSkipService.isRunning()) {
            stopService(new Intent(this, OcrSkipService.class));
            Toast.makeText(this, "正在重新启动 OCR…", Toast.LENGTH_SHORT).show();
        }
        NotifyHelper.setAutoSkipWanted(this, true);
        // 重置本会话标记，确保这次一定弹出录屏授权
        autoStartAttempted = true;
        requestProjection();
    }

    private void requestProjection() {
        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm != null) {
            try {
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION);
            } catch (Exception e) {
                Toast.makeText(this, "无法发起录屏授权：" + e.getMessage(), Toast.LENGTH_LONG).show();
                syncSwitch();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                NotifyHelper.setAutoSkipWanted(this, true);
                NotifyHelper.cancelRecovery(this);
                // 缓存授权 token：后续 OCR 关闭可静默恢复，无需再点授权
                ProjectionTokenStore.save(resultCode, data);
                Intent svc = new Intent(this, OcrSkipService.class);
                svc.putExtra("code", resultCode);
                svc.putExtra("data", data);
                startForegroundService(svc);
                // OCR 已启动：自动把红果视频拉到前台，否则 OCR 对着本 App 屏幕会失效
                bringHongguoToFront();
                Toast.makeText(this, "已启动并切到红果视频", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "未授权录屏，功能未开启", Toast.LENGTH_SHORT).show();
            }
            // onActivityResult 先于 onResume 执行，这里手动同步开关显示
            syncSwitch();
        } else if (requestCode == REQ_OVERLAY) {
            if (Settings.canDrawOverlays(this)) {
                startFloat();
            } else {
                setFloatPref(false);
                Toast.makeText(this, "未授予悬浮窗权限，控制台未开启", Toast.LENGTH_SHORT).show();
            }
            syncFloat();
        }
    }

    private void startFloat() {
        try {
            startForegroundService(new Intent(this, FloatingConsoleService.class));
        } catch (Exception e) {
            Toast.makeText(this, "启动悬浮窗失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 启动 OCR 后，把红果（红果短剧 / 红果免费短剧 等，应用名含「红果」即可）一键拉到前台。
     * 否则用户停留在「红果跳广告」本 App 界面，OCR 识别不到广告页 → 表现为「OCR 失效」。
     */
    private void bringHongguoToFront() {
        // 统一走公共工具：尊重用户在「恢复后切回」里设置的 短剧/漫剧/跟随最近
        Log.i("HGSkipper", "bringHongguoToFront 调用，设置目标=" + ProjectionTokenStore.getSwitchTarget(this));
        HongguoLauncher.bringToFront(this);
    }

    /**
     * 构造拉起红果的 Intent。
     * 已知包优先用「实测可拉起的显式导出入口」—— 红果(com.phoenix.read)的 LAUNCHER 过滤带 data，
     * 导致 getLaunchIntentForPackage() 隐式解析失败（am -a MAIN -c LAUNCHER -p 也会 unable to resolve），
     * 但显式指定 Activity 组件一定能拉起。其它红果系包再走常规解析兜底。
     */
    private Intent buildLaunch(PackageManager pm, String pkg) {
        if (SkipAccessibilityService.HONGGUO_LAUNCH_PACKAGE.equals(pkg)) {
            // 直接用实测可拉起的显式导出组件；若组件名日后变更，resolveActivity 会失败再回退
            Intent explicit = explicitLauncher(pkg, "com.dragon.read.pages.splash.SplashActivity");
            if (explicit.resolveActivity(pm) != null) return explicit;
        }
        Intent g = pm.getLaunchIntentForPackage(pkg);
        if (g != null) return g;
        return resolveExportedLauncher(pm, pkg);
    }

    private Intent explicitLauncher(String pkg, String activity) {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_LAUNCHER);
        i.setClassName(pkg, activity);
        return i;
    }

    /** 显式解析目标包中「已导出」的 LAUNCHER 入口，避免拉起未导出/带 data 的 Activity 抛异常 */
    private Intent resolveExportedLauncher(PackageManager pm, String pkg) {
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

    /** 找出已安装的红果 App 包名：最近看过的主App(短剧/漫剧) > 固定短剧包 > 应用名含「红果」 */
    private String findHongguoPackage() {
        PackageManager pm = getPackageManager();
        // 1) 用户最近正在看的主 App（短剧或漫剧）优先，拉起它才符合用户意图
        String lastMain = SkipAccessibilityService.lastMainPkg();
        if (lastMain != null && !lastMain.isEmpty() && isInstalled(pm, lastMain)) return lastMain;
        // 2) 兜底固定短剧包
        String known = SkipAccessibilityService.HONGGUO_LAUNCH_PACKAGE;
        if (known != null && isInstalled(pm, known)) return known;
        try {
            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            for (ApplicationInfo ai : apps) {
                if (ai == null || ai.packageName == null) continue;
                // 本 App 名称就叫「红果跳广告」，必须排除，否则会把拉起操作指向自己
                if (ai.packageName.equals(getPackageName())) continue;
                CharSequence label = pm.getApplicationLabel(ai);
                if (label != null && label.toString().contains("红果")) {
                    return ai.packageName;
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private boolean isInstalled(PackageManager pm, String pkg) {
        try {
            pm.getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void stopFloat() {
        try {
            stopService(new Intent(this, FloatingConsoleService.class));
        } catch (Exception ignored) { }
    }

    private void requestOverlayPermission() {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivityForResult(i, REQ_OVERLAY);
        } catch (Exception e) {
            Toast.makeText(this, "请到系统设置-应用-红果跳广告-悬浮窗中手动授权",
                    Toast.LENGTH_LONG).show();
        }
    }

    private boolean isFloatPrefOn() {
        return getSharedPreferences("hg_skip_prefs", MODE_PRIVATE).getBoolean(PREF_FLOAT, false);
    }

    private void setFloatPref(boolean on) {
        getSharedPreferences("hg_skip_prefs", MODE_PRIVATE).edit()
                .putBoolean(PREF_FLOAT, on).apply();
    }

    /** 同步悬浮窗开关显示，并在偏好开启且已获权限但服务未起时自动拉起 */
    private void syncFloat() {
        suppressFloatSync = true;
        boolean running = FloatingConsoleService.isRunning();
        boolean pref = isFloatPrefOn();
        boolean canDraw = Settings.canDrawOverlays(this);
        swFloat.setChecked(running || (pref && canDraw));
        suppressFloatSync = false;
        if (pref && canDraw && !running) {
            startFloat();
        }
    }

    private void syncSwitch() {
        suppressOcrSync = true;
        swOcr.setChecked(OcrSkipService.isRunning());
        suppressOcrSync = false;
    }

    private void openAccessibilitySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Exception e) {
            Toast.makeText(this, "无法打开无障碍设置，请手动前往 系统设置-无障碍", Toast.LENGTH_LONG).show();
        }
    }

    private void refreshStatus() {
        boolean enabled = isServiceEnabled();
        boolean running = OcrSkipService.isRunning();
        if (running) {
            tvStatus.setText("● 自动跳广告运行中 —— 去红果看剧即可");
            tvStatus.setTextColor(0xFF2E7D32);
            dotStatus.getBackground().setTint(0xFF43A047);
        } else if (enabled) {
            tvStatus.setText("● 无障碍已就绪 —— 正在自动开启跳广告…");
            tvStatus.setTextColor(0xFFEF6C00);
            dotStatus.getBackground().setTint(0xFFFB8C00);
        } else {
            tvStatus.setText("○ 无障碍服务未开启 —— 请点击下方按钮开启");
            tvStatus.setTextColor(0xFFC62828);
            dotStatus.getBackground().setTint(0xFFE53935);
        }
    }

    /** 把输入框里的关键词（可一次输入多个，逗号/空格分隔）加入自定义命中标签 */
    private void addCustomKeywords() {
        List<String> words = CustomKeywords.load(this);
        List<String> add = CustomKeywords.parse(etKeyword.getText().toString());
        if (add.isEmpty()) {
            Toast.makeText(this, "请先输入关键词", Toast.LENGTH_SHORT).show();
            return;
        }
        int added = 0, dup = 0, overflow = 0;
        for (String w : add) {
            if (words.contains(w)) { dup++; continue; }
            if (words.size() >= CustomKeywords.MAX_COUNT) { overflow++; continue; }
            words.add(w);
            added++;
        }
        CustomKeywords.save(this, words);
        etKeyword.setText("");
        rebuildKeywordRows();
        StringBuilder msg = new StringBuilder("已添加 " + added + " 个标签");
        if (dup > 0) msg.append("，").append(dup).append(" 个重复跳过");
        if (overflow > 0) msg.append("，超过上限 ").append(CustomKeywords.MAX_COUNT).append(" 个");
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    /** 删除一个自定义命中标签 */
    private void deleteKeyword(String word) {
        List<String> words = CustomKeywords.load(this);
        words.remove(word);
        CustomKeywords.save(this, words);
        rebuildKeywordRows();
        Toast.makeText(this, "已删除「" + word + "」", Toast.LENGTH_SHORT).show();
    }

    /** 重建标签列表：每行 标签名 + ✕ 删除；空时显示占位提示 */
    private void rebuildKeywordRows() {
        if (llKeywords == null) return;
        llKeywords.removeAllViews();
        List<String> words = CustomKeywords.load(this);
        if (words.isEmpty()) {
            TextView hint = new TextView(this);
            hint.setText("暂无自定义标签");
            hint.setTextColor(0xFFBDBDBD);
            hint.setTextSize(12);
            hint.setPadding(0, dp8(), 0, 0);
            llKeywords.addView(hint);
            return;
        }
        for (String w : words) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp8(), 0, 0);

            TextView tvWord = new TextView(this);
            tvWord.setText("· " + w);
            tvWord.setTextColor(0xFF333333);
            tvWord.setTextSize(14);
            row.addView(tvWord, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView tvDel = new TextView(this);
            tvDel.setText("✕");
            tvDel.setTextColor(0xFFC62828);
            tvDel.setTextSize(14);
            tvDel.setTypeface(null, android.graphics.Typeface.BOLD);
            tvDel.setPadding(dp8(), dp8(), dp8(), dp8());
            tvDel.setOnClickListener(v -> deleteKeyword(w));
            row.addView(tvDel, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            llKeywords.addView(row, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private int dp8() {
        return (int) (8 * getResources().getDisplayMetrics().density);
    }

    /** 检查本 App 的无障碍服务是否已在系统中开启（兼容完整类名与 /.缩写 两种写法） */
    private boolean isServiceEnabled() {
        String enabled = Settings.Secure.getString(
                getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null || enabled.isEmpty()) return false;
        String full = getPackageName() + "/" + SkipAccessibilityService.class.getName();
        String shortName = getPackageName() + "/." + SkipAccessibilityService.class.getSimpleName();
        return enabled.contains(full) || enabled.contains(shortName);
    }
}
