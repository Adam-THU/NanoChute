package io.mobidive.app;

/** Single audio stream, 16 kHz mono PCM16LE. No transcription or speaker ID. */
final class SpeechEdges {
    private static final int FRAME = 640;
    private final int[] samples = new int[FRAME];
    private int used, pending = -1, prev;
    private double filtered, floor = 32;
    private boolean candidate, deferred;
    private int hold;

    boolean active() { return hold > 0; }

    /** Supports partial reads. A 1280-byte frame produces at most one edge. */
    boolean offer(byte[] data, int offset, int size) {
        if (offset < 0 || size < 0 || offset > data.length - size)
            throw new IndexOutOfBoundsException();
        boolean edge = false;
        for (int i = offset; i < offset + size; ++i) {
            if (pending < 0) {
                pending = data[i] & 255;
                continue;
            }
            int x = pending | (data[i] << 8);
            pending = -1;
            // One-pole high pass (~100 Hz) suppresses DC and low rumble.
            filtered = x - prev + .96 * filtered;
            prev = x;
            samples[used++] = (int)filtered;
            if (used == FRAME) {
                used = 0;
                edge |= step();
            }
        }
        return edge;
    }

    private boolean step() {
        double threshold = Math.max(72, floor * (active() ? 1.35 : 1.8));
        int loud = 0;
        double sum = 0;
        for (int i = 0; i < FRAME; i += 160) {
            long e = 0;
            for (int k = i; k < i + 160; ++k)
                e += (long)samples[k] * samples[k];
            if (e >= 160 * threshold * threshold) ++loud;
            sum += e;
        }
        double rms = Math.sqrt(sum / FRAME);
        double period = loud >= 2 ? periodicity() : 0;
        // Random noise has little periodicity. Steady single tones have
        // nearly perfect repetition. Neither should sustain the hangover.
        boolean voiced = period >= .38 && period < .982;
        boolean energy = loud >= 2 && period < .982;
        boolean edge = !active() && candidate && voiced;
        if (edge || (active() && voiced)) {
            hold = 11;
            deferred = false;
        }
        // A returning fricative at the boundary gets one frame to resolve.
        // Unvoiced noise alone must never keep the gate open indefinitely.
        else if (hold == 1 && energy && !deferred) deferred = true;
        else if (hold > 0) --hold;
        candidate = energy;
        // Learn the ambient level only when speech evidence is weak.
        if (!voiced && !active()) {
            double rate = rms < floor ? .22 : .08;
            floor = Math.max(20, floor + rate * (Math.min(rms, 4 * floor) - floor));
        }
        return edge;
    }

    private double periodicity() {
        // Normalized correlation over a fixed 27.5 ms window. Compare
        // alternate samples for lags corresponding to 80–400 Hz.
        double a = 1, best = 0, prev1 = 0, prev2 = 0;
        for (int i = 202; i < FRAME; i += 2) a += (double)samples[i] * samples[i];
        for (int lag = 38; lag <= 202; lag += 2) {
            double ab = 0, b = 1;
            for (int i = 202; i < FRAME; i += 2) {
                double x = samples[i - lag];
                ab += x * samples[i];
                b += x * x;
            }
            double score = ab / Math.sqrt(a * b);
            if (lag >= 42 && prev1 >= score && prev1 > prev2)
                best = Math.max(best, prev1);
            prev2 = prev1;
            prev1 = score;
        }
        return best;
    }
}
