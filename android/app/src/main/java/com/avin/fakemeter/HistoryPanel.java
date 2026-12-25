package com.avin.fakemeter;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.time.LocalDate;

/**
 * History (last 4 weeks) as an embedded panel: MainActivity hosts it under the bottom tab
 * bar, so the tabs never disappear. A real Fit Meter keeps 4 weeks, so the app matches that;
 * anything older is only visible in the game.
 *
 * Layout: one calendar week (Mon..Sun) per group, headed by a line such as "12/07 - 12/13 · this week",
 * followed by those 7 days. A divider separates the groups so 28 rows do not blur into
 * one block. Empty days — past days with no data and days still in the future — are
 * never listed; each group only shows the days that actually have a file.
 */
public class HistoryPanel {

    private static final int WEEKS = 4;

    /** Build the page. Called every time the tab becomes active, so the data is fresh. */
    public static View build(Activity act, Prefs prefs) {
        LocalDate today = LocalDate.now();

        LinearLayout col = Ui.column(act);
        col.setBackgroundColor(Ui.BG);
        /* 66 = bottom tab bar (60) + 4: the list ends right above the tab bar */
        col.setPadding(Ui.dpi(act, 16), Ui.dpi(act, 16), Ui.dpi(act, 16), Ui.dpi(act, 66));
        col.addView(Ui.text(act, Str.r(R.string.hist_history_last_4_weeks), 20, Ui.TEXT, true));
        col.addView(Ui.spacer(act, 10));

        LinearLayout list = Ui.column(act);
        list.setBackgroundColor(Ui.CARD);
        list.setPadding(0, Ui.dpi(act, 2), 0, Ui.dpi(act, 6));

        for (int w = 0; w < WEEKS; w++) {
            /* Same calendar weeks as the home chart: Monday..Sunday, the current week ends this Sunday */
            LocalDate end = today.with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SUNDAY))
                    .minusDays(7L * w);
            LocalDate start = end.minusDays(6);

            boolean any = false;
            LinearLayout week = Ui.column(act);
            week.setPadding(Ui.dpi(act, 16), 0, Ui.dpi(act, 16), Ui.dpi(act, 6));
            /* Newest first inside each week: the week's latest day is the first line.
             * Empty days are never listed — not in past weeks, and not in the current week
             * either (today with no data yet, or days still in the future). */
            for (int i = 6; i >= 0; i--) {
                LocalDate d = start.plusDays(i);
                if (d.isAfter(today)) continue;
                DayData day = DayStore.load(act, d.toString());
                if (day == null) continue;
                any = true;
                /* kcal comes from storage: run it through applyKcal to repair stale values and persist them */
                if (DayStore.applyKcal(day, prefs, d.equals(today))) DayStore.save(act, day);
                int gain = 0;
                for (int v : day.dz) if (v > 0) gain += v;
                week.addView(row(act, d.toString().substring(5), day.steps, day.kcal, gain));
            }
            if (!any) continue;                        /* nothing in this week: skip the whole group */

            if (w > 0) list.addView(divider(act));
            list.addView(header(act, start, end, w));
            list.addView(week);
        }

        ScrollView sv = new ScrollView(act);
        sv.setBackgroundColor(Ui.CARD);
        sv.addView(list);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.topMargin = Ui.dpi(act, 8);
        sv.setLayoutParams(lp);
        col.addView(sv);

        return col;
    }

    /**
     * One day row. Each figure sits in its own fixed-width, right-aligned box, so the three
     * columns stay put even when the digit counts differ between days (the boxes are sized
     * for 5-digit steps "99,999", 4-digit kcal "9,999" and 4-digit climb "9999" — both
     * locales align on the same grid, the unit labels just take their natural widths: 步 vs steps).
     * The widths and gaps are kept tight so the longer English "steps" still leaves room for
     * the trailing "m" on a 360 dp phone with a slightly larger system font.
     */
    private static LinearLayout row(Activity act, String date, long steps, int kcal, int gain) {
        LinearLayout r = new LinearLayout(act);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(android.view.Gravity.CENTER_VERTICAL);
        r.setPadding(0, Ui.dpi(act, 3), 0, Ui.dpi(act, 3));
        r.addView(fixed(act, date, 44, android.view.Gravity.START, Ui.SUB, false, 0));
        r.addView(fixed(act, String.format(java.util.Locale.US, "%,d", steps), 50,
                android.view.Gravity.END, Ui.TEXT, false, 2));
        r.addView(fixed(act, Str.r(R.string.hist_unit_steps), 0, android.view.Gravity.START, Ui.SUB, false, 3));
        r.addView(fixed(act, "·", 0, android.view.Gravity.START, Ui.SUB, false, 8));
        r.addView(fixed(act, String.format(java.util.Locale.US, "%,d", kcal), 44,
                android.view.Gravity.END, Ui.TEXT, false, 0));
        r.addView(fixed(act, "cal", 0, android.view.Gravity.START, Ui.SUB, false, 3));
        r.addView(fixed(act, "·", 0, android.view.Gravity.START, Ui.SUB, false, 8));
        r.addView(fixed(act, String.valueOf(gain), 36,
                android.view.Gravity.END, Ui.TEXT, false, 0));
        r.addView(fixed(act, "m", 0, android.view.Gravity.START, Ui.SUB, false, 3));
        return r;
    }

    /** A row cell: widthDp 0 = natural width; leftPadDp adds breathing room before the cell. */
    private static TextView fixed(Activity act, String s, int widthDp, int gravity, int color, boolean bold, int leftPadDp) {
        TextView tv = Ui.text(act, s, 13, color, bold);
        tv.setGravity(gravity);
        tv.setIncludeFontPadding(false);
        tv.setPadding(Ui.dpi(act, leftPadDp), 0, 0, 0);
        tv.setLayoutParams(new LinearLayout.LayoutParams(
                widthDp > 0 ? Ui.dpi(act, widthDp) : ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return tv;
    }

    private static TextView header(Activity act, LocalDate start, LocalDate end, int weeksAgo) {
        String tag = weeksAgo == 0
                ? Str.r(R.string.hist_this_week)
                : act.getResources().getQuantityString(R.plurals.hist_w_ago, weeksAgo, weeksAgo);
        String s = Str.r(R.string.hist_02d_02d_02d_02d_s, start.getMonthValue(), start.getDayOfMonth(), end.getMonthValue(), end.getDayOfMonth(), tag);
        TextView tv = Ui.text(act, s, 12, Ui.SUB, true);
        tv.setPadding(Ui.dpi(act, 16), Ui.dpi(act, 10), Ui.dpi(act, 16), Ui.dpi(act, 4));
        return tv;
    }

    private static ViewGroup divider(Activity act) {
        LinearLayout wrap = Ui.column(act);
        wrap.setPadding(Ui.dpi(act, 16), Ui.dpi(act, 6), Ui.dpi(act, 16), 0);
        android.view.View line = new android.view.View(act);
        line.setBackgroundColor(android.graphics.Color.rgb(228, 232, 226));
        line.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dpi(act, 0.6f))));
        wrap.addView(line);
        return wrap;
    }
}
