package com.avin.fakemeter;

import android.content.Context;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/**
 * Builds the text of sd:/wiiu/fake_meter/users/u<account>/meter_data.txt.
 * The file contract (see TECHNICAL.md, "meter_data.txt"):
 *   # meter_data v2 rev=... lines=...  +  D/M lines + # end=1
 * Device ids are not hard-coded: they come from the current user's ids.bin and are written
 * as profile_account / device_user_id / device_samu_id.
 */
public class MeterFile {

    /** Newest days exported minute by minute; the plugin reads at most 300,000 bytes. */
    private static final int FULL_DAYS = 3;
    private static final int BODY_LIMIT = 265000;

    public static String build(Context c, Prefs p) {
        long uid = p.deviceUserId();
        long sid = p.deviceSamuId();
        if (uid == 0 || sid == 0) {
            throw new IllegalStateException(Str.r(R.string.meter_missing_the_current_user_s_device_id_selec));
        }

        long rev = System.currentTimeMillis() / 1000L;
        if (rev <= p.rev()) rev = p.rev() + 1;        // monotonically increasing
        p.setRev(rev);

        List<DayData> days = DayStore.lastDays(c, 7);
        int kcalSum = 0, kcalN = 0;
        for (DayData d : days) {
            if (d.kcal > 0) { kcalSum += d.kcal; kcalN++; }
        }
        long nowMin = System.currentTimeMillis() / 60000L;
        /* The newest FULL_DAYS days are exported minute by minute (sleep and quiet minutes
         * included), older days only carry minutes with steps or altitude. The plugin fills a
         * missing minute with a constant METs of 20, which is what drew one flat blue band. */
        String body = buildBody(days, nowMin, FULL_DAYS);
        if (body.length() > BODY_LIMIT) body = buildBody(days, nowMin, 1);
        if (body.length() > BODY_LIMIT) body = buildBody(days, nowMin, 0);

        int avgKcal = kcalN > 0 ? kcalSum / kcalN : 500;
        if (avgKcal <= 0) avgKcal = 500;
        int tzMin = ZoneId.systemDefault().getRules()
                .getOffset(java.time.Instant.now()).getTotalSeconds() / 60;
        /* Real unix minute anchor: the plugin measures the console timezone from it (OSGetTime
         * ticks are a local-time base, so treating them as UTC is off by one timezone). */
        long exportMin = System.currentTimeMillis() / 60000L;
        String exportUtc = java.time.Instant.now().toString();
        String exportLocal = java.time.OffsetDateTime.now().toString();

        String header = "# meter_data v2 rev=" + rev + " lines=" + (12 + countLines(body) + 1) + "\n"
                + "# app_version=" + Prefs.APP_VERSION + "\n"
                + "# tz_offset_min=" + tzMin + "\n"
                + "# export_epoch_min=" + exportMin + "\n"
                + "# export_utc=" + exportUtc + "\n"
                + "# export_local=" + exportLocal + "\n"
                + "# metabolism=" + p.metabolism() + "\n"
                + "# calorie_goal=" + p.goal() + "\n"
                + "# avg_kcal=" + avgKcal + "\n"
                + "# profile_account=" + p.selectedAccount() + "\n"
                + "# device_user_id=" + uid + "\n"
                + "# device_samu_id=" + sid + "\n";

        return header + body + "# end=1\n";
    }

    /**
     * D lines first (newest day first), then the M lines.
     *
     * Bar colour comes from the game's table DAT_1004ccec[tag] (Step.rpx, decompiled):
     *
     *   tag 0/1         -> 5 rest (grey)
     *   tag 2/4/12/22   -> 4 light activity (dark blue)
     *   tag 3/5/13      -> 3 walking (light blue)
     *   tag 6..9        -> 0 running (red)
     *   tag 10/11/20/21 -> 5 rest (grey)
     *   tag 14..19      -> 1 ascent (orange)
     *   tag 23..29      -> 2 descent (green)
     *
     * Only minutes with tag in [14,19] and dz>0 add challenge height (SaveTag); METs feed the
     * bar graph only (SetupNewestBarGraph), where one bar is the highest MET of its 12 minutes.
     *
     * METs is METs x 10. Measured against real meter captures (2026-11-17..20): the bar top on
     * the in-game axis is about mets/10 + 1.1, and the real meter shows dark blue bars between
     * roughly 1.5 and 3.0 (light blue walking just above 3), i.e. raw values around 4..22.
     * The previous fixed steps (18 / 22-30 / 32-50 / 60-90) sat far higher and were constant
     * inside a class, which drew a flat blue band and isolated red spikes.
     */
    private static String buildBody(List<DayData> days, long nowMin, int fullDays) {
        StringBuilder body = new StringBuilder();
        for (int di = 0; di < days.size(); di++) {
            DayData d = days.get(di);
            body.append("D ").append(d.date).append(' ').append(d.steps).append(' ').append(d.kcal).append('\n');
        }
        for (int di = 0; di < days.size(); di++) {
            DayData d = days.get(di);
            boolean full = di < fullDays;
            long baseMin = LocalDate.parse(d.date).atStartOfDay(ZoneId.systemDefault()).toEpochSecond() / 60L;
            for (int m = 0; m < 1440; m++) {
                if (!full && d.stepsMin[m] == 0 && d.dz[m] == 0) continue;
                /* Never export future minutes: the game derives the next request window from the
                 * gap "latest saved minute -> now", so a future minute pushes it ahead for good. */
                if (baseMin + m > nowMin) continue;
                int spm = d.stepsMin[m];
                int dz = d.dz[m];
                int[] mt = minute(d, m, baseMin);
                body.append("M ").append(baseMin + m)
                        .append(' ').append(spm)
                        .append(' ').append(mt[0])
                        .append(' ').append(mt[1])
                        .append(' ').append(dz).append('\n');
            }
        }
        return body.toString();
    }

    /** METs x 10 of one minute of a day, exactly what its M line carries. The app's chart uses it too. */
    public static int minuteMets(DayData d, int m) {
        return minute(d, m, baseMinOf(d))[0];
    }

    /** Activity tag of one minute of a day, exactly what its M line carries. */
    public static int minuteTag(DayData d, int m) {
        return minute(d, m, baseMinOf(d))[1];
    }

    private static long baseMinOf(DayData d) {
        return LocalDate.parse(d.date).atStartOfDay(ZoneId.systemDefault()).toEpochSecond() / 60L;
    }

    /** {mets x 10, tag} for minute m; absMin is the absolute minute (seeds the wobble). */
    private static int[] minute(DayData d, int m, long absMin) {
        int spm = d.stepsMin[m];
        int dz = d.dz[m];
        boolean running = isRunning(d, m);
        int mets;
        int tag;
        if (dz > 0) {
            tag = 15;                                   /* ascent -> orange */
            mets = level(d, m, absMin, running, false) + 3;
        } else if (dz < 0) {
            tag = 23;                                   /* descent -> green (22 is dark blue) */
            mets = level(d, m, absMin, running, false);
        } else if (running) {
            tag = 6;                                    /* running -> red */
            mets = level(d, m, absMin, running, false);
        } else if (spm >= 60) {
            tag = 3;                                    /* walking -> light blue */
            mets = level(d, m, absMin, running, false);
        } else if (spm > 0) {
            tag = 2;                                    /* light activity -> dark blue */
            mets = level(d, m, absMin, running, false);
        } else if (isSleep(d, m)) {
            /* A real meter shows the night as the grey "rest" class, barely above the floor
             * (the game's dark band hides most of it). Daytime sitting is dark blue there,
             * so only the sleeping hours take the grey class. */
            tag = 0;
            mets = level(d, m, absMin, running, true);
        } else {
            tag = 2;                                    /* rest / light activity -> dark blue */
            mets = level(d, m, absMin, running, false);
        }
        return new int[]{mets, tag};
    }

    /**
     * Sleeping minutes: no steps, and either the night hours (23:00-06:00), or a quiet
     * stretch of at least an hour before 09:00 / from 21:00 on (early risers, going to bed
     * late). Quiet means no step at all in the 60 minutes before and after.
     */
    private static boolean isSleep(DayData d, int m) {
        int hour = m / 60;
        if (hour >= 23 || hour < 6) return true;
        if (hour >= 9 && hour < 21) return false;
        for (int i = Math.max(0, m - 60); i < Math.min(1440, m + 60); i++) {
            if (d.stepsMin[i] > 0) return false;
        }
        return true;
    }

    /**
     * METs x 10 for one minute. The step count alone cannot carry the ups and downs a real
     * meter shows, so every minute also gets a deterministic wobble (seeded by the absolute
     * minute, so a re-sync sends the same values). Levels, raw units:
     *   sleep 9..14, rest 11..27, light activity 17..24, walking 19..33, running 38..58.
     *
     * Rest needs the most help: the game shows the highest minute of a 12-minute slot, and a
     * wobble of +-3 is capped by that maximum, so resting slots all came out the same height
     * (one flat band). Rest therefore has three independent parts: a slow drift, a per-minute
     * wobble, and now and then a few extra METs ("getting up, reaching for something"), which
     * is what makes neighbouring slots differ.
     */
    private static int level(DayData d, int m, long absMin, boolean running, boolean sleep) {
        int spm = d.stepsMin[m];
        int fast = rnd(absMin, 1, 3);                /* changes every minute: 0..2 */
        int slow = rnd(absMin / 5, 2, 4);            /* changes every five minutes: 0..3 */
        if (running) return 38 + Math.min(14, (spm - 130) / 4) + rnd(absMin, 4, 4);
        if (spm >= 60) return 19 + Math.min(5, (spm - 60) / 15)
                + rnd(absMin / 3, 5, 5) + rnd(absMin, 6, 4);
        if (spm > 0) return 17 + Math.min(3, spm / 20) + fast;
        if (sleep) {
            /* A real meter's night shows the grey rest band with its top at about 1.0 MET on
             * the game's axis (raw value around 10); a slightly higher minute now and then is
             * turning over. */
            return 9 + rnd(absMin / 15, 3, 3) + fast
                    + (rnd(absMin, 7, 100) < 5 ? 1 + rnd(absMin, 8, 3) : 0);
        }
        int v = 11 + rnd(absMin / 4, 9, 6) + fast;
        int chance = rnd(absMin, 7, 100);
        if (chance < 12) v += 4 + rnd(absMin, 8, 7);        /* 12%: a short burst, +4..10 */
        else if (chance < 19) v -= 3 + rnd(absMin, 8, 4);   /* 7%: very still, -3..6 */
        return Math.max(4, v);
    }

    /** Running needs a sustained cadence: one or two fast minutes (sensor noise) stay "walking". */
    private static boolean isRunning(DayData d, int m) {
        if (d.stepsMin[m] < 90) return false;
        int lo = Math.max(0, m - 2), hi = Math.min(1439, m + 2);
        int sum = 0;
        for (int i = lo; i <= hi; i++) sum += d.stepsMin[i];
        return sum >= 130 * (hi - lo + 1);
    }

    /** Deterministic 0..range-1 from the absolute minute and a salt. */
    private static int rnd(long absMin, int salt, int range) {
        long h = absMin * 0x9E3779B97F4A7C15L + (long) salt * 0xC2B2AE3D27D4EB4FL;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        return (int) Math.floorMod(h, range);
    }

    private static int countLines(CharSequence s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') n++;
        return n;
    }
}
