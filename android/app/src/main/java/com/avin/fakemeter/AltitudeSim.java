package com.avin.fakemeter;

import java.util.Random;

/**
 * Altitude simulation: **fabricated from accumulated steps**, not a temperature-based barometric model.
 *
 * Rules the user asked for:
 *   - every 950-1100 steps (random) produces one climb of 3-4 m (random);
 *   - the change happens inside the time window those steps took; it may be pure ascent or up then down;
 *   - the game only accepts whole metres, so everything is rounded;
 *   - while a step window is still filling, grant a proportional part -- 2500 steps is about 8-10 m;
 *   - **no daily cap** (the old DAILY_CAP=120 is gone): steps are real, so grant what was
 *     walked, roughly 3.5 m per 1000 steps.
 *
 * Generation is **deterministic**: the same day and step table always give the same curve;
 * when steps grow, existing minutes keep their delta and new ones are appended.
 *
 * These numbers only exist to keep the in-game altitude curve alive; they are not a pressure
 * measurement (most phones have no barometer -- see the project constraints).
 */
public class AltitudeSim {

    private static final int N = 1440;

    /** Steps per "block": 950..1100. */
    private static final int BLOCK_MIN = 950;
    private static final int BLOCK_SPAN = 151;      // nextInt(151) -> 0..150
    /** Climb per block: 3..4 m (lowered from 4..6 after real measurements). */
    private static final int AMP_MIN = 3;
    private static final int AMP_SPAN = 2;
    /** Probability of going up then down (1/4); the rest is pure ascent. */
    private static final int UPDOWN_ONE_IN = 4;

    /**
     * Generate per-minute altitude deltas from the day's per-minute steps.
     *
     * @param seed     date seed ({@code DayStore.dateSeed})
     * @param stepsMin 1440 per-minute step counts
     */
    public static int[] build(int seed, int[] stepsMin) {
        int[] dz = new int[N];
        if (stepsMin == null) return dz;

        Random r = new Random(seed * 31L + 11);

        int cum = 0;                 // steps accumulated today
        int blockStartMin = -1;      // first minute with steps in the current block
        int blockStartCum = 0;       // cumulative steps when the current block started
        int need = 0, amp = 0;
        boolean upDown = false;
        double pos = 0.5;            // where in the block the ascent happens, 0..1
        int lastStepMin = 0;

        for (int m = 0; m < N; m++) {
            int s = stepsMin[m];
            if (blockStartMin < 0) {
                if (s <= 0) continue;
                /* New block: draw this block's random parameters once so it is reproducible */
                blockStartMin = m;
                blockStartCum = cum;
                need = BLOCK_MIN + r.nextInt(BLOCK_SPAN);
                amp = AMP_MIN + r.nextInt(AMP_SPAN);
                upDown = r.nextInt(UPDOWN_ONE_IN) == 0;
                /* "Up then down" blocks only emit half the ascent (upFull=amp/2), which pulls the
                 * average climb down to 4.4 m instead of 5 m; doubling the amplitude keeps the
                 * ascent at 3-4 m while the descent brings the net height back, so "about
                 * 3.5 m per 1000 steps" holds for both block types. */
                if (upDown) amp *= 2;
                pos = r.nextDouble();
            }
            cum += s;
            if (s > 0) lastStepMin = m;
            if (cum - blockStartCum >= need) {
                emit(dz, blockStartMin, m, amp, upDown, pos, 1.0);
                blockStartMin = -1;
            }
        }

        /* Partially filled final block: grant a proportional part (2500 steps ~ 2.5 blocks ~
         * 8-10 m). Ascent only, starting at the same minute a full block would use. */
        if (blockStartMin >= 0) {
            double progress = (double) Math.min(cum - blockStartCum, need) / need;
            emit(dz, blockStartMin, lastStepMin, amp, upDown, pos, progress);
        }

        return dz;
    }

    /**
     * Spread one block's amp metres over [t0, t1].
     * progress=1 is a full block (may go up then down); progress&lt;1 is a partial block (up only).
     * Ascent starts at t0+pos*span and emits +1 per minute, so growing progress keeps old minutes.
     */
    private static void emit(int[] dz, int t0, int t1, int amp, boolean upDown, double pos, double progress) {
        if (amp <= 0) return;
        if (t0 < 0) t0 = 0;
        if (t1 < t0) t1 = t0;
        int span = t1 - t0 + 1;

        int upFull = upDown ? Math.max(1, amp / 2) : amp;
        int up = (int) Math.round(upFull * progress);
        if (up <= 0) return;

        /* The start only depends on pos (0..5 minutes), **not** on block length -- otherwise the
         * same block would jump to other minutes between "half walked" and "fully walked". */
        int start = t0 + (int) Math.floor(pos * 6);
        if (start > t1) start = t0;
        if (start + up - 1 > t1) start = Math.max(t0, t1 - up + 1);
        for (int i = 0; i < up; i++) dz[Math.min(N - 1, start + i)] += 1;

        /* The descent only makes the curve look natural; it never counts for challenges. */
        if (progress >= 1.0 && amp > up) {
            int down = amp - up;
            int ds = Math.min(t1, start + up);
            for (int i = 0; i < down && ds + i <= t1; i++) dz[Math.min(N - 1, ds + i)] -= 1;
        }
    }

    /**
     * Lay the user's manual hike height onto the day's curve (no 1.2x scaling).
     *
     * No daily cap: the simulated part (~3.5 m per 1000 steps) and hikes are **added**, neither
     * erodes the other. The old code used capAscent(dz, max(120, hikeSum)), so a big hike wiped
     * out the simulated part: 5800 steps + 600 m only yielded 606 m.
     */
    public static void applyHikes(int[] dz, DayData d) {
        if (dz == null || d == null) return;

        for (long[] h : d.hikes) {
            if (h == null || h[6] == 0) continue;
            int t0 = Math.max(0, Math.min(N - 1, (int) h[0]));
            int t1 = Math.max(t0 + 1, Math.min(N, (int) h[1]));
            int dh = (int) h[2];
            Random r = new Random(t0 * 131L + dh * 17L + 5);
            if (dh >= 0) addClimb(dz, t0, t1, dh, r);
            else addDescent(dz, t0, t1, -dh, r);
        }
    }

    /** Spread all of dh inside the window with random weights (the total stays exact). */
    /**
     * Spread dh as "1 metre per minute for dh consecutive minutes", always ending at t1.
     *
     * Changed after a real case: the old code distributed by weight and dumped the remainder
     * into one minute, so a 5 m block became "+4 in one minute, 0 elsewhere". On the game side
     * SaveHeight and SaveTag are **two independent streams aligned by minute**, so a one-minute
     * spike is lost if it is one minute off, while consecutive minutes tolerate the offset.
     * Consecutive +1 also matches hardware: one capture had 595 x +1 and 596 x -1. */
    private static void addClimb(int[] dz, int t0, int t1, int dh, Random r) {
        if (dh <= 0) return;
        int span = Math.max(1, t1 - t0);
        /* Start: dh consecutive minutes must fit in the block; a shorter block borrows from the past, never past t1 */
        int start = (span > dh) ? t0 + r.nextInt(span - dh + 1) : t1 - dh;
        if (start < 0) start = 0;
        for (int i = 0; i < dh; i++) {
            int m = start + i;
            if (m < 0 || m >= N) continue;
            dz[m] += 1;
        }
    }

    private static void addDescent(int[] dz, int t0, int t1, int dh, Random r) {
        int remain = dh;
        for (int i = t0; i < t1 && remain > 0; i++) {
            if (r.nextDouble() < 0.7) {
                dz[i] -= 1;
                remain--;
            }
        }
    }

    /**
     * Going up means coming down.
     *
     * A real meter is a barometer and the game **zeroes the altitude reference on every sync**,
     * so the curve is the day's net change: on flat ground it is +-1 m noise, a hike goes up and
     * back down ending near 0. We only produced positive deltas, so the curve only climbed and
     * looked like "moved in at the summit".
     *
     * Rule (user-specified): after each ascent, stop at the summit for 8-16 minutes, then come
     * down at **the same rate** -- as long as it took to climb; a short gap compresses to at most
     * -3 m per minute. The descent **never counts for challenges** (SaveTag needs tag 14..19).
     *
     * Three guarantees:
     *   1) idempotent -- only fills dz==0 minutes, so minutes already filled are never rewritten;
     *   2) existing descent is credited -- a hike's own downhill (dz<0) counts as already
     *      descended and is not added twice;
     *   3) never writes the future -- nothing beyond uptoMin, so no "tomorrow's descent" is sent.
     *
     * @param uptoMin upper bound of minutes that may be written (today = elapsed, past = 1440)
     * @return whether dz changed
     */
    public static boolean settleDown(int[] dz, int uptoMin) {
        if (dz == null) return false;
        int end = Math.max(0, Math.min(N, uptoMin));
        if (end < 3) return false;

        /* Key point: need is always computed from the running dz total, and existing descent in
         * the gap is credited. A top-up added last time is credited next time, hence idempotent. */
        boolean changed = false;
        int cur = 0;
        int i = 0;
        while (i < end) {

            while (i < end && dz[i] <= 0) { cur += dz[i]; i++; }
            if (i >= end) break;

            int s = i;                                   /* start of the ascent segment */
            while (i < end && dz[i] > 0) { cur += dz[i]; i++; }
            int e = i - 1;

            int gapStart = e + 8 + (s % 9);               /* summit stop, 8..16 minutes */
            if (gapStart >= end) break;

            int atGap = cur;
            for (int m = e + 1; m < gapStart; m++) atGap += dz[m];

            int gapEnd = gapStart;                        /* gap: until the next ascent segment */
            while (gapEnd < end && dz[gapEnd] <= 0) gapEnd++;

            int need = atGap, zeros = 0;
            for (int m = gapStart; m < gapEnd; m++) {
                if (dz[m] < 0) need += dz[m];
                else zeros++;
            }

            if (need > 0 && zeros > 0) {
                int perMin = (need + zeros - 1) / zeros;  /* spread evenly so it does not pile up at the start */
                if (perMin < 1) perMin = 1;
                if (perMin > 3) perMin = 3;               /* steeper than this does not look human */
                int remain = need;
                for (int m = gapStart; m < gapEnd && remain > 0; m++) {
                    if (dz[m] == 0) {
                        int k = Math.min(perMin, remain);
                        dz[m] = -k;
                        remain -= k;
                        changed = true;
                    }
                }
            }
            cur = atGap;
            for (int m = gapStart; m < gapEnd; m++) cur += dz[m];
            i = Math.max(gapEnd, i);
        }
        return changed;
    }

    public static int gain(int[] dz) {
        int g = 0;
        if (dz == null) return 0;
        for (int v : dz) if (v > 0) g += v;
        return g;
    }
}
