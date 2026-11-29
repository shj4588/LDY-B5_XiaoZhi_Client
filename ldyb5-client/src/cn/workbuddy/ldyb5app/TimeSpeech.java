package cn.workbuddy.ldyb5app;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v0.6.6：中文口语「时间/时长」解析（纯 Java，无 Android 依赖，可离线跑用例）。
 *
 * 用于定点播放：把云端 LLM 原样传下来的口语（「三分二十秒」「第十分钟」「一个半小时」
 * 「两分半」「一半」）换算成毫秒。LLM 不做数字换算，换算一律在本机做 —— 云端把
 * 「三分二十秒」转成 200 还是 320 完全不可控，本地解析才稳。
 *
 * 约定：
 * · 没有单位、只有数字 → 按「秒」理解（「跳到90」= 1分30秒）；
 * · mm:ss / hh:mm:ss → 按时间点解析；
 * · 「一半/中间」→ 传进来的总时长的一半；「百分之N」→ 总时长的 N%；
 * · 解析失败返回 -1，由调用方回一句「没听懂」。
 */
public final class TimeSpeech {

    private TimeSpeech() {
    }

    private static final String CN_DIGITS = "0-9零一二三四五六七八九十百千万";

    /** 全角/口语归一：全角数字、全角冒号、两→二、一刻钟、半小时、钟头 */
    public static String norm(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '０' && c <= '９') {
                c = (char) ('0' + (c - '０'));       // 全角数字
            } else if (c == '：') {
                c = ':';
            } else if (c == '　' || c == ' ') {
                continue;                            // 去掉空格
            } else if (c == '两') {
                c = '二';
            } else if (c == '〇' || c == '○' || c == 'O' || c == 'o') {
                c = '零';
            }
            b.append(c);
        }
        String s = b.toString();
        s = s.replace("钟头", "小时");
        // 固定短语先落地（顺序不能乱：「一个半小时」要在「半小时」之前）
        s = s.replace("一个半小时", "90分钟");
        s = s.replace("一小时半", "90分钟");
        s = s.replace("半个小时", "30分钟");
        s = s.replace("半小时", "30分钟");
        s = s.replace("半分钟", "30秒");
        s = s.replace("一刻钟", "15分钟");
        s = s.replace("三刻钟", "45分钟");
        return s;
    }

    /** 中文数字单字 → 0~9；不是数字返回 -1 */
    private static int cnDigit(char c) {
        switch (c) {
            case '一': return 1;
            case '二': return 2;
            case '三': return 3;
            case '四': return 4;
            case '五': return 5;
            case '六': return 6;
            case '七': return 7;
            case '八': return 8;
            case '九': return 9;
            default: return -1;
        }
    }

    /**
     * 解析中文整数（支持 零/十/百/千/万）。无法解析返回 -1。
     * 「一百零五」→105、「二十」→20、「十五」→15、「九」→9。
     */
    public static long cnInt(String s) {
        if (s == null || s.length() == 0) {
            return -1;
        }
        long total = 0;      // 万以上累计
        long section = 0;    // 万以下当前节
        long num = 0;        // 待定数字
        boolean any = false; // 见过数字或单位
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                num = num * 10 + (c - '0');   // 支持 "90" 这种连写
                any = true;
            } else if (cnDigit(c) >= 0) {
                num = num * 10 + cnDigit(c);
                any = true;
            } else if (c == '零') {
                any = true;                    // 一百零五：跳过占位
            } else if (c == '十' || c == '百' || c == '千') {
                long unit = c == '十' ? 10 : (c == '百' ? 100 : 1000);
                if (num == 0) {
                    num = 1;                   // 「十五」「一百」的隐含 1
                }
                section += num * unit;
                num = 0;
                any = true;
            } else if (c == '万') {
                if (num == 0 && section == 0) {
                    num = 1;
                }
                total += (section + num) * 10000L;
                section = 0;
                num = 0;
                any = true;
            } else {
                return -1;                     // 出现非数字字符
            }
        }
        if (!any) {
            return -1;
        }
        return total + section + num;
    }

    /** 毫秒 → 「1小时02分/3分20秒」口语 */
    public static String human(long ms) {
        if (ms < 0) {
            ms = 0;
        }
        long t = ms / 1000L;
        long h = t / 3600L;
        long m = (t % 3600L) / 60L;
        long sec = t % 60L;
        StringBuilder b = new StringBuilder();
        if (h > 0) {
            b.append(h).append("小时");
        }
        if (m > 0) {
            b.append(m).append("分");
        }
        if (sec > 0 || b.length() == 0) {
            b.append(sec).append("秒");
        }
        return b.toString();
    }

    /**
     * 口语 → 毫秒时长/时间点。
     *
     * @param raw     用户原话（可含「跳到」「第」「大概」等杂词）
     * @param totalMs 当前内容总时长；<=0 表示未知（直播/流媒体），此时「一半」类解析失败
     * @return 毫秒；无法解析返回 -1
     */
    public static long parseMs(String raw, long totalMs) {
        String s = norm(raw);
        if (s.length() == 0) {
            return -1;
        }

        // ① hh:mm:ss / mm:ss
        Matcher clock = Pattern.compile("(\\d{1,2}):(\\d{1,2})(?::(\\d{1,2}))?").matcher(s);
        if (clock.find()) {
            long a = Long.parseLong(clock.group(1));
            long b = Long.parseLong(clock.group(2));
            long c = clock.group(3) == null ? 0 : Long.parseLong(clock.group(3));
            if (clock.group(3) == null) {
                return (a * 60 + b) * 1000L;          // mm:ss
            }
            return (a * 3600 + b * 60 + c) * 1000L;   // hh:mm:ss
        }

        // ② 比例词
        if (s.contains("一半") || s.contains("中间") || s.contains("中点")) {
            return totalMs > 0 ? totalMs / 2 : -1;
        }
        Matcher pct = Pattern.compile("百分之([" + CN_DIGITS + "]+)").matcher(s);
        if (pct.find() && totalMs > 0) {
            long v = cnInt(pct.group(1));
            if (v > 0) {
                return totalMs * Math.min(100, v) / 100;
            }
        }
        if (s.equals("半") || s.contains("半分钟")) {
            return 30_000L;
        }

        // ③ 「数字+单位」逐段累加
        long ms = 0;
        boolean any = false;
        String lastUnit = "";
        Matcher m = Pattern.compile("([" + CN_DIGITS + "]+)(小时|分钟|分|秒钟|秒)").matcher(s);
        while (m.find()) {
            long v = cnInt(m.group(1));
            if (v <= 0) {
                continue;
            }
            String u = m.group(2);
            if (u.startsWith("小时")) {
                ms += v * 3600_000L;
            } else if (u.startsWith("分")) {
                ms += v * 60_000L;
            } else {
                ms += v * 1000L;
            }
            lastUnit = u;
            any = true;
        }
        if (any) {
            // 「两分半」= 2分30秒、「两小时半」= 2小时30分；「三秒半」退化为 3 秒
            if (s.endsWith("半")) {
                if (lastUnit.startsWith("小时")) {
                    ms += 1_800_000L;
                } else if (lastUnit.startsWith("分")) {
                    ms += 30_000L;
                }
            }
            return ms;
        }

        // ④ 纯数字（无单位）→ 按秒
        Matcher bare = Pattern.compile("([" + CN_DIGITS + "]+)").matcher(s);
        if (bare.find()) {
            long v = cnInt(bare.group(1));
            if (v > 0) {
                return v * 1000L;
            }
        }
        return -1;
    }

    /** 相对秒数：解析失败时用默认值 */
    public static long relMsOrDefault(String raw, long defMs) {
        if (raw == null || raw.trim().length() == 0) {
            return defMs;
        }
        long v = parseMs(raw, -1);
        return v > 0 ? v : defMs;
    }
}
