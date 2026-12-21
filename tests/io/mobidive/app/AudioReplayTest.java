package io.mobidive.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** No microphone or HTTP. Exercise real PCM framing plus the isolated in-app replay. */
public final class AudioReplayTest {
    private static final class Capture implements Backend, Surface {
        final CountDownLatch prefix = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(1);
        volatile int first, last;
        volatile boolean acted;

        public Update listen(byte[] pcm, String goal, boolean partial) {
            if (partial) {
                first = pcm.length;
                prefix.countDown();
            } else {
                last = pcm.length;
                end.countDown();
            }
            return new Update("wait", "");
        }
        public Action decide(String goal, String trace, Scene s) {
            acted = true;
            return new Action("done", 0, "", false);
        }
        public void close() {}
        public void cancelDecision() {}
        public Scene observe() { return new Scene("stub", "", "a"); }
        public boolean perform(Scene scene, Action a, BooleanSupplier valid) {
            acted = true;
            return false;
        }
    }

    public static void main(String[] args) throws Exception {
        Capture c = new Capture();
        try (Harness h = new Harness(c, c, false, e -> {})) {
            AudioPump input = new AudioPump(h);
            byte[] silence = new byte[AudioPump.FRAME];
            for (int i = 0; i < 20; i++) input.accept(silence);
            if (c.first != 0 || c.last != 0) throw new AssertionError("silence");
            Random random = new Random(4357);
            for (int i = 0; i < 60; i++) {
                byte[] data = new byte[AudioPump.FRAME];
                for (int j = 0; j < data.length; j += 2) {
                    double t = (i * data.length + j) / 32000.0;
                    int s = (int)(4800 * Math.sin(2 * Math.PI * 157 * t) + 1000 * random.nextGaussian());
                    data[j] = (byte)s;
                    data[j+1] = (byte)(s >> 8);
                }
                input.accept(data);
            }
            if (!c.prefix.await(2, TimeUnit.SECONDS) || c.first != 64000)
                throw new AssertionError("expected a 2 s prefix");
            for (int i = 0; i < 15; i++) input.accept(silence);
            if (!c.end.await(2, TimeUnit.SECONDS) || c.last <= c.first || c.acted)
                throw new AssertionError("end of utterance");
        }

        List<String> result = new ArrayList<>();
        Replay.run(result::add);
        if (result.stream().filter(e -> e.contains("dispatch.")).count() != 2
                || result.stream().anyMatch(e -> e.contains("#99")))
            throw new AssertionError(result.toString());
        System.out.println("AudioReplayTest passed (synthetic PCM, onset, prefix, end, offline demo)");
    }
}
