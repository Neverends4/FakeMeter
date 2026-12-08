package com.avin.fakemeter;

import android.app.Activity;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.time.LocalDate;

/**
 * History (last 4 weeks). A real Fit Meter keeps 4 weeks, so the app matches that;
 * anything older is only visible in the game.
 *
 * Layout: one group per 7 days, headed by a line such as "11/25 - 12/01 · this week",
 * followed by those 7 days. A divider separates the groups so 28 rows do not blur into
 * one block. Only the current 7 days report "no data"; older weeks list just the days
 * that actually have a file, never empty rows.
 */
public class HistoryActivity extends Activity {

    private static final int WEEKS = 4;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Prefs prefs = new Prefs(this);
        LocalDate today = LocalDate.now();

        LinearLayout col = Ui.column(this);
        col.setBackgroundColor(Ui.BG);
        col.setPadding(Ui.dpi(this, 16), Ui.dpi(this, 16), Ui.dpi(this, 16), 0);
        col.addView(Ui.text(this, Str.r(R.string.hist_history_last_4_weeks), 20, Ui.TEXT, true));
        col.addView(Ui.spacer(this, 10));

        LinearLayout list = Ui.column(this);
        list.setBackgroundColor(Ui.CARD);
        list.setPadding(0, Ui.dpi(this, 2), 0, Ui.dpi(this, 6));

        for (int w = 0; w < WEEKS; w++) {
            LocalDate end = today.minusDays(7L * w);
            LocalDate start = end.minusDays(6);

            boolean any = false;
            StringBuilder body = new StringBuilder();
            /* Newest first inside each week: the week's latest day is the first line */
            for (int i = 6; i >= 0; i--) {
                LocalDate d = start.plusDays(i);
                if (d.isAfter(today)) continue;
                DayData day = DayStore.load(this, d.toString());
                if (day == null) {
                    if (w == 0) {
                        body.append(d.toString().substring(5))
                                .append(Str.r(R.string.hist_no_data))
                                .append('\n');
                        any = true;
                    }
                    continue;
                }
                any = true;
                /* kcal comes from storage: run it through applyKcal to repair stale values and persist them */
                if (DayStore.applyKcal(day, prefs, d.equals(today))) DayStore.save(this, day);
                int gain = 0;
                for (int v : day.dz) if (v > 0) gain += v;
                body.append(Str.r(R.string.hist_steps_cal_climbed_m, d.toString().substring(5), day.steps, day.kcal, gain))
                        .append('\n');
            }
            if (!any) continue;                        /* nothing in this week: skip the whole group */

            if (w > 0) list.addView(divider());
            list.addView(header(start, end, w));
            list.addView(body(body.toString()));
        }

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.CARD);
        sv.addView(list);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.topMargin = Ui.dpi(this, 8);
        sv.setLayoutParams(lp);
        col.addView(sv);

        setContentView(col);
        Ui.edgeToEdge(this, col, Ui.dpi(this, 16), Ui.dpi(this, 16), Ui.dpi(this, 16), 0);
    }

    /** Group header: 11/25 - 12/01 · this week / 3 weeks ago */
    private TextView header(LocalDate start, LocalDate end, int weeksAgo) {
        String tag = weeksAgo == 0
                ? Str.r(R.string.hist_this_week)
                : Str.r(R.string.hist_w_ago, weeksAgo);
        String s = Str.r(R.string.hist_02d_02d_02d_02d_s, start.getMonthValue(), start.getDayOfMonth(), end.getMonthValue(), end.getDayOfMonth(), tag);
        TextView tv = Ui.text(this, s, 12, Ui.SUB, true);
        tv.setPadding(Ui.dpi(this, 16), Ui.dpi(this, 10), Ui.dpi(this, 16), Ui.dpi(this, 4));
        return tv;
    }

    private TextView body(String text) {
        TextView tv = Ui.text(this, text.trim(), 13, Ui.TEXT, false);
        tv.setLineSpacing(Ui.dp(this, 6), 1f);
        tv.setPadding(Ui.dpi(this, 16), 0, Ui.dpi(this, 16), Ui.dpi(this, 10));
        return tv;
    }

    private ViewGroup divider() {
        LinearLayout wrap = Ui.column(this);
        wrap.setPadding(Ui.dpi(this, 16), Ui.dpi(this, 6), Ui.dpi(this, 16), 0);
        android.view.View line = new android.view.View(this);
        line.setBackgroundColor(android.graphics.Color.rgb(228, 232, 226));
        line.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dpi(this, 0.6f))));
        wrap.addView(line);
        return wrap;
    }
}
