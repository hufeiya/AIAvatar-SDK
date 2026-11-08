package com.neethu.talkshowsidecar;

/**
 * 事件 → 「一行一事件 JSON」。字段与 app 侧 DanmakuCodec.parseEvent 的契约严格一致
 * （docs/talkshow-feasibility.md §6.1）：
 *   chat   {"type":"chat","user":"..","text":".."}
 *   like   {"type":"like","user":"..","count":N}
 *   gift   {"type":"gift","user":"..","gift":"..","count":N}
 *   follow {"type":"follow","user":".."}
 *   enter  {"type":"enter","user":".."}
 * type 用小写（app 侧大小写不敏感）；count 缺省即 1 的场景直接省略。手写 JSON 转义
 * 避免为几百行工具引入 Jackson。用户昵称可能含引号/emoji/控制字符，esc 必须全覆盖。
 */
final class EventJson {

    private EventJson() {
    }

    static String chat(String user, String text) {
        return "{\"type\":\"chat\",\"user\":" + esc(user) + ",\"text\":" + esc(text) + "}";
    }

    static String like(String user, long count) {
        return "{\"type\":\"like\",\"user\":" + esc(user) + ",\"count\":" + count + "}";
    }

    static String gift(String user, String gift, long count) {
        return "{\"type\":\"gift\",\"user\":" + esc(user) + ",\"gift\":" + esc(gift) + ",\"count\":" + count + "}";
    }

    static String follow(String user) {
        return "{\"type\":\"follow\",\"user\":" + esc(user) + "}";
    }

    static String enter(String user) {
        return "{\"type\":\"enter\",\"user\":" + esc(user) + "}";
    }

    /** 最小 JSON 字符串转义：反斜杠、引号与全部控制字符；UTF-8 原样透传。 */
    static String esc(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
