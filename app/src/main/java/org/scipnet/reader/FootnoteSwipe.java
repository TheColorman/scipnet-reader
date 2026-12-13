package org.scipnet.reader;

/** Tracks a single vertical pull that began at the top of the note. */
final class FootnoteSwipe {
    private final float threshold;
    private float x;
    private float y;
    private boolean eligible;

    FootnoteSwipe(float threshold) {
        this.threshold = threshold;
    }

    void start(float x, float y, boolean atTop) {
        this.x = x;
        this.y = y;
        eligible = atTop;
    }

    boolean move(float x, float y, boolean atTop) {
        float dx = x - this.x;
        float dy = y - this.y;
        if (!atTop || (Math.abs(dx) > threshold / 4 && Math.abs(dx) > Math.abs(dy))) {
            eligible = false;
        }
        return eligible && dy > threshold;
    }

    void cancel() {
        eligible = false;
    }
}
