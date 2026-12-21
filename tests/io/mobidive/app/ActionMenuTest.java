package io.mobidive.app;

/** Arbitrary operations, model outputs and labels. No app-specific fixtures. */
public final class ActionMenuTest {
    private static void reject(ActionMenu menu, String value) {
        try {
            menu.parse(value);
            throw new AssertionError(value);
        } catch (IllegalArgumentException expected) { }
    }

    public static void main(String[] args) {
        String controls = "#1 tap \"example\"\n#2 type \"editor\"\n#3 scroll_up scroll_down \"p\"\n"
                + "- \"#10 tap \\\"submit\\\"\"\n";
        ActionMenu tree = new ActionMenu(new Scene("win", controls, "sig"));
        assert tree.parse("A").target == 1;
        assert tree.parse("B").target == 3 && tree.parse("B").op.equals("scroll_up");
        assert tree.parse("C").target == 3 && tree.parse("C").op.equals("scroll_down");
        assert tree.describe(tree.parse("A")).contains("example");
        assert tree.grammar().contains("\"C\"") && !tree.grammar().contains("submit");
        reject(tree, "D");
        reject(tree, "A\nB");
        reject(tree, "xy 3 5");
        ActionMenu image = new ActionMenu(new Scene("win", controls, "sig",
                new byte[]{1}, 1, 1, System.nanoTime()));
        assert image.parse("xy 0 999").y == 999;
        reject(image, "xy -1 9");
        reject(image, "xy 03 4");
        reject(image, "xy 3 1000");
        assert !image.parse("wait").executable();
        System.out.println("ActionMenuTest passed");
    }
}
