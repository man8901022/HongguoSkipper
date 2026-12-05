/*
 * 红果短剧 自动跳广告 —— AutoJs6 脚本版
 * ===========================================================================
 * 思路与原 Java 版（HongguoSkipper App）完全一致：
 *   前台判定 -> 截屏 -> 对两块区域做 OCR
 *     (1) 右上角「广告」标签  (2) 底部「上滑继续看短剧 / 跳过」提示
 *   -> 双信号命中判定 -> 注入上滑手势 / 点按「跳过」按钮 -> 命中冷却
 *
 * 悬浮窗控制台（新增）：
 *   本脚本启动时会自动用「独立引擎」运行同目录下的 console.js，显示悬浮控制台：
 *     · 展开：无障碍 / OCR / 红果前台 / 最近OCR / 最近动作；
 *     · 最小化：一行关键状态（无障碍✓ OCR✓ 红果✓）+ 可选「最近OCR / 最近动作」横向滚动；
 *     · 表头可拖动；点表头折叠/展开；「滚动详情」按钮切换最小化时是否滚动显示；「关闭」关掉控制台。
 *   两个脚本通过 storages('hongguo_skip_status') 共享状态。console.js 缺失/报错
 *   **不影响**本脚本的跳广告功能（控制台只是显示层）。
 *
 * 依赖：AutoJs6（内置 ocr 基于 Google ML Kit 离线中文；更高精度可装 PaddleOCR 插件）
 * 权限：无障碍服务（auto：前台包名跟踪 + 上滑/点击手势）、
 *        截屏（images.requestScreenCapture 首次弹窗授权）、
 *        悬浮窗（仅控制台需要，首次运行 console.js 会提示授权）
 * 停止：按「音量上」键；或在 AutoJs6 悬浮图标上长按停止脚本
 *
 * 兼容说明：本脚本按 Rhino 引擎（AutoJs6 内嵌）的 ES5 子集编写，不使用 for-of /
 *          let/const/箭头函数等 ES6 语法，确保在 AutoJs6 中可解析运行。
 * ===========================================================================
 */

'use strict';

// ============================ 可调参数 ============================
var HONGGUO_PKG = 'com.phoenix.read';   // 红果短剧包名
var CAPTURE_INTERVAL = 1000;             // 截屏识别间隔(ms)：越短发现广告越快但越耗电
var HIT_COOLDOWN = 5000;                 // 命中后冷却(ms)：防止连续识别到同一广告反复上滑
var USE_PADDLE = false;                  // false=内置 ML Kit；true=用 PaddleOCR 插件(需先装)

// 底部提示带占屏幕高度比例（手机）
var CROP_TOP_RATIO = 0.60;
// 右上角「广告」标签区域（占屏幕比例）
var AD_LABEL_SIDE_RATIO = 0.50;          // 只取右半侧
var AD_LABEL_HEIGHT_RATIO = 0.15;        // 顶部 15%

// 底部「上滑继续观看短剧」精确/近似文案（高置信）
var OCR_HIT_EXACT = [
    '上滑继续观看短剧', '上滑继续看短剧', '继续观看短剧', '继续看短剧',
    '上滑继续观看', '上滑继续看', '上滑继续', '上滑观看短剧', '上滑看短剧'
];
// 上滑类动作词：底部同时出现「上滑/滑动」+「内容词」才算数
var OCR_SWIPE_WORDS = ['上滑', '滑动'];
var OCR_CONTENT_WORDS = ['短剧', '看剧', '观看', '剧集', '视频'];
// 显式「跳过」按钮（无上滑提示时点按它；不含「关闭」以免误点弹幕/通知）
var OCR_DISMISS_WORDS = ['跳过'];

// 平板适配：最小宽度 >= 600dp 时放宽底部识别区（避免文字被裁掉）。
// 用 try 保护，context 不可用时回退为手机模式（0.60）。
var IS_TABLET = false;
try {
    if (typeof context !== 'undefined' && context.getResources) {
        IS_TABLET = context.getResources().getConfiguration().smallestScreenWidthDp >= 600;
    }
} catch (e) { IS_TABLET = false; }
var CROP_TOP_USED = IS_TABLET ? 0.45 : CROP_TOP_RATIO;

// ============================ 运行状态 ============================
var stopped = false;
var lastHit = 0;
var tick = 0;

// ============================ 工具函数 ============================

function containsAny(text, arr) {
    for (var i = 0; i < arr.length; i++) {
        if (text.indexOf(arr[i]) >= 0) return true;
    }
    return false;
}

function blockText(b) {
    if (typeof b === 'string') return b;
    if (b && typeof b === 'object') return b.text || b.label || '';
    return '';
}

// ocr.recognizeText() 在 Rhino 下返回的是「类数组对象」（带 0..n-1 下标与 .length，
// 但 instanceof Array === false）。用 isArrayLike 统一判定，按下标遍历。
function isArrayLike(x) {
    return x && typeof x === 'object' && typeof x.length === 'number';
}

function blocksToText(blocks) {
    if (!blocks) return '';
    if (typeof blocks === 'string') return blocks;
    if (isArrayLike(blocks)) {
        var s = '';
        for (var i = 0; i < blocks.length; i++) s += blockText(blocks[i]);
        return s;
    }
    return '';
}

// 在 OCR 文本块里找包含「跳过/关闭」的块，返回其包围盒（裁剪图坐标）
function findDismissBlock(blocks) {
    if (!isArrayLike(blocks)) return null;
    for (var i = 0; i < blocks.length; i++) {
        var b = blocks[i];
        var t = blockText(b).replace(/\s+/g, '');
        if (containsAny(t, OCR_DISMISS_WORDS)) {
            var bd = b.bounds || b.rect;
            if (bd && typeof bd.centerX === 'function') return bd;       // AutoJs6 Rect
            if (bd && typeof bd.width === 'number') {                     // {x,y,width,height}
                return {
                    centerX: function () { return bd.x + bd.width / 2; },
                    centerY: function () { return bd.y + bd.height / 2; }
                };
            }
        }
    }
    return null;
}

// 统一 OCR 入口：优先 recognizeText（带坐标），失败回退 ocr()（仅文本）
function ocrBlocks(img) {
    var res;
    try {
        if (USE_PADDLE && ocr.paddle) res = ocr.paddle.recognizeText(img);
        else res = ocr.recognizeText(img);
    } catch (e) {
        try { res = ocr(img); } catch (e2) { res = []; }
    }
    return res || [];
}

function imgWidth(img) {
    return (typeof img.getWidth === 'function') ? img.getWidth() : img.width;
}
function imgHeight(img) {
    return (typeof img.getHeight === 'function') ? img.getHeight() : img.height;
}

// 前台判定：用 currentPackage()（依赖 AutoJs6 无障碍服务已绑定，且发生过窗口切换事件）。
function isHongguoForeground() {
    try {
        return currentPackage() === HONGGUO_PKG;
    } catch (e) {
        return false;
    }
}

// ============================ 控制台状态桥（供 console.js 读取）============================
// 两个脚本通过同名 storages 共享数据；主脚本每轮写入，console.js 定时读取刷新界面。
var statusStore = null;
try { statusStore = storages.create('hongguo_skip_status'); } catch (e) { statusStore = null; }

var st = {
    acc: false, ocr: false, fg: false, pkg: '',
    adLabel: false, ocrResult: '', ocrText: '', ocrTime: 0,
    action: '', actionTime: 0
};

function pushStatus() {
    if (!statusStore) return;
    try {
        statusStore.put('acc', !!st.acc);
        statusStore.put('ocr', !!st.ocr);
        statusStore.put('fg', !!st.fg);
        statusStore.put('pkg', st.pkg || '');
        statusStore.put('adLabel', !!st.adLabel);
        statusStore.put('ocrResult', st.ocrResult || '');
        statusStore.put('ocrText', st.ocrText || '');
        statusStore.put('ocrTime', st.ocrTime || 0);
        statusStore.put('action', st.action || '');
        statusStore.put('actionTime', st.actionTime || 0);
        statusStore.put('running', !stopped);
        statusStore.put('updatedAt', Date.now());
    } catch (e) { }
}

// 取本脚本所在目录（用于定位同目录的 console.js）
function currentDir() {
    try {
        var src = String(engines.myEngine().source);
        var p = src.replace(/^file:\/\//, '');
        var idx = p.lastIndexOf('/');
        if (idx >= 0) return p.substring(0, idx);
    } catch (e) { }
    return '/sdcard/AutoJs6/hongguo-skip';
}

// 以「独立引擎」启动控制台脚本；失败只记日志，绝不影响跳广告主流程。
function startConsole() {
    try {
        if (typeof engines === 'undefined' || !engines.execScriptFile) return;
        var path = currentDir() + '/console.js';
        engines.execScriptFile(path);
        log('已启动控制台子脚本: ' + path);
    } catch (e) {
        log('启动控制台失败(可忽略，不影响跳广告): ' + (e && e.message ? e.message : e));
    }
}

// ============================ 初始化 ============================
// 用 AutoJs6 原生 auto.waitFor() 绑定无障碍服务。
// 注意：不要用 shell() 读系统设置来判断开关——AutoJs6 非 root 的 shell() 读不到
// settings/dumpsys（带管道的命令还会整体失败）；且务必开启「AutoJs6 自带」的无障碍
// 服务（org.autojs.autojs6/...AccessibilityServiceUsher），不要开旧版 Auto.js 的
// （org.autojs.autojs/...），否则 auto.service 永远绑定不上、脚本卡死。
function ensureAccessibility() {
    try {
        auto.waitFor();   // 未开启会跳转系统设置并阻塞等待；已开启且绑定成功则立即返回
    } catch (e) {
        toast('请先在系统设置开启 AutoJs6 的无障碍服务，再运行本脚本');
        log('无障碍未就绪，退出: ' + (e && e.message ? e.message : e));
        exit();
    }
    if (!auto.service) {
        toast('AutoJs6 无障碍服务未绑定：请在系统设置里只开启 AutoJs6 自带的无障碍服务，关掉旧版 Auto.js 的，再运行');
        log('无障碍服务未绑定（auto.service=null），退出');
        exit();
    }
    st.acc = true;
}

function ensureScreenCapture() {
    for (var i = 0; i < 8; i++) {
        try {
            if (images.requestScreenCapture()) return true;
        } catch (e) {
            log('requestScreenCapture 异常(尝试' + (i + 1) + '): ' + (e && e.message ? e.message : e));
        }
        toast('截屏授权失败，请在弹窗点「立即开始/允许」（若 MIUI 弹出权限拦截，请先允许）');
        sleep(2000);
    }
    return false;
}

// ============================ 主循环 ============================
function loop() {
    while (!stopped) {
        tick++;
        try {
            // 省电：仅红果前台才截屏识别
            var pkg = currentPackage();
            st.pkg = pkg || '';
            st.fg = isHongguoForeground();
            if (!st.fg) {
                if (tick % 10 === 0) log('等待红果前台，currentPackage=' + (pkg || '<空>'));
                pushStatus();
                sleep(CAPTURE_INTERVAL);
                continue;
            }

            var img = images.captureScreen();
            if (!img) { sleep(CAPTURE_INTERVAL); continue; }
            var W = imgWidth(img), H = imgHeight(img);
            // 截图像素 -> 屏幕像素 的缩放（多数设备为 1:1，保留以便适配缩放屏）
            var scaleX = device.width / W;
            var scaleY = device.height / H;

            // 区域1：右上角「广告」标签（顶部 15% × 右半侧）
            var labelX = Math.round(W * (1 - AD_LABEL_SIDE_RATIO));
            var labelH = Math.round(H * AD_LABEL_HEIGHT_RATIO);
            var adLabelClip = images.clip(img, labelX, 0, W - labelX, labelH);
            var adLabelText = blocksToText(ocrBlocks(adLabelClip)).replace(/\s+/g, '');

            // 区域2：底部提示带（手机 60%~100% / 平板 45%~100%）
            var bottomY = Math.round(H * CROP_TOP_USED);
            var bottomH = H - bottomY;
            var bottomClip = images.clip(img, 0, bottomY, W, bottomH);
            var bottomBlocks = ocrBlocks(bottomClip);
            var bottomText = blocksToText(bottomBlocks).replace(/\s+/g, '');

            // 回收位图，避免长循环内存泄漏
            adLabelClip.recycle();
            bottomClip.recycle();
            img.recycle();

            var adLabel = adLabelText.indexOf('广告') >= 0;
            var swipeCue = containsAny(bottomText, OCR_SWIPE_WORDS);
            var contentCue = containsAny(bottomText, OCR_CONTENT_WORDS);
            var dismissCue = containsAny(bottomText, OCR_DISMISS_WORDS);

            // 判据1：底部上滑提示（精确短语 或 上滑/滑动 + 短剧/观看）
            var hitSwipe = false;
            for (var i = 0; i < OCR_HIT_EXACT.length; i++) {
                if (bottomText.indexOf(OCR_HIT_EXACT[i]) >= 0) { hitSwipe = true; break; }
            }
            if (!hitSwipe && swipeCue && contentCue) hitSwipe = true;

            var willHit = hitSwipe || (dismissCue && adLabel);

            // 更新控制台状态（OCR 结果）
            st.ocr = true;
            st.adLabel = adLabel;
            st.ocrText = bottomText;
            st.ocrTime = Date.now();
            st.ocrResult = willHit ? (hitSwipe ? '命中-上滑' : '命中-跳过') : '未命中';
            pushStatus();

            if (tick % 5 === 0) {
                log('OCR 广告标签=' + (adLabel ? '有' : '无') + ' | 底部: ' + bottomText.slice(0, 60));
            }

            // 触发判定：上滑类提示（无论有无标签都跳）；纯「跳过」按钮仅在带广告标签时点按
            if (!willHit) {
                continue; // 未命中
            }

            var now = Date.now();
            if (now - lastHit < HIT_COOLDOWN) {
                log('命中但冷却中(' + (HIT_COOLDOWN / 1000) + 's)，跳过');
                continue;
            }
            lastHit = now;

            if (hitSwipe) {
                var cx = device.width / 2;
                var okSwipe = swipe(cx, device.height * 0.8, cx, device.height * 0.3, 400);
                if (okSwipe === undefined) okSwipe = true;
                st.action = '上滑' + (okSwipe ? '✓' : '✗');
                st.actionTime = Date.now();
                log('命中[底部提示] -> 自动上滑');
                toast('已自动上滑跳过广告');
            } else {
                var target = findDismissBlock(bottomBlocks);
                if (target) {
                    var sx = target.centerX() * scaleX;
                    var sy = (bottomY + target.centerY()) * scaleY;
                    var okTap = click(sx, sy);
                    if (okTap === undefined) okTap = true;
                    st.action = '点跳过' + (okTap ? '✓' : '✗');
                    st.actionTime = Date.now();
                    log('命中[广告标签+跳过按钮] -> 点击 (' + Math.round(sx) + ',' + Math.round(sy) + ')');
                    toast('已点击跳过');
                } else {
                    var cx2 = device.width / 2;
                    var okSwipe2 = swipe(cx2, device.height * 0.8, cx2, device.height * 0.3, 400);
                    if (okSwipe2 === undefined) okSwipe2 = true;
                    st.action = '上滑(回退)' + (okSwipe2 ? '✓' : '✗');
                    st.actionTime = Date.now();
                    log('命中跳过按钮但无法定位坐标，回退上滑');
                }
            }
            pushStatus();
        } catch (e) {
            log('循环异常: ' + (e && e.message ? e.message : e));
        }
        sleep(CAPTURE_INTERVAL);
    }
}

// ============================ 启动 ============================
function main() {
    ensureAccessibility();     // 确认 AutoJs6 无障碍已开启（未开则提示退出）
    if (!ensureScreenCapture()) {
        toast('截屏授权失败，脚本退出');
        exit();
    }

    // 启动悬浮窗控制台（独立引擎，失败不影响跳广告）
    startConsole();

    // 音量上键停止（需 AutoJs6 已授予「按键监听」权限；未授予则忽略，用悬浮图标停止）
    try {
        events.observeKey();
        events.onKeyDown('volume_up', function () {
            stopped = true;
            pushStatus();
            toast('已停止');
        });
    } catch (e) {
        log('按键监听未启用(可忽略)，请用悬浮图标停止: ' + (e && e.message ? e.message : e));
    }

    toast('红果自动跳广告已启动（音量上键停止）');
    log('启动成功 pkg=' + HONGGUO_PKG + ' interval=' + CAPTURE_INTERVAL + 'ms paddle=' + USE_PADDLE);
    pushStatus();
    loop();
    stopped = true;
    pushStatus();
    log('脚本已停止');
}

main();
