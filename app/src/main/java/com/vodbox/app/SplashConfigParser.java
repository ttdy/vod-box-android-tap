package com.vodbox.app;

import org.json.JSONObject;

/**
 * 启动图远程配置解析器。
 *
 * <p>远程 abc.json 是人工在网页上维护的，实际出现过末尾多余逗号的情况，
 * 标准 {@link JSONObject} 会直接把整份配置判为非法，导致启动图永远不更新。
 * 这里先按标准 JSON 解析，失败后再忽略字符串外、紧挨着 } 或 ] 的多余逗号重试。</p>
 */
final class SplashConfigParser {

    private SplashConfigParser() {
    }

    static JSONObject parseObject(String raw) {
        if (raw == null) return null;
        String json = raw.trim();
        if (json.startsWith("\uFEFF")) json = json.substring(1).trim();
        if (json.isEmpty()) return null;
        try {
            return new JSONObject(json);
        } catch (Exception strictError) {
            try {
                return new JSONObject(stripTrailingCommas(json));
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    /**
     * 去掉对象/数组末尾多余的逗号（例如 {"a":1,}），只处理字符串字面量之外的内容，
     * 不会改写 URL 或说明文字中的 "},"、"]" 等字符。
     */
    static String stripTrailingCommas(String json) {
        if (json == null) return null;
        StringBuilder out = new StringBuilder(json.length());
        boolean inString = false;
        boolean escaped = false;
        int length = json.length();
        for (int i = 0; i < length; i++) {
            char ch = json.charAt(i);
            if (inString) {
                out.append(ch);
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (ch == '"') {
                    inString = false;
                }
            } else if (ch == '"') {
                inString = true;
                out.append(ch);
            } else if (ch == ',') {
                int next = i + 1;
                while (next < length && Character.isWhitespace(json.charAt(next))) next++;
                if (next >= length || (json.charAt(next) != '}' && json.charAt(next) != ']')) {
                    out.append(ch);
                }
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }
}
