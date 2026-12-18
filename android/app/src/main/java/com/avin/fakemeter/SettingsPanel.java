package com.avin.fakemeter;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.CheckBox;

/**
 * The settings page as an embedded panel: MainActivity hosts it under the bottom tab bar,
 * so the tabs never disappear. All action buttons use {@link Ui#accentButton} — the same
 * rounded, theme-coloured look as the home "Sync" button. The theme chooser sits at the
 * bottom, to the right of the launcher-icon chooser.
 */
public class SettingsPanel {

    /** The activity that hosts this panel; provides Context + onActivityResult routing. */
    private final Activity act;
    private final Prefs prefs;
    private final Runnable onUserCleared;

    private EditText host;
    private TextView result;
    private TextView hcStatus;
    private TextView sensorStepsText, hcStepsText;
    private RadioButton rbSensor, rbHc;
    /** Data-tier card (HC mode only): status line, Tier 2 toggle, kcal preview, origin choice. */
    private TextView tierStatus, tierPreview, tierWarn;
    private CheckBox tier2Toggle;
    private RadioGroup originGroup;
    /** The Tier 2 checkbox is being set programmatically; its listener must stay silent. */
    private boolean tierToggling;
    /** A source-switch question is on screen; radio callbacks are ignored meanwhile. */
    private boolean asking;
    /** The radio buttons are being put back programmatically; its callback must stay silent. */
    private boolean reverting;
    private StepCounter.Listener sensor;
    /** The accent action buttons on this page; recoloured in place when the theme changes. */
    private final java.util.List<android.widget.Button> accentButtons = new java.util.ArrayList<>();

    /** accentButton + keep the reference for theme switches, so the page never needs a rebuild. */
    private android.widget.Button accentBtn(String label) {
        android.widget.Button b = Ui.accentButton(act, label);
        accentButtons.add(b);
        return b;
    }

    public SettingsPanel(Activity act, Prefs prefs, Runnable onUserCleared) {
        this.act = act;
        this.prefs = prefs;
        this.onUserCleared = onUserCleared;
    }

    /** Build the whole page. Called every time the tab becomes active, so the state is fresh. */
    public View build() {
        ScrollView sv = new ScrollView(act);
        sv.setBackgroundColor(Ui.BG);
        sv.setFillViewport(true);
        LinearLayout col = Ui.column(act);
        int p16 = Ui.dpi(act, 16);
        /* 70 = bottom tab bar (60) + 4: the list ends right above the tab bar */
        col.setPadding(p16, p16, p16, Ui.dpi(act, 70));

        col.addView(Ui.text(act, Str.r(R.string.main_settings), 22, Ui.TEXT, true));
        col.addView(Ui.text(act, Str.r(R.string.set_fake_meter_com_avin_fitmeter, Prefs.APP_VERSION), 11, Ui.SUB, false));
        col.addView(Ui.text(act, Str.r(R.string.set_upload_path) + prefs.remotePath(), 11, Ui.SUB, false));
        col.addView(Ui.spacer(act, 12));

        host = field(col, Str.r(R.string.set_wii_u_console_ip_address), prefs.host(), InputType.TYPE_CLASS_TEXT);
        host.setHint(Str.r(R.string.main_e_g_192_168_66_4));

        android.widget.Button test = accentBtn(Str.r(R.string.set_save_and_test_connection));
        test.setOnClickListener(v -> {
            prefs.setHost(host.getText().toString().trim());
            if (!prefs.hostSet()) {
                result.setText(Str.r(R.string.set_enter_the_ip_first));
                result.setTextColor(Color.rgb(170, 60, 40));
                return;
            }
            result.setText(Str.r(R.string.set_testing));
            result.setTextColor(Ui.SUB);
            SyncManager.test(act, prefs, new SyncManager.L() {
                @Override public void onProgress(String msg) { result.setText(msg); }
                @Override public void onDone(boolean ok, String msg) {
                    MiiBank.reload(act, prefs.selectedAccount());
                    result.setText((ok ? "✔ " : "✘ ") + msg);
                    result.setTextColor(ok ? Color.rgb(58, 96, 30) : Color.rgb(170, 60, 40));
                }
            });
        });
        col.addView(test);

        android.widget.Button switchUser = accentBtn(Str.r(R.string.set_choose_console_user_again));
        switchUser.setOnClickListener(v -> {
            prefs.clearSelectedAccount();
            MiiBank.reload(act, "");
            Toast.makeText(act, Str.r(R.string.set_current_user_cleared_go_back_to_home_to_sc), Toast.LENGTH_SHORT).show();
            if (onUserCleared != null) onUserCleared.run();
        });
        col.addView(switchUser);

        col.addView(Ui.spacer(act, 12));
        col.addView(Ui.text(act, Str.r(R.string.set_step_source), 12, Ui.SUB, false));
        RadioGroup srcGroup = new RadioGroup(act);
        srcGroup.setOrientation(LinearLayout.VERTICAL);
        /* A RadioButton must be a direct child of RadioGroup for grouping to work; explanation text sits at the same level */
        rbSensor = sourceOption(srcGroup, Str.r(R.string.set_step_sensor), Str.r(R.string.set_no_activity_type_records_but_guaranteed_to));
        rbHc = sourceOption(srcGroup, Str.r(R.string.set_health_data_sharing_health_connect), Str.r(R.string.set_includes_activity_types_but_requires_anoth));
        srcGroup.setOnCheckedChangeListener((g, id) -> {
            /* While the question is on screen, or while the radio button is being put back, the
             * group must not react: every extra callback would otherwise open another dialog. */
            if (asking || reverting) return;
            int target = id == rbHc.getId() ? Prefs.SRC_HC : Prefs.SRC_SENSOR;
            if (target == prefs.stepSource()) return;
            asking = true;
            /* Changing the source in the middle of a day mixes two step tables; ask first, and
             * put the radio button back when the user cancels. */
            AlertDialog dlg = new AlertDialog.Builder(act)
                    .setTitle(Str.r(R.string.set_switch_source_title))
                    .setMessage(Str.r(R.string.set_switch_source_warn))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(Str.r(R.string.set_switch_source_ok), (d, w) -> applySource(target, g))
                    .create();
            /* Cancel button, Back and a tap outside all end here: one place, run once. */
            dlg.setOnDismissListener(d -> {
                asking = false;
                if (prefs.stepSource() != target) revertSource(g);
            });
            dlg.show();
        });
        srcGroup.check(prefs.stepSource() == Prefs.SRC_HC ? rbHc.getId() : rbSensor.getId());
        col.addView(srcGroup);

        sensorStepsText = Ui.text(act, "", 12, Ui.TEXT, false);
        col.addView(sensorStepsText);
        hcStepsText = Ui.text(act, "", 12, Ui.TEXT, false);
        col.addView(hcStepsText);

        hcStatus = Ui.text(act, "", 10, Ui.MUTED, false);
        col.addView(hcStatus);
        android.widget.Button openHc = accentBtn(Str.r(R.string.set_open_health_connect_manual_access));
        openHc.setOnClickListener(v -> {
            String err = HealthConnectSource.openHcSettings(act);
            if (err != null) hcErrorDialog(err);
            else Toast.makeText(act, Str.r(R.string.set_in_health_connect_allow_step_reading_under),
                    Toast.LENGTH_LONG).show();
        });
        col.addView(openHc);
        refreshHcStatus();

        /* Data-tier card, top to bottom in decision order:
         *   1. status   -- which tier is in effect and from which writing app
         *   2. source   -- the origin switch (what everything below is computed from)
         *   3. Tier 2   -- the optional switch + its kcal preview
         *   4. Tier 3   -- a passive note (exercise windows apply automatically) */
        if (prefs.stepSource() == Prefs.SRC_HC) {
            col.addView(Ui.spacer(act, 12));
            col.addView(Ui.text(act, Str.r(R.string.set_data_tiers), 12, Ui.SUB, false));

            /* 1. Status + stale warning. */
            tierStatus = Ui.text(act, "", 12, Ui.TEXT, false);
            col.addView(tierStatus);
            tierWarn = Ui.text(act, "", 11, Color.rgb(176, 128, 20), false);
            col.addView(tierWarn);

            /* 2. Origin switch: only shown when more than one writing app exists. The richest
             * source is preselected automatically; the user can override it. */
            String[] origins = prefs.hcOrigins().isEmpty()
                    ? new String[0] : prefs.hcOrigins().split(",");
            if (origins.length > 1) {
                col.addView(Ui.text(act, Str.r(R.string.set_step_sources_found_in_health_c), 12, Ui.SUB, false));
                originGroup = new RadioGroup(act);
                originGroup.setOrientation(LinearLayout.VERTICAL);
                RadioButton auto = originOption(originGroup, Str.r(R.string.set_origin_auto_richest_source));
                String override = prefs.hcOriginOverride();
                if (override.isEmpty()) originGroup.check(auto.getId());
                for (String o : origins) {
                    RadioButton rb = originOption(originGroup, friendlyOrigin(o));
                    if (o.equals(override)) originGroup.check(rb.getId());
                }
                originGroup.setOnCheckedChangeListener((g, id) -> {
                    int idx = 0;
                    for (int i = 0; i < g.getChildCount(); i++) {
                        if (g.getChildAt(i).getId() == id) idx = i;
                    }
                    String pick = idx == 0 ? "" : origins[idx - 1];
                    if (pick.equals(prefs.hcOriginOverride())) return;
                    prefs.setHcOriginOverride(pick);
                    HealthConnectSource.refresh(act, prefs, err -> {
                        refreshTierStatus();
                        refreshTierPreview();
                    });
                    refreshTierStatus();
                });
                col.addView(originGroup);
            }

            /* 3. Tier 2 switch + kcal preview. */
            tier2Toggle = new CheckBox(act);
            tier2Toggle.setText(Str.r(R.string.set_tier2_use_real_sleep_and_workout));
            tier2Toggle.setTextSize(14);
            tier2Toggle.setTextColor(Ui.TEXT);
            tier2Toggle.setChecked(prefs.hcTier2Enabled());
            tier2Toggle.setEnabled(prefs.hcTier2Avail() || prefs.hcTier2Enabled());
            tier2Toggle.setOnCheckedChangeListener((b, on) -> {
                if (tierToggling) return;
                prefs.setHcTier2Enabled(on);
                /* Calories and the curve are recomputed at the next sync; run one right away. */
                Toast.makeText(act, Str.r(R.string.set_tier2_takes_effect_at_next_sync), Toast.LENGTH_SHORT).show();
                HealthConnectSource.refresh(act, prefs, err -> {
                    refreshTierStatus();
                    refreshTierPreview();
                });
                refreshTierStatus();
            });
            col.addView(tier2Toggle);
            tierPreview = Ui.text(act, "", 11, Ui.SUB, false);
            col.addView(tierPreview);

            /* 4. Tier 3 note. */
            if (prefs.hcHasExercise()) {
                col.addView(Ui.text(act, Str.r(R.string.set_tier3_exercise_sessions_are_used_auto), 10, Ui.MUTED, false));
            }
        }

        result = Ui.text(act, "", 12, Ui.SUB, false);
        result.setPadding(0, Ui.dpi(act, 8), 0, Ui.dpi(act, 8));
        col.addView(result);

        android.widget.Button hike = accentBtn(Str.r(R.string.hike_hike_log));
        hike.setOnClickListener(v -> act.startActivity(new Intent(act, HikeActivity.class)));
        col.addView(hike);

        /* Read-only Health Connect inspection: which record types exist and who wrote them.
         * Answers "without a band, does the phone provide walking/running breakdowns at all". */
        android.widget.Button diag = accentBtn(Str.r(R.string.diag_health_data_categories));
        diag.setOnClickListener(v -> act.startActivity(new Intent(act, HealthDiagActivity.class)));
        col.addView(diag);

        /* Bottom row: launcher icon choice on the left, theme on the right — the two least-used
         * settings, side by side below everything else. */
        LinearLayout bottom = Ui.row(act);
        bottom.addView(buildIconChooser(), Ui.lpW(1f, ViewGroup.LayoutParams.WRAP_CONTENT));
        bottom.addView(buildThemeChooser(), Ui.lpW(1f, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(bottom);

        sv.addView(col);
        onResume();
        return sv;
    }

    /**
     * Launcher icon: follow the system language (checked when the app starts), or force the
     * Chinese or the English one. The choice takes effect at once via IconSwitcher, although
     * some launchers refresh their icons only after a moment or a reboot.
     */
    private LinearLayout buildIconChooser() {
        LinearLayout box = Ui.column(act);
        box.addView(Ui.text(act, Str.r(R.string.set_app_icon), 12, Ui.SUB, false));
        RadioGroup group = new RadioGroup(act);
        group.setOrientation(LinearLayout.VERTICAL);
        String[] labels = {Str.r(R.string.set_icon_auto), Str.r(R.string.set_icon_zh), Str.r(R.string.set_icon_en)};
        int mode = prefs.iconMode();
        for (int i = 0; i < labels.length; i++) {
            RadioButton rb = new RadioButton(act);
            rb.setId(View.generateViewId());
            rb.setText(labels[i]);
            rb.setTextSize(14);
            rb.setTextColor(Ui.TEXT);
            group.addView(rb);
            if (i == mode) group.check(rb.getId());
        }
        group.setOnCheckedChangeListener((g, id) -> {
            int mode2 = 0;
            for (int i = 0; i < 3; i++) if (group.getChildAt(i).getId() == id) mode2 = i;
            prefs.setIconMode(mode2);
            IconSwitcher.apply(act);
        });
        box.addView(group);
        return box;
    }

    /** Theme: green (default), graphite black, red — right of the icon chooser. */
    private LinearLayout buildThemeChooser() {
        LinearLayout box = Ui.column(act);
        box.addView(Ui.text(act, Str.r(R.string.set_theme), 12, Ui.SUB, false));
        RadioGroup group = new RadioGroup(act);
        group.setOrientation(LinearLayout.VERTICAL);
        String[] labels = {Str.r(R.string.set_theme_green), Str.r(R.string.set_theme_black), Str.r(R.string.set_theme_red)};
        int mode = prefs.theme();
        for (int i = 0; i < labels.length; i++) {
            RadioButton rb = new RadioButton(act);
            rb.setId(View.generateViewId());
            rb.setText(labels[i]);
            rb.setTextSize(14);
            rb.setTextColor(Ui.TEXT);
            group.addView(rb);
            if (i == mode) group.check(rb.getId());
        }
        group.setOnCheckedChangeListener((g, id) -> {
            int mode2 = 0;
            for (int i = 0; i < 3; i++) if (group.getChildAt(i).getId() == id) mode2 = i;
            if (mode2 == prefs.theme()) return;
            prefs.setTheme(mode2);
            Ui.applyTheme(act);
            if (onUserCleared != null) onUserCleared.run();   // MainActivity rebuilds the UI in place
        });
        box.addView(group);
        return box;
    }

    /** Put the radio buttons back on the source that is really in use, without triggering a question. */
    private void revertSource(RadioGroup g) {
        reverting = true;
        try {
            g.check(prefs.stepSource() == Prefs.SRC_HC ? rbHc.getId() : rbSensor.getId());
        } finally {
            reverting = false;
        }
    }

    /** The user confirmed the switch. The step data itself is merged by HealthConnectSource.apply. */
    private void applySource(int target, RadioGroup g) {
        if (target == Prefs.SRC_HC) {
            try {
                if (!HealthConnectSource.available(act)) {
                    Toast.makeText(act, Str.r(R.string.set_health_connect_is_not_available_on_this_ph),
                            Toast.LENGTH_LONG).show();
                    g.check(rbSensor.getId());
                    return;
                }
                prefs.setStepSource(Prefs.SRC_HC);
                String err = HealthConnectSource.requestPermission(act, 301);
                if (err != null) hcErrorDialog(err);
            } catch (Throwable t) {
                prefs.setStepSource(Prefs.SRC_SENSOR);
                g.check(rbSensor.getId());
                hcErrorDialog(t.getClass().getSimpleName() + "：" + t.getMessage()
                        + "\n" + android.util.Log.getStackTraceString(t));
            }
        } else {
            prefs.setStepSource(Prefs.SRC_SENSOR);
            prefs.setStepCum(-1);      // re-baseline so steps counted during HC mode are not added twice
        }
        refreshHcStatus();
    }

    /** Radio option: title at normal size, explanation a little smaller below. Both are direct children of RadioGroup. */
    private RadioButton sourceOption(RadioGroup group, String title, String desc) {
        RadioButton rb = new RadioButton(act);
        rb.setId(View.generateViewId());
        rb.setText(title);
        rb.setTextSize(14);
        rb.setTextColor(Ui.TEXT);
        group.addView(rb);
        TextView d = Ui.text(act, desc, 10, Ui.MUTED, false);
        LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dp.leftMargin = Ui.dpi(act, 32);
        d.setLayoutParams(dp);
        group.addView(d);
        return rb;
    }

    /** Route the HC permission result of the embedded panel; returns true when it was consumed. */
    public boolean handleActivityResult(int code, int result, Intent data) {
        if (code != 301) return false;
        refreshHcStatus();
        if (!HealthConnectSource.parsePermissionResult(result, data)
                .contains(HealthConnectSource.READ_STEPS)) {
            new AlertDialog.Builder(act)
                    .setTitle(Str.r(R.string.set_health_connect_not_authorized))
                    .setMessage(Str.r(R.string.set_step_reading_was_not_allowed_the_source_st))
                    .setPositiveButton(Str.r(R.string.set_open_health_connect), (d, w) -> {
                        String err = HealthConnectSource.openHcSettings(act);
                        if (err != null) hcErrorDialog(err);
                    })
                    .setNegativeButton(Str.r(R.string.set_switch_to_step_sensor), (d, w) -> {
                        prefs.setStepSource(Prefs.SRC_SENSOR);
                        prefs.setStepCum(-1);
                        srcGroupCheckSensor();
                        refreshHcStatus();
                    })
                    .setNeutralButton(Str.r(R.string.hike_cancel), null)
                    .show();
        }
        return true;
    }

    private void srcGroupCheckSensor() {
        if (rbSensor != null) rbSensor.setChecked(true);
    }

    private void refreshHcStatus() {
        if (hcStatus == null) return;
        try {
            hcStatus.setText(Str.r(R.string.set_hc_diagnostics) + HealthConnectSource.statusDetail(act));
        } catch (Throwable t) {
            hcStatus.setText(Str.r(R.string.set_hc_diagnostics_error) + t.getClass().getSimpleName());
        }
        refreshTierStatus();
        refreshTierPreview();
    }

    /** The tier line: which tier is in effect and from which writing app the data comes. */
    private void refreshTierStatus() {
        if (tierStatus == null) return;
        boolean avail = prefs.hcTier2Avail();
        boolean tier2 = prefs.hcTier2Enabled() && avail;
        String origin = prefs.hcOrigin();
        StringBuilder sb = new StringBuilder();
        String onOff = tier2 ? Str.r(R.string.set_realdata_on) : Str.r(R.string.set_realdata_off);
        sb.append(Str.r(R.string.set_tier_line,
                origin.isEmpty() ? Str.r(R.string.set_origin_unknown) : friendlyOrigin(origin), onOff));
        if (avail && !tier2) {
            sb.append('\n').append(Str.r(R.string.set_tier2_available_not_enabled));
        }
        if (tier2Toggle != null) {
            tierToggling = true;
            try {
                tier2Toggle.setChecked(prefs.hcTier2Enabled());
                tier2Toggle.setEnabled(avail || prefs.hcTier2Enabled());
            } finally {
                tierToggling = false;
            }
        }
        tierStatus.setText(sb.toString());
        if (tierWarn != null) {
            tierWarn.setText(prefs.hcTier2Stale()
                    ? Str.r(R.string.set_tier2_stale_falling_back_to_tier_1) : "");
        }
    }

    /** Today's kcal with the current algorithm vs the Tier 2 integral, from the stored day. */
    private void refreshTierPreview() {
        if (tierPreview == null) return;
        DayData d = DayStore.load(act, DayStore.today());
        if (d == null) {
            tierPreview.setText(Str.r(R.string.set_tier_preview_sync_first));
            return;
        }
        /* Both columns are recomputed deterministically from the same stored day, so the
         * pair stays identical before and after the switch -- the checkbox only decides
         * which one is live. */
        int stepsOnly = DayStore.kcalStepsPreview(d, prefs, true);
        int real = DayStore.kcalFromMetsPreview(d, prefs, true);
        tierPreview.setText(Str.r(R.string.set_tier_preview_today_calories, stepsOnly, real));
    }

    /** Radio option with a plain label (used by the origin switch). */
    private RadioButton originOption(RadioGroup group, String label) {
        RadioButton rb = new RadioButton(act);
        rb.setId(View.generateViewId());
        rb.setText(label);
        rb.setTextSize(14);
        rb.setTextColor(Ui.TEXT);
        group.addView(rb);
        return rb;
    }

    /** Short readable name of a data origin package. The phone's own pedometer writes to
     * Health Connect under com.android.healthconnect.phone.* (suffix varies by ROM/version),
     * so that family is matched by prefix and shown as "Phone". Unknown packages are shown
     * as-is (that is a finding too). */
    private static String friendlyOrigin(String pkg) {
        if (pkg.startsWith("com.android.healthconnect.phone")) return Str.r(R.string.set_origin_phone);
        if ("com.google.android.apps.healthdata".equals(pkg)
                || "com.android.healthconnect.controller".equals(pkg)) return "Health Connect";
        if ("nodomain.freeyourgadget.gadgetbridge".equals(pkg)) return "Gadgetbridge";
        if ("com.google.android.apps.fitness".equals(pkg)) return "Google Fit";
        if ("com.sec.android.app.shealth".equals(pkg)) return "Samsung Health";
        if ("com.xiaomi.health".equals(pkg) || "com.mi.health".equals(pkg)) return "Mi Health";
        if ("com.huawei.health".equals(pkg)) return "Huawei Health";
        int dot = pkg.lastIndexOf('.');
        return dot >= 0 && dot < pkg.length() - 1 ? pkg.substring(dot + 1) : pkg;
    }

    /** Show long errors in a dialog (a toast truncates them) and offer a fallback entry point. */
    private void hcErrorDialog(String msg) {
        new AlertDialog.Builder(act)
                .setTitle(Str.r(R.string.set_health_connect_unavailable))
                .setMessage(msg)
                .setPositiveButton(Str.r(R.string.set_open_health_connect), (d, w) -> {
                    String err = HealthConnectSource.openHcSettings(act);
                    if (err != null) Toast.makeText(act, err, Toast.LENGTH_LONG).show();
                })
                .setNegativeButton(Str.r(R.string.hike_got_it), null)
                .show();
    }

    /** Called when the tab becomes visible and on the host's resume; keeps the step lines live. */
    public void onResume() {
        /* The Home screen's listener keeps running for the home numbers; the sensor line here
         * follows the same counter live instead of freezing at the moment of leaving Home. */
        if (sensor == null) sensor = new StepCounter.Listener(act, prefs, this::refreshSensorLine);
        sensor.start();
        refreshHcStatus();
        refreshStepDisplay();
    }

    /** Re-paint the action buttons after a theme switch, in place (scroll position preserved). */
    public void applyTheme() {
        for (android.widget.Button b : accentButtons) b.setBackground(Ui.accentButtonBackground(act));
    }

    /** Called when the tab is left or the host pauses; saves the IP field as the old page did. */
    public void onPause() {
        if (sensor != null) sensor.stop();
        if (host != null) {
            String v = host.getText().toString().trim();
            if (!v.isEmpty()) prefs.setHost(v);
        }
    }

    /** Refresh today's steps from both sources whenever settings open; HC is batch-written, so this is the latest pool value. */
    private void refreshStepDisplay() {
        if (sensorStepsText == null) return;
        refreshSensorLine();
        if (!HealthConnectSource.available(act)) {
            hcStepsText.setText(Str.r(R.string.set_health_connect_today_unavailable));
            return;
        }
        hcStepsText.setText(Str.r(R.string.set_health_connect_today_reading));
        HealthConnectSource.queryToday(act, prefs, (steps, err) -> {
            if (err != null) {
                hcStepsText.setText(Str.r(R.string.set_health_connect_today)
                        + ("perm".equals(err) ? Str.r(R.string.set_not_authorized) : err));
            } else {
                String at = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                        .format(new java.util.Date(prefs.hcReadAt()));
                hcStepsText.setText(Str.r(R.string.set_health_connect_today) + steps + Str.r(R.string.set_steps_read) + at);
            }
        });
    }

    /** The "Step sensor (today)" line only; cheap, so it can run on every step event. */
    private void refreshSensorLine() {
        if (sensorStepsText == null) return;
        String td = DayStore.today();
        int s = td.equals(prefs.sensorStepsDate()) ? prefs.sensorSteps() : 0;
        String sensorAt = prefs.stepAt() > 0
                ? new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
                        .format(new java.util.Date(prefs.stepAt()))
                : "—";
        sensorStepsText.setText(Str.r(R.string.set_step_sensor_today) + s + Str.r(R.string.set_steps_as_of) + sensorAt
                + Str.r(R.string.set_counted_while_on_home_screen));
    }

    private EditText field(LinearLayout parent, String label, String value, int type) {
        TextView t = Ui.text(act, label, 12, Ui.SUB, false);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = Ui.dpi(act, 8);
        t.setLayoutParams(tp);
        parent.addView(t);

        EditText e = new EditText(act);
        e.setText(value);
        e.setInputType(type);
        e.setTextSize(14);
        e.setSingleLine(true);
        e.setBackground(Ui.stroke(Color.WHITE, Color.rgb(220, 224, 218), 10, act));
        e.setPadding(Ui.dpi(act, 10), Ui.dpi(act, 8), Ui.dpi(act, 10), Ui.dpi(act, 8));
        LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ep.topMargin = Ui.dpi(act, 4);
        e.setLayoutParams(ep);
        parent.addView(e);
        return e;
    }
}
