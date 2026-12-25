package com.avin.fakemeter;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    private Prefs prefs;
    private DayData today;
    private MiiView mii;
    private TextView miiName, syncBtn;
    private TextView kcalNum, stepsNum, goalLine, pill, syncNote;
    private MetsChartView metChart;
    private AltitudeChartView altChart;
    private TextView altSub;
    /** Grey line under the MET title; mirrors the altitude card's "Today · climbed" line. */
    private TextView metSub;
    private BarsView bars;
    private TextView weekTitle, weekRange, weekPrev, weekNext;
    /** Week card paging: 0 = the current Mon..Sun week, 3 = four weeks back (a real meter keeps 4 weeks). */
    private int weekPage = 0;
    private static final int WEEK_PAGES = 4;
    private FrameLayout gateView;
    private TextView gateTitle, gateSub, gateBtn, gateSetLink;
    private boolean scanningProfiles = false;

    /* ---- embedded tabs ----
     * History and settings are panels inside MainActivity, hosted above the bottom tab bar:
     * switching tabs never covers the bar, and the active tab's dot paints with the theme
     * accent colour. */
    private FrameLayout content, homeWrap;
    private int activeTab = 0;
    private View[] dots;
    private TextView[] tabLabels;
    private SettingsPanel settingsPanel;
    /** Ui.ACCENT the visible UI was built with; a mismatch means the theme changed in settings. */
    private int builtAccent;

    private StepCounter.Listener sensor;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean animRunning = false;
    private int miiGroup = 0, miiFrame = 0, miiCycles = 0;
    /* Three stable states of the connection pill in the top right (the fourth, "in progress",
     * is set by the caller as text).
     *   NO_IP   red:    no console IP yet -- the state of a fresh install
     *   OFFLINE yellow: IP set, but this run has not connected (always the state at startup)
     *   ONLINE  green:  the last FTP interaction succeeded
     * No "test on launch": the console is left alone until the user taps sync. */
    private static final int CONN_NO_IP = 0;
    private static final int CONN_OFFLINE = 1;
    private static final int CONN_ONLINE = 2;
    private int connState = CONN_OFFLINE;
    private boolean autoTested = false;
    private boolean hcPermAsked = false;

    private final Runnable miiTick = new Runnable() {
        @Override
        public void run() {
            stepMii();
            handler.postDelayed(this, 800);
        }
    };

    /* HC batches into its store, so minute-level refresh needs polling; sensor mode does not. */
    private final Runnable hcTick = new Runnable() {
        @Override
        public void run() {
            hcRefresh(false);
            handler.postDelayed(this, 60000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = new Prefs(this);
        Ui.applyTheme(this);                             // theme colour before any view is built
        MiiBank.reload(this, prefs.selectedAccount());   // read files/mii/u<account> for the current user
        buildUi();
        requestPerms();
        refreshAll();
        /* Fresh install with no IP: show the IP dialog right away instead of waiting for a tap. */
        if (!prefs.hostSet()) askHost();
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.applyTheme(this);
        if (builtAccent != Ui.ACCENT) applyThemeInPlace();
        /* Exactly one step counter runs at a time: the home listener on the home tab, the
         * settings panel's own listener while settings are open — running both would
         * double-count every step. Even in HC mode the settings page wants "sensor steps
         * today"; the deltas simply no longer go into DayStore (HC batch data owns that). */
        if (activeTab == 2) {
            if (settingsPanel != null) settingsPanel.onResume();
        } else {
            startSensor();
        }
        if (prefs.stepSource() == Prefs.SRC_HC) {
            hcRefresh(true);
            handler.postDelayed(hcTick, 60000);
        } else {
            handler.removeCallbacks(hcTick);
        }
        startAnim();
        refreshAll();
        if (!autoTested) {
            /* Launch never contacts the console. Even a paired setup starts as "not connected"
             * (yellow); the user triggers a connection by tapping sync or the pill. */
            autoTested = true;
            connState = CONN_OFFLINE;
            updatePill();
            updateGate();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopSensor();
        if (activeTab == 2 && settingsPanel != null) settingsPanel.onPause();
        stopAnim();
        handler.removeCallbacks(hcTick);
    }

    // ------------------------------------------------------------ permissions
    private void requestPerms() {
        List<String> req = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED)
            req.add(Manifest.permission.ACTIVITY_RECOGNITION);
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            req.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (!req.isEmpty()) requestPermissions(req.toArray(new String[0]), 100);
    }

    // ------------------------------------------------------------ step counting
    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(code, perms, grants);
        startSensor();
        refreshAll();
    }

    private void startSensor() {
        /* Sensor always on: even in HC mode the settings page wants "sensor steps today";
         * the deltas simply no longer go into DayStore (HC batch data owns that). */
        if (sensor == null) sensor = new StepCounter.Listener(this, prefs, this::refreshAll);
        sensor.start();
    }

    private void stopSensor() {
        if (sensor != null) sensor.stop();
    }

    // ------------------------------------------------------------ UI
    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        LinearLayout col = Ui.column(this);
        int pad = Ui.dpi(this, 14);
        /* 66 = bottom navigation (60) + 4: the list ends right above the navigation bar */
        col.setPadding(pad, Ui.dpi(this, 10), pad, Ui.dpi(this, 66));

        // top bar
        LinearLayout head = Ui.row(this);
        TextView title = Ui.text(this, Str.appName(), 22, Ui.TEXT, true);
        head.addView(title);
        head.addView(Ui.hspacer(this, 8, 1));
        pill = Ui.text(this, Str.r(R.string.main_not_connected), 11, Ui.SUB, false);
        pill.setPadding(Ui.dpi(this, 12), Ui.dpi(this, 7), Ui.dpi(this, 12), Ui.dpi(this, 7));
        pill.setBackground(Ui.rounded(Color.rgb(253, 243, 216), 16, this));
        pill.setOnClickListener(v -> {
            /* The pill doubles as the "next step" entry: no IP -> ask for it; no user -> scan;
             * no profile -> fetch it; only then run one connection test. */
            if (!prefs.hostSet()) askHost();
            else if (prefs.selectedAccount().isEmpty()) discoverProfiles();
            else if (!profileReady()) pullProfile();
            else testConnection();
        });
        head.addView(pill);
        col.addView(head);

        // LCD card: same background as the Mii's screen, like the real meter's display
        LinearLayout lcd = card(12, 20, MiiView.BG);
        LinearLayout body = Ui.row(this);
        LinearLayout miiCol = Ui.column(this);
        miiCol.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams mcp = Ui.lp(Ui.dpi(this, 104), ViewGroup.LayoutParams.WRAP_CONTENT);
        mcp.rightMargin = Ui.dpi(this, 16);
        miiCol.setLayoutParams(mcp);
        mii = new MiiView(this);
        mii.setLayoutParams(Ui.lp(Ui.dpi(this, 104), Ui.dpi(this, 104)));
        miiCol.addView(mii);
        miiName = Ui.text(this, "", 11, Ui.SUB, false);
        miiName.setGravity(Gravity.CENTER);
        miiName.setSingleLine(true);
        LinearLayout.LayoutParams mnp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mnp.topMargin = Ui.dpi(this, 4);
        miiName.setLayoutParams(mnp);
        miiCol.addView(miiName);
        syncBtn = Ui.text(this, Str.r(R.string.main_sync), 14, Color.WHITE, true);
        syncBtn.setGravity(Gravity.CENTER);
        syncBtn.setPadding(Ui.dpi(this, 8), Ui.dpi(this, 9), Ui.dpi(this, 8), Ui.dpi(this, 9));
        syncBtn.setBackground(Ui.rounded(Ui.ACCENT, 10, this));
        LinearLayout.LayoutParams sbp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbp.topMargin = Ui.dpi(this, 8);
        syncBtn.setLayoutParams(sbp);
        syncBtn.setOnClickListener(v -> confirmSync());
        miiCol.addView(syncBtn);
        body.addView(miiCol);

        /* Right column, laid out like the meter's screen: every number and its unit is right-aligned. */
        LinearLayout nums = Ui.column(this);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        nums.setLayoutParams(nlp);
        kcalNum = Ui.text(this, "0", 38, Ui.TEXT, true);
        kcalNum.setGravity(Gravity.END);
        kcalNum.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        nums.addView(kcalNum);
        TextView kcalUnit = Ui.text(this, Str.r(R.string.main_cal_unit), 11, Ui.SUB, false);
        kcalUnit.setGravity(Gravity.END);
        kcalUnit.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        nums.addView(kcalUnit);

        /* Steps: footprints on the left of the number, about one digit apart; the number stays
         * right-aligned, so a wider number pushes the icon to the left. No label. */
        LinearLayout stepRow = Ui.row(this);
        stepRow.addView(Ui.hspacer(this, 0, 1));
        stepRow.addView(icon(R.drawable.ic_footprints, 22));
        stepRow.addView(Ui.hspacer(this, 10, 0));
        stepsNum = Ui.text(this, "0", 28, Ui.TEXT, true);
        stepRow.addView(stepsNum);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dpi(this, 6);
        stepRow.setLayoutParams(slp);
        nums.addView(stepRow);

        /* Calorie goal: a small flag left of the number (about one digit apart);
         * "----" until the game sends one */
        LinearLayout goalRow = Ui.row(this);
        goalRow.addView(Ui.hspacer(this, 0, 1));
        goalRow.addView(icon(R.drawable.ic_flag, 18));
        goalRow.addView(Ui.hspacer(this, 8, 0));
        goalLine = Ui.text(this, Str.r(R.string.main_goal_none), 14, Ui.TEXT, false);
        goalRow.addView(goalLine);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.topMargin = Ui.dpi(this, 6);
        goalRow.setLayoutParams(glp);
        nums.addView(goalRow);

        body.addView(nums);
        lcd.addView(body);
        /* Pull the chart row a little closer to the LCD card, and leave more air between the
         * charts and the week card below. Top-aligned + no child clipping: with CENTER_VERTICAL
         * the row can sit the cards above its own top edge and the card's top border stroke
         * gets cut off (the outer frame looked open at the top). */
        LinearLayout.LayoutParams lcdLp = (LinearLayout.LayoutParams) lcd.getLayoutParams();
        lcdLp.bottomMargin = Ui.dpi(this, 10);
        lcd.setLayoutParams(lcdLp);
        col.addView(lcd);

        // two chart cards
        LinearLayout charts = Ui.row(this);
        charts.setGravity(Gravity.TOP);
        charts.setClipChildren(false);
        charts.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        /* Both cards: title, one grey subtitle line, then a chart of the same height, so the two
         * cards and the two plot frames line up whatever the screen width. */
        int chartH = Ui.dpi(this, 92);
        LinearLayout calCard = card(12, 16);
        calCard.addView(Ui.text(this, Str.r(R.string.main_calories_burned), 14, Ui.TEXT, true));
        metSub = Ui.text(this, "", 11, Ui.SUB, false);
        calCard.addView(metSub);
        metChart = new MetsChartView(this);
        metChart.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, chartH));
        calCard.addView(metChart);
        LinearLayout.LayoutParams cp = Ui.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT);
        cp.rightMargin = Ui.dpi(this, 6);
        cp.bottomMargin = Ui.dpi(this, 18);
        calCard.setLayoutParams(cp);
        charts.addView(calCard);

        LinearLayout altCard = card(12, 16);
        altCard.addView(Ui.text(this, Str.r(R.string.main_altitude_change), 14, Ui.TEXT, true));
        altSub = Ui.text(this, Str.r(R.string.main_today_climbed_m, 0), 11, Ui.SUB, false);
        altCard.addView(altSub);
        altChart = new AltitudeChartView(this);
        altChart.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, chartH));
        altCard.addView(altChart);
        LinearLayout.LayoutParams ap = Ui.lpW(1, ViewGroup.LayoutParams.WRAP_CONTENT);
        ap.leftMargin = Ui.dpi(this, 6);
        ap.bottomMargin = Ui.dpi(this, 18);
        altCard.setLayoutParams(ap);
        charts.addView(altCard);
        col.addView(charts);

        /* Both cards open the same chart as a wide, hour-by-hour, scrollable view. */
        calCard.setOnClickListener(v -> showChartDialog(R.string.main_calories_burned, metSub.getText(),
                new MetsChartView(this)));
        altCard.setOnClickListener(v -> showChartDialog(R.string.main_altitude_change, altSub.getText(),
                new AltitudeChartView(this)));
        updateCharts();

        // week bar chart
        LinearLayout week = card(12, 16);
        LinearLayout weekHead = Ui.row(this);
        weekTitle = Ui.text(this, Str.r(R.string.main_weekly_cal), 15, Ui.TEXT, true);
        weekHead.addView(weekTitle);
        weekHead.addView(Ui.hspacer(this, 8, 1));
        /* Larger triangles in the accent colour, matching the sync button */
        weekPrev = Ui.text(this, "◀", 16, Ui.ACCENT, true);
        weekNext = Ui.text(this, "▶", 16, Ui.ACCENT, true);
        weekPrev.setPadding(Ui.dpi(this, 12), Ui.dpi(this, 2), Ui.dpi(this, 12), Ui.dpi(this, 2));
        weekNext.setPadding(Ui.dpi(this, 12), Ui.dpi(this, 2), Ui.dpi(this, 12), Ui.dpi(this, 2));
        /* ◀ = older week, ▶ = newer week, like turning pages in a calendar; at the ends the
         * page only gives a small bounce instead of turning. */
        weekPrev.setOnClickListener(v -> {
            if (weekPage < WEEK_PAGES - 1) { weekPage++; refreshWeek(1); }
            else bars.bounce(1);
        });
        weekNext.setOnClickListener(v -> {
            if (weekPage > 0) { weekPage--; refreshWeek(-1); }
            else bars.bounce(-1);
        });
        weekHead.addView(weekPrev);
        weekHead.addView(weekNext);
        week.addView(weekHead);
        weekRange = Ui.text(this, "", 11, Ui.SUB, false);
        week.addView(weekRange);
        bars = new BarsView(this);
        bars.setOnBarClick(this::showDayDialog);
        /* Whole-week paging by swipe, the same as the arrows (see weekSwipe). The gesture is
         * recognised on the whole card (title row, date line and bars alike), so a swipe
         * never depends on where exactly the finger lands. */
        View.OnTouchListener weekSwipe = new SwipeListener(this, this::weekSwipe);
        weekHead.setOnTouchListener(weekSwipe);
        weekRange.setOnTouchListener(weekSwipe);
        bars.setOnWeekSwipe(this::weekSwipe);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dpi(this, 112));
        blp.topMargin = Ui.dpi(this, 6);
        bars.setLayoutParams(blp);
        week.addView(bars);
        col.addView(week);

        syncNote = Ui.text(this, "", 11, Ui.SUB, false);
        col.addView(syncNote);

        sv.addView(col);
        builtAccent = Ui.ACCENT;

        // full-screen gate while there is no profile: fetch metabolism + Mii first, then kcal
        gateView = new FrameLayout(this);
        gateView.setBackgroundColor(Ui.BG);
        gateView.setClickable(true);
        LinearLayout gateBox = Ui.column(this);
        gateBox.setGravity(Gravity.CENTER_HORIZONTAL);
        int gpad = Ui.dpi(this, 24);
        gateBox.setPadding(gpad, gpad, gpad, gpad);
        TextView gateTitle = Ui.text(this, Str.r(R.string.main_get_your_profile_from_the_console_first), 22, Ui.TEXT, true);
        this.gateTitle = gateTitle;
        gateBox.addView(gateTitle);
        gateSub = Ui.text(this, "", 12, Ui.SUB, false);
        LinearLayout.LayoutParams gslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gslp.topMargin = Ui.dpi(this, 10);
        gateSub.setLayoutParams(gslp);
        gateBox.addView(gateSub);
        gateBtn = Ui.text(this, Str.r(R.string.main_connect_and_fetch_profile), 15, Color.WHITE, true);
        gateBtn.setGravity(Gravity.CENTER);
        gateBtn.setPadding(Ui.dpi(this, 18), Ui.dpi(this, 13),
                Ui.dpi(this, 18), Ui.dpi(this, 13));
        gateBtn.setBackground(Ui.rounded(Ui.ACCENT, 12, this));
        LinearLayout.LayoutParams gblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gblp.topMargin = Ui.dpi(this, 18);
        gateBtn.setLayoutParams(gblp);
        gateBtn.setOnClickListener(v -> {
            if (!prefs.hostSet()) askHost();
            else if (prefs.selectedAccount().isEmpty()) discoverProfiles();
            else pullProfile();
        });
        gateBox.addView(gateBtn);
        gateSetLink = Ui.text(this, Str.r(R.string.main_change_console_ip), 15, Color.WHITE, true);
        gateSetLink.setGravity(Gravity.CENTER);
        /* Same green button as "Connect and fetch profile", one button-height below it */
        gateSetLink.setPadding(Ui.dpi(this, 18), Ui.dpi(this, 13),
                Ui.dpi(this, 18), Ui.dpi(this, 13));
        gateSetLink.setBackground(Ui.rounded(Ui.ACCENT, 12, this));
        LinearLayout.LayoutParams gslp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gslp2.topMargin = Ui.dpi(this, 14);
        gateSetLink.setLayoutParams(gslp2);
        /* This entry opens the IP dialog directly (same one as settings), not the settings page */
        gateSetLink.setOnClickListener(v -> askHost());
        gateBox.addView(gateSetLink);

        FrameLayout.LayoutParams gateLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gateLp.gravity = Gravity.CENTER;
        gateLp.leftMargin = Ui.dpi(this, 28);
        gateLp.rightMargin = Ui.dpi(this, 28);
        gateView.addView(gateBox, gateLp);

        /* Assemble the root: home panel (content + gate) inside the panel container, the
         * tab bar at the bottom. The gate belongs to the home tab only, so the tab bar
         * stays usable on every tab. */
        homeWrap = new FrameLayout(this);
        homeWrap.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        homeWrap.addView(gateView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content = new FrameLayout(this);
        content.addView(homeWrap, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(buildNav(), navParams());

        setContentView(root);
        Ui.edgeToEdge(this, root, 0, 0, 0, 0);   // status/navigation bar insets, so icons never overlap the title
    }

    private LinearLayout card(int padDp, int radiusDp) {
        return card(padDp, radiusDp, Color.WHITE);
    }

    private LinearLayout card(int padDp, int radiusDp, int fill) {
        LinearLayout c = Ui.column(this);
        c.setBackground(Ui.stroke(fill, Color.rgb(228, 232, 226), radiusDp, this));
        int p = Ui.dpi(this, padDp);
        c.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Ui.dpi(this, 12);
        c.setLayoutParams(lp);
        return c;
    }

    /** Vector icon tinted to the text colour, vertically centred in its row. */
    private ImageView icon(int res, int sizeDp) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(res);
        iv.setColorFilter(Ui.TEXT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                Ui.dpi(this, sizeDp), Ui.dpi(this, sizeDp));
        lp.gravity = Gravity.CENTER_VERTICAL;
        iv.setLayoutParams(lp);
        return iv;
    }

    private FrameLayout.LayoutParams navParams() {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dpi(this, 60));
        p.gravity = Gravity.BOTTOM;
        return p;
    }

    private LinearLayout buildNav() {
        LinearLayout nav = Ui.row(this);
        nav.setBackgroundColor(Color.WHITE);
        nav.setElevation(Ui.dp(this, 6));
        dots = new View[3];
        tabLabels = new TextView[3];
        String[] tabs = {Str.r(R.string.main_home), Str.r(R.string.main_history), Str.r(R.string.main_settings)};
        for (int i = 0; i < tabs.length; i++) {
            LinearLayout item = Ui.column(this);
            item.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams ip = Ui.lpW(1, ViewGroup.LayoutParams.MATCH_PARENT);
            item.setLayoutParams(ip);

            View dot = new View(this);
            LinearLayout.LayoutParams dp = Ui.lp(Ui.dpi(this, 8), Ui.dpi(this, 8));
            dot.setLayoutParams(dp);
            item.addView(dot);
            dots[i] = dot;

            TextView t = Ui.text(this, tabs[i], 12, Ui.MUTED, false);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tp.topMargin = Ui.dpi(this, 4);
            t.setLayoutParams(tp);
            item.addView(t);
            tabLabels[i] = t;

            final int idx = i;
            item.setOnClickListener(v -> onNav(idx));
            nav.addView(item);
        }
        updateNav();
        return nav;
    }

    /** Active tab: theme-coloured dot + bold label; the rest stay muted. */
    private void updateNav() {
        if (dots == null) return;
        for (int i = 0; i < dots.length; i++) {
            dots[i].setBackground(Ui.rounded(i == activeTab ? Ui.ACCENT : Ui.MUTED, 5, this));
            tabLabels[i].setTextColor(i == activeTab ? Ui.TEXT : Ui.MUTED);
            tabLabels[i].setTypeface(Typeface.create(Typeface.DEFAULT,
                    i == activeTab ? Typeface.BOLD : Typeface.NORMAL));
        }
    }

    private void onNav(int i) {
        if (i == activeTab) return;
        /* With no IP set the other tabs do nothing: the IP dialog is the only way in */
        if (!prefs.hostSet()) return;
        switchTab(i);
    }

    /** Swap the visible panel; the tab bar itself never leaves the screen. */
    private void switchTab(int i) {
        leavePanel();
        activeTab = i;
        content.removeAllViews();
        FrameLayout.LayoutParams match = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        if (i == 0) {
            content.addView(homeWrap, match);
        } else {
            View p = i == 1 ? HistoryPanel.build(this, prefs) : newSettingsPanel().build();
            content.addView(p, match);
        }
        updateNav();
    }

    private SettingsPanel newSettingsPanel() {
        settingsPanel = new SettingsPanel(this, prefs, this::onSettingsAction);
        return settingsPanel;
    }

    /** Stop whatever the leaving panel was doing (sensor listener, IP field save). */
    private void leavePanel() {
        if (activeTab == 2 && settingsPanel != null) settingsPanel.onPause();
    }

    /** Callback from the settings panel: either the theme changed or the user was cleared. */
    private void onSettingsAction() {
        if (builtAccent != Ui.ACCENT) handler.post(this::applyThemeInPlace);
        else handler.post(this::goHomeTab);
    }

    /** Re-paint every accent element in place after a theme switch; nothing is rebuilt, so
     * the settings page keeps its scroll position (the chooser sits at the very bottom). */
    private void applyThemeInPlace() {
        builtAccent = Ui.ACCENT;
        syncBtn.setBackground(Ui.accentButtonBackground(this));
        gateBtn.setBackground(Ui.accentButtonBackground(this));
        gateSetLink.setBackground(Ui.accentButtonBackground(this));
        bars.setAccentColor(Ui.ACCENT);
        refreshWeek();
        updateNav();
        if (activeTab == 2 && settingsPanel != null) settingsPanel.applyTheme();
    }

    /** "Reselect console user" cleared the account: back to home where the picker flow restarts. */
    private void goHomeTab() {
        switchTab(0);
        refreshAll();
    }

    // ------------------------------------------------------------ data refresh
    private void refreshAll() {
        today = DayStore.today(this, prefs);
        DayStore.applyKcal(today, prefs, true);
        DayStore.save(this, today);

        kcalNum.setText(String.format(Locale.CHINA, "%d", today.kcal));
        stepsNum.setText(String.format(Locale.CHINA, "%,d", today.steps));
        miiName.setText(prefs.selectedAccount().isEmpty() ? Str.r(R.string.main_no_user_selected) : profileLabel());

        int goal = prefs.goal();
        boolean valid = goal > 0 && goal != Prefs.GOAL_UNSET;
        goalLine.setText(valid
                ? String.format(Locale.CHINA, "%d", goal)
                : Str.r(R.string.main_goal_none));
        updateCharts();
        int gain = 0;
        for (int v : today.dz) if (v > 0) gain += v;
        altSub.setText(Str.r(R.string.main_today_climbed_m, gain));
        refreshWeek();
        updatePill();
        syncNote.setText(lastSyncText());
        updateGate();
    }

    /** Current hour (0..23): both curves stop at "now" and leave a dashed baseline after it. */
    private int nowHour() {
        return java.time.LocalTime.now().getHour();
    }

    private boolean profileReady() {
        return !prefs.selectedAccount().isEmpty()
                && prefs.personalSynced()
                && prefs.deviceUserId() != 0
                && prefs.deviceSamuId() != 0
                && MiiBank.hasData();
    }

    /** Until a user is selected and metabolism + 8 Mii blocks are here, the main screen shows the gate. */
    private void updateGate() {
        if (gateView == null) return;
        boolean ready = profileReady();
        gateView.setVisibility(ready ? View.GONE : View.VISIBLE);
        if (ready) return;

        /* Default text: used for every state once the IP is set */
        if (gateBtn != null) gateBtn.setText(Str.r(R.string.main_connect_and_fetch_profile));
        if (gateSetLink != null) gateSetLink.setVisibility(View.VISIBLE);

        if (!prefs.hostSet()) {
            /* One step instead of two: the title and the button use the same sentence, and
             * tapping it fills the IP, scans users and fetches metabolism/Mii in one go. */
            String merged = Str.r(R.string.main_set_console_ip_and_fetch_profile);
            gateTitle.setText(merged);
            gateSub.setText(Str.r(R.string.main_enter_your_wii_u_s_ip_once_ftpiiu_uses_por));
            if (gateBtn != null) gateBtn.setText(merged);
            if (gateSetLink != null) gateSetLink.setVisibility(View.GONE);
            return;
        }
        if (prefs.selectedAccount().isEmpty()) {
            gateTitle.setText(Str.r(R.string.main_select_a_console_user));
            gateSub.setText(Str.r(R.string.main_the_app_scans_users_on_the_sd_card_to_read)
                    + Str.r(R.string.main_make_sure_the_console_is_on_and_ftpiiu_is));
            return;
        }

        gateTitle.setText(Str.r(R.string.main_get_your_profile_from_the_console_first));
        int n = MiiBank.readyCount();
        if (!prefs.personalSynced() && n < 8) {
            gateSub.setText(Str.r(R.string.main_user_needs_metabolism_and_the_mii_bitmap_r, profileLabel())
                    + Str.r(R.string.main_make_sure_the_wii_u_is_on_and_ftpiiu_is_en));
        } else if (!prefs.personalSynced()) {
            gateSub.setText(Str.r(R.string.main_user_has_mii_8_but_is_missing_metabolism_p, profileLabel(), n)
                    + Str.r(R.string.main_go_back_to_the_game_and_complete_one_pedom));
        } else {
            gateSub.setText(Str.r(R.string.main_user_has_metabolism, profileLabel(), prefs.metabolism())
                    + Str.r(R.string.main_but_the_mii_bitmap_is_incomplete_8_blocks, n));
        }
    }

    private String profileLabel() {
        String n = prefs.selectedName();
        if (n == null || n.trim().isEmpty()) n = Str.r(R.string.main_user) + prefs.selectedAccount();
        /* Append a hint when unpaired, matching the picker, so the main screen shows the meter is gone. */
        if (!prefs.selectedPaired()) n += Str.r(R.string.main_not_paired);
        return n;
    }

    /**
     * Hourly kcal: split the day's total into two parts and spread each over the hours.
     *
     * <p>Before 1.7.2 the total was split purely by each hour's share of steps, and the step
     * buckets were written in UTC minutes (see {@link DayStore#minuteOfDay}), so all kcal piled
     * into one small hour -- a single vertical line on the curve. Now:
     * <ul>
     *   <li>the basal term {@code met x 2.4 x elapsedMin/1440} is spread evenly over elapsed hours (smooth floor);</li>
     *   <li>the walking term {@code met x 3.5e-4 x steps} follows each hour's share of steps (the peaks).</li>
     * </ul>
     * Their sum equals {@link DayStore#kcal}, so it never contradicts the number on top.
     */
    private float[] hourlyKcal() {
        float[] out = new float[24];
        int met = prefs.metabolism();
        if (met <= 0) return out;
        int elapsed = DayStore.elapsedMinToday();
        int elapsedHours = Math.max(1, Math.min(24, (elapsed + 59) / 60));
        double baseKcal = met * 2.4 * elapsed / 1440.0;
        double walkKcal = met * 3.5e-4 * today.steps;
        for (int h = 0; h < elapsedHours; h++) out[h] = (float) (baseKcal / elapsedHours);

        int total = 0;
        for (int v : today.stepsMin) total += v;
        if (total <= 0) return out;
        for (int h = 0; h < 24; h++) {
            int s = 0;
            for (int m = h * 60; m < (h + 1) * 60; m++) s += today.stepsMin[m];
            out[h] += (float) (walkKcal * s / total);
        }
        return out;
    }

    /**
     * Running altitude for every minute of the day (the game's altitude curve): the simulated
     * 3-4 m climbs and the descent after them, plus the height difference of logged hikes.
     * One value per minute, so a climb that goes up and back down inside an hour is still visible.
     */
    private float[] minuteAlt() {
        float[] out = new float[1440];
        int cum = 0;
        for (int m = 0; m < 1440; m++) {
            cum += today.dz[m];
            out[m] = cum;
        }
        return out;
    }

    /** Both small charts read the same minute data the export sends to the console. */
    private void updateCharts() {
        if (today == null || metChart == null) return;
        int end = DayStore.elapsedMinToday() - 1;
        metChart.setData(today, end);
        altChart.setData(minuteAlt(), end);
        /* Same scale as the chart: the stored value divided by 10, plus the 1.0 MET basal floor
         * the game (and MetsChartView) draw on top, so the subtitle matches the tallest bar. */
        int peak = 0;
        for (int m = 0; m <= end && m < 1440; m++) peak = Math.max(peak, MeterFile.minuteMets(today, m));
        metSub.setText(Str.r(R.string.main_today_peak_met, (peak + 10) / 10f));
    }

    private void bindChart(View chart) {
        if (today == null) return;
        int end = DayStore.elapsedMinToday() - 1;
        if (chart instanceof MetsChartView) ((MetsChartView) chart).setData(today, end);
        else if (chart instanceof AltitudeChartView) ((AltitudeChartView) chart).setData(minuteAlt(), end);
    }

    /**
     * Tapping a chart card opens the chart as wide as the screen (minus the margins), holding
     * a chart that is HOUR_WIDTH_DP per hour for the whole day. The chart is therefore about
     * 2,600 dp wide whatever the screen is, and scrolls left and right; it starts scrolled to
     * the right end, i.e. to the current time.
     */
    private static final int HOUR_WIDTH_DP = 110;

    /** sub is shown under the title; null = no subtitle. */
    private void showChartDialog(int titleRes, CharSequence sub, View chart) {
        int pad = Ui.dpi(this, 16);
        LinearLayout box = Ui.column(this);
        box.setPadding(pad, pad, pad, pad);
        box.setBackground(Ui.stroke(Color.WHITE, Color.rgb(228, 232, 226), 16, this));
        box.addView(Ui.text(this, Str.r(titleRes), 17, Ui.TEXT, true));
        if (sub != null) box.addView(Ui.text(this, sub.toString(), 12, Ui.SUB, false));
        int width = Math.min(getResources().getDisplayMetrics().widthPixels - Ui.dpi(this, 24),
                Ui.dpi(this, 640));
        box.setLayoutParams(new FrameLayout.LayoutParams(
                width, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        bindChart(chart);
        if (chart instanceof MetsChartView) ((MetsChartView) chart).setHourWidthDp(HOUR_WIDTH_DP);
        else if (chart instanceof AltitudeChartView) ((AltitudeChartView) chart).setHourWidthDp(HOUR_WIDTH_DP);

        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(true);
        scroll.addView(chart);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dpi(this, 260)));
        box.addView(scroll);

        FrameLayout wrap = new FrameLayout(this);
        wrap.addView(box);
        Dialog dlg = new Dialog(this);
        dlg.setContentView(wrap);
        Window win = dlg.getWindow();
        if (win != null) {
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        dlg.show();
        /* Start with the nearest whole hour at the right edge (15:29 -> 15:00, 15:31 -> 16:00),
         * so the current time is in view without scrolling; clamped to the chart's ends. */
        scroll.getViewTreeObserver().addOnGlobalLayoutListener(
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                scroll.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                int nowMin = DayStore.elapsedMinToday();
                int hour = Math.max(0, Math.min(24, (nowMin + 30) / 60));
                float x = chart instanceof MetsChartView
                        ? ((MetsChartView) chart).hourX(hour) : ((AltitudeChartView) chart).hourX(hour);
                int max = Math.max(0, chart.getWidth() - scroll.getWidth());
                int target = (int) (x + Ui.dpi(MainActivity.this, 8) - scroll.getWidth());
                scroll.scrollTo(Math.max(0, Math.min(max, target)), 0);
            }
        });
    }

    /**
     * The weeks are laid out like a calendar: the past lies to the left and the current week is
     * the right-most page. So at the current week the right arrow is grey and nothing lies to
     * the right; the left arrow goes back one week, and so does dragging the finger to the
     * right, which pulls the previous week in from the left. Dragging left returns towards the
     * current week and does nothing once there.
     */
    private void weekSwipe(int dir) {
        if (dir > 0) {
            if (weekPage < WEEK_PAGES - 1) { weekPage++; refreshWeek(1); }
            else bars.bounce(1);
        } else if (dir < 0) {
            if (weekPage > 0) { weekPage--; refreshWeek(-1); }
            else bars.bounce(-1);
        }
    }

    /** Sunday that ends the visible week (weekPage weeks back). Weeks run Monday..Sunday like
     * a calendar; the current week ends this Sunday, and days after today stay empty. */
    private LocalDate weekEnd() {
        return LocalDate.now()
                .with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SUNDAY))
                .minusDays(7L * weekPage);
    }

    private void refreshWeek() { refreshWeek(0); }

    /** motion: 0 = swap at once (data refresh / theme); +1 or -1 = slide the bars in that direction. */
    private void refreshWeek(int motion) {
        /* Today's bar is highlighted: it sits at the weekday slot (Mon = 0 ... Sun = 6). */
        int accentIdx = weekPage == 0
                ? LocalDate.now().getDayOfWeek().getValue() - 1 : -1;
        if (motion == 0) bars.setData(weekKcal(), weekLabels(), accentIdx);
        else bars.setDataAnimated(weekKcal(), weekLabels(), accentIdx, motion);
        /* The title never changes; paging back adds "x week(s) ago" after the date range,
         * in the same grey as the date range. */
        weekTitle.setText(Str.r(R.string.main_weekly_cal));
        String range = weekRangeText();
        if (weekPage > 0) range += "   " + getResources().getQuantityString(R.plurals.main_week_ago, weekPage, weekPage);
        weekRange.setText(range);
        weekPrev.setTextColor(weekPage < WEEK_PAGES - 1 ? Ui.ACCENT : Ui.MUTED);
        weekNext.setTextColor(weekPage > 0 ? Ui.ACCENT : Ui.MUTED);
        weekPrev.setAlpha(weekPage < WEEK_PAGES - 1 ? 1f : 0.35f);
        weekNext.setAlpha(weekPage > 0 ? 1f : 0.35f);
    }

    private int[] weekKcal() {
        int[] out = new int[7];
        LocalDate end = weekEnd();
        for (int i = 6; i >= 0; i--) {
            LocalDate d = end.minusDays(6 - i);
            if (d.isAfter(LocalDate.now())) { out[i] = 0; continue; }
            DayData day = DayStore.load(this, d.toString());
            out[i] = day == null ? 0 : day.kcal;
        }
        return out;
    }

    private String[] weekLabels() {
        String[] out = new String[7];
        idLabel(out);
        return out;
    }

    private void idLabel(String[] out) {
        String[] cn = {Str.r(R.string.bar_mon), Str.r(R.string.bar_tue), Str.r(R.string.bar_wed), Str.r(R.string.bar_thu), Str.r(R.string.bar_fri), Str.r(R.string.bar_sat), Str.r(R.string.bar_sun)};
        LocalDate d = weekEnd().minusDays(6);
        for (int i = 0; i < 7; i++, d = d.plusDays(1)) {
            out[i] = cn[d.getDayOfWeek().getValue() - 1];
        }
    }

    private String weekRangeText() {
        LocalDate end = weekEnd(), start = end.minusDays(6);
        return Str.r(R.string.main_02d_02d_02d_02d, start.getMonthValue(), start.getDayOfMonth(), end.getMonthValue(), end.getDayOfMonth());
    }

    /** Tap bar i of the week chart (0 = 6 days ago ... 6 = today) -> show that day's totals. */
    private void showDayDialog(int i) {
        LocalDate date = weekEnd().minusDays(6 - i);
        boolean isToday = date.equals(LocalDate.now());
        DayData day = isToday ? today : DayStore.load(this, date.toString());
        String[] cn = {Str.r(R.string.bar_mon), Str.r(R.string.bar_tue), Str.r(R.string.bar_wed), Str.r(R.string.bar_thu), Str.r(R.string.bar_fri), Str.r(R.string.bar_sat), Str.r(R.string.bar_sun)};
        String title = date + Str.r(R.string.main_text) + cn[date.getDayOfWeek().getValue() - 1] + Str.r(R.string.hike_text);
        if (day == null) {
            new AlertDialog.Builder(this).setTitle(title)
                    .setMessage(Str.r(R.string.main_no_data)).setPositiveButton(Str.r(R.string.hike_got_it), null).show();
            return;
        }
        int kcal = isToday
                ? DayStore.kcal(day.steps, prefs.metabolism(), DayStore.elapsedMinToday())
                : day.kcal;
        int gain = 0;
        for (int v : day.dz) if (v > 0) gain += v;
        String msg = Str.r(R.string.main_steps_ncalories_cal_nclimbed_m, day.steps, kcal, gain);
        new AlertDialog.Builder(this).setTitle(title)
                .setMessage(msg).setPositiveButton(Str.r(R.string.hike_got_it), null).show();
    }

    private String lastSyncText() {
        String s = "App " + Prefs.APP_VERSION;
        long t = prefs.lastSync();
        if (t <= 0) return s;
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.CHINA);
        return s + Str.r(R.string.main_last_sync) + f.format(new java.util.Date(t));
    }

    private void updatePill() {
        if (!prefs.hostSet()) {                     // red: no IP yet
            connState = CONN_NO_IP;
            pill.setText(Str.r(R.string.main_no_console_ip));
            pill.setTextColor(Color.rgb(160, 48, 36));
            pill.setBackground(Ui.rounded(Color.rgb(250, 233, 229), 16, this));
            return;
        }
        if (connState == CONN_ONLINE) {             // green: connected
            pill.setText(Str.r(R.string.main_connected));
            pill.setTextColor(Color.rgb(58, 96, 30));
            pill.setBackground(Ui.rounded(Color.rgb(232, 242, 220), 16, this));
            return;
        }
        connState = CONN_OFFLINE;                   // yellow: not connected
        pill.setText(Str.r(R.string.main_not_connected));
        pill.setTextColor(Color.rgb(138, 106, 18));
        pill.setBackground(Ui.rounded(Color.rgb(253, 243, 216), 16, this));
    }

    private void connOnline() { connState = CONN_ONLINE; updatePill(); }
    private void connOffline() { connState = CONN_OFFLINE; updatePill(); }

    // ------------------------------------------------------------ first IP / connection test
    private void askHost() {
        EditText e = new EditText(this);
        e.setHint(Str.r(R.string.main_e_g_192_168_66_4));
        e.setText(prefs.host());
        e.setInputType(InputType.TYPE_CLASS_TEXT);
        e.setSingleLine(true);
        int pad = Ui.dpi(this, 18);
        LinearLayout box = Ui.column(this);
        box.setPadding(pad, Ui.dpi(this, 6), pad, 0);
        box.addView(e, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle(Str.r(R.string.main_set_console_ip_and_fetch_profile))
                .setMessage(Str.r(R.string.main_enter_your_wii_u_s_ip_ftpiiu_uses_port_21))
                .setView(box)
                .setPositiveButton(Str.r(R.string.main_save_and_fetch), (x, w) -> {
                    String s = e.getText().toString().trim();
                    if (s.isEmpty()) return;
                    prefs.setHost(s);
                    if (prefs.selectedAccount().isEmpty()) discoverProfiles();
                    else if (!profileReady()) pullProfile();
                    else testConnection();
                })
                .setNegativeButton(Str.r(R.string.main_later), null)
                .create();
        d.show();
    }

    // ------------------------------------------------------------ user picker
    private void discoverProfiles() {
        if (!prefs.hostSet()) {
            askHost();
            return;
        }
        if (scanningProfiles) return;
        scanningProfiles = true;
        pill.setText(Str.r(R.string.main_scanning_users));
        pill.setTextColor(Ui.SUB);
        SyncManager.listProfiles(this, prefs, (profiles, error) -> {
            scanningProfiles = false;
            if (error != null) {
                connOffline();
                Toast.makeText(this, error, Toast.LENGTH_LONG).show();
                updateGate();
                return;
            }
            if (profiles.isEmpty()) {
                prefs.clearSelectedAccount();
                MiiBank.reload(this, "");
                connOnline();                    // FTP works, the console just has no profile yet
                Toast.makeText(this,
                        Str.r(R.string.main_no_user_profiles_on_the_console_yet_comple),
                        Toast.LENGTH_LONG).show();
                updateGate();
                return;
            }
            if (profiles.size() == 1) {
                chooseProfile(profiles.get(0));
                return;
            }
            showUserPicker(profiles);
        });
    }

    /**
     * User picker: one row per user, separated by thin dividers, account id only; if a local
     * Mii bitmap exists draw the avatar, otherwise a "?" placeholder. Save ID and Mii block
     * counts are not shown -- meaningless to end users.
     */
    private void showUserPicker(final List<Profile> profiles) {
        LinearLayout col = Ui.column(this);
        int pad = Ui.dpi(this, 20);
        col.setPadding(pad, Ui.dpi(this, 4), pad, 0);

        final AlertDialog[] holder = new AlertDialog[1];
        for (int i = 0; i < profiles.size(); i++) {
            final Profile pf = profiles.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, Ui.dpi(this, 12), 0, Ui.dpi(this, 12));

            /* No avatar when unpaired: the local cache may still hold the previous meter's Mii */
            boolean[][] px = pf.paired ? MiiBank.pixelsFor(this, pf.accountId) : null;
            int av = Ui.dpi(this, 46);
            if (px != null) {
                MiiView mv = new MiiView(this);
                mv.setPixels(px);
                row.addView(mv, new LinearLayout.LayoutParams(av, av));
            } else {
                TextView q = Ui.text(this, "?", 22, Ui.MUTED, true);
                q.setGravity(Gravity.CENTER);
                q.setBackground(Ui.rounded(Color.rgb(240, 242, 237), 8, this));
                row.addView(q, new LinearLayout.LayoutParams(av, av));
            }

            LinearLayout texts = Ui.column(this);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = Ui.dpi(this, 14);
            texts.setLayoutParams(tlp);
            texts.addView(Ui.text(this, pf.label(), 16, Ui.TEXT, true));
            TextView acc = Ui.text(this, pf.detail(), 12, Ui.SUB, false);
            acc.setPadding(0, Ui.dpi(this, 2), 0, 0);
            texts.addView(acc);
            if (pf.current) {
                TextView cur = Ui.text(this, Str.r(R.string.main_current_console_user), 11, Ui.ACCENT, false);
                cur.setPadding(0, Ui.dpi(this, 2), 0, 0);
                texts.addView(cur);
            }
            row.addView(texts, Ui.lpW(1f, ViewGroup.LayoutParams.WRAP_CONTENT));

            row.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                chooseProfile(pf);
            });
            col.addView(row);

            if (i < profiles.size() - 1) {
                View line = new View(this);
                line.setBackgroundColor(Color.rgb(233, 236, 230));
                col.addView(line, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dpi(this, 1))));
            }
        }

        ScrollView sv = new ScrollView(this);
        sv.addView(col);
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle(Str.r(R.string.main_select_wii_u_user))
                .setView(sv)
                .setNegativeButton(Str.r(R.string.main_later), null)
                .create();
        holder[0] = d;
        d.show();
    }

    private void chooseProfile(Profile pf) {
        prefs.setSelectedAccount(pf.accountId);
        prefs.setSelectedPaired(pf.paired);
        prefs.setSelectedProfile(pf.saveDataId, pf.samuId, pf.name);
        MiiBank.reload(this, pf.accountId);
        connState = CONN_ONLINE;                 // user scan succeeded = the console is reachable
        pullProfile();
    }

    private void testConnection() {
        if (!prefs.hostSet()) {
            askHost();
            return;
        }
        pill.setText(Str.r(R.string.main_checking));
        pill.setTextColor(Ui.SUB);
        SyncManager.test(this, prefs, new SyncManager.L() {
            @Override public void onProgress(String msg) { pill.setText(msg); }
            @Override public void onDone(boolean ok, String msg) {
                connState = ok ? CONN_ONLINE : CONN_OFFLINE;
                MiiBank.reload(MainActivity.this, prefs.selectedAccount());
                refreshAll();
                if (ok) showResult(true, msg);
                else Toast.makeText(MainActivity.this,
                        Str.r(R.string.main_connection_failed_check_ftp), Toast.LENGTH_LONG).show();
            }
        });
    }

    // ------------------------------------------------------------ first profile fetch
    private void pullProfile() {
        if (!prefs.hostSet()) {
            askHost();
            return;
        }
        if (prefs.selectedAccount().isEmpty()) {
            discoverProfiles();
            return;
        }
        pill.setText(Str.r(R.string.main_fetching_profile));
        pill.setTextColor(Ui.SUB);
        SyncManager.pullProfile(this, prefs, new SyncManager.L() {
            @Override public void onProgress(String msg) { pill.setText(msg); }
            @Override public void onDone(boolean ok, String msg) {
                /* Business errors (not paired yet / physical meter / incomplete data) mean the
                 * FTP connection itself worked: stay ONLINE and show the real reason instead of
                 * the generic "check FTP" toast. */
                boolean business = msg != null && (msg.startsWith(Str.ERR_MISSING_PROFILE)
                        || msg.startsWith(Str.ERR_MII_INCOMPLETE)
                        || msg.startsWith(Str.ERR_BOUND_PREFIX));
                connState = (ok || business) ? CONN_ONLINE : CONN_OFFLINE;
                MiiBank.reload(MainActivity.this, prefs.selectedAccount());
                refreshAll();
                updateGate();
                if (ok) showResult(true, msg);
                else Toast.makeText(MainActivity.this,
                        business ? msg.replaceFirst("^(缺少资料|Missing personal\\.bin)", "")
                                 : Str.r(R.string.main_connection_failed_check_ftp),
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    // ------------------------------------------------------------ sync
    /** Sync is a no-op until a user is selected and the profile is complete; never upload a stale cache. */
    private void confirmSync() {
        if (prefs.selectedAccount().isEmpty() || !profileReady()) {
            Toast.makeText(this, Str.r(R.string.main_select_a_console_user_and_fetch_the_profil), Toast.LENGTH_LONG).show();
            updateGate();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(Str.r(R.string.main_sync_to_console))
                .setMessage(Str.r(R.string.main_this_will_upload_steps_calories_altitude_f, profileLabel()))
                .setPositiveButton(Str.r(R.string.main_sync), (d, w) -> proceedSync())
                .setNegativeButton(Str.r(R.string.hike_cancel), null)
                .show();
    }

    private void proceedSync() {
        if (prefs.stepSource() == Prefs.SRC_HC) {
            pill.setText(Str.r(R.string.main_reading_health_data));
            HealthConnectSource.refresh(this, prefs, err -> {
                if (err != null) {
                    updatePill();
                    if ("perm".equals(err)) requestHcPerm();
                    else Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                    return;
                }
                uploadNow();
            });
        } else {
            uploadNow();
        }
    }

    private void uploadNow() {
        pill.setText(Str.r(R.string.main_syncing));
        SyncManager.upload(this, prefs, new SyncManager.L() {
            @Override
            public void onProgress(String msg) {
                pill.setText(msg);
            }

            @Override
            public void onDone(boolean ok, String msg) {
                connState = ok ? CONN_ONLINE : CONN_OFFLINE;
                MiiBank.reload(MainActivity.this, prefs.selectedAccount());   // 8 banks may have just arrived
                updatePill();
                refreshAll();
                if (ok) {
                    playSuccess();
                    showResult(true, msg);
                } else {
                    /* Cannot reach the console: pill turns yellow plus a short hint; the detail
                     * stays under the card so a toast cannot truncate it. Bind conflicts still use a dialog. */
                    syncNote.setText(Str.r(R.string.main_upload_failed) + msg);
                    if (msg != null && msg.contains(Str.ERR_BOUND_PREFIX)) showResult(false, msg);
                    else Toast.makeText(MainActivity.this,
                            Str.r(R.string.main_connection_failed_check_ftp), Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    /** Upload finished OK: play the bundled success chime (res/raw/success_inverted.wav). */
    private void playSuccess() {
        try {
            MediaPlayer mp = MediaPlayer.create(this, R.raw.success_inverted);
            if (mp == null) return;
            mp.setOnCompletionListener(MediaPlayer::release);
            mp.start();
        } catch (Exception ignored) {
            /* sound is cosmetic: never let it fail the sync result */
        }
    }

    /** Short hints go to a toast; long text such as a bind conflict uses a dialog so nothing is truncated. */
    private void showResult(boolean ok, String msg) {
        if (!ok && msg != null && msg.contains(Str.ERR_BOUND_PREFIX)) {
            new AlertDialog.Builder(this)
                    .setTitle(Str.r(R.string.main_cannot_sync))
                    .setMessage(msg + Str.r(R.string.main_n_nbinding_is_tied_to_a_phone_id_generated))
                    .setPositiveButton(Str.r(R.string.main_rebind_to_this_phone), (d, w) -> confirmRebind())
                    .setNegativeButton(Str.r(R.string.hike_cancel), null)
                    .show();
            return;
        }
        Toast.makeText(this, msg, ok ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
    }

    private void confirmRebind() {
        new AlertDialog.Builder(this)
                .setTitle(Str.r(R.string.main_rebind_to_this_phone))
                .setMessage(Str.r(R.string.main_this_rebinds_user_to_this_phone, profileLabel(), prefs.phoneName())
                        + Str.r(R.string.main_the_previously_bound_phone_will_no_longer))
                .setPositiveButton(Str.r(R.string.main_rebind_and_sync), (d, w) -> {
                    SyncManager.rebind(this, prefs, new SyncManager.L() {
                        @Override public void onProgress(String m) { pill.setText(m); }
                        @Override public void onDone(boolean ok2, String m2) {
                            updatePill();
                            Toast.makeText(MainActivity.this, m2, Toast.LENGTH_LONG).show();
                            if (ok2) proceedSync();
                        }
                    });
                })
                .setNegativeButton(Str.r(R.string.hike_cancel), null)
                .show();
    }

    // ------------------------------------------------------------ Health Connect
    private void hcRefresh(boolean fromResume) {
        HealthConnectSource.refresh(this, prefs, err -> {
            if (err == null) {
                /* The tier flow needs the sleep/calorie/exercise reads too; ask once per run
                 * when they are still missing (denial just degrades to Tier 1). */
                if (!hcPermAsked && HealthConnectSource.missingExtraPermissions(this)) requestHcPerm();
                refreshAll();
                return;
            }
            if ("perm".equals(err)) {
                if (!hcPermAsked) requestHcPerm();
            } else if (fromResume) {
                Toast.makeText(this, err, Toast.LENGTH_LONG).show();
            }
        });
    }

    private void requestHcPerm() {
        hcPermAsked = true;
        if (!HealthConnectSource.available(this)) {
            Toast.makeText(this, Str.r(R.string.main_health_connect_is_not_available_on_this_ph),
                    Toast.LENGTH_LONG).show();
            return;
        }
        String err = HealthConnectSource.requestPermission(this, 300);
        if (err != null) {
            new AlertDialog.Builder(this)
                    .setTitle(Str.r(R.string.main_health_connect_authorization_failed))
                    .setMessage(err + Str.r(R.string.main_n_nyou_can_tap_open_health_connect_in_sett))
                    .setPositiveButton(Str.r(R.string.hike_got_it), null)
                    .show();
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        /* The settings panel's HC permission request (301) is answered here first */
        if (settingsPanel != null && settingsPanel.handleActivityResult(code, result, data)) return;
        if (code != 300) return;
        if (HealthConnectSource.parsePermissionResult(result, data)
                .contains(HealthConnectSource.READ_STEPS)) {
            hcRefresh(false);
        } else {
            Toast.makeText(this, Str.r(R.string.main_step_reading_from_health_connect_was_not_a),
                    Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------ Mii animation
    private void startAnim() {
        if (!animRunning) {
            animRunning = true;
            handler.post(miiTick);
        }
    }

    private void stopAnim() {
        animRunning = false;
        handler.removeCallbacks(miiTick);
    }

    private void stepMii() {
        if (today == null) refreshAll();
        if (!MiiBank.hasData()) {          // the console has not sent an avatar yet: keep the placeholder
            mii.setPixels(null);
            return;
        }
        if (miiGroup == 0) pickGroup();
        mii.setPixels(MiiBank.frame(miiGroup, miiFrame));
        if (miiFrame == 0) {
            miiFrame = 1;
        } else {
            miiFrame = 0;
            miiCycles++;
            if (miiCycles >= 9) {
                miiCycles = 0;
                pickGroup();
            }
        }
    }

    /** Goal met -> only group 2; otherwise (including no goal) rotate groups 1/3/4. */
    private void pickGroup() {
        int goal = prefs.goal();
        boolean achieved = goal > 0 && goal != Prefs.GOAL_UNSET && today != null && today.kcal >= goal;
        List<Integer> cand = new ArrayList<>();
        if (achieved) {
            cand.add(2);
        } else {
            cand.add(1);
            cand.add(3);
            cand.add(4);
        }
        if (cand.size() == 1) {
            miiGroup = cand.get(0);
        } else {
            int g;
            do {
                g = cand.get((int) (Math.random() * cand.size()));
            } while (g == miiGroup);
            miiGroup = g;
        }
        miiFrame = 0;
        miiCycles = 0;
    }
}
