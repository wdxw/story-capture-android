package cn.storycapture.android;

/** Compares high-contrast strokes in a fixed subtitle region. */
final class DialogueDetector {
    enum Update { KEEP, REPLACE, DISCARD }

    private static final long SETTLE_MS = 180;
    private static final int CHANGED_EDGES = 4;
    private byte[] saved;
    private byte[] candidateStart;
    private byte[] candidateLatest;
    private long candidateSince;

    static byte[] strokes(int[] levels, int width, int height) {
        byte[] sample = new byte[levels.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int i = y * width + x;
                // Adjacent pixels preserve thin strokes whose two outer neighbors match.
                int across = x == 0 ? 0 : levels[i] - levels[i - 1];
                int down = y == 0 ? 0 : levels[i] - levels[i - width];
                sample[i] = (byte) (edge(across) | (edge(down) << 2));
            }
        }
        return sample;
    }

    private static int edge(int delta) {
        if (delta >= 20) return 1;
        if (delta <= -20) return 2;
        return 0;
    }

    Update observe(byte[] sample, long now) {
        if ((saved != null && !differs(saved, sample, CHANGED_EDGES)) || !hasStrokes(sample)) {
            boolean hadCandidate = candidateLatest != null;
            discard();
            return hadCandidate ? Update.DISCARD : Update.KEEP;
        }
        if (candidateStart == null || differs(candidateStart, sample, CHANGED_EDGES)) {
            candidateStart = sample;
            candidateSince = now;
        }
        if (candidateLatest != null && !differs(candidateLatest, sample, 1)) {
            return Update.KEEP;
        }
        candidateLatest = sample;
        return Update.REPLACE;
    }

    long readyAt() {
        return candidateLatest == null ? Long.MAX_VALUE : candidateSince + SETTLE_MS;
    }

    void commit() {
        commit(candidateLatest);
    }

    void commit(byte[] sample) {
        saved = sample;
        discard();
    }

    void discard() {
        candidateStart = null;
        candidateLatest = null;
    }

    private static boolean hasStrokes(byte[] sample) {
        for (byte stroke : sample) {
            if (stroke != 0) return true;
        }
        return false;
    }

    private static boolean differs(byte[] first, byte[] second, int limit) {
        int changes = 0;
        for (int i = 0; i < first.length; i++) {
            if (first[i] != second[i] && ++changes >= limit) return true;
        }
        return false;
    }
}
