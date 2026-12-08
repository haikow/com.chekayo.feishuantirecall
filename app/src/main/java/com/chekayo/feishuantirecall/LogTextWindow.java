package com.chekayo.feishuantirecall;

/** 仅限制展示窗口，复制仍使用读取到的完整快照；截断不拆分 UTF-16 字符。 */
final class LogTextWindow {
    static final int MAX_CHARS = 30000;
    static final int MAX_LINES = 600;

    static String display(String source, boolean newestAtEnd) {
        String text = source == null ? "" : source;
        if (text.isEmpty()) return "暂无日志";
        int start = 0, end = text.length(), lines = 0;
        if (newestAtEnd) {
            start = Math.max(0, end - MAX_CHARS);
            if (start > 0 && Character.isLowSurrogate(text.charAt(start))) start++;
            for (int i = end - 1; i >= start; i--) {
                if (text.charAt(i) == '\n' && i != end - 1 && ++lines >= MAX_LINES) { start = i + 1; break; }
            }
            if (start > 0) return "较早内容已折叠，复制可获取完整快照。\n\n" + text.substring(start);
        } else {
            end = Math.min(end, MAX_CHARS);
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            for (int i = 0; i < end; i++) {
                if (text.charAt(i) == '\n' && ++lines >= MAX_LINES) { end = i + 1; break; }
            }
            if (end < text.length()) return text.substring(0, end) + "\n\n较早内容已折叠，复制可获取完整快照。";
        }
        return text;
    }
    private LogTextWindow() { }
}
