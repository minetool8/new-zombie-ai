package com.example.zombieai.ai;

/** Shared by server and client: which get-up it is, how long it takes, and how far the zombie really crawls. */
public final class RiseMath {
    private RiseMath() {}

    public static final int NORMAL = 0, STOMACH = 1, BROKEN_BACK = 2, BROKEN_STOMACH = 3, HEADSHOT_FALL = 4;
    private static final int[] TOTAL = {148, 190, 200, 230, 136};

    public static int total(int v) { return TOTAL[Math.max(0, Math.min(4, v))]; }

    /** Broken legs: the animation ends in a crawl and the zombie is held until the crawl takes over. */
    public static boolean broken(int v) { return v == BROKEN_BACK || v == BROKEN_STOMACH; }

    public static float sm(float u) { u = Math.max(0.0F, Math.min(1.0F, u)); return u * u * (3.0F - 2.0F * u); }

    /** Blocks the zombie has moved forward by tick t of the animation (only the crawling get-ups move). */
    public static float dist(int v, float t) {
        return v == BROKEN_STOMACH ? 0.9F * sm((t - 165.0F) / 62.0F) : 0.0F;
    }

    public static int variant(boolean broken, boolean faceDown) {
        return broken ? (faceDown ? BROKEN_STOMACH : BROKEN_BACK) : (faceDown ? STOMACH : NORMAL);
    }
}
