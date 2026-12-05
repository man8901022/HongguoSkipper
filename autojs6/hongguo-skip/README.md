# 红果自动跳广告 —— AutoJs6 脚本版

用 AutoJs6 重写的红果短剧自动跳广告脚本，**判定逻辑与原 HongguoSkipper App（Java 版）完全一致**，只是运行载体从独立 APK 换成 AutoJs6 里的 JS 脚本，免去编译安装、更适合随手改词/调参。

## 它做了什么

| 步骤       | 实现                                                         | 对应 Java 版                                                                        |
| -------- | ---------------------------------------------------------- | -------------------------------------------------------------------------------- |
| 前台判定     | `currentPackage() == com.phoenix.read` 才截屏                 | `SkipAccessibilityService` 前台包名跟踪                                                |
| 截屏       | `images.requestScreenCapture()` + `images.captureScreen()` | `MediaProjection` 每 1s 截帧                                                        |
| 两块区域 OCR | `images.clip()` 裁右上「广告」标签 + 底部提示带，分别 `ocr.recognizeText()` | 右上标签区 + 底部提示带并行 ML Kit OCR                                                       |
| 双信号命中    | 底部精确短语 **或**（上滑/滑动 + 短剧/观看）；纯「跳过」按钮仅在带「广告」标签时点按            | 同（`OCR_HIT_EXACT` / `OCR_SWIPE_WORDS`+`OCR_CONTENT_WORDS` / `OCR_DISMISS_WORDS`） |
| 动作       | 上滑类 → `swipe()` 上滑；按钮类 → `click()` 坐标                      | `swipeUpNow()` / `tapNow()`（均由无障碍注入）                                             |
| 冷却       | 命中后 5s 冷却                                                  | `HIT_COOLDOWN_MS`                                                                |

> 为何仍需 OCR：红果广告由播放器自绘（Canvas/SurfaceView），无障碍树读不到、媒体会话无进度，只能截屏识别。

## 安装与运行

1. 手机安装 **AutoJs6**（开源版，非 Auto.js Pro 也行；Pro 版 API 略有差异，本脚本按开源版写）。
   - 注意：不要同时装旧版 **Auto.js**（包名 `org.autojs.autojs`）。若两个都装了，系统无障碍列表里会出现**两个**服务，容易开错（见下方排障）。
2. 在 AutoJs6 里：
   - 授予**无障碍服务**（设置 → 无障碍 → 找到 **AutoJs6**，开启）。⚠️ 务必确认开的是 **AutoJs6 自带**的服务（`org.autojs.autojs6/...AccessibilityServiceUsher`），**不要**开成旧版 Auto.js 的（`org.autojs.autojs/...`）——两者共存时极易开错，开错会导致 `auto.service` 永远绑定不上、脚本卡死。
   - 首次运行脚本时，系统会弹**截屏授权** → 点「立即开始」（授权会被系统缓存，同一次 App 运行内后续运行不再弹）。
   - 首次运行后，控制台（`console.js`）会请求**悬浮窗权限** → 允许「在其他应用上层显示」。（拒绝也不影响跳广告，只是看不到控制台。）
   - 如需「音量上键停止」，在 AutoJs6 里授予**按键监听**权限（不授予也能跑，用悬浮图标停止即可）。
3. 把 `main.js` 导入 AutoJs6（文件管理器里用 AutoJs6 打开，或复制进 AutoJs6 的脚本目录）。
4. **运行方式**：建议在 AutoJs6 的脚本列表里点「运行」，让 AutoJs6 自己在前台执行（保证截屏授权框能正常弹出）。若用 `adb am start` 后台拉起，可能因「App 不在前台」导致 `images.requestScreenCapture()` 超时失败（见排障）。
5. 打开红果看剧即可，广告底部出现「上滑继续看短剧」约 1s 后自动上滑；控制台会 toast + 日志。

## 悬浮窗控制台（可选显示）

`main.js` 启动时会用**独立引擎**自动运行同目录的 `console.js`，在屏幕左上角显示实时控制台（复刻 Java 版 `FloatingConsoleService` 的显示）：

| 控件            | 作用                                           |
| ------------- | -------------------------------------------- |
| 表头（● 红果跳广告 ▾） | **拖动**移动浮窗；**点按**切换「展开 ↔ 最小化」                |
| 展开态           | 逐行显示：无障碍 / OCR识别 / 红果前台(含包名) / 最近OCR / 最近动作  |
| 最小化态          | 一行关键状态（无障碍✓ OCR✓ 红果✓）+「最近OCR / 最近动作」**横向滚动** |
| 「滚动详情」按钮      | 切换**最小化时是否滚动显示** OCR/动作长文本（偏好持久化）            |
| 「锁定」按钮        | 锁定/解锁浮窗位置：锁定后表头**不可拖动**（仍可点按折叠），避免误触移动；偏好持久化 |
| 「透明度」滑杆       | 拖动调节浮窗**整体不透明度**（20%~100%），偏好持久化、重启沿用        |
| 「关闭」按钮        | 关闭控制台浮窗（**不影响** `main.js` 继续跳广告）             |

- **行格式**：`最近OCR: <命中/未命中> | 广告标签✓/✗ | <底部OCR文本> @HH:mm:ss`、`最近动作: 上滑✓ @HH:mm:ss`。
- **数据通道**：两脚本通过 `storages('hongguo_skip_status')` 共享状态；`main.js` 每轮写入，`console.js` 每 0.5s 读取刷新（视图更新统一走 `ui.run()`）。
- **健壮性**：`console.js` 缺失 / 报错 / 无悬浮窗权限都**不影响**跳广告主流程；`main.js` 停止后控制台会在 ~12s 内自动关闭，避免残留浮窗。
- **为什么贴左上角、宽度 ≤45%**：浮窗也会被截屏，固定放在左上角且窄于半屏，可避开 main.js 的「右上广告标签区」与「底部提示带」，防止浮窗自己的文字被 OCR 误判。拖动时请尽量保持它不覆盖这两块区域。

> 不需要控制台：注释掉 `main.js` 里 `main()` 中的 `startConsole();` 即可。

## OCR 引擎选择

- **默认（推荐）**：内置 `ocr`，基于 Google ML Kit 离线中文模型，**无需联网**、无需额外插件。
- **更高精度 / 内置 ocr 识别不理想时**：装 **PaddleOCR 插件**（AutoJs6 插件中心搜 PaddleOCR PP-OCRv5），然后把 `main.js` 顶部 `USE_PADDLE = false` 改为 `true`，即用 `ocr.paddle.recognizeText()`。

## 常用调参（文件顶部常量）

| 常量                                                                              | 含义               | 默认    |
| ------------------------------------------------------------------------------- | ---------------- | ----- |
| `CAPTURE_INTERVAL`                                                              | 截屏识别间隔(ms)       | 1000  |
| `HIT_COOLDOWN`                                                                  | 命中后冷却(ms)        | 5000  |
| `CROP_TOP_RATIO`                                                                | 底部识别区起始高度比例（手机）  | 0.60  |
| `OCR_HIT_EXACT` / `OCR_SWIPE_WORDS` / `OCR_CONTENT_WORDS` / `OCR_DISMISS_WORDS` | 判定词表             | 见文件   |
| `USE_PADDLE`                                                                    | 是否用 PaddleOCR 插件 | false |

若「未命中」日志里底部文本已出现广告提示但没被识别，把那行实际文字加进 `OCR_HIT_EXACT` 或对应词表即可。

## 与 Java 版的关系

- 判定规则、区域比例、词表、冷却时间**逐条对齐**，效果应一致。
- 区别只在载体：Java 版是常驻前台服务 + 悬浮窗控制台；本脚本是 AutoJs6 内运行，靠日志/toast 看状态（可改 `log()` 行为或加 `ui` 做面板）。
- 真机已验证的 Java 版「OCR 停止自动恢复」在脚本版里不强制需要——AutoJs6 脚本本身常驻，异常可在 `loop()` 的 `try/catch` 里加重启逻辑（需要可补）。

## ⚠️ 真机排障记录（小米 HyperOS / MIUI 实测）

脚本在小米 HyperOS 上跑通前踩了以下坑，按重要性排列：

1. **无障碍服务开错（最常见、最隐蔽）**：设备若同时装了旧版 Auto.js（`org.autojs.autojs`）和 AutoJs6（`org.autojs.autojs6`），系统无障碍列表会出现两个服务。开错成旧版的 `org.autojs.autojs/com.stardust...AccessibilityService` 时，AutoJs6 自己的 `auto.service` 永远为 `null`，`auto.waitFor()` 静默卡死、无任何报错。`dumpsys accessibility` 还会显示该服务 `Crashed`。**修复**：用 `settings put secure enabled_accessibility_services` 把启用列表改为只含 AutoJs6 自身的 `org.autojs.autojs6/org.autojs.autojs.core.accessibility.AccessibilityServiceUsher`。
2. **`shell()` 读不到系统设置**：AutoJs6 非 root 的 `shell(cmd, false)` 能跑 `echo`（返回对象、`.result` 有值），但 `settings get` / `dumpsys ... | grep ...` 返回空——既不能读无障碍列表，也读不到前台包名（管道命令在非 shell 解释下整条失败）。因此脚本**不能**用 `shell()` 做开关/前台判定，一律改用原生 API：`auto.waitFor()` 绑无障碍、`currentPackage()` 判前台。（`currentPackage()` 依赖无障碍服务收到窗口切换事件，刚绑定时需等一次窗口变换才有值。）
3. **截屏授权「App 不在前台」超时**：`images.requestScreenCapture()` 要求 AutoJs6 处于前台。通过 `adb am start` 后台拉起脚本时，MIUI 会拦截、导致 `Start activity to request screen capture timeout (5000ms)`。**修复**：从 AutoJs6 自己的脚本列表里点「运行」让其在前台执行；或在拉起脚本前先把 AutoJs6 主界面置于前台。
4. **`currentPackage()` 偶发空值**：服务刚绑定、还没收到首个窗口事件时返回空。脚本 `loop()` 里每帧都会重新取，正常进入红果后即稳定返回 `com.phoenix.read`，不影响使用。
5. **Rhino 引擎只认 ES5**：AutoJs6 内嵌 Rhino，不支持 `for...of` / `let` / `const` / 箭头函数。脚本全程用 `var` + 索引 `for` + `function` 编写。
6. **`ocr.recognizeText()` 返回「类数组对象」而非真数组（最易踩、最隐蔽）**：Rhino 下 `ocr.recognizeText(img)` 返回的是一个 Proxy —— 有 `0..n-1` 下标与 `.length`，但 `instanceof Array === false`，用 `Array.isArray()` / `instanceof Array` 判定会全部落空。后果：若用 `blocks instanceof Array` 做分支，函数会直接走「非数组」分支返回空字符串，导致 **底部 OCR 文本恒为空、广告永远不被识别**（表现为日志 `OCR 广告标签=无 | 底部:` 且从不触发上滑）。**正确写法**：用 `isArrayLike(x)`（`x && typeof x==='object' && typeof x.length==='number'`）判定，再按下标 `for (var i=0;i<x.length;i++)` 遍历。诊断用 `ocr_probe.js`（`/sdcard/AutoJs6/hongguo-skip/`，已实测确认该返回形态）；一次性验证用 `verify_ad.js`（截当前屏、跑同款判据、命中即上滑）。

> 复核记录：此前「真机验证通过」仅验证了「无障碍+截屏授权+前台心跳」链路；真实广告「上滑/点跳过」动作因本 bug 从未被验证。修复 `blocksToText` / `findDismissBlock` 改用 `isArrayLike` 后，底部 OCR 文本才会被正确拼接，广告判定与手势才能生效。

日志查看：`adb logcat -s GlobalConsole:V`（AutoJs6 的 `log()` / `toast()` 都打在这个 tag 下）。
