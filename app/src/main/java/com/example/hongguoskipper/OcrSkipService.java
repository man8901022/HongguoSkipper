package com.example.hongguoskipper;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

/**
 * 唯一功能：识别「广告」=> 自动跳过。
 *
 * 关键：底部「上滑继续观看短剧」这类提示在**正常播放时也会出现**，单看底部文字必然误跳。
 * 因此判定需要**两个信号同时成立**：
 *   1) 右上角出现广告专属标识「广告」；
 *   2) 底部出现上滑提示（「上滑/滑动」+「短剧/观看」等）或「跳过」按钮。
 *
 * - MediaProjection 每 1s 截一帧，ML Kit 中文 OCR（bundled 离线模型）分别识别
 *   右上角标签区 + 主识别区（屏幕 35%~100%）；
 * - 自定义命中标签：用户在 App 内自行添加关键词（CustomKeywords），主识别区文本或右上角
 *   文本包含任一标签即按广告处理（主识别区→上滑，右上→视为广告标识），改完立即生效；
 * - 直播带货信息流广告：无「广告」标签、无上滑提示，靠同帧命中 ≥2 个电商特征词判定；
 * - 截帧自愈：旋屏 / 分屏后 VirtualDisplay 可能停止推帧，连续数帧取不到画面即整条重建，
 *   OCR 回调超时则放弃本帧；心跳会打印「最近识别=N秒前 ⚠识别停滞」便于定位；
 * - 本 App 在前台时整帧跳过 OCR：本 App 包名含 "hongguo" 会被前台白名单模糊匹配误判，
 *   且界面使用说明里就有「上滑继续看短剧」文字，不排除就会自己对自己注入上滑手势；
 * - 命中后：上滑类广告注入上滑手势，纯「跳过」按钮则点按该按钮坐标；
 * - 仅红果前台时截屏，其他情况自动跳过省电；
 * - 权限要求：每次开启需用户授权录屏（系统限制，无法绕过）
 */
public class OcrSkipService extends Service {

    private static final String TAG = "HGSkipper";
    /** 命中专用 TAG：logcat 里只看命中详情用 `adb logcat -s HGSkipperHit` */
    private static final String TAG_HIT = "HGSkipperHit";
    private static final String CHANNEL_ID = "hg_skipper_ocr";
    private static final int NOTIF_ID = 1002;
    /** 截屏识别间隔（越短发现广告越快，但更耗电） */
    private static final long CAPTURE_INTERVAL_MS = 1000;
    /** 命中后的触发冷却（防止连续识别到同一广告反复上滑；太短会连滑，太长失败重试慢） */
    private static final long HIT_COOLDOWN_MS = 5000;
    /**
     * 截帧尺寸自适应：取屏幕宽度（上限内），保证右上角小号「广告」标签也能被 OCR 看清。
     */
    private static final int CAPTURE_MIN_WIDTH = 720;
    private static final int CAPTURE_MAX_WIDTH = 1440;

    /**
     * 主识别区：屏幕 2%~100%（原来 10%~100%，更早 35%~100%）。
     * 关键：红果「漫剧」的信息流广告把「↑上滑继续观看短剧」提示条放在屏幕顶部约 4% 处
     * （就在状态栏下方），10% 起点会把它整条裁掉 → 上滑词恒为 false、广告跳不过。
     * 降到 2% 同时覆盖：
     *   · 顶部「↑上滑继续观看短剧/漫剧」提示条（约 4%）；
     *   · 右上角半透明「广告」标签（约 4%~8%）；
     *   · 直播带货信息流广告中部标识（直播中/进入直播/点击进入直播间等）；
     *   · 自定义命中标签所在的整块广告卡片。
     * 命中仍依赖「精确短语」或「上滑词+内容词」组合，正常剧情文字不会误触发。
     */
    private static final float CROP_TOP_RATIO_PHONE = 0.02f;
    /** 平板/横屏：状态栏略高，起点略低但同样覆盖顶部提示条 */
    private static final float CROP_TOP_RATIO_TABLET = 0.02f;
    private static final float CROP_BOTTOM_RATIO = 1.0f;

    /** 右上角「广告」标签区域（占屏幕比例）——广告专属标识，正常播放没有 */
    private static final float AD_LABEL_SIDE_RATIO = 0.50f;   // 只取右半侧
    private static final float AD_LABEL_HEIGHT_RATIO = 0.15f; // 顶部 15%

    /** 底部「上滑继续观看短剧/漫剧」精确/近似文案（高置信） */
    private static final String[] OCR_HIT_EXACT = {
            "上滑继续观看短剧", "上滑继续看短剧", "继续观看短剧", "继续看短剧",
            "上滑继续观看漫剧", "上滑继续看漫剧", "继续观看漫剧", "继续看漫剧",
            "上滑继续观看漫画", "上滑继续看漫画", "继续观看漫画",
            "上滑继续观看", "上滑继续看", "上滑继续", "上滑观看短剧", "上滑看短剧",
    };
    /** 上滑类动作词：底部同时出现「上滑/滑动」+「内容词」才算数 */
    private static final String[] OCR_SWIPE_WORDS = {"上滑", "滑动"};
    private static final String[] OCR_CONTENT_WORDS = {
            "短剧", "看剧", "观看", "剧集", "视频", "漫剧", "漫画", "看漫"
    };
    /** 显式「跳过」按钮（无上滑提示时点按它；不含「关闭」以免误点弹幕/通知等） */
    private static final String[] OCR_DISMISS_WORDS = {"跳过"};

    /**
     * 直播带货信息流广告的「行动号召按钮」文案（高置信、单条命中即上滑）。
     * 这类按钮出现在广告卡片底部（如橙色大按钮「进入直播」），正片剧情里绝不会有，
     * 因此无需像 LIVE_AD_WORDS 那样要求 ≥2 词组合，单条即可判定为广告。
     * 上一版漏跳根因：词表只有「点击进入直播间/直播中」，OCR 读到的是「进入直播」，不含子串，恒不命中。
     */
    private static final String[] LIVE_ACTION_WORDS = {
            "进入直播", "进入直播间", "立即进入直播", "进直播间",
            "进入小黄车", "去直播间", "看直播", "抢先看", "立即观看"
    };

    /**
     * 直播带货类信息流广告特征词。这类卡片既没有右上角「广告」标签，也没有
     * 「上滑继续看短剧」提示，靠同帧命中 ≥2 个不同特征词判定，避免短剧字幕里
     * 单个「直播 / 购买」字样误触发上滑。词表内不放互为子串的词，防止一个短语被算两次。
     */
    private static final String[] LIVE_AD_WORDS = {
            "直播中", "讲解中", "点击进入直播间", "正在直播", "万人复购",
            "消费券", "优惠券", "已售", "立即购买", "去购买", "去抢购",
            "领券", "限时抢购", "小黄车", "购物车",
    };
    private static final int LIVE_AD_MIN_HITS = 2;

    /** 连续取不到图像的帧数上限：超过就重建 VirtualDisplay（旋屏后 MIUI 常停止推帧） */
    private static final int MAX_EMPTY_FRAMES = 4;
    /** 单帧 OCR 回调超时：超时放弃本帧，避免等待永远不返回的回调 */
    private static final long OCR_TIMEOUT_MS = 3000;

    /**
     * 悬浮控制台文字特征词。MediaProjection 截屏会把浮在红果之上的控制台一起截进去，
     * 而控制台里恰好显示「最近动作：上滑 ✓」——若不过滤，"上滑"会和剧情字幕里的
     * "观看/短剧"跨块拼在一起，被宽松的「上滑+内容词」组合误判为广告，导致正常播放时
     * 每隔一个冷却周期就误跳一集（用户反馈"还没看完就跳了/时机不对"）。
     * 判定前按文本块整块剔除含这些特征词的内容。
     */
    private static final String[] CONSOLE_MARKERS = {
            "控制台", "无障碍", "最近动作", "最近OCR", "OCR识别",
            "红果前台", "前台包名", "透明度", "滚动显示", "打开App", "关闭浮窗", "红果跳广告"
    };

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private HandlerThread captureThread;
    private Handler captureHandler;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private TextRecognizer recognizer;
    private int captureW;
    private int captureH;
    private float cropTopRatio = CROP_TOP_RATIO_PHONE;
    private boolean tabletMode = false;
    private long lastHitTime = 0L;
    /** 连续多少帧 acquireLatestImage 返回 null */
    private int emptyFrameCount = 0;
    /** 最近一次 onOcrCombined 完成时间（uptimeMillis），用于心跳暴露「识别是否停滞」 */
    private long lastOcrDoneTime = 0L;
    /** 「本App在前台跳过OCR」日志只打一次，避免每秒刷屏 */
    private boolean selfForegroundLogged = false;
    /** 最近一次截帧时，底部裁剪区域在「整帧」中的上边界（用于把 OCR 坐标映射回屏幕） */
    private int lastCropTopCapturePx = 0;
    private volatile boolean running = false;

    private static volatile OcrSkipService sInstance;
    private static volatile boolean sRunning = false;

    /**
     * MediaProjection 世代号：每次成功拿到 projection 就自增。
     * 静默恢复时会重建新的 projection，旧 projection 的 onStop 回调可能延迟到达，
     * 若不按世代号拦截，旧回调会误清掉新 token / 误停新服务（表现为「恢复后又关了」）。
     */
    private int projectionEpoch = 0;
    /** 本次是否由「静默恢复」拉起（用于恢复成功后自动切红果） */
    private boolean silentRecover = false;

    public static final String EXTRA_SILENT_RECOVER = "silent_recover";

    /** 供 App 界面判断服务是否在跑（同步开关显示用） */
    public static boolean isRunning() {
        return sRunning;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        startAsForeground();
        recognizer = TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());

        // 设备自适应：平板最小宽度 ≥600dp 视为平板，加大识别区域
        tabletMode = getResources().getConfiguration().smallestScreenWidthDp >= 600;
        cropTopRatio = tabletMode ? CROP_TOP_RATIO_TABLET : CROP_TOP_RATIO_PHONE;

        int screenW = getResources().getDisplayMetrics().widthPixels;   // 当前方向下的屏幕宽
        int screenH = getResources().getDisplayMetrics().heightPixels;  // 当前方向下的屏幕高
        captureW = computeCaptureWidth(screenW);
        captureH = Math.max(1, Math.round(screenH * (captureW / (float) screenW)));

        captureThread = new HandlerThread("OcrCapture");
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());
        Log.i(TAG, "OCR 服务已创建 设备=" + (tabletMode ? "平板" : "手机")
                + " 屏幕=" + screenW + "x" + screenH
                + " 截帧 " + captureW + "x" + captureH
                + "（识别右上角「广告」标签 + 底部 " + (int) (cropTopRatio * 100) + "%~"
                + (int) (CROP_BOTTOM_RATIO * 100) + "% 上滑提示）");
    }

    /** 截帧宽度：取屏幕宽度并限制在 [MIN, MAX]，保证小号「广告」标签可识别 */
    private static int computeCaptureWidth(int screenW) {
        return Math.max(CAPTURE_MIN_WIDTH, Math.min(CAPTURE_MAX_WIDTH, screenW));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 已在运行：只刷新 intent 意图，不重复初始化投影（否则会双重截帧）
        if (running) {
            if (intent != null) {
                // 已在跑但仍带新授权 data：补存 token，保证后续静默恢复可用
                Intent d = intent.getParcelableExtra("data");
                int c = intent.getIntExtra("code", -1);
                if (d != null && c != -1) ProjectionTokenStore.save(c, d);
                if (intent.getBooleanExtra(EXTRA_SILENT_RECOVER, false)) silentRecover = true;
            }
            return START_STICKY;
        }
        int code = -1;
        Intent data = null;
        if (intent != null) {
            code = intent.getIntExtra("code", -1);
            data = intent.getParcelableExtra("data");
            silentRecover = intent.getBooleanExtra(EXTRA_SILENT_RECOVER, false);
        }

        // 关键：intent 没带 data（服务被系统用 START_STICKY 重启 / 看门狗静默拉起）
        // 时用进程内缓存的 token 重建，全程无需用户再点授权。
        if (data == null && ProjectionTokenStore.hasToken()) {
            code = ProjectionTokenStore.code();
            data = ProjectionTokenStore.data();
            silentRecover = true;
            Log.i(TAG, "使用缓存录屏 token 静默重建 OCR（无需用户重新授权）");
        }
        if (data == null) {
            Log.w(TAG, "无可用录屏授权 token（进程被杀/系统终止录屏），停止并请求恢复");
            stopSelf();
            if (NotifyHelper.isAutoSkipWanted(this)) {
                NotifyHelper.showRecovery(this, "红果跳广告：录屏授权已失效",
                        "点此重新授权（系统限制，重启后需确认一次）");
            }
            return START_NOT_STICKY;
        }
        try {
            MediaProjectionManager mpm =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            MediaProjection mp = mpm.getMediaProjection(code, data);
            if (mp == null) throw new IllegalStateException("getMediaProjection returned null");
            projection = mp;
            // 保存 token：本次授权成功后，后续任意关闭都能静默恢复
            ProjectionTokenStore.save(code, data);
        } catch (Exception e) {
            Log.w(TAG, "获取 MediaProjection 失败", e);
            ProjectionTokenStore.clearToken();
            stopSelf();
            if (NotifyHelper.isAutoSkipWanted(this)) {
                NotifyHelper.showRecovery(this, "红果跳广告：录屏已失效",
                        "点此重新授权后自动切回红果");
            }
            return START_NOT_STICKY;
        }
        final int myEpoch = ++projectionEpoch;
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                // 只处理「当前世代」的终止：静默恢复重建后，旧 projection 的延迟 onStop
                // 不得清掉新 token / 停掉新服务。
                if (myEpoch != projectionEpoch) {
                    Log.i(TAG, "收到旧 projection 的终止回调（已重建，忽略）");
                    return;
                }
                Log.i(TAG, "录屏被系统/用户终止，OCR 服务停止");
                ProjectionTokenStore.clearToken(); // token 真失效，必须清，避免反复静默失败
                // 系统终止属于真正失效：无法静默，走通知 + 授权页（用户点一次即可）
                if (NotifyHelper.isAutoSkipWanted(OcrSkipService.this)) {
                    RecoveryHelper.autoRecover(OcrSkipService.this, "红果跳广告：录屏已停止",
                            "点此恢复（授权后自动切回红果）");
                }
                stopSelf();
            }
        }, mainHandler);

        imageReader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2);
        virtualDisplay = projection.createVirtualDisplay("HGOcr",
                captureW, captureH, getResources().getDisplayMetrics().densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(), null, captureHandler);

        running = true;
        sRunning = true;
        StatusBus.ocrRunning = true;
        RecoveryHelper.rearm(); // OCR 成功重启，重新允许下一次「停止后自动恢复」
        NotifyHelper.cancelRecovery(this); // 恢复成功，撤掉之前的失效通知
        mainHandler.removeCallbacks(captureLoop);
        mainHandler.postDelayed(captureLoop, CAPTURE_INTERVAL_MS);
        Log.i(TAG, "OCR 跳广告已启动（每 " + CAPTURE_INTERVAL_MS / 1000 + "s 检查一次底部广告提示）"
                + (silentRecover ? " [静默恢复]" : ""));
        if (!SkipAccessibilityService.isConnected()) {
            Log.w(TAG, "启动时发现无障碍服务未连接，弹恢复通知");
            NotifyHelper.showRecovery(this, "红果跳广告：无障碍未开启",
                    "点此打开设置重新开启「红果跳广告服务」");
        }

        // 静默恢复成功后，自动把红果切回前台（默认最近看过的主App，含漫剧），
        // 实现「关闭后全自动恢复 + 自动切红果，无需手动操作」。
        if (silentRecover && ProjectionTokenStore.isAutoSwitchEnabled(this)) {
            mainHandler.postDelayed(() -> {
                if (running) {
                    Log.i(TAG, "静默恢复完成，自动切回红果前台（可在主界面关闭此行为）");
                    HongguoLauncher.bringToFront(getApplicationContext());
                }
            }, 800);
        }
        silentRecover = false;
        // 返回 STICKY：服务若被系统回收会被自动重建，重建时 intent 无 data，
        // 由上面的「缓存 token」分支静默恢复，无需用户操作。
        return START_STICKY;
    }

    private final Runnable captureLoop = new Runnable() {
        private int tick = 0;

        @Override
        public void run() {
            tick++;
            try {
                adaptCaptureSize();
                captureAndRecognize();
            } catch (Exception e) {
                Log.w(TAG, "capture error", e);
            }
            // 心跳：每 10s 必打一条，用于在 Logcat 确认服务活着、各环节状态
            if (tick % 5 == 0) {
                boolean accOk = SkipAccessibilityService.isConnected();
                String fgPkg = SkipAccessibilityService.currentForegroundPkg();
                boolean fg = SkipAccessibilityService.isHongguoForeground();
                long ageSec = lastOcrDoneTime <= 0 ? -1
                        : (SystemClock.uptimeMillis() - lastOcrDoneTime) / 1000;
                Log.i(TAG, "心跳: OCR运行中 | 无障碍=" + (accOk ? "已连接" : "未连接!")
                        + " | 红果前台=" + (fg ? "是(开始识别)" : "否(等待中)")
                        + " | 前台包名=" + (fgPkg.isEmpty() ? "<空>" : fgPkg)
                        + " | 最近识别=" + (ageSec < 0 ? "无" : ageSec + "s前")
                        + (fg && ageSec > 8 ? " ⚠识别停滞" : ""));
                if (!accOk) {
                    Log.w(TAG, "心跳警告: 无障碍服务未开启，即使识别到广告也无法上滑！请到系统设置开启「红果跳广告服务」");
                    if (NotifyHelper.isAutoSkipWanted(OcrSkipService.this)) {
                        NotifyHelper.showRecovery(OcrSkipService.this, "红果跳广告：无障碍已断开",
                                "点此重新开启「红果跳广告服务」");
                    }
                } else {
                    NotifyHelper.cancelRecovery(OcrSkipService.this);
                }
            }
            if (running) {
                mainHandler.postDelayed(this, CAPTURE_INTERVAL_MS);
            }
        }
    };

    /**
     * 平板/横竖屏自适应：屏幕尺寸（旋转、折叠展开、分屏）变化时，
     * 重新计算截帧尺寸并复用同一个 MediaProjection 重建 VirtualDisplay 表面。
     */
    private void adaptCaptureSize() {
        if (!running || projection == null || virtualDisplay == null) return;
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int newW = computeCaptureWidth(screenW);
        int newH = Math.max(1, Math.round(screenH * (newW / (float) screenW)));
        if (newW == captureW && newH == captureH) return;

        captureW = newW;
        captureH = newH;
        rebuildVirtualDisplay(newW, newH,
                "屏幕尺寸变化（" + screenW + "x" + screenH + "），截帧自适应");
    }

    /**
     * 完整重建 VirtualDisplay + ImageReader。
     *
     * 旧实现用 setSurface()/resize() 原地换表面：实测在 MIUI 旋屏后会**停止推帧**，
     * 表现为心跳还在跳「红果前台=是(开始识别)」，但 acquireLatestImage() 永远返回 null，
     * 控制台的「最近OCR」时间戳冻结在旋屏那一刻，看起来像「识别了没命中」，其实是根本没识别。
     * 改成 release + createVirtualDisplay 整条链路重建，可稳定恢复。
     */
    private void rebuildVirtualDisplay(int w, int h, String reason) {
        if (!running || projection == null) return;
        ImageReader newReader = null;
        try {
            VirtualDisplay oldVd = virtualDisplay;
            ImageReader oldReader = imageReader;
            newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            VirtualDisplay newVd = projection.createVirtualDisplay("HGOcr",
                    w, h, getResources().getDisplayMetrics().densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    newReader.getSurface(), null, captureHandler);
            virtualDisplay = newVd;
            imageReader = newReader;
            newReader = null; // 所有权已移交，异常时不再重复 close
            if (oldVd != null) oldVd.release();
            if (oldReader != null) oldReader.close();
            emptyFrameCount = 0;
            Log.i(TAG, reason + "，已重建 VirtualDisplay " + w + "x" + h);
        } catch (Exception e) {
            if (newReader != null) {
                try { newReader.close(); } catch (Exception ignored) { }
            }
            Log.w(TAG, "rebuildVirtualDisplay failed", e);
        }
    }

    private void captureAndRecognize() {
        if (!running || projection == null) return;
        // 硬闸：本 App 自己在前台时绝不截屏识别。
        // 本 App 界面的使用说明里就写着「上滑继续看短剧」，识别后会对自己注入上滑手势（历史误滑）。
        if (SkipAccessibilityService.isSelfForeground()) {
            if (selfForegroundLogged) {
                StatusBus.hongguoForeground = false;
                return;
            }
            selfForegroundLogged = true;
            StatusBus.hongguoForeground = false;
            Log.i(TAG, "前台=本App，暂停 OCR（避免自识别/自滑动）");
            return;
        }
        selfForegroundLogged = false;
        // 省电：只有红果在前台才截屏识别
        if (!SkipAccessibilityService.isHongguoForeground()) {
            StatusBus.hongguoForeground = false;
            return;
        }
        StatusBus.hongguoForeground = true;
        StatusBus.foregroundPkg = SkipAccessibilityService.currentForegroundPkg();

        Image image = null;
        try {
            image = imageReader.acquireLatestImage();
        } catch (Exception e) {
            Log.w(TAG, "acquireLatestImage failed", e);
        }
        if (image == null) {
            // 无帧不能静默吞掉：旋屏/分屏/录屏被降权后 VirtualDisplay 会停止推帧，
            // 连续几帧取不到就整条重建，否则 OCR 永远停在上一次结果。
            if (++emptyFrameCount >= MAX_EMPTY_FRAMES) {
                Log.w(TAG, "连续 " + emptyFrameCount + " 帧取不到画面（VirtualDisplay 停止推帧），重建");
                rebuildVirtualDisplay(captureW, captureH, "截帧无画面");
            }
            return;
        }
        emptyFrameCount = 0;

        final Bitmap full = imageToBitmap(image);
        image.close();
        if (full == null) return;

        // 区域 1：右上角「广告」标签（广告专属标识）
        Bitmap adLabelBmp = cropRegion(full, 0f, AD_LABEL_HEIGHT_RATIO, AD_LABEL_SIDE_RATIO, 1f);
        // 区域 2：底部「上滑继续观看短剧」提示带
        lastCropTopCapturePx = Math.round(full.getHeight() * cropTopRatio);
        Bitmap bottomBmp = cropRegion(full, cropTopRatio, CROP_BOTTOM_RATIO, 0f, 1f);

        final long t1 = SystemClock.uptimeMillis();
        // 右上标签 + 底部提示 两块**并行** OCR，都拿到后统一判定（缩短识别延迟）
        final Text[] results = new Text[2]; // [0]=主识别区, [1]=广告标签
        final int[] pending = {2};
        final boolean[] done = {false};
        final Runnable[] timeoutHolder = new Runnable[1];
        final Runnable onBothDone = () -> {
            if (done[0]) return;
            done[0] = true;
            if (timeoutHolder[0] != null) mainHandler.removeCallbacks(timeoutHolder[0]);
            long cost = SystemClock.uptimeMillis() - t1;
            lastOcrDoneTime = SystemClock.uptimeMillis();
            onOcrCombined(results[1], results[0], cost);
            recycleAll(bottomBmp, adLabelBmp);
        };
        // 兜底：某个 OCR 回调永远不返回时，放弃本帧（不回收 bitmap，交给 GC），下一帧照常发起
        timeoutHolder[0] = () -> {
            if (done[0]) return;
            done[0] = true;
            Log.w(TAG, "OCR 回调超时(" + OCR_TIMEOUT_MS + "ms)，放弃本帧");
        };
        mainHandler.postDelayed(timeoutHolder[0], OCR_TIMEOUT_MS);
        recognizer.process(InputImage.fromBitmap(bottomBmp, 0))
                .addOnSuccessListener(r -> { results[0] = r; if (--pending[0] == 0) onBothDone.run(); })
                .addOnFailureListener(e -> { Log.w(TAG, "OCR(bottom) failed: " + e.getMessage()); if (--pending[0] == 0) onBothDone.run(); });
        recognizer.process(InputImage.fromBitmap(adLabelBmp, 0))
                .addOnSuccessListener(r -> { results[1] = r; if (--pending[0] == 0) onBothDone.run(); })
                .addOnFailureListener(e -> { Log.w(TAG, "OCR(adLabel) failed: " + e.getMessage()); if (--pending[0] == 0) onBothDone.run(); });
    }

    /** 按比例裁剪整帧的某个区域（异常时退回整帧） */
    private Bitmap cropRegion(Bitmap full, float topR, float bottomR, float leftR, float rightR) {
        try {
            int x = Math.max(0, Math.round(full.getWidth() * leftR));
            int y = Math.max(0, Math.round(full.getHeight() * topR));
            int w = Math.round(full.getWidth() * (rightR - leftR));
            int h = Math.round(full.getHeight() * (bottomR - topR));
            if (x + w > full.getWidth()) w = full.getWidth() - x;
            if (y + h > full.getHeight()) h = full.getHeight() - y;
            if (w <= 0 || h <= 0) return full;
            return Bitmap.createBitmap(full, x, y, w, h);
        } catch (Exception e) {
            return full;
        }
    }

    private static void recycleAll(Bitmap... bitmaps) {
        for (Bitmap b : bitmaps) {
            try {
                if (b != null && !b.isRecycled()) b.recycle();
            } catch (Exception ignored) { }
        }
    }

    /**
     * 两个区域 OCR 结果合并判定：
     * 只有「右上角有广告标签」+「底部有上滑提示/跳过按钮」同时成立才动作，
     * 避免正常播放时底部出现同类文案被误跳过。
     */
    private void onOcrCombined(Text adLabelResult, Text bottomResult, long ocrCost) {
        String adLabelRaw = (adLabelResult == null || adLabelResult.getText() == null)
                ? "" : adLabelResult.getText().replaceAll("\\s+", "");
        String textRaw = (bottomResult == null || bottomResult.getText() == null)
                ? "" : bottomResult.getText().replaceAll("\\s+", "");
        // 繁简归一化：OCR 常把「下载」识别成「下載」，用户按简体加的关键字才不会漏匹配
        adLabelRaw = TextNormalizer.normalize(adLabelRaw);
        textRaw = TextNormalizer.normalize(textRaw);
        // 剔除悬浮控制台被截进来的文字块（「最近动作:上滑」等）：否则其"上滑"与剧情"观看/短剧"
        // 跨块拼成「上滑+短剧」误判，正常播放每隔一个冷却周期就误跳一集。
        String adLabelText = stripConsoleBlocks(adLabelResult, adLabelRaw);
        String text = stripConsoleBlocks(bottomResult, textRaw);

        // 判据 1：右上角「广告」标签；主识别区（已降到 2% 覆盖顶部标签）出现「广告」也算。
        // 旧版只读右上角小裁剪区，常被状态栏时间干扰读成乱码 → 广告标签恒 false。
        String[] customWords = CustomKeywords.array(this);
        String customLabelHit = firstMatch(adLabelText, customWords);
        boolean adLabel = adLabelText.contains("广告") || text.contains("广告") || customLabelHit != null;

        // 把本次 OCR 关键结果写进状态总线，供悬浮窗控制台实时显示
        StatusBus.lastOcrText = text;
        StatusBus.lastOcrAdLabel = adLabel;
        StatusBus.lastOcrTime = System.currentTimeMillis();

        // 判据 2：底部跳过提示（自定义标签优先级最高：用户手动添加 = 明确意图）
        String customBottomHit = firstMatch(text, customWords);
        boolean swipeCue = containsAny(text, OCR_SWIPE_WORDS);
        boolean contentCue = containsAny(text, OCR_CONTENT_WORDS);
        boolean dismissCue = containsAny(text, OCR_DISMISS_WORDS);

        boolean hitSwipe = false;
        String hitPhrase = "";
        if (customBottomHit != null) {
            // 底部出现自定义标签 → 无论有无「广告」标签都跳过
            hitSwipe = true;
            hitPhrase = "自定义[" + customBottomHit + "]";
        }
        // 直播带货广告的「行动号召按钮」（如「进入直播」）：正片绝无，单条命中即上滑
        if (!hitSwipe) {
            String actionHit = firstMatch(text, LIVE_ACTION_WORDS);
            if (actionHit != null) {
                hitSwipe = true;
                hitPhrase = "直播行动按钮[" + actionHit + "]";
            }
        }
        if (!hitSwipe) {
            for (String p : OCR_HIT_EXACT) {
                if (text.contains(p) || text.contains(TextNormalizer.normalize(p))) {
                    hitSwipe = true;
                    hitPhrase = p;
                    break;
                }
            }
        }
        // 兜底判据（必须同块紧邻）：广告上滑提示是一条完整短语「上滑继续观看短剧」，
        // OCR 会把它识别在**同一个文本块**里，且已由上面的 OCR_HIT_EXACT 精确覆盖。
        // 旧版用「整帧任意位置出现上滑词 && 内容词」的宽松组合，会把浮窗"上滑"+剧情"观看"
        // 或不同字幕行拼成误判——这是"还没看完就跳集"的根因。收紧为同块紧邻，杜绝跨块拼凑。
        if (!hitSwipe && sameBlockSwipeHint(bottomResult)) {
            hitSwipe = true;
            hitPhrase = "上滑+短剧(同块紧邻)";
        }

        // 判据 2b：直播带货信息流广告。这类卡片没有「广告」标签也没有上滑提示，
        // 只有「直播中 / 讲解中 / 点击进入直播间 / 消费券 / 已售」等电商标识，
        // 同帧命中 ≥2 个不同特征词才上滑（单个词可能只是短剧台词/字幕）。
        String[] liveHits = liveAdHits(text);
        if (!hitSwipe && liveHits.length >= LIVE_AD_MIN_HITS) {
            hitSwipe = true;
            hitPhrase = "直播带货[" + liveHits[0] + "+" + liveHits[1] + "]";
        }

        // 命中判定明细：命中和未命中都带上，Logcat 里能看出「为什么命中/为什么没命中」
        StringBuilder liveSb = new StringBuilder();
        for (int i = 0; i < liveHits.length; i++) {
            if (i > 0) liveSb.append('+');
            liveSb.append(liveHits[i]);
        }
        String decisionInfo = "广告标签=" + (adLabel ? "有" : "无")
                + " 上滑词=" + swipeCue + " 内容词=" + contentCue + " 跳过词=" + dismissCue
                + " 直播词=" + (liveHits.length == 0 ? "无" : liveSb)
                + " 自定义=" + (customBottomHit == null ? "无" : customBottomHit)
                + " 右上文本=" + safeSub(adLabelText, 40);

        // 诊断：未触发时打印广告标签状态 + 识别文本，便于确认漏跳/误跳
        if (!hitSwipe && !(dismissCue && adLabel)) {
            Log.i(TAG, "OCR(" + ocrCost + "ms) 未命中 | " + decisionInfo
                    + " | 识别区: " + safeSub(text, 80));
        }

        // 触发判定：
        //  - 上滑类提示（含「上滑/滑动+短剧」）无论有无广告标签都跳过（正常播放不会显示该文字）；
        //  - 纯「跳过」按钮仅在带广告标签时点击，避免误点正常播放的「跳过片头」。
        if (!hitSwipe && !(dismissCue && adLabel)) {
            StatusBus.lastOcrResult = "未命中";
            return;
        }

        long now = SystemClock.uptimeMillis();
        if (now - lastHitTime < HIT_COOLDOWN_MS) {
            Log.i(TAG_HIT, "命中(冷却中跳过) 依据=" + (hitSwipe ? hitPhrase : "跳过按钮")
                    + " 冷却剩余=" + (HIT_COOLDOWN_MS - (now - lastHitTime)) / 1000 + "s | "
                    + decisionInfo + " | 识别文本=" + safeSub(text, 80));
            return;
        }
        lastHitTime = now;

        if (hitSwipe) {
            Log.i(TAG, "OCR(" + ocrCost + "ms) 命中[底部提示=" + hitPhrase
                    + (adLabel ? " +广告标签" : " 无标签") + "] -> 自动上滑");
            boolean ok = SkipAccessibilityService.swipeUpNow("OCR底部广告提示");
            StatusBus.lastOcrResult = "命中-上滑";
            StatusBus.lastAction = ok ? "上滑 ✓" : "上滑 ✗";
            StatusBus.lastActionTime = System.currentTimeMillis();
            Log.i(TAG_HIT, "命中: 动作=上滑 依据=" + hitPhrase + " 执行=" + (ok ? "成功" : "失败")
                    + " OCR耗时=" + ocrCost + "ms | " + decisionInfo
                    + " | 识别文本=" + safeSub(text, 80));
            if (!ok) {
                Log.w(TAG, "上滑失败：请到系统设置确认「红果跳广告服务」已开启");
            }
            return;
        }

        // 纯「跳过」按钮 -> 点按按钮坐标（底部裁剪图坐标 -> 整帧 -> 屏幕）
        android.graphics.Rect target = findDismissBlock(bottomResult, customWords);
        if (target != null) {
            float scaleX = getScreenW() / (float) captureW;
            float scaleY = getScreenH() / (float) captureH;
            float cx = target.centerX() * scaleX;
            float cy = (lastCropTopCapturePx + target.centerY()) * scaleY;
            Log.i(TAG, "OCR(" + ocrCost + "ms) 命中[广告标签+跳过按钮] -> 点击 ("
                    + (int) cx + "," + (int) cy + ")");
            boolean ok = SkipAccessibilityService.tapNow(cx, cy, "OCR跳过按钮");
            StatusBus.lastOcrResult = "命中-跳过";
            StatusBus.lastAction = (ok ? "点击 ✓ (" : "点击 ✗ (") + (int) cx + "," + (int) cy + ")";
            StatusBus.lastActionTime = System.currentTimeMillis();
            Log.i(TAG_HIT, "命中: 动作=点击 依据=跳过按钮 坐标=(" + (int) cx + "," + (int) cy
                    + ") 执行=" + (ok ? "成功" : "失败") + " OCR耗时=" + ocrCost + "ms | "
                    + decisionInfo + " | 识别文本=" + safeSub(text, 80));
            if (!ok) Log.w(TAG, "点击失败：请到系统设置确认「红果跳广告服务」已开启");
        } else {
            Log.i(TAG, "OCR 命中跳过按钮但无法定位坐标，回退上滑");
            StatusBus.lastOcrResult = "命中-跳过(兜底上滑)";
            boolean ok = SkipAccessibilityService.swipeUpNow("OCR兜底上滑");
            Log.i(TAG_HIT, "命中: 动作=上滑(跳过按钮无坐标兜底) 执行=" + (ok ? "成功" : "失败")
                    + " OCR耗时=" + ocrCost + "ms | " + decisionInfo
                    + " | 识别文本=" + safeSub(text, 80));
        }
    }

    /** 在 OCR 文本块中找包含「跳过」或自定义标签的块，返回其包围盒（裁剪图坐标） */
    private android.graphics.Rect findDismissBlock(Text result, String[] extraWords) {
        try {
            for (Text.TextBlock block : result.getTextBlocks()) {
                String b = block.getText().replaceAll("\\s+", "");
                if (containsAny(b, OCR_DISMISS_WORDS) || firstMatch(b, extraWords) != null) {
                    android.graphics.Rect r = block.getBoundingBox();
                    if (r != null) return r;
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** 返回主识别区里命中的直播带货特征词（按词表顺序去重） */
    private static String[] liveAdHits(String text) {
        java.util.LinkedHashSet<String> hits = new java.util.LinkedHashSet<>();
        if (text == null) return new String[0];
        String norm = TextNormalizer.normalize(text);
        for (String w : LIVE_AD_WORDS) {
            if (norm.contains(TextNormalizer.normalize(w))) hits.add(w);
        }
        return hits.toArray(new String[0]);
    }

    /** 返回 text 中第一个命中的关键词；未命中返回 null（繁简归一化后匹配） */
    private static String firstMatch(String text, String[] arr) {
        if (arr == null || text == null) return null;
        String norm = TextNormalizer.normalize(text);
        for (String a : arr) {
            if (a != null && !a.isEmpty() && norm.contains(TextNormalizer.normalize(a))) return a;
        }
        return null;
    }

    private static boolean containsAny(String text, String[] arr) {
        String norm = TextNormalizer.normalize(text);
        for (String a : arr) {
            if (!a.isEmpty() && norm.contains(TextNormalizer.normalize(a))) return true;
        }
        return false;
    }

    /**
     * 剔除悬浮控制台被截进 OCR 帧的文字块，返回干净文本。
     * 控制台固定在左上角，浮在红果之上，MediaProjection 会把它一起截进来；
     * 其中「最近动作:上滑」「最近OCR:...」等字样会污染判定。按块整块剔除，
     * 避免只删词留下半截串导致误判。
     */
    private static String stripConsoleBlocks(Text result, String fallback) {
        if (result == null || result.getTextBlocks() == null || result.getTextBlocks().isEmpty()) {
            return stripConsoleInline(fallback);
        }
        StringBuilder sb = new StringBuilder();
        for (Text.TextBlock block : result.getTextBlocks()) {
            String b = block.getText();
            if (b == null) continue;
            String norm = TextNormalizer.normalize(b.replaceAll("\\s+", ""));
            boolean console = false;
            for (String marker : CONSOLE_MARKERS) {
                if (norm.contains(TextNormalizer.normalize(marker))) { console = true; break; }
            }
            if (!console) sb.append(b).append(' ');
        }
        String cleaned = TextNormalizer.normalize(sb.toString().replaceAll("\\s+", ""));
        return cleaned.isEmpty() ? "" : cleaned;
    }

    /** 无块信息时的兜底：按浮窗特征词整段剔除（宁可少判，不可因浮窗文字误跳） */
    private static String stripConsoleInline(String text) {
        if (text == null || text.isEmpty()) return "";
        String norm = TextNormalizer.normalize(text);
        for (String marker : CONSOLE_MARKERS) {
            if (norm.contains(TextNormalizer.normalize(marker))) return "";
        }
        return norm;
    }

    /**
     * 上滑提示兜底判据：必须「上滑/滑动」与内容词出现在**同一个文本块**内才算，
     * 杜绝浮窗"上滑" + 剧情字幕"观看/短剧"跨块拼凑的误判。
     * 真正广告的「上滑继续观看短剧」是一条完整短语，OCR 读出来必在同一块。
     */
    private static boolean sameBlockSwipeHint(Text result) {
        if (result == null || result.getTextBlocks() == null) return false;
        for (Text.TextBlock block : result.getTextBlocks()) {
            String b = block.getText();
            if (b == null) continue;
            String norm = TextNormalizer.normalize(b.replaceAll("\\s+", ""));
            // 跳过控制台块
            boolean console = false;
            for (String marker : CONSOLE_MARKERS) {
                if (norm.contains(TextNormalizer.normalize(marker))) { console = true; break; }
            }
            if (console) continue;
            if (containsAny(norm, OCR_SWIPE_WORDS) && containsAny(norm, OCR_CONTENT_WORDS)) {
                return true;
            }
        }
        return false;
    }

    private static String safeSub(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private int getScreenW() {
        return getResources().getDisplayMetrics().widthPixels;
    }

    private int getScreenH() {
        return getResources().getDisplayMetrics().heightPixels;
    }

    /** Image(RGBA_8888) -> Bitmap，处理 rowStride 与宽度不一致的情况 */
    private Bitmap imageToBitmap(Image image) {
        try {
            Image.Plane plane = image.getPlanes()[0];
            int rowStride = plane.getRowStride();
            int pixelStride = plane.getPixelStride();
            int w = image.getWidth(), h = image.getHeight();
            Bitmap bmp;
            if (rowStride == w * pixelStride) {
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                plane.getBuffer().rewind();
                bmp.copyPixelsFromBuffer(plane.getBuffer());
            } else {
                bmp = Bitmap.createBitmap(rowStride / pixelStride, h, Bitmap.Config.ARGB_8888);
                plane.getBuffer().rewind();
                bmp.copyPixelsFromBuffer(plane.getBuffer());
                bmp = Bitmap.createBitmap(bmp, 0, 0, w, h);
            }
            return bmp;
        } catch (Exception e) {
            Log.w(TAG, "imageToBitmap failed", e);
            return null;
        }
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "自动跳过广告", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = builder
                .setContentTitle("红果跳过：自动识别运行中")
                .setContentText("识别到「广告」标签时自动跳过")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            Log.w(TAG, "startForeground failed", e);
        }
    }

    private void cleanup() {
        // 主动停止时让旧的 onStop 回调失效：否则 projection.stop() 触发的 onStop
        // 会 clearToken + autoRecover，把「仍可用于静默恢复」的 token 清掉 / 误弹通知。
        projectionEpoch++;
        running = false;
        sRunning = false;
        StatusBus.ocrRunning = false;
        mainHandler.removeCallbacks(captureLoop);
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Exception ignored) { }
            virtualDisplay = null;
        }
        if (imageReader != null) {
            try { imageReader.close(); } catch (Exception ignored) { }
            imageReader = null;
        }
        if (projection != null) {
            try { projection.stop(); } catch (Exception ignored) { }
            projection = null;
        }
        if (recognizer != null) {
            try { recognizer.close(); } catch (Exception ignored) { }
            recognizer = null;
        }
        if (captureThread != null) {
            captureThread.quitSafely();
            captureThread = null;
        }
    }

    @Override
    public void onDestroy() {
        cleanup();
        if (sInstance == this) sInstance = null;
        Log.i(TAG, "OCR 服务已停止");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
