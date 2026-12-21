package io.mobidive.app;

final class Action {
    final String op;
    final int target;
    final String text;
    final boolean sensitive;
    // Normalized to the current window image. Non-coordinate actions have neither axis.
    final int x, y;

    Action(String op, int target, String text, boolean sensitive) {
        this(op, target, text, sensitive, -1, -1);
    }

    Action(String op, int target, String text, boolean sensitive, int x, int y) {
        this.op = op;
        this.target = target;
        this.text = text;
        this.sensitive = sensitive;
        this.x = x;
        this.y = y;
    }

    boolean sameMove(Action other) {
        return other != null && op.equals(other.op) && target == other.target
                && x == other.x && y == other.y;
    }

    String destination() {
        if ("tap_xy".equals(op)) return "(" + x + "," + y + ")";
        return target > 0 ? "#" + target : "";
    }

    boolean validPoint() {
        return x >= 0 && x <= 999 && y >= 0 && y <= 999;
    }

    boolean executable() {
        if (sensitive || op == null || !"".equals(text)) return false;
        if ("tap_xy".equals(op)) return target == 0 && validPoint();
        if (x != -1 || y != -1) return false;
        switch (op) {
            case "back":
            case "home":
                return target == 0;
            case "tap":
            case "scroll_up":
            case "scroll_down":
                return target > 0;
            default:
                return false;
        }
    }
}
