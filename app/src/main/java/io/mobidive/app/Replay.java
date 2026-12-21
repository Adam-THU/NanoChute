package io.mobidive.app;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Deterministic, isolated fixture. No real input, model service or Android dispatch. */
final class Replay {
    static void run(Consumer<String> trace) throws Exception {
        CountDownLatch planning = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        final class Device implements Surface {
            volatile int cursor;
            @Override public Scene observe() {
                return new Scene("fixture", "screen " + cursor, "revision " + cursor);
            }
            @Override public boolean perform(Scene s, Action action, java.util.function.BooleanSupplier valid) {
                if (!s.sameSurface(observe()) || !valid.getAsBoolean()) return false;
                if (action.target != cursor + 1) throw new AssertionError("obsolete dispatch");
                cursor++;
                return true;
            }
        }
        Device fixture = new Device();
        Backend script = new Backend() {
            @Override public Update listen(byte[] bytes, String goal, boolean partial) {
                return new Update("replace", bytes[0] == 1 ? "old" : "new");
            }
            @Override public Action decide(String goal, String history, Scene scene) throws Exception {
                if (goal.equals("old")) {
                    planning.countDown();
                    if (!release.await(2, TimeUnit.SECONDS)) throw new IllegalStateException();
                    return new Action("tap", 99, "", false);
                }
                int step = fixture.cursor;
                return step == 2 ? new Action("done", 0, "", false)
                        : new Action("tap", step + 1, "", false);
            }
            @Override public void cancelDecision() { /* Simulate a provider that cannot cancel. */ }
            @Override public void close() { release.countDown(); }
        };
        try (Harness h = new Harness(script, fixture, true, event -> {
            trace.accept(event);
            if (event.endsWith("task.done")) done.countDown();
        })) {
            h.audio(h.onset(), new byte[]{1}, false);
            if (!planning.await(2, TimeUnit.SECONDS)) throw new IllegalStateException();
            trace.accept("模拟改口 · 原决策仍在计算");
            h.audio(h.onset(), new byte[]{2}, false);
            release.countDown();
            if (!done.await(4, TimeUnit.SECONDS) || fixture.cursor != 2) throw new IllegalStateException();
            trace.accept("通过 · 丢弃过期响应，完成两步虚拟操作");
        }
    }
}
