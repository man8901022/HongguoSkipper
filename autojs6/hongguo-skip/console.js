/*
 * 红果跳广告 —— 悬浮窗控制台（独立引擎，由 main.js 自动启动）
 * ===========================================================================
 * 功能（复刻 Java 版 FloatingConsoleService 的显示）：
 *   · 展开态：无障碍 / OCR识别 / 红果前台(含包名) / 最近OCR / 最近动作 逐行详情；
 *   · 最小化态：一行关键状态（无障碍✓ OCR✓ 红果✓）+ 「最近OCR / 最近动作」横向滚动；
 *   · 表头可拖动、点表头折叠/展开；「滚动详情」按钮切换最小化时是否滚动显示；「关闭」关掉浮窗。
 *
 * 数据来源：通过 storages('hongguo_skip_status') 读取 main.js 每轮写入的状态；
 *          main.js 若已停止（updatedAt 超时），本控制台会自动关闭，避免残留浮窗。
 *
 * 排版注意：浮窗固定贴左上角且宽度 ≤45% 屏宽，避开 main.js 的「右上广告标签区」和
 *          「底部提示带」，防止浮窗文字被自己的截屏 OCR 误判。
 *
 * 兼容：Rhino ES5；浮窗布局用 AutoJs6 的 XML 字面量（floaty.window 的标准用法）。
 * 视图更新必须在 UI 线程执行，故统一走 ui.run()。
 * ===========================================================================
 */

'use strict';

// ============================ 常量 ============================
var VIS = 0, GONE = 8;

// 颜色统一取 32 位有符号整数（Java View.setTextColor(int) 需要）
var C_OK = 0xFF43A047 | 0, C_WARN = 0xFFFB8C00 | 0, C_BAD = 0xFFE53935 | 0;
var C_DIM = 0xFFBDBDBD | 0, C_GREEN = 0xFFA5D6A7 | 0, C_RED = 0xFFEF9A9A | 0;

var MINI_WINDOW = 26;          // 最小化滚动窗口字符数
var TICK_MS = 300;             // 滚动步进间隔
var POLL_MS = 500;             // 状态刷新间隔
var STALE_MS = 12000;          // 主脚本「存活」判定：超过此时长未更新即认为已停止
var CONSOLE_WIDTH_RATIO = 0.45; // 浮窗宽度占屏比（须 <0.5，避开右上广告标签区）

// ============================ 状态 ============================
var store = null;
try { store = storages.create('hongguo_skip_status'); } catch (e) { store = null; }

var win = null;
var expanded = true;
var showMiniDetail = true;
var locked = false;          // 是否锁定位置（锁定后表头不可拖动，仍可点按折叠）
var alpha = 1.0;             // 浮窗整体不透明度 0.2~1.0（滑杆控制）
var tickOffset = 0;
var startedAt = Date.now();
var ALPHA_SEEK_MAX = 80;     // 透明度滑杆进度 0..80 -> 不透明度 0.2..1.0

// ============================ 工具 ============================
function logc(m) { try { log(m); } catch (e) { } }

function getS(key, def) {
    try {
        var v = store ? store.get(key, def) : def;
        return (v === undefined || v === null) ? def : v;
    } catch (e) { return def; }
}
function putS(key, v) { try { if (store) store.put(key, v); } catch (e) { } }

// 视图更新统一在 UI 线程执行（floaty 要求）
function uiUpd(fn) {
    try {
        if (typeof ui !== 'undefined' && ui.run) ui.run(fn);
        else fn();
    } catch (e) { logc('ui.run 异常: ' + e); }
}

function fmtTime(ms) {
    ms = Number(ms) || 0;
    if (ms <= 0) return '—';
    var d = new Date(ms);
    function p(n) { return n < 10 ? ('0' + n) : ('' + n); }
    return p(d.getHours()) + ':' + p(d.getMinutes()) + ':' + p(d.getSeconds());
}

// 取 full 的滚动窗口（尾部循环，用全角空格分隔，形成连续跑马灯）
function windowText(full, off) {
    if (!full) return '';
    if (full.length <= MINI_WINDOW) return full;
    var s = full + '　　';
    var m = s.length, out = '';
    for (var i = 0; i < MINI_WINDOW; i++) out += s.charAt((off + i) % m);
    return out;
}

function ocrFullText() {
    var r = getS('ocrResult', '') || '—';
    var tag = getS('adLabel', false) ? '广告标签✓' : '广告标签✗';
    var txt = getS('ocrText', '');
    return '最近OCR: ' + r + ' | ' + tag + ' | ' + txt + ' @' + fmtTime(getS('ocrTime', 0));
}
function actionFullText() {
    var a = getS('action', '');
    return '最近动作: ' + (a ? a : '—') + ' @' + fmtTime(getS('actionTime', 0));
}

// 滑杆进度(0..80) -> 不透明度(0.2..1.0)
function progressToAlpha(p) {
    p = Number(p) || 0;
    if (p < 0) p = 0;
    if (p > ALPHA_SEEK_MAX) p = ALPHA_SEEK_MAX;
    return 0.2 + (p / ALPHA_SEEK_MAX) * 0.8;
}

// 应用不透明度：优先设置根布局 alpha（覆盖面板与文字，效果等同整窗透明度）；
// 若根视图无法直接取用，则对三块子容器分别设 alpha 兜底。
function applyAlpha(progress, fromUser) {
    var a = progressToAlpha(progress);
    alpha = a;
    uiUpd(function () {
        try {
            var ok = false;
            if (win.root && win.root.setAlpha) { win.root.setAlpha(a); ok = true; }
            if (!ok) {
                if (win.hdr && win.hdr.setAlpha) win.hdr.setAlpha(a);
                if (win.body && win.body.setAlpha) win.body.setAlpha(a);
                if (win.mini && win.mini.setAlpha) win.mini.setAlpha(a);
            }
            win.tvAlpha.setText('透明度 ' + Math.round(a * 100) + '%');
        } catch (e) { }
    });
    if (fromUser) putS('alpha', progress);
}

// ============================ 交互 ============================
function toggleExpanded() {
    expanded = !expanded;
    if (!win) return;
    uiUpd(function () {
        try {
            win.body.setVisibility(expanded ? VIS : GONE);
            win.mini.setVisibility(expanded ? GONE : VIS);
            win.tvToggle.setText(expanded ? '  ▾' : '  ▸');
        } catch (e) { logc('切换折叠异常: ' + e); }
    });
    refresh();
}

function applyMiniDetailVisibility() {
    if (!win) return;
    var vis = showMiniDetail ? VIS : GONE;
    uiUpd(function () {
        try {
            win.mOcrScroll.setVisibility(vis);
            win.mActScroll.setVisibility(vis);
        } catch (e) { }
    });
}

function closeConsole(reason) {
    logc('控制台关闭: ' + reason);
    try { if (win) win.close(); } catch (e) { }
    try { exit(); } catch (e) { }
}

function refresh() {
    if (!win) return;
    var acc = !!getS('acc', false);
    var ocr = !!getS('ocr', false);
    var fg = !!getS('fg', false);
    var pkg = getS('pkg', '') || '<空>';
    var ocrLine = ocrFullText();
    var actLine = actionFullText();

    uiUpd(function () {
        try {
            win.tvDot.setTextColor((acc && ocr) ? C_OK : ((acc || ocr) ? C_WARN : C_BAD));
            win.tvAcc.setText('无障碍: ' + (acc ? '已连接' : '未连接'));
            win.tvAcc.setTextColor(acc ? C_GREEN : C_RED);
            win.tvOcr.setText('OCR识别: ' + (ocr ? '运行中' : '已停止'));
            win.tvOcr.setTextColor(ocr ? C_GREEN : C_RED);
            win.tvFg.setText('红果前台: ' + (fg ? '是' : '否') + '   (' + pkg + ')');
            win.tvFg.setTextColor(fg ? C_GREEN : C_DIM);
            win.tvOcrLast.setText(ocrLine);
            win.tvAction.setText(actLine);

            win.mAcc.setText(acc ? '无障碍 ✓' : '无障碍 ✗');
            win.mAcc.setTextColor(acc ? C_GREEN : C_RED);
            win.mOcr.setText('  ' + (ocr ? 'OCR ✓' : 'OCR ✗'));
            win.mOcr.setTextColor(ocr ? C_GREEN : C_RED);
            win.mFg.setText('  ' + (fg ? '红果 ✓' : '红果 ✗'));
            win.mFg.setTextColor(fg ? C_GREEN : C_DIM);

            if (!expanded && showMiniDetail) {
                win.mOcrScroll.setText(windowText(ocrLine, tickOffset));
                win.mActScroll.setText(windowText(actLine, tickOffset));
            }
        } catch (e) { logc('refresh 异常: ' + e); }
    });
}

// 表头拖动（ACTION_DOWN=0 / MOVE=2 / UP=1；点击未拖动则切换折叠）
function makeDragHandler() {
    var downX = 0, downY = 0, wX = 0, wY = 0, dragging = false, TH = 8;
    return function (v, e) {
        var a = e.getAction();
        if (a === 0) {
            downX = e.getRawX(); downY = e.getRawY();
            try { wX = win.getX(); wY = win.getY(); } catch (err) { }
            dragging = false;
            return true;
        }
        if (a === 2) {
            if (locked) return true;          // 已锁定：不响应拖动
            var dx = Math.round(e.getRawX() - downX);
            var dy = Math.round(e.getRawY() - downY);
            if (Math.abs(dx) > TH || Math.abs(dy) > TH) dragging = true;
            if (dragging) { try { win.setPosition(wX + dx, wY + dy); } catch (err) { } }
            return true;
        }
        if (a === 1) {
            if (!dragging) toggleExpanded();
            dragging = false;
            return true;
        }
        return true;
    };
}

// ============================ 构建浮窗 ============================
function buildConsole() {
    if (typeof floaty === 'undefined' || !floaty.window) {
        logc('floaty 不可用，控制台不显示');
        return false;
    }
    var hasPerm = false;
    try {
        hasPerm = (typeof floaty.hasPermission === 'function') ? floaty.hasPermission() : floaty.checkPermission();
    } catch (e) {
        try { hasPerm = floaty.checkPermission(); } catch (e2) { hasPerm = false; }
    }
    if (!hasPerm) {
        toast('控制台需要悬浮窗权限，请授予后重新运行脚本');
        try { floaty.requestPermission(); } catch (e) { }
        return false;
    }

    win = floaty.window(
        <vertical id="root" bg="#CC000000" padding="8">
            <horizontal id="hdr" paddingBottom="4">
                <text id="tvDot" text="●" textColor="#9E9E9E" textSize="12sp"/>
                <text id="tvTitle" text=" 红果跳广告" textColor="#FFFFFF" textSize="13sp"/>
                <text id="tvToggle" text="  ▾" textColor="#FFFFFF" textSize="14sp"/>
            </horizontal>
            <vertical id="body">
                <text id="tvAcc" textColor="#BDBDBD" textSize="11sp"/>
                <text id="tvOcr" textColor="#BDBDBD" textSize="11sp"/>
                <text id="tvFg" textColor="#BDBDBD" textSize="11sp"/>
                <text id="tvOcrLast" textColor="#BDBDBD" textSize="11sp"/>
                <text id="tvAction" textColor="#BDBDBD" textSize="11sp"/>
                <horizontal paddingTop="4">
                    <button id="btnScroll" text="滚动详情:开" textSize="10sp"/>
                    <button id="btnLock" text="锁定:关" textSize="10sp"/>
                    <button id="btnClose" text="关闭" textSize="10sp"/>
                </horizontal>
                <text id="tvAlpha" text="透明度 100%" textColor="#BDBDBD" textSize="10sp" paddingTop="4"/>
                <seekbar id="sbAlpha" max="80" progress="80" w="130dp" paddingTop="2"/>
            </vertical>
            <vertical id="mini" visibility="gone">
                <horizontal>
                    <text id="mAcc" textColor="#BDBDBD" textSize="11sp"/>
                    <text id="mOcr" textColor="#BDBDBD" textSize="11sp"/>
                    <text id="mFg" textColor="#BDBDBD" textSize="11sp"/>
                </horizontal>
                <text id="mOcrScroll" textColor="#BDBDBD" textSize="11sp" maxLines="1"/>
                <text id="mActScroll" textColor="#BDBDBD" textSize="11sp" maxLines="1"/>
            </vertical>
        </vertical>
    );

    try { win.setAdjustEnabled(false); } catch (e) { }

    // 贴左上角：避开右上「广告」标签区(右半侧且顶部15%)与底部提示带(60%以下)
    try { win.setPosition(Math.round(device.width * 0.02), Math.round(device.height * 0.06)); } catch (e) { }

    // 约束文本宽度至 45% 屏宽（浮窗整体窄于 50%，不会落入右上「广告」标签识别区）
    var wc = Math.round(device.width * CONSOLE_WIDTH_RATIO);
    uiUpd(function () {
        try {
            win.tvOcrLast.setWidth(wc);
            win.tvAction.setWidth(wc);
            win.mOcrScroll.setWidth(wc);
            win.mActScroll.setWidth(wc);
        } catch (e) { }
    });

    // 交互绑定
    uiUpd(function () {
        try {
            win.hdr.setOnTouchListener(makeDragHandler());
            win.btnScroll.on('click', function () {
                showMiniDetail = !showMiniDetail;
                putS('miniDetail', showMiniDetail);
                try { win.btnScroll.setText('滚动详情:' + (showMiniDetail ? '开' : '关')); } catch (e) { }
                applyMiniDetailVisibility();
                refresh();
            });
            win.btnLock.on('click', function () {
                locked = !locked;
                putS('locked', locked);
                try { win.btnLock.setText('锁定:' + (locked ? '开' : '关')); } catch (e) { }
            });
            win.btnClose.on('click', function () { closeConsole('用户点击关闭'); });
            win.sbAlpha.setOnSeekBarChangeListener({
                onProgressChanged: function (sb, progress, fromUser) { applyAlpha(progress, fromUser); },
                onStartTrackingTouch: function (sb) { },
                onStopTrackingTouch: function (sb) { }
            });
            // 兜底：部分版本也支持 on('progress_change')
            try { win.sbAlpha.on('progress_change', function (p) { applyAlpha(p, true); }); } catch (e) { }
        } catch (e) { logc('绑定交互异常: ' + e); }
    });

    // 读取持久化设置：最小化滚动详情 / 锁定 / 透明度
    showMiniDetail = !!getS('miniDetail', true);
    uiUpd(function () { try { win.btnScroll.setText('滚动详情:' + (showMiniDetail ? '开' : '关')); } catch (e) { } });
    applyMiniDetailVisibility();

    locked = !!getS('locked', false);
    uiUpd(function () { try { win.btnLock.setText('锁定:' + (locked ? '开' : '关')); } catch (e) { } });

    var ap = Number(getS('alpha', ALPHA_SEEK_MAX)) || ALPHA_SEEK_MAX;
    uiUpd(function () { try { win.sbAlpha.setProgress(ap); } catch (e) { } });
    applyAlpha(ap, false);

    refresh();
    return true;
}

// ============================ 循环 ============================
function startLoops() {
    // 状态刷新 + 主脚本存活检测（主脚本停止后自动关闭，避免残留浮窗）
    setInterval(function () {
        var updatedAt = Number(getS('updatedAt', 0)) || 0;
        if (updatedAt > 0) {
            if (Date.now() - updatedAt > STALE_MS) { closeConsole('主脚本已停止'); return; }
        } else if (Date.now() - startedAt > STALE_MS) {
            closeConsole('未检测到主脚本'); return;
        }
        refresh();
    }, POLL_MS);

    // 最小化时的横向滚动（跑马灯）
    setInterval(function () {
        if (!win || expanded || !showMiniDetail) return;
        tickOffset = (tickOffset + 1) % 100000;
        var o = windowText(ocrFullText(), tickOffset);
        var a = windowText(actionFullText(), tickOffset);
        uiUpd(function () {
            try {
                win.mOcrScroll.setText(o);
                win.mActScroll.setText(a);
            } catch (e) { }
        });
    }, TICK_MS);
}

function main() {
    if (!buildConsole()) {
        sleep(1500);   // 无权限/floaty 不可用：稍候退出，避免空跑
        exit();
    }
    startLoops();
    logc('控制台已启动（点表头折叠/展开，拖动表头移动，「滚动详情」切换最小化滚动）');
}

main();
