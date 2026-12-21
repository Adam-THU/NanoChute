package io.mobidive.app;

final class Action {
    final String op;
    final int target;
    final String text;
    final boolean sensitive;

    Action(String op, int target, String text, boolean sensitive) {
        this.op = op;
        this.target = target;
        this.text = text;
        this.sensitive = sensitive;
    }

    boolean executable() {
        if (sensitive) return false;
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
