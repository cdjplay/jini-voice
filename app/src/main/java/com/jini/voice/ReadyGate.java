package com.jini.voice;

/** Main-thread gate for one listening request. Elapsed times use a monotonic clock. */
final class ReadyGate {
    private boolean recognizer, samples, ended, early;
    private long ready = -1, first = -1;
    ReadyGate(boolean needsPcm) { samples = !needsPcm; }
    boolean recognizerReady(long now) { recognizer = true; return open(now); }
    boolean firstSamples(long now) { samples = true; return open(now); }
    private boolean open(long now) {
        if (ended || ready >= 0 || !recognizer || !samples || early) return false;
        ready = now;
        return true;
    }
    void speech(long now) {
        if (ended || first >= 0) return;
        first = now;
        if (ready < 0) early = true;
    }
    boolean ready() { return !ended && ready >= 0; }
    boolean early() { return early; }
    long onset() { return ready >= 0 && first >= 0 ? first-ready : -1; }
    boolean retry(float confidence) {
        return !ready() || early || (onset() >= 0 && onset() < 120 && confidence >= 0 && confidence < 0.60f);
    }
    void close() { ended = true; }
}
