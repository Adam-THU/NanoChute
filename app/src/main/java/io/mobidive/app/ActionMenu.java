package io.mobidive.app;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bind short model choices to the operations advertised by this frame only. */
final class ActionMenu {
    private static final Pattern ROW = Pattern.compile(
            "^#([1-9][0-9]{0,2})((?: (?:tap|type|scroll_up|scroll_down))+)([^\\n]*)$");
    private static final Pattern POINT = Pattern.compile("xy (0|[1-9][0-9]{0,2}) (0|[1-9][0-9]{0,2})");
    private final Map<String, Action> choices = new LinkedHashMap<>();
    private final Map<String, String> labels = new LinkedHashMap<>();
    private final StringBuilder rows = new StringBuilder();
    private final boolean image;

    ActionMenu(Scene scene) {
        image = scene.jpeg != null;
        for (String line : scene.text.split("\n")) {
            Matcher m = ROW.matcher(line);
            if (!m.matches()) continue;
            int target = Integer.parseInt(m.group(1));
            for (String op : m.group(2).trim().split(" ")) {
                if ("type".equals(op)) continue;
                int n = choices.size();
                String key = (n < 26 ? "" : Character.toString((char)('A' + n / 26 - 1)))
                        + (char)('A' + n % 26);
                String name = "tap".equals(op) ? "点按" : "scroll_up".equals(op) ? "向上滚动" : "向下滚动";
                choices.put(key, new Action(op, target, "", false));
                labels.put(key, name + m.group(3));
                rows.append(key).append(' ').append(labels.get(key)).append('\n');
                if (choices.size() >= 128 || rows.length() >= 2400) return;
            }
        }
    }

    String rows() { return rows.toString(); }

    String grammar() {
        StringBuilder root = new StringBuilder("root ::= \"wait\" | \"done\" | \"back\" | \"home\"");
        for (String k : choices.keySet()) root.append(" | \"").append(k).append('"');
        if (image) root.append(" | \"xy \" num \" \" num\nnum ::= \"0\" | [1-9] [0-9]{0,2}");
        return root.append('\n').toString();
    }

    Action parse(String reply) {
        if (choices.containsKey(reply)) return choices.get(reply);
        if ("wait".equals(reply) || "done".equals(reply) || "back".equals(reply) || "home".equals(reply))
            return new Action(reply, 0, "", false);
        Matcher m = POINT.matcher(reply);
        if (!image || !m.matches()) throw new IllegalArgumentException("Invalid selection");
        return new Action("tap_xy", 0, "", false, Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
    }

    String describe(Action action) {
        for (Map.Entry<String, Action> e : choices.entrySet()) {
            if (action.sameMove(e.getValue())) return labels.get(e.getKey());
        }
        return action.op + " " + action.destination();
    }
}
