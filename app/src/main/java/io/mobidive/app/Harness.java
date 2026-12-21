package io.mobidive.app;

import java.util.ArrayDeque;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One session. Callers never wait for inference on the recorder thread.
 * An onset revokes outstanding dispatch permits synchronously. A model then
 * decides whether to continue, revise, extend, suspend, or cancel the task.
 */
final class Harness implements AutoCloseable {
    private static final int LIMIT = 10;
    private final Backend model;
    private final Surface surface;
    private final boolean execute;
    private final Consumer<String> events;
    private final ThreadPoolExecutor ears = lane("voice");
    private final ThreadPoolExecutor actor = lane("action");
    private final ThreadPoolExecutor control = lane("control");
    private final ArrayDeque<String> history = new ArrayDeque<>();
    private long turn, revision, listeningTurn;
    private String goal = "", previous = "";
    private boolean closed, held, wasHeld, interim, committedEarly, finalPending, resolved;
    private int remaining;
    private Scene lastScene;
    private Action lastAction;

    private static ThreadPoolExecutor lane(String name) {
        // Latest pending work wins. An in-flight network response may still arrive.
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), r -> new Thread(r, "Dive-" + name),
                new ThreadPoolExecutor.DiscardOldestPolicy());
    }

    Harness(Backend model, Surface surface, boolean execute, Consumer<String> events) {
        this.model = model;
        this.surface = surface;
        this.execute = execute;
        this.events = events;
    }

    synchronized long onset() {
        return beginTurn(false);
    }

    synchronized boolean unheard(long id) {
        return !closed && turn == id && finalPending && !resolved && !interim && !committedEarly;
    }

    /** Text is already an explicit goal. A new submission replaces the uncommitted plan. */
    synchronized boolean text(String input) {
        if (closed || input == null || input.trim().isEmpty() || input.trim().length() > 2048) return false;
        beginTurn(true);
        apply(new Update("replace", input.trim()), false);
        return true;
    }

    private long beginTurn(boolean text) {
        if (closed) return -1;
        ++turn;
        ++revision;
        previous = goal;
        wasHeld = held;
        held = true;
        interim = false;
        committedEarly = false;
        finalPending = false;
        resolved = false;
        notifyAll();
        actor.getQueue().clear();
        ears.getQueue().clear();
        final long now = revision;
        if (text) {
            // Both methods are non-blocking. Cancel before queuing the replacement.
            model.cancelListening();
            model.cancelDecision();
        } else control.execute(() -> {
            synchronized (Harness.this) {
                if (closed || now != revision) return;
                if (listeningTurn != turn) model.cancelListening();
                model.cancelDecision(); // schedules disconnect, never waits for the network
            }
        });
        emit(text ? "text.onset" : "voice.onset");
        return turn;
    }

    /** A single optional early request, then the complete captured audio segment. */
    synchronized void audio(long id, byte[] samples, boolean partial) {
        if (closed || id != turn || id < 1 || finalPending) return;
        if (!partial) finalPending = true;
        String prior = previous;
        ears.execute(() -> {
            synchronized (Harness.this) {
                if (!current(id) || (partial && finalPending)) return;
                listeningTurn = id;
            }
            long start = System.nanoTime();
            try {
                Update update = model.listen(samples, prior, partial);
                synchronized (Harness.this) {
                    if (!current(id) || (partial && finalPending)) return;
                    if (!partial) resolved = true;
                    emit((partial ? "prefix." : "voice.") + update.kind + " " + ms(start) + "ms");
                    apply(update, partial);
                    Harness.this.notifyAll();
                }
            } catch (Exception error) {
                synchronized (Harness.this) {
                    if (!current(id)) return;
                    if (!partial) { resolved = true; suspend("voice.failed"); }
                    else emit("prefix.skipped");
                }
            }
        });
    }

    private synchronized boolean current(long id) { return !closed && id == turn; }
    private synchronized boolean valid(long v) { return !closed && !held && v == revision; }

    private void apply(Update u, boolean partial) {
        if (partial && !u.kind.equals("replace") && !u.kind.equals("append")) return;
        String next;
        switch (u.kind) {
            case "cancel":
                goal = "";
                history.clear();
                suspend("task.cancelled");
                return;
            case "wait":
                suspend("task.wait");
                return;
            case "ignore":
                if (interim || wasHeld || previous.isEmpty()) {
                    suspend("task.idle");
                    return;
                }
                next = previous;
                break;
            case "append":
                next = previous.isEmpty() ? u.goal : previous + "\n" + u.goal;
                break;
            case "replace":
                next = u.goal;
                break;
            default:
                suspend("task.invalid");
                return;
        }
        if (next.trim().isEmpty() || next.length() > 2048) {
            suspend("task.limit");
            return;
        }
        // The completed audio confirms the tentative plan. Keep the in-flight
        // decision instead of submitting a second copy for the same screen.
        if (!partial && interim && next.equals(goal)) {
            interim = false;
            if (!committedEarly) return;
        } else if (!interim && !u.kind.equals("ignore")) {
            if (u.kind.equals("replace")) history.clear();
            remaining = LIMIT;
            lastAction = null;
            lastScene = null;
        }
        goal = next;
        held = false;
        boolean settle = committedEarly;
        interim = partial;
        final long v = ++revision;
        actor.execute(() -> {
            // A final update can arrive immediately after an early dispatch.
            if (settle) {
                try { Thread.sleep(400); }
                catch (InterruptedException stopped) { return; }
            }
            runPlan(v);
        });
    }

    private void runPlan(long version) {
        int stale = 0;
        while (valid(version)) {
            String instruction, trace;
            synchronized (this) {
                if (!valid(version)) return;
                if (remaining <= 0) { suspend("step.limit"); return; }
                instruction = goal;
                trace = String.join("\n", history);
            }
            try {
                Scene scene = surface.observe();
                long t = System.nanoTime();
                synchronized (this) {
                    if (!valid(version)) return;
                    emit("input." + (scene.jpeg == null ? "tree" : "jpeg " + scene.width
                            + "x" + scene.height) + " age=" + ms(scene.capturedNanos) + "ms");
                }
                Action a = model.decide(instruction, trace, scene);
                synchronized (this) {
                    // A complete clip can contain a correction. Do not dispatch a
                    // tentative plan while that audio is being resolved.
                    while (valid(version) && interim && finalPending) wait();
                    if (!valid(version)) return;
                    emit("plan." + a.op + " " + ms(t) + "ms");
                    if (!surface.current(scene)) {
                        if (++stale > 1) { suspend("ui.rejected"); return; }
                        emit("ui.refresh");
                        continue;
                    }
                    if (a.op.equals("submitted")) {
                        if (!interim) goal = "";
                        suspend("task.submitted");
                        return;
                    }
                    if (a.op.equals("done")) {
                        if (!interim) goal = "";
                        suspend("task.done");
                        return;
                    }
                    if (a.op.equals("wait")) { suspend("task.wait"); return; }
                    if (!a.executable()) { suspend("action.blocked"); return; }
                    if (!execute) { suspend("preview." + a.op + " " + a.destination()); return; }
                    if (scene.sameSurface(lastScene) && lastAction != null
                            && a.sameMove(lastAction)) {
                        suspend("action.duplicate");
                        return;
                    }
                }
                if (!valid(version)) return;
                boolean sent = surface.perform(scene, a, () -> permit(version));
                synchronized (this) {
                    if (!valid(version)) return;
                    if (!sent) {
                        if (++stale > 1) { suspend("ui.rejected"); return; }
                        emit("ui.refresh");
                    } else {
                        stale = 0;
                        remaining--;
                        lastScene = scene.identity();
                        lastAction = a;
                        if (history.size() == LIMIT) history.removeFirst();
                        history.addLast(a.op + " " + a.destination() + " (旧编号) " + new ActionMenu(scene).describe(a));
                        emit("dispatch." + a.op + " " + a.destination());
                        // Allow at most one early dispatch. The full segment may
                        // change the goal. An already sent action is never undone.
                        if (interim) { committedEarly = true; return; }
                    }
                }
                Thread.sleep(sent ? 400 : 100);
                // Re-observe after every action. Only a model verdict can complete the task.
            } catch (Exception error) {
                synchronized (this) {
                    if (valid(version)) suspend(error instanceof IllegalStateException
                            ? "ui.unavailable" : "plan.failed");
                }
                return;
            }
        }
    }

    private synchronized boolean permit(long version) {
        return valid(version) && !(interim && finalPending);
    }

    private void suspend(String event) {
        held = true;
        ++revision;
        notifyAll();
        emit(event);
    }

    private void emit(String tag) { events.accept("t" + turn + " " + tag); }
    private static long ms(long start) { return (System.nanoTime() - start) / 1_000_000L; }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            ++revision;
            notifyAll();
            goal = previous = "";
            lastScene = null;
            lastAction = null;
            history.clear();
        }
        ears.shutdownNow();
        actor.shutdownNow();
        control.shutdownNow();
        model.close();
    }
}
