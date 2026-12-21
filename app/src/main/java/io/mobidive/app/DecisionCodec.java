package io.mobidive.app;

import java.util.HashMap;
import java.util.Map;

/**
 * Parse exactly one flat JSON object. Android's JSONObject(String) also accepts
 * comments, duplicate keys and unquoted values, undesirable for an action channel.
 * These checks constrain the wire format, not which UI target a task should choose.
 */
final class DecisionCodec {
    private final String input;
    private int pos;
    private final Map<String, Object> fields = new HashMap<>();

    static Update update(String json) {
        DecisionCodec r = new DecisionCodec(json);
        String kind = r.required("kind", String.class);
        String goal = r.required("goal", String.class);
        if (r.fields.size() != 2 || !kind.matches("replace|append|cancel|wait|ignore")
                || goal.length() > 1024 || !printable(goal)) throw invalid();
        boolean hasGoal = kind.equals("replace") || kind.equals("append");
        if (hasGoal ? goal.trim().isEmpty() : !goal.isEmpty()) throw invalid();
        return new Update(kind, goal.trim());
    }

    static Action action(String json) {
        return action(json, false);
    }

    static Action action(String json, boolean image) {
        DecisionCodec r = new DecisionCodec(json);
        String op = r.required("op", String.class);
        int target = r.required("target", Integer.class);
        String text = r.required("text", String.class);
        boolean sensitive = r.required("sensitive", Boolean.class);
        if ("tap_xy".equals(op)) {
            if (!image || r.fields.size() != 6 || target != 0 || !text.isEmpty()) throw invalid();
            Action point = new Action(op, target, text, sensitive,
                    r.required("x", Integer.class), r.required("y", Integer.class));
            if (!point.validPoint()) throw invalid();
            return point;
        }
        if (r.fields.size() != 4 || !op.matches("tap|type|scroll_up|scroll_down|back|home|wait|done")
                || text.length() > 512 || !printable(text)) throw invalid();
        boolean needsTarget = op.matches("tap|type|scroll_up|scroll_down");
        if (needsTarget != (target > 0) || op.equals("type") == text.isEmpty()) throw invalid();
        return new Action(op, target, text, sensitive || op.equals("type"));
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("模型未返回有效的结构化决策");
    }

    private static boolean printable(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c) || Character.isLowSurrogate(c)) return false;
            if (Character.isHighSurrogate(c)
                    && (++i == text.length() || !Character.isLowSurrogate(text.charAt(i)))) return false;
        }
        return true;
    }

    private <T> T required(String key, Class<T> type) {
        Object value = fields.get(key);
        if (!type.isInstance(value)) throw invalid();
        return type.cast(value);
    }

    private DecisionCodec(String input) {
        if (input == null || input.length() > 4096) throw invalid();
        this.input = input;
        expect('{');
        do {
            String key = string();
            expect(':');
            Object value;
            if (peek() == '"') value = string();
            else if (input.startsWith("true", pos)) { value = true; pos += 4; }
            else if (input.startsWith("false", pos)) { value = false; pos += 5; }
            else {
                int start = pos;
                while (pos < input.length() && input.charAt(pos) >= '0' && input.charAt(pos) <= '9') pos++;
                int count = pos - start;
                if (count == 0 || count > 6 || (count > 1 && input.charAt(start) == '0')) throw invalid();
                value = Integer.parseInt(input.substring(start, pos));
            }
            if (fields.put(key, value) != null || fields.size() > 6) throw invalid();
            if (peek() == '}') break;
            expect(',');
        } while (true);
        expect('}');
        skipSpace();
        if (pos != input.length()) throw invalid();
    }

    private void skipSpace() {
        while (pos < input.length() && " \t\r\n".indexOf(input.charAt(pos)) >= 0) pos++;
    }

    private char peek() {
        skipSpace();
        if (pos >= input.length()) throw invalid();
        return input.charAt(pos);
    }

    private void expect(char expected) {
        if (peek() != expected) throw invalid();
        pos++;
    }

    private String string() {
        expect('"');
        StringBuilder s = new StringBuilder();
        while (pos < input.length()) {
            char c = input.charAt(pos++);
            if (c == '"') return s.toString();
            if (c < 32) throw invalid();
            if (c == '\\') {
                if (pos >= input.length()) throw invalid();
                c = input.charAt(pos++);
                if (c == 'u') {
                    if (pos + 4 > input.length()) throw invalid();
                    String hex = input.substring(pos, pos + 4);
                    if (!hex.matches("[0-9a-fA-F]{4}")) throw invalid();
                    c = (char) Integer.parseInt(hex, 16);
                    pos += 4;
                } else if ("\"\\/".indexOf(c) < 0) {
                    // Other JSON escapes are control characters, never accepted here.
                    throw invalid();
                }
            }
            s.append(c);
        }
        throw invalid();
    }
}
