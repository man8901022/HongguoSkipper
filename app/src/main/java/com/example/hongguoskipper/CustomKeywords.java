package com.example.hongguoskipper;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 用户自定义 OCR 命中标签的存取。
 * 存储：hg_skip_prefs / custom_keywords，以单个字符串保存（逗号分隔展示用），
 * 解析时按 逗号/顿号/分号/竖线/换行/空格 任意分隔拆词，方便手机上随手输入。
 * OCR 每帧读取（SharedPreferences 首次加载后常驻内存，开销可忽略），改完立即生效，无需重启服务。
 */
public class CustomKeywords {

    private static final String KEY = "custom_keywords";
    /** 最多允许的标签数量（防止无限堆积拖慢每帧匹配） */
    public static final int MAX_COUNT = 20;
    /** 单个标签最大长度（OCR 识别的长句不适合当标签） */
    public static final int MAX_LEN = 20;

    private CustomKeywords() { }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences("hg_skip_prefs", Context.MODE_PRIVATE);
    }

    /** 读取全部自定义标签（已按输入顺序去重） */
    public static List<String> load(Context ctx) {
        return parse(prefs(ctx).getString(KEY, ""));
    }

    /** 覆盖保存 */
    public static void save(Context ctx, List<String> words) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        if (words != null) {
            for (String w : words) {
                if (w == null) continue;
                String t = w.trim();
                if (!t.isEmpty()) set.add(t);
            }
        }
        prefs(ctx).edit().putString(KEY, join(new ArrayList<>(set))).apply();
    }

    /** 拼回逗号分隔字符串（展示 + 存储） */
    public static String join(List<String> words) {
        if (words == null || words.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (sb.length() > 0) sb.append("，");
            sb.append(w);
        }
        return sb.toString();
    }

    /** 解析用户输入：支持 逗号/顿号/分号/竖线/换行/空格 任意分隔，去空去重 */
    public static List<String> parse(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        String[] parts = raw.split("[,，、;；|\\n\\r\\t ]+");
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String p : parts) {
            if (p == null) continue;
            String t = p.trim();
            if (t.isEmpty()) continue;
            if (t.length() > MAX_LEN) t = t.substring(0, MAX_LEN);
            seen.add(t);
        }
        out.addAll(seen);
        return out;
    }

    /** 每帧匹配用数组（空数组表示未配置自定义标签） */
    public static String[] array(Context ctx) {
        List<String> l = load(ctx);
        return l.toArray(new String[0]);
    }
}
