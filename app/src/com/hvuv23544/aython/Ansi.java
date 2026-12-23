package com.hvuv23544.aython;

import android.graphics.Color;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.style.UnderlineSpan;

/**
 * 终端输出的 ANSI 转义解析。
 *
 * 只认 SGR（…m），其余 CSI 序列（清屏、光标移动、私有模式）直接吞掉——
 * Android 的 TextView 不是终端，留着只会显示成 `[1;32m` 这种垃圾。
 * 支持 8 色 / 亮色 / 256 色 / 真彩色，以及粗体、下划线。
 */
final class Ansi {

    private static final int[] BASE16 = {
            0xFF000000, 0xFFCD0000, 0xFF00CD00, 0xFFCDCD00,
            0xFF0000EE, 0xFFCD00CD, 0xFF00CDCD, 0xFFE5E5E5,
            0xFF7F7F7F, 0xFFFF0000, 0xFF00FF00, 0xFFFFFF00,
            0xFF5C5CFF, 0xFFFF00FF, 0xFF00FFFF, 0xFFFFFFFF,
    };

    private Ansi() {}

    static boolean hasEscape(String s) {
        return s.indexOf('\u001b') >= 0;
    }

    static Spannable parse(String text, int defFg) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        int fg = defFg;
        int bg = 0;
        boolean bold = false;
        boolean underline = false;
        int mark = 0;               // 当前样式从 out 的哪个位置开始

        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c != '\u001b' || i + 1 >= n) {
                i++;
                continue;
            }
            char kind = text.charAt(i + 1);
            if (kind == '[') {
                int j = i + 2;
                while (j < n && !(text.charAt(j) >= 0x40 && text.charAt(j) <= 0x7E)) j++;
                if (j >= n) break;
                char finalByte = text.charAt(j);
                String body = text.substring(i + 2, j);
                int startInOut = out.length();
                out.append(text, mark, i);              // 转义前的正文
                applyStyle(out, startInOut, out.length(), fg, bg, bold, underline);
                if (finalByte == 'm') {
                    int[] st = sgr(body, fg, bg, bold, underline);
                    fg = st[0];
                    bg = st[1];
                    bold = st[2] != 0;
                    underline = st[3] != 0;
                }
                // 其它 CSI（K/J/H/…）直接丢弃
                i = j + 1;
                mark = i;
            } else if (kind == ']') {
                // OSC … BEL 或 ST，整段丢
                int j = i + 2;
                while (j < n && text.charAt(j) != '\u0007') j++;
                i = Math.min(n, j + 1);
                mark = i;
            } else {
                i += 2;
            }
        }
        int s = out.length();
        out.append(text, mark, n);
        applyStyle(out, s, out.length(), fg, bg, bold, underline);
        return out;
    }

    private static void applyStyle(SpannableStringBuilder out, int s, int e,
                                   int fg, int bg, boolean bold, boolean underline) {
        if (s >= e) return;
        out.setSpan(new ForegroundColorSpan(fg), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (bg != 0) out.setSpan(new BackgroundColorSpan(bg), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (bold) out.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (underline) out.setSpan(new UnderlineSpan(), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /** 返回 {fg, bg, bold, underline}；解析失败就当复位 */
    private static int[] sgr(String body, int fg, int bg, boolean bold, boolean underline) {
        int[] out = {fg, bg, bold ? 1 : 0, underline ? 1 : 0};
        if (body.isEmpty()) {
            out[0] = 0xFFD8D8D8;
            out[1] = 0;
            out[2] = 0;
            out[3] = 0;
            return out;
        }
        String[] parts = body.replace(':', ';').split(";", -1);
        int k = 0;
        while (k < parts.length) {
            int v;
            try {
                v = parts[k].trim().isEmpty() ? 0 : Integer.parseInt(parts[k].trim());
            } catch (NumberFormatException e) {
                v = 0;
            }
            if (v == 0) {
                out[0] = 0xFFD8D8D8;
                out[1] = 0;
                out[2] = 0;
                out[3] = 0;
            } else if (v >= 1 && v <= 9) {
                if (v == 1) out[2] = 1;
                if (v == 4) out[3] = 1;
                if (v == 22) out[2] = 0;
                if (v == 24) out[3] = 0;
            } else if (v >= 30 && v <= 37) {
                out[0] = BASE16[v - 30];
            } else if (v >= 90 && v <= 97) {
                out[0] = BASE16[v - 90 + 8];
            } else if (v == 39) {
                out[0] = 0xFFD8D8D8;
            } else if (v >= 40 && v <= 47) {
                out[1] = BASE16[v - 40];
            } else if (v >= 100 && v <= 107) {
                out[1] = BASE16[v - 100 + 8];
            } else if (v == 49) {
                out[1] = 0;
            } else if (v == 38 || v == 48) {
                int target = v == 38 ? 0 : 1;
                if (k + 1 < parts.length && "5".equals(parts[k + 1].trim())) {
                    int idx = num(parts, k + 2);
                    out[target] = xterm(idx);
                    k += 2;
                } else if (k + 1 < parts.length && "2".equals(parts[k + 1].trim())) {
                    int r = num(parts, k + 2), g = num(parts, k + 3), b = num(parts, k + 4);
                    out[target] = 0xFF000000 | (r << 16) | (g << 8) | b;
                    k += 4;
                }
            }
            k++;
        }
        return out;
    }

    private static int num(String[] parts, int i) {
        if (i >= parts.length) return 0;
        try {
            return Integer.parseInt(parts[i].trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** xterm-256 → ARGB */
    private static int xterm(int i) {
        if (i < 16) return BASE16[Math.max(0, i)];
        if (i >= 232) {
            int v = 8 + (i - 232) * 10;
            return 0xFF000000 | (v << 16) | (v << 8) | v;
        }
        int n = i - 16;
        int r = n / 36, g = (n % 36) / 6, b = n % 6;
        int[] lv = {0, 95, 135, 175, 215, 255};
        return 0xFF000000 | (lv[r] << 16) | (lv[g] << 8) | lv[b];
    }

    /** 常用短名字，方便 Java 侧自己打彩色日志 */
    static String fg(int code, String text) {
        return "\u001b[" + code + "m" + text + "\u001b[0m";
    }

    static final int RESET = 0;
}
