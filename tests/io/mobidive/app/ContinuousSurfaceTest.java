package io.mobidive.app;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Exercise the real sampler. A subsequent device read proves the prior result was published. */
public final class ContinuousSurfaceTest {
    private static final Action TAP = new Action("tap", 1, "", false);

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        check(latch.await(4, TimeUnit.SECONDS), "Timed out waiting for screen I/O");
    }

    private static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        void pause() throws InterruptedException {
            entered.countDown();
            await(release);
        }
    }

    private static Scene frame(String version) {
        return new Scene("window", "", version, new byte[]{1}, 1, 1, System.nanoTime());
    }

    private abstract static class Device implements Surface {
        @Override public boolean perform(Scene expected, Action action, BooleanSupplier valid)
                throws Exception {
            throw new AssertionError("Unexpected dispatch");
        }
    }

    private static void slowConsumerGetsNewest() throws Exception {
        Gate second = new Gate(), fourth = new Gate();
        Device device = new Device() {
            int count;
            @Override public Scene observe() throws InterruptedException {
                if (++count == 2) second.pause();
                if (count == 4) fourth.pause();
                return frame("v" + count);
            }
        };
        try (ContinuousSurface stream = new ContinuousSurface(device, 1)) {
            Scene initial = stream.observe();
            check(initial.signature.equals("v1"), "Missing first image");
            // Hold the planner's first observation while two newer images arrive.
            second.release.countDown();
            await(fourth.entered);
            check(!stream.current(initial), "Old decision survived a screen change");
            check(stream.observe().signature.equals("v3"), "Queued an obsolete image");
            check(stream.stats().contains("images=3 replaced=1 reads=2"), stream.stats());
        }
    }

    private static void invalidReadsAndClose() throws Exception {
        Gate deny = new Gate(), expired = new Gate(), recover = new Gate(), last = new Gate();
        CountDownLatch interrupted = new CountDownLatch(1);
        Device device = new Device() {
            int count;
            @Override public Scene observe() throws InterruptedException {
                switch (++count) {
                    case 1: return frame("initial");
                    case 2:
                        deny.pause();
                        throw new IllegalStateException("protected");
                    case 3:
                        expired.pause();
                        return new Scene("window", "", "expired", null, 0, 0,
                                System.nanoTime() - TimeUnit.SECONDS.toNanos(10));
                    case 4:
                        recover.pause();
                        return frame("recovered");
                    default:
                        try { last.pause(); }
                        catch (InterruptedException stop) {
                            interrupted.countDown();
                            throw stop;
                        }
                        throw new AssertionError("Sampler was not interrupted");
                }
            }
        };
        ContinuousSurface stream = new ContinuousSurface(device, 1);
        try {
            Scene initial = stream.observe();
            deny.release.countDown();
            await(expired.entered);
            check(!stream.current(initial), "Denied window retained the old frame");
            expired.release.countDown();
            await(recover.entered);
            check(!stream.current(frame("expired")), "Accepted an expired observation");
            check(stream.stats().contains("unavailable=2"), stream.stats());
            recover.release.countDown();
            await(last.entered);
            check(stream.observe().signature.equals("recovered"), "Sampler did not recover");
        } finally {
            stream.close();
        }
        await(interrupted);
        check(!stream.current(frame("recovered")), "Closed session retained an image");
        try {
            stream.observe();
            throw new AssertionError("Read after close");
        } catch (IllegalStateException closed) { /* expected */ }
    }

    private static void refreshAfterDispatch(boolean accepted) throws Exception {
        Gate refresh = new Gate();
        Device device = new Device() {
            boolean attempted;
            @Override public Scene observe() throws InterruptedException {
                if (!attempted) return frame("old");
                refresh.pause();
                return frame("after");
            }
            @Override public boolean perform(Scene expected, Action action, BooleanSupplier valid) {
                attempted = true;
                return valid.getAsBoolean() && accepted;
            }
        };
        try (ContinuousSurface stream = new ContinuousSurface(device, 1)) {
            Scene original = stream.observe();
            check(!stream.perform(frame("wrong"), TAP, () -> true), "Accepted stale decision");
            check(stream.perform(original, TAP, () -> true) == accepted, "Wrong dispatch result");
            await(refresh.entered);
            check(!stream.current(original), "Reused pre-dispatch observation");
            refresh.release.countDown();
            check(stream.observe().signature.equals("after"), "Missing refreshed scene");
        }
    }

    private static void closeRevokesInFlightPermit() throws Exception {
        Gate dispatch = new Gate();
        Device device = new Device() {
            @Override public Scene observe() { return frame("open"); }
            @Override public boolean perform(Scene expected, Action action, BooleanSupplier valid)
                    throws InterruptedException {
                dispatch.pause();
                return valid.getAsBoolean();
            }
        };
        ContinuousSurface stream = new ContinuousSurface(device, 1);
        FutureTask<Boolean> send = new FutureTask<>(() -> stream.perform(stream.observe(), TAP, () -> true));
        try {
            new Thread(send, "dispatch-test").start();
            await(dispatch.entered);
        } finally {
            stream.close();
            dispatch.release.countDown();
        }
        check(!send.get(4, TimeUnit.SECONDS), "Closed session allowed a pending dispatch");
    }

    public static void main(String[] args) throws Exception {
        slowConsumerGetsNewest();
        invalidReadsAndClose();
        refreshAfterDispatch(true);
        refreshAfterDispatch(false);
        closeRevokesInFlightPermit();
        System.out.println("ContinuousSurfaceTest passed");
    }
}
