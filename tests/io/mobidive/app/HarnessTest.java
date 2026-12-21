package io.mobidive.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Android-free tests. Barriers, rather than sleeps, put voice onset at the race of interest. */
public final class HarnessTest {
    private static final long TIMEOUT = 4;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void await(CountDownLatch signal, String name) throws InterruptedException {
        check(signal.await(TIMEOUT, TimeUnit.SECONDS), "Timed out waiting for " + name);
    }

    private static Action tap(int target) { return new Action("tap", target, "", false); }
    private static final Action DONE = new Action("done", 0, "", false);

    private static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        void pause() throws InterruptedException {
            entered.countDown();
            await(release, "gate release");
        }
    }

    private static final class Rig implements Backend, Surface {
        final List<Update> clips = new CopyOnWriteArrayList<>();
        final List<String> priors = new CopyOnWriteArrayList<>();
        final List<String> events = new ArrayList<>();
        final List<String> goals = new CopyOnWriteArrayList<>();
        final List<String> traces = new CopyOnWriteArrayList<>();
        final List<Integer> sent = new CopyOnWriteArrayList<>();
        final CountDownLatch performed = new CountDownLatch(1);
        final Action[] answers;
        Gate listening, deciding, submitting;
        volatile BooleanSupplier permit;
        int attempts, reject, observations, screen;
        boolean fixedScreen;

        Rig(Action... answers) { this.answers = answers; }

        Harness start(boolean execute) { return new Harness(this, this, execute, this::event); }

        private synchronized void event(String tag) {
            events.add(tag);
            notifyAll();
        }

        synchronized void expect(String tag) throws InterruptedException {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT);
            for (;;) {
                for (String e : events) if (e.equals(tag) || e.startsWith(tag + " ")) return;
                long left = end - System.nanoTime();
                check(left > 0, "Missing " + tag + " in " + events);
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
        }

        // An opaque clip ID selects a scripted model response. No task text is parsed.
        void audio(Harness h, long turn, boolean partial, String kind, String goal) {
            int index = clips.size();
            clips.add(new Update(kind, goal));
            h.audio(turn, new byte[] { (byte) index }, partial);
        }

        void say(Harness h, String kind, String goal) {
            audio(h, h.onset(), false, kind, goal);
        }

        @Override public Update listen(byte[] pcm, String previous, boolean partial) throws Exception {
            priors.add(previous);
            if (listening != null) listening.pause();
            return clips.get(pcm[0]);
        }

        @Override public Action decide(String goal, String trace, Scene scene) throws Exception {
            int i = goals.size();
            goals.add(goal);
            traces.add(trace);
            if (deciding != null) deciding.pause();
            return i < answers.length ? answers[i] : DONE;
        }

        // Simulate a backend that can finish a request even after transport cancellation.
        @Override public void cancelDecision() {}
        @Override public void close() {}

        @Override public Scene observe() {
            observations++;
            return new Scene("window", "controls " + screen, "version-" + screen);
        }

        @Override public boolean perform(Scene expected, Action action, BooleanSupplier valid)
                throws Exception {
            attempts++;
            permit = valid;
            if (submitting != null) submitting.pause();
            if (attempts <= reject) screen++;
            boolean ok = expected.signature.equals("version-" + screen) && valid.getAsBoolean();
            if (ok) {
                sent.add(action.target);
                if (!fixedScreen) screen++;
            }
            performed.countDown();
            return ok;
        }

        void taps(Integer... expected) {
            check(sent.equals(Arrays.asList(expected)),
                    "Expected taps " + Arrays.toString(expected) + ", got " + sent);
        }
    }

    private static void observeUntilDone() throws Exception {
        Rig r = new Rig(tap(1), tap(2), DONE);
        try (Harness h = r.start(true)) {
            r.say(h, "replace", "one goal");
            r.expect("t1 task.done");
            r.taps(1, 2);
            check(r.observations == 3, "Need a fresh scene after each dispatch");
            check(r.goals.equals(Arrays.asList("one goal", "one goal", "one goal")), "Lost goal");
            check(r.traces.get(0).isEmpty() && r.traces.get(1).contains("#1")
                    && r.traces.get(2).contains("#2"), "Missing action history");
        }
    }

    private static void textInput() throws Exception {
        Rig r = new Rig(DONE, DONE);
        Harness h = r.start(true);
        char[] chars = new char[2048];
        Arrays.fill(chars, 'x');
        String limit = new String(chars);
        try (Harness session = h) {
            check(!session.text(null) && !session.text("") && !session.text("  \t\n")
                    && !session.text(limit + "x"),
                    "Accepted missing, blank or oversized text");
            check(session.text("  first goal \n"), "Rejected valid text");
            r.expect("t1 text.onset");
            r.expect("t1 task.done");
            check(session.text(limit), "Rejected goal at the length limit");
            r.expect("t2 text.onset");
            r.expect("t2 task.done");
            check(r.goals.equals(Arrays.asList("first goal", limit)), "Unexpected text model input");
            check(r.priors.isEmpty(), "Text input invoked audio inference");
            r.say(session, "ignore", "");
            r.expect("t3 task.idle");
            check(r.priors.equals(Arrays.asList("")), "Completed text leaked into the next voice turn");
            r.taps();
        }
        check(!h.text("after close"), "Closed session accepted text");
    }

    private static void textReplacesPendingDecision() throws Exception {
        Rig r = new Rig(tap(11), tap(22), DONE);
        r.deciding = new Gate();
        try (Harness h = r.start(true)) {
            check(h.text("old"), "Rejected first goal");
            await(r.deciding.entered, "first text decision");
            check(h.text("  new  "), "Rejected replacement");
            r.expect("t2 text.onset");
            r.deciding.release.countDown();
            r.expect("t2 task.done");
            r.taps(22);
            check(r.priors.isEmpty(), "Text replacement invoked audio inference");
            check(r.goals.equals(Arrays.asList("old", "new", "new")), "Goal was not replaced");
            check(r.traces.get(1).isEmpty(), "Discarded action appeared in the new task");
        }
    }

    private static void textOvertakesPendingVoice() throws Exception {
        Rig r = new Rig(DONE);
        r.listening = new Gate();
        try (Harness h = r.start(true)) {
            r.say(h, "replace", "old");
            await(r.listening.entered, "original audio request");
            check(h.text("replacement"), "Rejected text during voice inference");
            r.expect("t2 text.onset");
            r.expect("t2 task.done");
            r.listening.release.countDown();
            r.say(h, "ignore", "");
            r.expect("t3 task.idle");
            check(r.goals.equals(Arrays.asList("replacement")), "Late audio replaced text");
            check(r.priors.equals(Arrays.asList("", "")), "Unexpected voice turn or prior goal");
            r.taps();
        }
    }

    private static void interruptDecision(String kind, String text, String expectedGoal)
            throws Exception {
        Rig r = new Rig(tap(11), tap(22));
        r.deciding = new Gate();
        try (Harness h = r.start(true)) {
            r.say(h, "replace", "old");
            await(r.deciding.entered, "original decision");
            r.say(h, kind, text);
            r.expect("t2 voice." + kind);
            r.deciding.release.countDown();
            r.expect("t2 task.done");
            r.taps(22);
            check(r.goals.get(1).equals(expectedGoal), "Unexpected resumed goal " + r.goals);
            check(r.traces.get(1).isEmpty(), "Late decision appeared as a dispatch");
        }
    }

    private static void lateVoice() throws Exception {
        Rig r = new Rig(tap(4));
        r.listening = new Gate();
        try (Harness h = r.start(true)) {
            r.say(h, "replace", "old");
            await(r.listening.entered, "old voice request");
            r.say(h, "replace", "new");
            r.audio(h, 1, false, "cancel", ""); // late terminal packet from the old turn
            r.listening.release.countDown();
            r.expect("t2 task.done");
            r.taps(4);
            check(r.goals.equals(Arrays.asList("new", "new")), "Old audio leaked " + r.goals);
        }
    }

    private static void cancelAtCommit() throws Exception {
        Rig r = new Rig(tap(3));
        r.submitting = new Gate();
        try (Harness h = r.start(true)) {
            r.say(h, "replace", "original");
            await(r.submitting.entered, "pending dispatch");
            check(r.permit.getAsBoolean(), "Missing permit before interruption");
            long turn = h.onset();
            check(!r.permit.getAsBoolean(), "Onset did not synchronously revoke dispatch");
            r.audio(h, turn, false, "cancel", "");
            r.expect("t2 task.cancelled");
            r.submitting.release.countDown();
            await(r.performed, "revoked dispatch check");
            r.say(h, "ignore", "");
            r.expect("t3 task.idle");
            r.taps();
            check(r.goals.size() == 1, "An aside resurrected the cancelled goal");
        }
    }

    private static void blocked(Action action, boolean execute, String event) throws Exception {
        Rig r = new Rig(action);
        try (Harness h = r.start(execute)) {
            r.say(h, "replace", "test");
            r.expect("t1 " + event);
            r.taps();
            check(r.attempts == 0, "Forbidden action reached the surface");
        }
    }

    private static void changedUi(int rejections) throws Exception {
        Rig r = new Rig(tap(8), tap(9));
        r.reject = rejections;
        try (Harness h = r.start(true)) {
            r.say(h, "replace", "goal");
            r.expect("t1 ui.refresh");
            r.expect(rejections == 1 ? "t1 task.done" : "t1 ui.rejected");
            if (rejections == 1) r.taps(9);
            else r.taps();
            check(r.attempts == 2 && r.observations >= 2, "UI refresh must be bounded");
            check(r.traces.get(1).isEmpty(), "Rejected action appeared in history");
        }
    }

    private static void sameScreenDuplicate() throws Exception {
        Rig r = new Rig(tap(7), tap(7));
        r.fixedScreen = true;
        try (Harness h = r.start(true)) {
            r.say(h, "replace", "goal");
            r.expect("t1 action.duplicate");
            r.taps(7);
            check(r.attempts == 1, "Duplicate reached the surface");
        }
    }

    private static void confirmPrefix(boolean whileDeciding) throws Exception {
        Rig r = new Rig(tap(5), DONE);
        if (whileDeciding) r.deciding = new Gate();
        try (Harness h = r.start(true)) {
            long id = h.onset();
            r.audio(h, id, true, "replace", "goal");
            if (whileDeciding) await(r.deciding.entered, "early inference");
            else r.expect("t1 dispatch.tap #5");
            r.audio(h, id, false, "replace", "goal");
            r.expect("t1 voice.replace");
            if (whileDeciding) r.deciding.release.countDown();
            r.expect("t1 task.done");
            r.taps(5);
            check(r.attempts == 1 && r.traces.size() == 2 && r.traces.get(1).contains("#5"),
                    "Full audio repeated or forgot the early action");
        }
    }

    private static void repeatedPlanAfterPrefix() throws Exception {
        Rig r = new Rig(tap(6), tap(6));
        r.fixedScreen = true;
        try (Harness h = r.start(true)) {
            long id = h.onset();
            r.audio(h, id, true, "replace", "goal");
            r.expect("t1 dispatch.tap #6");
            r.audio(h, id, false, "replace", "goal");
            r.expect("t1 action.duplicate");
            r.taps(6);
            check(r.attempts == 1, "Final audio cleared the duplicate guard");
        }
    }

    private static void correctionInsideSameClip() throws Exception {
        Rig r = new Rig(tap(2), tap(5));
        r.deciding = new Gate();
        try (Harness h = r.start(true)) {
            long id = h.onset();
            r.audio(h, id, true, "replace", "old");
            await(r.deciding.entered, "tentative decision");
            r.listening = new Gate();
            r.audio(h, id, false, "replace", "new");
            await(r.listening.entered, "full clip");
            r.deciding.release.countDown();
            r.listening.release.countDown();
            r.expect("t1 task.done");
            r.taps(5);
        }
    }

    private static void stopAtCommit() throws Exception {
        Rig r = new Rig(tap(3));
        r.submitting = new Gate();
        try (Harness h = r.start(true)) {
            r.say(h, "replace", "stop at last check");
            await(r.submitting.entered, "dispatch permit");
            h.close();
            check(!r.permit.getAsBoolean(), "closed session still had authority");
            r.submitting.release.countDown();
            r.taps();
        }
    }

    public static void main(String[] args) throws Exception {
        observeUntilDone();
        textInput();
        textReplacesPendingDecision();
        textOvertakesPendingVoice();
        interruptDecision("replace", "new", "new");
        interruptDecision("ignore", "", "old");
        interruptDecision("append", "more", "old\nmore");
        lateVoice();
        cancelAtCommit();
        blocked(tap(3), false, "preview.tap #3");
        blocked(new Action("tap", 3, "", true), true, "action.blocked");
        blocked(new Action("unknown", 1, "", false), true, "action.blocked");
        changedUi(1);
        changedUi(2);
        sameScreenDuplicate();
        confirmPrefix(false);
        confirmPrefix(true);
        repeatedPlanAfterPrefix();
        correctionInsideSameClip();
        stopAtCommit();
        System.out.println("HarnessTest passed (20 scenarios)");
    }
}
