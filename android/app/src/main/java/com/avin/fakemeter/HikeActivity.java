package com.avin.fakemeter;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Locale;

/**
 * Manual hike logging (segment b): one record per day. Start and end are each "read altitude
 * -> log"; the log needs confirmation and cannot be edited afterwards.
 *
 * Since 1.7.1 logging the end point has to pass two gates, both based on the window after the
 * start was logged:
 *   1) step gate: steps in the window >= height difference x 5. A lift or car ride does not
 *      produce those steps, so walk more first. 5 steps/m is about a 29% average grade, while
 *      real trails (10-20%) pass from 8 to 14 steps/m.
 *   2) speed gate: ascent <= 600 m/h, descent <= 800 m/h (whole-segment average). That is a
 *      human ceiling, not an average (real hiking is 300-450 m/h), so it only blocks lifts.
 *
 * A descent still counts its absolute height difference towards today's ascent.
 *
 * One record per day: an empty slot appears only while today has no real record yet.
 */
public class HikeActivity extends Activity {

    /** Vertical speed ceiling (m/h): ascent uses a fit human's ceiling, descent is naturally faster. */
    private static final double RATE_UP_MH = 600.0;
    private static final double RATE_DOWN_MH = 800.0;
    /** Minimum steps per metre of height difference (5 steps/m is about a 29% average grade). */
    private static final int STEPS_PER_M = 5;
    private static final int MIN_DH = 3;             // below 3 m is GPS noise

    /* Altitude sampling parameters (see the comment above fetchAltitude) */
    private static final int   ALT_BUDGET_MS    = 12000;  // wait at most 12 s
    private static final int   ALT_NEED_SAMPLES = 4;      // 4 valid samples to call it stable
    private static final int   ALT_STABLE_SPAN  = 12;     // sample range <= 12 m counts as stable
    private static final float ALT_MAX_VACC     = 25f;    // vertical accuracy limit (m, 68%)
    private static final float ALT_MAX_HACC     = 30f;    // horizontal accuracy limit (m)
    private static final long  ALT_LASTKNOWN_MS = 30000L; // a fix younger than 30 s can be used

    private Prefs prefs;
    private LinearLayout col;
    /* Altitudes already read but not logged yet: key = slot*2 (start) / slot*2+1 (end).
     * A cross-day half also owns a slot index, so a small Map beats a fixed array. */
    private final java.util.HashMap<Integer, Integer> pendingAlt = new java.util.HashMap<>();
    private Integer crossAlt = null;                                  // end altitude read for a cross-day log
    private LocationListener pendingListener;
    private Runnable altTick;                 // sampling progress ticker
    private final Handler handler = new Handler(Looper.getMainLooper());

    /* Altitude sampling state */
    private final java.util.ArrayList<Double> altSamples = new java.util.ArrayList<>();
    private TextView altTarget;
    private AltCb altCb;
    private long altStartMs;
    private float altVaccWorst;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = new Prefs(this);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.BG);
        sv.setFillViewport(true);
        col = Ui.column(this);
        col.setPadding(Ui.dpi(this, 16), Ui.dpi(this, 16), Ui.dpi(this, 16), Ui.dpi(this, 24));
        sv.addView(col);
        setContentView(sv);
        Ui.edgeToEdge(this, sv, 0, 0, 0, 0);
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();                       // redraw from the latest save on resume / after logging
    }

    private DayData day() {
        return DayStore.today(this, prefs);
    }

    private void render() {
        cancelPending();
        col.removeAllViews();
        col.addView(Ui.text(this, Str.r(R.string.hike_hike_log), 20, Ui.TEXT, true));
        col.addView(Ui.text(this, Str.r(R.string.hike_one_log_per_day_no_edits_after), 11, Ui.SUB, false));
        col.addView(Ui.spacer(this, 10));

        DayData d = day();

        /* Cross-day: yesterday's start has no end yet -> a pinned card; completing it uses no slot today */
        DayData yd = yesterdayWithPendingStart();
        if (yd != null) {
            crossDayCard(yd, pendingIndex(yd));
            col.addView(Ui.spacer(this, 12));
        }

        /* Records already present today (including a cross-day half) */
        for (int i = 0; i < d.hikes.size(); i++) {
            slotPanel(i, d.hikes.get(i));
            col.addView(Ui.spacer(this, 12));
        }

        /* One record per day: an empty slot only appears while today has no real record.
         * The cross-day half (h[7]==1) does not consume today's slot, so the next day can log. */
        int realSlots = 0;
        for (long[] h : d.hikes) if (!isContinuation(h)) realSlots++;
        if (realSlots == 0) {
            emptySlotPanel(d.hikes.size(), d.hikes.size());
            col.addView(Ui.spacer(this, 12));
        }

        col.addView(Ui.spacer(this, 4));

        Button back = Ui.accentButton(this, Str.r(R.string.diag_back));
        back.setOnClickListener(v -> finish());
        col.addView(back);
    }

    /** Empty slot: start can be read/logged, end is disabled. append = index into hikes, label = display number. */
    private void emptySlotPanel(int append, int label) {
        col.addView(Ui.text(this, Str.r(R.string.hike_hike) + (label + 1), 15, Ui.TEXT, true));
        altRow(append, false, null);
        altRow(append, true, null);
    }

    /** Field 8 == 1: the "today half" of a cross-day log; it does not consume today's slot. */
    private static int pendingKey(int slot, boolean isEnd) {
        return slot * 2 + (isEnd ? 1 : 0);
    }

    private static boolean isContinuation(long[] h) {
        return h != null && h.length > 7 && h[7] == 1;
    }

    /** Whether yesterday has a start without an end; returns yesterday's DayData when it does. */
    private DayData yesterdayWithPendingStart() {
        String y = LocalDate.now().minusDays(1).toString();
        DayData yd = DayStore.load(this, y);
        if (yd == null) return null;
        return pendingIndex(yd) >= 0 ? yd : null;
    }

    private static int pendingIndex(DayData d) {
        if (d == null) return -1;
        for (int i = 0; i < d.hikes.size(); i++) {
            if (d.hikes.get(i)[6] == 0) return i;
        }
        return -1;
    }

    /**
     * Cross-day card: start logged at 23:59 yesterday, end logged today.
     * The height difference is split by each day's window steps (by time when both are 0) and
     * written into yesterday's / today's dz separately, so midnight never gets a 100 m spike.
     */
    private void crossDayCard(final DayData yd, final int idx) {
        final long[] yh = yd.hikes.get(idx);
        col.addView(Ui.text(this, Str.r(R.string.hike_cross_midnight_end_pending), 15, Ui.TEXT, true));
        col.addView(Ui.text(this, Str.r(R.string.hike_start_yesterday_altitude_m_nthis_half_goes, (int) yh[0] / 60, (int) yh[0] % 60, (int) yh[3]),
                12, Ui.SUB, false));

        final TextView val = Ui.text(this, crossAlt == null ? "—" : crossAlt + " m", 13, Ui.TEXT, false);
        Button read = Ui.accentButton(this, Str.r(R.string.hike_read_end_altitude));
        read.setOnClickListener(v -> fetchAltitude(val, (alt, label) -> {
            if (alt == Integer.MIN_VALUE) {
                Toast.makeText(this, Str.r(R.string.hike_location_failed_or_no_altitude_data_try_ag), Toast.LENGTH_LONG).show();
                return;
            }
            crossAlt = alt;
            val.setText(label);
        }));
        Button commit = Ui.accentButton(this, Str.r(R.string.hike_log_end_point));
        commit.setOnClickListener(v -> {
            if (crossAlt == null) return;
            confirmCrossEnd(yd, idx, crossAlt);
        });
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rlp.rightMargin = Ui.dpi(this, 6);           // gap between the side-by-side buttons
        btns.addView(read, rlp);
        btns.addView(commit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(val);
        col.addView(btns);
    }

    private void confirmCrossEnd(final DayData yd, final int idx, final int alt) {
        final DayData td = day();
        final long[] yh = yd.hikes.get(idx);
        long now = System.currentTimeMillis();
        long elapsedSec = Math.max(1, (now - yh[5]) / 1000);
        int dh = alt - (int) yh[3];
        final int gain = Math.abs(dh);
        if (gain < MIN_DH) {
            Toast.makeText(this, Str.r(R.string.hike_height_difference_too_small_3_m_not_counte), Toast.LENGTH_LONG).show();
            return;
        }

        final int m0 = (int) yh[0];
        final int m1 = Math.max(1, Math.min(1440, minuteOf(now)));
        final int w1 = stepsIn(yd, m0, 1440);
        final int w2 = stepsIn(td, 0, m1);
        final int walked = w1 + w2;

        int needSteps = gain * STEPS_PER_M;
        if (walked < needSteps && (td.steps + yd.steps) > 0) {
            new AlertDialog.Builder(this)
                    .setTitle(Str.r(R.string.hike_not_enough_steps))
                    .setMessage(Str.r(R.string.hike_only_steps_across_both_days_yesterday_toda, walked, w1, w2, gain, needSteps))
                    .setPositiveButton(Str.r(R.string.hike_got_it), null)
                    .show();
            return;
        }
        double limit = dh >= 0 ? RATE_UP_MH : RATE_DOWN_MH;
        double rateMh = gain * 3600.0 / elapsedSec;
        if (rateMh > limit) {
            int needMin = (int) Math.ceil(gain * 60.0 / limit);
            new AlertDialog.Builder(this)
                    .setTitle(Str.r(R.string.hike_too_fast))
                    .setMessage(Str.r(R.string.hike_about_m_h_for_this_stretch_above_the_m_h_l, (int) rateMh, (int) limit, needMin, (int) Math.ceil(elapsedSec / 60.0)))
                    .setPositiveButton(Str.r(R.string.hike_got_it), null)
                    .show();
            return;
        }

        /* Split by the two window step counts; fall back to time when both are 0 */
        int dh1;
        if (walked > 0) {
            dh1 = (int) Math.round(gain * (double) w1 / (double) walked);
        } else {
            int s1 = 1440 - m0, s2 = m1;
            dh1 = (int) Math.round(gain * (double) s1 / (double) (s1 + s2));
        }
        if (dh1 < 0) dh1 = 0;
        if (dh1 > gain) dh1 = gain;
        final int d1 = dh1, d2 = gain - dh1;
        final int sign = dh >= 0 ? 1 : -1;

        new AlertDialog.Builder(this)
                .setTitle(Str.r(R.string.hike_log_end_point))
                .setMessage(Str.r(R.string.hike_end_altitude_m_difference_m_nyesterday_m_2, alt, gain, d1, m0 / 60, m0 % 60, d2, m1 / 60, m1 % 60))
                .setPositiveButton(Str.r(R.string.hike_log), (x, w) -> {
                    yh[1] = 1440;
                    yh[2] = sign * d1;
                    yh[4] = (int) yh[3] + sign * d1;
                    yh[6] = now;
                    if (d2 > 0) {
                        td.hikes.add(new long[]{0, m1, sign * d2, (int) yh[4], alt, now, now, 1});
                    }
                    DayStore.rebuild(this, yd, prefs);
                    DayStore.rebuild(this, td, prefs);
                    crossAlt = null;
                    Toast.makeText(this, Str.r(R.string.hike_logged_yesterday_m_today_m, d1, d2), Toast.LENGTH_SHORT).show();
                    render();
                })
                .setNegativeButton(Str.r(R.string.hike_cancel), null)
                .show();
    }

    /** Existing slot: h[6]==0 means only the start was logged; otherwise it is complete. */
    private void slotPanel(int slot, long[] h) {
        boolean done = h[6] != 0;
        col.addView(Ui.text(this, Str.r(R.string.hike_hike) + (slot + 1), 15, Ui.TEXT, true));
        altRow(slot, false, h);
        altRow(slot, true, h);
        if (done) {
            col.addView(Ui.text(this, Str.r(R.string.hike_logged_m, h[2], h[0] / 60, h[0] % 60, h[1] / 60, h[1] % 60)
                    + (isContinuation(h) ? Str.r(R.string.hike_continued_from_yesterday) : ""), 12, Ui.SUB, false));
        } else {
            col.addView(Ui.text(this, Str.r(R.string.hike_start_logged_at) + hhmm(h[5]) + Str.r(R.string.hike_end_pending), 12, Ui.SUB, false));
        }
    }

    /**
     * One slot: first row "start/end + altitude", second row two buttons.
     *
     * Everything used to be one row (label + value + two buttons), and the wide English button
     * "READ ALTITUDE" squeezed the value to zero width and wrapped it character by character
     * (the misaligned.png case). Two rows never misalign in either language.
     *
     * h==null is an empty slot; otherwise the state of the logged record locks it.
     */
    private void altRow(int slot, boolean isEnd, long[] h) {
        boolean startRecorded = h != null;
        boolean done = h != null && h[6] != 0;
        boolean locked = isEnd ? done : startRecorded;
        boolean enabled = isEnd ? (startRecorded && !done) : !startRecorded;

        LinearLayout line = Ui.row(this);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = Ui.dpi(this, 4);
        line.setLayoutParams(llp);

        TextView label = Ui.text(this, isEnd ? Str.r(R.string.hike_end) : Str.r(R.string.hike_start), 14, Ui.TEXT, true);
        line.addView(label);

        TextView val = Ui.text(this, "", 14, Ui.TEXT, false);
        Integer pend = pendingAlt.get(pendingKey(slot, isEnd));
        if (locked) {
            long alt = isEnd ? h[4] : h[3];
            long at = isEnd ? h[6] : h[5];
            val.setText(alt + Str.r(R.string.hike_m_logged) + hhmm(at) + Str.r(R.string.hike_text));
        } else if (pend != null) {
            val.setText(pend + " m");
        } else {
            val.setText("—");
            val.setTextColor(Ui.MUTED);
        }
        LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        vp.leftMargin = Ui.dpi(this, 4);
        val.setLayoutParams(vp);
        line.addView(val);
        col.addView(line);

        LinearLayout btns = Ui.row(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = Ui.dpi(this, 2);
        btns.setLayoutParams(blp);

        Button commit = Ui.accentButton(this, Str.r(R.string.hike_log));
        commit.setEnabled(enabled && pend != null);
        commit.setOnClickListener(v -> {
            Integer cur = pendingAlt.get(pendingKey(slot, isEnd));
            if (cur == null) {
                Toast.makeText(this, Str.r(R.string.hike_read_the_altitude_first), Toast.LENGTH_SHORT).show();
                return;
            }
            if (!isEnd) confirmStart(slot, cur);
            else confirmEnd(slot, cur);
        });

        Button read = Ui.accentButton(this, Str.r(R.string.hike_read_altitude));
        read.setEnabled(enabled);
        read.setOnClickListener(v -> fetchAltitude(val, (alt, q) -> {
            if (alt == Integer.MIN_VALUE) {
                Toast.makeText(this, Str.r(R.string.hike_cannot_get_altitude_no_location_or_no_alti), Toast.LENGTH_LONG).show();
                return;
            }
            pendingAlt.put(pendingKey(slot, isEnd), alt);
            val.setText(q);
            val.setTextColor(Ui.TEXT);
            commit.setEnabled(true);
        }));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rlp.rightMargin = Ui.dpi(this, 6);           // gap between the side-by-side buttons
        btns.addView(read, rlp);
        btns.addView(commit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        col.addView(btns);
        col.addView(Ui.spacer(this, 6));
    }

    private void confirmStart(int slot, int alt) {
        new AlertDialog.Builder(this)
                .setTitle(Str.r(R.string.hike_log_start_point))
                .setMessage(Str.r(R.string.hike_start_altitude_m_nthis_cannot_be_edited_af, alt))
                .setPositiveButton(Str.r(R.string.hike_log), (d, w) -> {
                    DayData dd = day();
                    if (dd.hikes.size() != slot) { render(); return; }   // guard against races / midnight rollover
                    long now = System.currentTimeMillis();
                    int m0 = minuteOf(now);
                    dd.hikes.add(new long[]{m0, m0, 0, alt, 0, now, 0});
                    DayStore.save(this, dd);
                    pendingAlt.remove(pendingKey(slot, false));
                    Toast.makeText(this, Str.r(R.string.hike_start_logged_m, alt), Toast.LENGTH_SHORT).show();
                    render();
                })
                .setNegativeButton(Str.r(R.string.hike_cancel), null)
                .show();
    }

    private void confirmEnd(int slot, int alt) {
        DayData dd = day();
        if (slot >= dd.hikes.size()) { render(); return; }
        long[] h = dd.hikes.get(slot);
        if (h[6] != 0) { render(); return; }

        long now = System.currentTimeMillis();
        long elapsedSec = Math.max(1, (now - h[5]) / 1000);
        int dh = alt - (int) h[3];
        int gain = Math.abs(dh);
        if (gain < MIN_DH) {
            Toast.makeText(this, Str.r(R.string.hike_height_difference_too_small_3_m_not_counte), Toast.LENGTH_LONG).show();
            return;
        }

        /* Gate 1: steps since the start was logged >= height difference x 5.
         * Use the window step count, not the day total -- the total hands out credit to anyone. */
        int m0 = (int) h[0];
        int m1 = Math.max(m0 + 1, Math.min(1440, minuteOf(now)));
        int walked = stepsIn(dd, m0, m1);
        int needSteps = gain * STEPS_PER_M;
        if (walked < needSteps && dd.steps > 0) {      // dd.steps==0 = step data never started, let it through
            int shortfall = needSteps - walked;
            new AlertDialog.Builder(this)
                    .setTitle(Str.r(R.string.hike_not_enough_steps))
                    .setMessage(Str.r(R.string.hike_only_steps_logged_since_the_start_point_bu, walked, gain, needSteps, shortfall))
                    .setPositiveButton(Str.r(R.string.hike_got_it), null)
                    .show();
            return;
        }

        /* Gate 2: average vertical speed over the segment must stay under the human ceiling. */
        double limit = dh >= 0 ? RATE_UP_MH : RATE_DOWN_MH;
        double rateMh = gain * 3600.0 / elapsedSec;
        if (rateMh > limit) {
            String dir = dh >= 0 ? Str.r(R.string.hike_ascent) : Str.r(R.string.hike_descent);
            int needMin = (int) Math.ceil(gain * 60.0 / limit);
            int nowMin = (int) Math.ceil(elapsedSec / 60.0);
            new AlertDialog.Builder(this)
                    .setTitle(Str.r(R.string.hike_too_fast))
                    .setMessage(Str.r(R.string.hike_the_rate_is_about_m_h_above_the_m_h_limit, dir, (int) rateMh, (int) limit, needMin, nowMin))
                    .setPositiveButton(Str.r(R.string.hike_got_it), null)
                    .show();
            return;
        }

        new AlertDialog.Builder(this)
                .setTitle(Str.r(R.string.hike_log_end_point))
                .setMessage(Str.r(R.string.hike_end_altitude_m_a_difference_of_m_will_be_a, alt, gain))
                .setPositiveButton(Str.r(R.string.hike_log), (d, w) -> {
                    DayData dd2 = day();
                    if (slot >= dd2.hikes.size()) { render(); return; }
                    long[] hh = dd2.hikes.get(slot);
                    if (hh[6] != 0) { render(); return; }
                    long now2 = System.currentTimeMillis();
                    int s0 = minuteOf(hh[5]);
                    int s1 = Math.max(s0 + 1, Math.min(1440, minuteOf(now2)));
                    hh[0] = s0;
                    hh[1] = s1;
                    hh[2] = gain;
                    hh[4] = alt;
                    hh[6] = now2;
                    DayStore.rebuild(this, dd2, prefs);
                    pendingAlt.remove(pendingKey(slot, true));
                    Toast.makeText(this, Str.r(R.string.hike_added_to_today_m, gain), Toast.LENGTH_SHORT).show();
                    render();
                })
                .setNegativeButton(Str.r(R.string.hike_cancel), null)
                .show();
    }

    private static int minuteOf(long epochMs) {
        java.time.LocalTime t = Instant.ofEpochMilli(epochMs)
                .atZone(ZoneId.systemDefault()).toLocalTime();
        return t.getHour() * 60 + t.getMinute();
    }

    /** Steps accumulated in [m0, m1). DayData.stepsMin is per minute; the caller clips at midnight. */
    private static int stepsIn(DayData d, int m0, int m1) {
        if (d.stepsMin == null) return 0;
        int from = Math.max(0, m0);
        int to = Math.min(1440, m1);
        int sum = 0;
        for (int m = from; m < to; m++) sum += Math.max(0, d.stepsMin[m]);
        return sum;
    }

    private static String hhmm(long epochMs) {
        if (epochMs <= 1) return "—";
        return new java.text.SimpleDateFormat("HH:mm", Locale.CHINA)
                .format(new java.util.Date(epochMs));
    }

    /** label already carries +-accuracy and sample count; the caller can setText it directly. */
    private interface AltCb {
        void onAlt(int alt, String label);
    }

    /* ------------------------------------------------------------------
     * Altitude reading: GPS only, median of several fixes, tied to MSL.
     *
     * Measured on 2026-11-27: readings were +-40 m off GPS Test, and all three causes were ours:
     *   1) the old code accepted lastKnown altitude from NETWORK/PASSIVE -- cell/Wi-Fi altitude
     *      comes from a terrain database (+-30..100 m) and won whenever it looked "newer";
     *   2) requestSingleUpdate returns the first converged fix (+-20..50 m vertically, since GNSS
     *      vertical accuracy is 1.5-2x horizontal), while GPS Test has settled for tens of seconds;
     *   3) getAltitude() is WGS84 **ellipsoid** height while GPS Test shows **MSL** (NMEA GGA
     *      plus geoid correction): a fixed offset N, not noise.
     *
     * Absolute values do not matter to the game (SaveTag accumulates minute deltas), but noise
     * between two readings becomes a height error that the "5 steps/m" gate amplifies. So:
     *   - GPS_PROVIDER only; network/passive altitudes are never accepted;
     *   - 1 Hz for at most 12 s, vertical accuracy <= 25 m and horizontal <= 30 m, stop early at
     *     4 samples with a range <= 12 m;
     *   - median (robust to outliers), shown as "285 m +-6 m (5 samples)"; Android 14+ converts
     *     to MSL with the system geoid model and caches the offset for older systems.
     * ------------------------------------------------------------------ */

    /** One sampling run: GPS only, median of several fixes. */
    private void fetchAltitude(TextView target, AltCb cb) {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 200);
            cb.onAlt(Integer.MIN_VALUE, null);
            return;
        }
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        boolean gpsOn = false;
        try { gpsOn = lm.isProviderEnabled(LocationManager.GPS_PROVIDER); } catch (Exception ignored) { }

        /* 1) a recent fix can be reused, so every tap does not wait ten seconds */
        Location last = null;
        try { last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER); } catch (Exception ignored) { }
        if (last != null && altSampleOk(last)) {
            long age = System.currentTimeMillis() - last.getTime();
            if (age <= (gpsOn ? ALT_LASTKNOWN_MS : 3600000L)) {
                double v = altValue(last);
                cb.onAlt((int) Math.round(v),
                        altLabel(v, last.hasVerticalAccuracy() ? last.getVerticalAccuracyMeters() : 0f, 1));
                return;
            }
        }
        if (!gpsOn) {                        /* no GPS: fail instead of falling back to network altitude */
            cb.onAlt(Integer.MIN_VALUE, null);
            return;
        }

        cancelPending();
        altTarget = target;
        altCb = cb;
        altSamples.clear();
        altVaccWorst = 0f;
        altStartMs = System.currentTimeMillis();
        target.setTextColor(Ui.SUB);
        target.setText(progressText(0));

        pendingListener = new LocationListener() {
            @Override public void onLocationChanged(Location loc) { onAltSample(loc); }
            @Override public void onStatusChanged(String p, int s, Bundle extras) { }
            @Override public void onProviderEnabled(String p) { }
            /* GPS was switched off: samples already collected are still usable (median of >= 2) */
            @Override public void onProviderDisabled(String p) { finishAlt(altSamples.size() >= 2); }
        };
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f,
                    pendingListener, Looper.getMainLooper());
        } catch (Exception e) {
            finishAlt(false);
            return;
        }

        altTick = new Runnable() {
            @Override public void run() {
                long el = System.currentTimeMillis() - altStartMs;
                if (el >= ALT_BUDGET_MS) { finishAlt(altSamples.size() >= 2); return; }
                if (altTarget != null) altTarget.setText(progressText(el));
                handler.postDelayed(this, 400);
            }
        };
        handler.postDelayed(altTick, 400);
    }

    /**
     * Progress percentage ("locating... 50%"): time and sample count each give one and the
     * larger wins -- good satellites make the sample count climb fast, poor ones still advance
     * with time, so it never sticks at 0%. Capped at 95% until a value really exists.
     */
    private String progressText(long elapsedMs) {
        int byTime = (int) (elapsedMs * 100L / ALT_BUDGET_MS);
        int bySample = altSamples.size() * 20;          // 5 samples = 100%
        int pct = Math.max(byTime, bySample);
        if (pct > 95) pct = 95;
        if (pct < 5) pct = 5;
        return Str.r(R.string.hike_getting_location, pct);
    }

    private void onAltSample(Location loc) {
        if (!altSampleOk(loc)) return;
        altSamples.add(altValue(loc));
        if (loc.hasVerticalAccuracy()) {
            altVaccWorst = Math.max(altVaccWorst, loc.getVerticalAccuracyMeters());
        }
        if (altTarget != null) {
            altTarget.setText(progressText(System.currentTimeMillis() - altStartMs));
        }
        if (altSamples.size() >= ALT_NEED_SAMPLES
                && (spread() <= ALT_STABLE_SPAN || altSamples.size() >= 8)) {
            finishAlt(true);
        }
    }

    /** Finish: ok=false or no valid sample -> failure, let the user retry somewhere else. */
    private void finishAlt(boolean ok) {
        TextView t = altTarget;
        AltCb cb = altCb;
        int n = altSamples.size();
        cancelPending();
        if (!ok || n == 0) {
            if (t != null) { t.setText("—"); t.setTextColor(Ui.SUB); }
            if (cb != null) cb.onAlt(Integer.MIN_VALUE, null);
            return;
        }
        double med = median();
        String label = altLabel(med, altVaccWorst, n);
        if (t != null) { t.setText(label); t.setTextColor(Ui.TEXT); }
        if (cb != null) cb.onAlt((int) Math.round(med), label);
    }

    /**
     * Whether a fix can serve as a sample: it has an altitude, the value is valid (0 m means
     * "not provided") and the accuracy is good enough; below API 26 only horizontal is checked.
     */
    private static boolean altSampleOk(Location loc) {
        if (loc == null || !loc.hasAltitude()) return false;
        double a = loc.getAltitude();
        if (Double.isNaN(a) || Double.isInfinite(a) || Math.abs(a) < 1.0) return false;
        if (loc.hasVerticalAccuracy() && loc.getVerticalAccuracyMeters() > ALT_MAX_VACC) return false;
        if (loc.hasAccuracy() && loc.getAccuracy() > ALT_MAX_HACC) return false;
        return true;
    }

    /**
     * Value source: prefer system MSL (same as GPS Test's GGA), otherwise ellipsoid + the
     * learned offset. The offset is persisted so start and end always use one frame.
     */
    private double altValue(Location loc) {
        double ell = loc.getAltitude();
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            try {
                if (!loc.hasMslAltitude()) {
                    new android.location.altitude.AltitudeConverter().tryAddMslAltitudeToLocation(loc);
                }
                if (loc.hasMslAltitude() && Math.abs(loc.getMslAltitudeMeters()) > 1.0) {
                    double msl = loc.getMslAltitudeMeters();
                    float off = (float) (msl - ell);
                    if (Math.abs(off) <= 120f) prefs.setGeoidOffset(off);
                    return msl;
                }
            } catch (Throwable ignored) { }
        }
        return ell + prefs.geoidOffset();
    }

    /** "285 m +-6 m (5 samples)" -- lets the user judge whether the number is usable. */
    private String altLabel(double alt, float vacc, int n) {
        int m = (int) Math.round(alt);
        if (vacc <= 0f || Float.isNaN(vacc)) {
            return Str.r(R.string.hike_m_samples, m, n);
        }
        return Str.r(R.string.hike_m_m_samples, m, Math.round(vacc), n);
    }

    private double median() {
        java.util.ArrayList<Double> c = new java.util.ArrayList<>(altSamples);
        java.util.Collections.sort(c);
        int n = c.size();
        return (n % 2 == 1) ? c.get(n / 2) : (c.get(n / 2 - 1) + c.get(n / 2)) / 2.0;
    }

    private double spread() {
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (double v : altSamples) { lo = Math.min(lo, v); hi = Math.max(hi, v); }
        return hi - lo;
    }

    private void cancelPending() {
        if (pendingListener != null) {
            try {
                ((LocationManager) getSystemService(LOCATION_SERVICE)).removeUpdates(pendingListener);
            } catch (Exception ignored) { }
            pendingListener = null;
        }
        if (altTick != null) {
            handler.removeCallbacks(altTick);
            altTick = null;
        }
        altTarget = null;
        altCb = null;
    }

    @Override
    protected void onDestroy() {
        cancelPending();
        super.onDestroy();
    }
}