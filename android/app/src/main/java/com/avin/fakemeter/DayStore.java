package com.avin.fakemeter;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/** One JSON file per day; avoids pulling in Room. */
public class DayStore {

    private static final String TAG_ALT = "alt";

    /** Altitude algorithm version; bumping it forces a one-time rebuild of older saves. */
    /** Version 8: settleDown is idempotent (driven by the running total), so historical days must
     *  be rebuilt once -- older builds stacked down-hill top-ups until the curve went underground.
     *  Version 7 added the symmetrical "must come down" compensation, 5 changed ascent to one
     *  metre per consecutive minute, 4 fabricates altitude from accumulated steps. */
    public static final int ALT_V = 8;

    private static File dir(Context c) {
        File d = new File(c.getFilesDir(), "days");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static File file(Context c, String date) {
        return new File(dir(c), "day-" + date + ".json");
    }

    public static String today() {
        return LocalDate.now().toString();
    }

    public static DayData load(Context c, String date) {
        File f = file(c, date);
        if (!f.exists()) return null;
        try {
            String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            DayData d = DayData.fromJson(new JSONObject(s));
            if (d.mv < DayData.MV_LOCAL_MINUTES) {
                migrateToLocalMinutes(d);
                save(c, d);
            }
            return d;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Saves written before 1.7.2 put steps into a "UTC minute-of-day" bucket, which is 8 h off in
     * UTC+8. The bucket is just a 1440-slot ring, so one cyclic shift restores it exactly:
     *   local minute = (old index + tzOffset) mod 1440.
     * dz is not shifted (it is "simulated part + hike ranges", and hike ranges were already local);
     * it is flagged for rebuild so {@link #ensureAltitude} recomputes it from the fixed table.
     */
    private static void migrateToLocalMinutes(DayData d) {
        int shift = ((tzOffsetMinutes() % 1440) + 1440) % 1440;
        if (shift != 0) {
            int[] sm = new int[1440];
            for (int i = 0; i < 1440; i++) sm[(i + shift) % 1440] = d.stepsMin[i];
            d.stepsMin = sm;
        }
        d.mv = DayData.MV_LOCAL_MINUTES;
        d.altBuilt = false;
        d.altV = 0;
    }

    public static void save(Context c, DayData d) {
        try {
            FileOutputStream out = new FileOutputStream(file(c, d.date));
            out.write(d.toJson().toString().getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception ignored) {
        }
    }

    /** Ensure the day's entry exists; a new entry gets its altitude curve from the current steps. */
    public static DayData loadOrCreate(Context c, String date, Prefs p) {
        DayData d = load(c, date);
        if (d == null) {
            d = new DayData(date);
            buildAltitude(d);
            save(c, d);
            return d;
        }
        if (ensureAltitude(d)) save(c, d);
        return d;
    }

    public static DayData today(Context c, Prefs p) {
        return loadOrCreate(c, today(), p);
    }

    /**
     * Altitude follows steps: rebuild when steps changed, the algorithm version is older, or it was
     * never built. Generation is deterministic, so rebuilding never makes the curve jump.
     *
     * @return whether it was actually rebuilt
     */
    public static boolean ensureAltitude(DayData d) {
        if (d == null) return false;
        if (!d.altBuilt || d.altV < ALT_V || d.altSteps != d.steps) {
            buildAltitude(d);
            return true;
        }
        /* Even without a rebuild, top the descent up as time passes: an hour ago we were at the
         * summit, by now we should be down. settleDown only fills dz==0, so it stays idempotent. */
        return AltitudeSim.settleDown(d.dz, altitudeUpperBound(d));
    }

    /** Upper bound of minutes that may be written: today only elapsed minutes, past days all 1440. */
    private static int altitudeUpperBound(DayData d) {
        return today().equals(d.date) ? elapsedMinToday() : 1440;
    }

    /** Recompute one day's altitude: simulated from steps + manual hikes + top-up descent (no 1.2x). */
    public static void buildAltitude(DayData d) {
        int[] dz = AltitudeSim.build(dateSeed(d.date), d.stepsMin);
        AltitudeSim.applyHikes(dz, d);
        /* After going up, add a symmetrical descent, otherwise the curve only climbs (as older builds did). */
        AltitudeSim.settleDown(dz, altitudeUpperBound(d));
        d.dz = dz;
        d.altBuilt = true;
        d.altV = ALT_V;
        d.altSteps = d.steps;
    }

    public static void rebuild(Context c, DayData d, Prefs p) {
        buildAltitude(d);
        save(c, d);
    }

    public static int dateSeed(String date) {
        try {
            String[] a = date.split("-");
            return Integer.parseInt(a[0]) * 10000 + Integer.parseInt(a[1]) * 100 + Integer.parseInt(a[2]);
        } catch (Exception e) {
            return 20260101;
        }
    }

    /** Last n days, newest first; missing dates are not filled in. */
    public static List<DayData> lastDays(Context c, int n) {
        List<DayData> out = new ArrayList<>();
        LocalDate d = LocalDate.now();
        for (int i = 0; i < n; i++) {
            DayData day = load(c, d.toString());
            if (day != null) out.add(day);
            d = d.minusDays(1);
        }
        return out;
    }

    /**
     * Add a step delta, spread over the minutes of the window [winStartMs, winEndMs] so M lines
     * can be generated. The window must lie inside the day of {@code d} (a window that ends
     * exactly at midnight counts as the whole day; see {@link #minuteOfDay}).
     *
     * <p>The spread runs backwards from the window's end, capped at 240 minutes, and never
     * reaches into the previous day: for a window that starts before midnight the elapsed span
     * is shortened instead of wrapping around the 1440 ring.
     */
    public static void addSteps(DayData d, int deltaSteps, long winStartMs, long winEndMs, Prefs p) {
        if (deltaSteps <= 0) return;
        /* From now on the day also carries a sensor-only copy (kept equal while in sensor mode). */
        if (d.stepsSensor == null) d.stepsSensor = d.stepsMin.clone();
        int endMin = minuteOfDay(winEndMs);
        if (endMin == 0) endMin = 1440;                 // window ends at midnight: the last minute is 23:59
        if (endMin > 1440) endMin = 1440;
        long span = winEndMs - winStartMs;
        int elapsed = span > 0 ? (int) (span / 60000L) : 1;
        elapsed = Math.max(1, Math.min(240, elapsed));
        if (elapsed > endMin) elapsed = endMin;         // window shorter than the span start: stop at 00:00
        int lo = endMin - elapsed + 1;                  // minutes [lo, endMin] share the delta
        for (int i = 0; i < elapsed; i++) {
            int m = lo + i;
            if (m < 0) m = 0;
            d.stepsMin[m] += deltaSteps / elapsed;
            d.stepsSensor[m] += deltaSteps / elapsed;
        }
        int rem = deltaSteps % elapsed;
        int remMin = Math.min(endMin, 1439);
        d.stepsMin[remMin] += rem;
        d.stepsSensor[remMin] += rem;
        d.steps += deltaSteps;
        /* Altitude accumulates with steps: recompute whenever steps change (deterministic, old minutes unchanged) */
        ensureAltitude(d);
    }

    /**
     * Minute index (0..1439) of a moment within its **local** day.
     *
     * <p>This is the index space of {@link DayData#stepsMin}; {@link MeterFile} builds the absolute
     * M-line time as "local midnight epoch minute + index". Before 1.7.2 both write paths
     * ({@link #addSteps} and {@code HealthConnectSource.addRecord}) used {@code epochMin % 1440},
     * which is the **UTC** minute-of-day and is 8 h off in UTC+8: steps taken at 08:07 were
     * recorded at 00:07, so the kcal peak moved to the middle of the night, the hike window found
     * no steps, and every uploaded M line carried the wrong time. Everything goes through here now.
     */
    public static int minuteOfDay(long epochMs) {
        LocalTime t = java.time.Instant.ofEpochMilli(epochMs)
                .atZone(java.time.ZoneId.systemDefault()).toLocalTime();
        return t.getHour() * 60 + t.getMinute();
    }

    /** Minutes the local timezone is offset from UTC (UTC+8 = +480). */
    public static int tzOffsetMinutes() {
        return java.time.ZoneId.systemDefault().getRules()
                .getOffset(java.time.Instant.now()).getTotalSeconds() / 60;
    }

    /**
     * kcal from the game-provided metabolism and steps only (no height):
     * kcal = metabolism x (2.4 x elapsedMin/1440 + 3.5e-4 x steps)
     * 2.4xmet is the daily baseline prorated by elapsed time; 3.5e-4xmetxsteps is the walking term.
     * Fitted on 17 real "device x day" samples (R^2 = 0.849, RMSE ~64 kcal).
     */
    public static int kcal(int steps, int metabolism, int elapsedMin) {
        if (metabolism <= 0) return 0;
        int mins = Math.max(1, Math.min(1440, elapsedMin));
        double v = metabolism * (2.4 * mins / 1440.0 + 3.5e-4 * Math.max(0, steps));
        long r = Math.round(v);
        if (r < 0) r = 0;
        if (r > 65534) r = 65534;
        return (int) r;
    }

    /** Minutes elapsed so far today (1..1440). */
    public static int elapsedMinToday() {
        LocalTime t = LocalTime.now();
        return Math.max(1, Math.min(1440, t.getHour() * 60 + t.getMinute()));
    }

    /**
     * Write one day's kcal; this is the only kcal write path.
     *
     * <p>Two guards, both from a 2026-11-27 measurement: the history page showed "5,070 steps -
     * 0 cal" for 11-26 while meter_data.txt on the console already said 280, so the 0 was
     * **stored on the phone**, not a send error. Cause: metabolism had been cleared after the
     * 10:08 sync (switching account or reinstalling does that), the remaining steps were computed
     * with met=0 and kcal was persisted as 0. Only recomputeAll repairs it, at the next upload.
     *
     * <ul>
     *   <li>when metabolism is unknown (&lt;=0) an already computed non-zero kcal is **not** overwritten;</li>
     *   <li>the return value says whether anything changed, so the caller can decide to persist.</li>
     * </ul>
     *
     * @param isToday true = today, prorated by elapsed minutes; false = past day, full 1440 minutes
     */
    public static boolean applyKcal(DayData d, Prefs p, boolean isToday) {
        if (d == null) return false;
        if (d.kcalFromMets) return false;              // Tier 2 owns this day's kcal
        int met = p.metabolism();
        if (met <= 0 && d.kcal > 0) return false;
        int v = kcal(d.steps, met, isToday ? elapsedMinToday() : 1440);
        if (v == d.kcal) return false;
        d.kcal = v;
        return true;
    }

    /** Cadence METs: 1.0 + 0.024 x spm, so 100 spm ~ 3.4 METs (compendium, brisk walking). */
    private static final double STEP_ABOVE_PER_SPM = 0.024;

    /** Calibrated so the step integral at any cadence matches the fitted steps term (3.5e-4/step). */
    private static final double METS_HOUR_K = 0.875;

    /**
     * METs-hours above rest of the elapsed minutes, from **activity classification**, not from
     * the chart curve: the curve's rest band carries a decorative wobble (mean ~1.5 METs) that
     * mimics a real meter's graphics -- integrating it would add phantom calories to every
     * idle minute (real resting sits AT the baseline, so idle and sleep minutes contribute
     * nothing above rest). Only active minutes count: exercise windows at their type METs and
     * step minutes at cadence METs; inside a window the larger of the two wins, so a recorded
     * workout is never double-billed with its own steps.
     */
    private static double metsHours(DayData d, boolean isToday) {
        int lim = isToday ? elapsedMinToday() : 1440;
        double[] above = new double[1440];
        /* Cap the per-minute cadence input at 200 spm: a backlog dump (offline samples
         * compressed into one minute) is a data artifact, not sprinting; the integral is
         * per-step so the cap only guards the shape, the total stays conserved. */
        for (int m = 0; m < lim; m++) {
            above[m] = STEP_ABOVE_PER_SPM * Math.min(d.stepsMin[m], 200);
        }
        /* Level 1/2: real speed of the source (SpeedRecord or distance-derived) beats the
         * cadence model, same max() discipline as the windows -- no double billing. */
        if (d.speedCm != null) {
            for (int m = 0; m < lim; m++) {
                double sAbove = MeterFile.speedMetsAbove(d.speedCm[m]);
                if (sAbove > above[m]) above[m] = sAbove;
            }
        }
        for (long[] w : d.exercise) {
            double winAbove = w[2] / 10.0 - 1.0;
            if (winAbove <= 0) continue;
            int lo = Math.max(0, (int) w[0]);
            int hi = Math.min(lim - 1, (int) w[1]);
            for (int m = lo; m <= hi; m++) {
                if (winAbove > above[m]) above[m] = winAbove;
            }
        }
        double h = 0;
        for (int m = 0; m < lim; m++) h += above[m] / 60.0;
        return h;
    }

    /** Steps-only kcal of one day without persisting: the settings page's comparison column. */
    public static int kcalStepsPreview(DayData d, Prefs p, boolean isToday) {
        if (d == null) return 0;
        int met = p.metabolism();
        if (met <= 0) return 0;
        return kcal(d.steps, met, isToday ? elapsedMinToday() : 1440);
    }

    /** kcal of one day without persisting: the settings page's Tier 2 preview needs it. */
    public static int kcalFromMetsPreview(DayData d, Prefs p, boolean isToday) {
        if (d == null) return 0;
        int met = p.metabolism();
        if (met <= 0) return 0;
        int mins = isToday ? elapsedMinToday() : 1440;
        double v = met * (2.4 * mins / 1440.0 + METS_HOUR_K * metsHours(d, isToday));
        long r = Math.round(v);
        return (int) Math.max(0, Math.min(65534, r));
    }

    /**
     * Tier 2 kcal: activity-classified integration (Σ above-rest × 0.875 × metabolism, prorated
     * baseline as in {@link #kcal}). At typical cadence this equals the steps-only term exactly,
     * so Tier 2 = Tier 1 + the honest premium of recorded workout sessions; idle and sleep
     * minutes add nothing. Marks the day as {@code kcalFromMets} so applyKcal leaves it alone.
     */
    public static boolean applyKcalFromMets(DayData d, Prefs p, boolean isToday) {
        if (d == null) return false;
        int met = p.metabolism();
        d.kcalFromMets = true;
        if (met <= 0) return false;                    // metabolism unknown: leave the old value
        int v = kcalFromMetsPreview(d, p, isToday);
        if (v == d.kcal) return false;
        d.kcal = v;
        return true;
    }

    /** After metabolism changes, recompute today and the last 6 days from steps and persist; altitude too. */
    public static void recomputeAll(Context c, Prefs p) {
        LocalDate d = LocalDate.now();
        for (int i = 0; i < 7; i++) {
            DayData day = load(c, d.toString());
            if (day != null) {
                ensureAltitude(day);
                applyKcal(day, p, i == 0);
                save(c, day);
            }
            d = d.minusDays(1);
        }
    }
}
