package com.example.hongguoskipper;

/**
 * 各服务共享的运行状态，供悬浮窗控制台实时读取。
 * 所有服务与悬浮窗同进程，直接用 volatile 静态字段即可，无需跨进程通信。
 */
public final class StatusBus {
    public static volatile boolean accessibilityConnected = false;
    public static volatile boolean ocrRunning = false;
    public static volatile boolean hongguoForeground = false;
    public static volatile String foregroundPkg = "";
    public static volatile String lastOcrText = "";
    public static volatile boolean lastOcrAdLabel = false;
    public static volatile String lastOcrResult = "";   // 命中-上滑 / 命中-跳过 / 未命中 / ""
    public static volatile long lastOcrTime = 0;
    public static volatile String lastAction = "";        // 上滑 ✓ / 点击(x,y) / 上滑✗ / …
    public static volatile long lastActionTime = 0;

    private StatusBus() { }
}
