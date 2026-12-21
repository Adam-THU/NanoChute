package io.mobidive.app;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Arrays;

/** Continuous PCM capture. Only acoustic boundaries are detected on the phone. */
final class AudioPump {
    static final int FRAME = 1280; // 40 ms at 16 kHz mono PCM16
    private final ArrayDeque<byte[]> leading = new ArrayDeque<>();
    private final SpeechEdges edges = new SpeechEdges();
    private final Harness runtime;
    private ByteArrayOutputStream clip;
    private long id;
    private boolean sentPrefix;

    AudioPump(Harness runtime) { this.runtime = runtime; }

    void accept(byte[] frame) {
        if (frame.length != FRAME) throw new IllegalArgumentException("Expected 40 ms");
        boolean edge = edges.offer(frame, 0, frame.length);
        if (clip == null && (edge || edges.active())) {
            id = runtime.onset();
            clip = new ByteArrayOutputStream();
            for (byte[] f : leading) clip.write(f, 0, FRAME);
            leading.clear();
            sentPrefix = false;
        }
        if (clip == null) {
            if (leading.size() == 5) leading.removeFirst();
            leading.addLast(Arrays.copyOf(frame, FRAME));
            return;
        }
        clip.write(frame, 0, FRAME);
        if (!edges.active() || clip.size() >= 300 * FRAME) {
            runtime.audio(id, clip.toByteArray(), false);
            clip = null;
        } else if (!sentPrefix && clip.size() >= 50 * FRAME) {
            sentPrefix = true;
            runtime.audio(id, clip.toByteArray(), true);
        }
    }
}
