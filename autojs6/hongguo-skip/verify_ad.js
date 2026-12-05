/*
 * 一次性验证脚本：在当前屏幕上跑「修正后」的红果广告判定逻辑。
 * 用途：确认 ocr.recognizeText() 返回「类数组对象」已被正确处理（之前的 bug 会让
 *       底部 OCR 文本恒为空、广告永远不被识别）。运行一次即可，无需常驻。
 *
 * 运行方式：在 AutoJs6 脚本列表里点运行（建议先停掉正在跑的旧版 main.js，避免两脚本
 *          争抢截屏授权）。运行后会截当前屏、OCR、按 main.js 同款判据决策，命中则直接
 *          上滑跳过，并把识别到的文本打到日志（logcat -s GlobalConsole:V）。
 *
 * 兼容：Rhino ES5（var / 索引 for / function）。
 */

'use strict';

var HONGGUO_PKG = 'com.phoenix.read';
var CROP_TOP_RATIO = 0.60;     // 与 main.js 一致的底部识别区起始比例
var AD_LABEL_SIDE_RATIO = 0.50;
var AD_LABEL_HEIGHT_RATIO = 0.15;

var OCR_HIT_EXACT = [
    '上滑继续观看短剧', '上滑继续看短剧', '继续观看短剧', '继续看短剧',
    '上滑继续观看', '上滑继续看', '上滑继续', '上滑观看短剧', '上滑看短剧'
];
var OCR_SWIPE_WORDS = ['上滑', '滑动'];
var OCR_CONTENT_WORDS = ['短剧', '看剧', '观看', '剧集', '视频'];
var OCR_DISMISS_WORDS = ['跳过'];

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
// 关键修正：ocr.recognizeText() 在 Rhino 下返回「类数组对象」(有 0..n-1 下标与 .length，
// 但 instanceof Array === false)，必须按下标遍历，不能 instanceof Array。
function isArrayLike(x) { return x && typeof x === 'object' && typeof x.length === 'number'; }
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
function ocrBlocks(img) {
    var res;
    try { res = ocr.recognizeText(img); }
    catch (e) { try { res = ocr(img); } catch (e2) { res = []; } }
    return res || [];
}
function imgW(img) { return typeof img.getWidth === 'function' ? img.getWidth() : img.width; }
function imgH(img) { return typeof img.getHeight === 'function' ? img.getHeight() : img.height; }

function main() {
    try { if (!auto.service) auto.waitFor(); } catch (e) {}
    if (!images.requestScreenCapture()) {
        toast('截屏授权失败，请在弹窗点允许');
        exit();
    }
    sleep(800);  // 等授权生效
    var img = images.captureScreen();
    if (!img) { toast('截屏失败'); exit(); }
    var W = imgW(img), H = imgH(img);
    log('verify: 分辨率=' + W + 'x' + H + ' pkg=' + currentPackage());

    // 区域1：右上角「广告」标签
    var lx = Math.round(W * (1 - AD_LABEL_SIDE_RATIO));
    var lh = Math.round(H * AD_LABEL_HEIGHT_RATIO);
    var label = images.clip(img, lx, 0, W - lx, lh);
    var labelText = blocksToText(ocrBlocks(label)).replace(/\s+/g, '');
    label.recycle();

    // 区域2：底部提示带
    var by = Math.round(H * CROP_TOP_RATIO);
    var bottom = images.clip(img, 0, by, W, H - by);
    var bottomBlocks = ocrBlocks(bottom);
    var bottomText = blocksToText(bottomBlocks).replace(/\s+/g, '');
    bottom.recycle();
    img.recycle();

    var adLabel = labelText.indexOf('广告') >= 0;
    var swipeCue = containsAny(bottomText, OCR_SWIPE_WORDS);
    var contentCue = containsAny(bottomText, OCR_CONTENT_WORDS);
    var dismissCue = containsAny(bottomText, OCR_DISMISS_WORDS);

    var hitSwipe = false, exactMatch = '';
    for (var i = 0; i < OCR_HIT_EXACT.length; i++) {
        if (bottomText.indexOf(OCR_HIT_EXACT[i]) >= 0) { hitSwipe = true; exactMatch = OCR_HIT_EXACT[i]; break; }
    }
    if (!hitSwipe && swipeCue && contentCue) hitSwipe = true;

    log('verify: 广告标签OCR=[' + labelText + ']');
    log('verify: 底部OCR=[' + bottomText + ']');
    log('verify: adLabel=' + adLabel + ' swipeCue=' + swipeCue + ' contentCue=' + contentCue +
        ' dismissCue=' + dismissCue + ' hitSwipe=' + hitSwipe + (exactMatch ? ' exact=' + exactMatch : ' (fallback)'));

    if (hitSwipe) {
        var cx = device.width / 2;
        swipe(cx, device.height * 0.8, cx, device.height * 0.3, 400);
        log('verify: 命中 -> 已自动上滑跳过广告');
        toast('✅ 验证通过：已自动上滑跳过');
    } else if (dismissCue && adLabel) {
        var cx2 = device.width / 2;
        swipe(cx2, device.height * 0.8, cx2, device.height * 0.3, 400);
        log('verify: 命中[广告标签+跳过]，无坐标回退上滑');
        toast('✅ 验证通过：回退上滑');
    } else {
        log('verify: 未命中——本页未被识别为可跳过广告（请把日志里的底部OCR文本反馈给我）');
        toast('⚠️ 未命中，请看日志');
    }
}

main();
