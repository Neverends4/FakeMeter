package com.avin.fakemeter;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/** Settings: the console IP only. Port is fixed at 21 and anonymous; height/metabolism/goal come from the game. */
public class SettingsActivity extends Activity {

    private Prefs prefs;
    private EditText host;
    private TextView result;
    private TextView hcStatus;
    private TextView sensorStepsText, hcStepsText;
    private RadioButton rbSensor, rbHc;
    /** A source-switch question is on screen; radio callbacks are ignored meanwhile. */
    private boolean asking;
    /** The radio buttons are being put back programmatically; its callback must stay silent. */
    private boolean reverting;
    private StepCounter.Listener sensor;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = new Prefs(this);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.BG);
        sv.setFillViewport(true);
        LinearLayout col = Ui.column(this);
        int p16 = Ui.dpi(this, 16);
        col.setPadding(p16, p16, p16, Ui.dpi(this, 24));

        col.addView(Ui.text(this, Str.r(R.string.main_settings), 22, Ui.TEXT, true));
        col.addView(Ui.text(this, Str.r(R.string.set_fake_meter_com_avin_fitmeter, Prefs.APP_VERSION), 11, Ui.SUB, false));
        col.addView(Ui.text(this, Str.r(R.string.set_upload_path) + prefs.remotePath(), 11, Ui.SUB, false));
        col.addView(Ui.spacer(this, 12));

        host = field(col, Str.r(R.string.set_wii_u_console_ip_address), prefs.host(), InputType.TYPE_CLASS_TEXT);
        host.setHint(Str.r(R.string.main_e_g_192_168_66_4));

        Button test = new Button(this);
        test.setText(Str.r(R.string.set_save_and_test_connection));
        test.setOnClickListener(v -> {
            prefs.setHost(host.getText().toString().trim());
            if (!prefs.hostSet()) {
                result.setText(Str.r(R.string.set_enter_the_ip_first));
                result.setTextColor(Color.rgb(170, 60, 40));
                return;
            }
            result.setText(Str.r(R.string.set_testing));
            result.setTextColor(Ui.SUB);
            SyncManager.test(this, prefs, new SyncManager.L() {
                @Override public void onProgress(String msg) { result.setText(msg); }
                @Override public void onDone(boolean ok, String msg) {
                    MiiBank.reload(SettingsActivity.this, prefs.selectedAccount());
                    result.setText((ok ? "✔ " : "✘ ") + msg);
                    result.setTextColor(ok ? Color.rgb(58, 96, 30) : Color.rgb(170, 60, 40));
                }
            });
        });
        col.addView(test);

        Button switchUser = new Button(this);
        switchUser.setText(Str.r(R.string.set_choose_console_user_again));
        switchUser.setOnClickListener(v -> {
            prefs.clearSelectedAccount();
            MiiBank.reload(this, "");
            Toast.makeText(this, Str.r(R.string.set_current_user_cleared_go_back_to_home_to_sc), Toast.LENGTH_SHORT).show();
            finish();
        });
        col.addView(switchUser);

        col.addView(Ui.spacer(this, 12));
        col.addView(Ui.text(this, Str.r(R.string.set_step_source), 12, Ui.SUB, false));
        RadioGroup srcGroup = new RadioGroup(this);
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
            AlertDialog dlg = new AlertDialog.Builder(this)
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

        sensorStepsText = Ui.text(this, "", 12, Ui.TEXT, false);
        col.addView(sensorStepsText);
        hcStepsText = Ui.text(this, "", 12, Ui.TEXT, false);
        col.addView(hcStepsText);

        hcStatus = Ui.text(this, "", 10, Ui.MUTED, false);
        col.addView(hcStatus);
        Button openHc = new Button(this);
        openHc.setText(Str.r(R.string.set_open_health_connect_manual_access));
        openHc.setOnClickListener(v -> {
            String err = HealthConnectSource.openHcSettings(this);
            if (err != null) hcErrorDialog(err);
            else Toast.makeText(this, Str.r(R.string.set_in_health_connect_allow_step_reading_under),
                    Toast.LENGTH_LONG).show();
        });
        col.addView(openHc);
        refreshHcStatus();

        result = Ui.text(this, "", 12, Ui.SUB, false);
        result.setPadding(0, Ui.dpi(this, 8), 0, Ui.dpi(this, 8));
        col.addView(result);

        Button hike = new Button(this);
        hike.setText(Str.r(R.string.hike_hike_log));
        hike.setOnClickListener(v -> startActivity(new android.content.Intent(this, HikeActivity.class)));
        col.addView(hike);

        /* Read-only Health Connect inspection: which record types exist and who wrote them.
         * Answers "without a band, does the phone provide walking/running breakdowns at all". */
        Button diag = new Button(this);
        diag.setText(Str.r(R.string.diag_health_data_categories));
        diag.setOnClickListener(v -> startActivity(new android.content.Intent(this, HealthDiagActivity.class)));
        col.addView(diag);

        /* Launcher icon choice goes last, below the Health Connect categories: it is the
         * least-used setting on this page. */
        col.addView(buildIconChooser());

        sv.addView(col);
        setContentView(sv);
        Ui.edgeToEdge(this, sv, 0, 0, 0, 0);
    }

    /**
     * Launcher icon: follow the system language (checked when the app starts), or force the
     * Chinese or the English one. The choice takes effect at once via IconSwitcher, although
     * some launchers refresh their icons only after a moment or a reboot.
     */
    private LinearLayout buildIconChooser() {
        LinearLayout box = Ui.column(this);
        box.addView(Ui.spacer(this, 12));
        box.addView(Ui.text(this, Str.r(R.string.set_app_icon), 12, Ui.SUB, false));
        RadioGroup group = new RadioGroup(this);
        group.setOrientation(LinearLayout.VERTICAL);
        String[] labels = {Str.r(R.string.set_icon_auto), Str.r(R.string.set_icon_zh), Str.r(R.string.set_icon_en)};
        int mode = prefs.iconMode();
        for (int i = 0; i < labels.length; i++) {
            RadioButton rb = new RadioButton(this);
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
            IconSwitcher.apply(this);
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
                if (!HealthConnectSource.available(this)) {
                    Toast.makeText(this, Str.r(R.string.set_health_connect_is_not_available_on_this_ph),
                            Toast.LENGTH_LONG).show();
                    g.check(rbSensor.getId());
                    return;
                }
                prefs.setStepSource(Prefs.SRC_HC);
                String err = HealthConnectSource.requestPermission(this, 301);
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
        RadioButton rb = new RadioButton(this);
        rb.setId(View.generateViewId());
        rb.setText(title);
        rb.setTextSize(14);
        rb.setTextColor(Ui.TEXT);
        group.addView(rb);
        TextView d = Ui.text(this, desc, 10, Ui.MUTED, false);
        LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dp.leftMargin = Ui.dpi(this, 32);
        d.setLayoutParams(dp);
        group.addView(d);
        return rb;
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != 301) return;
        refreshHcStatus();
        if (!HealthConnectSource.parsePermissionResult(result, data)
                .contains(HealthConnectSource.READ_STEPS)) {
            new android.app.AlertDialog.Builder(this)
                    .setTitle(Str.r(R.string.set_health_connect_not_authorized))
                    .setMessage(Str.r(R.string.set_step_reading_was_not_allowed_the_source_st))
                    .setPositiveButton(Str.r(R.string.set_open_health_connect), (d, w) -> {
                        String err = HealthConnectSource.openHcSettings(this);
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
    }

    private void srcGroupCheckSensor() {
        if (rbSensor != null) rbSensor.setChecked(true);
    }

    private void refreshHcStatus() {
        if (hcStatus == null) return;
        try {
            hcStatus.setText(Str.r(R.string.set_hc_diagnostics) + HealthConnectSource.statusDetail(this));
        } catch (Throwable t) {
            hcStatus.setText(Str.r(R.string.set_hc_diagnostics_error) + t.getClass().getSimpleName());
        }
    }

    /** Show long errors in a dialog (a toast truncates them) and offer a fallback entry point. */
    private void hcErrorDialog(String msg) {        new android.app.AlertDialog.Builder(this)
                .setTitle(Str.r(R.string.set_health_connect_unavailable))
                .setMessage(msg)
                .setPositiveButton(Str.r(R.string.set_open_health_connect), (d, w) -> {
                    String err = HealthConnectSource.openHcSettings(this);
                    if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                })
                .setNegativeButton(Str.r(R.string.hike_got_it), null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        /* The Home screen's listener is off while this page is in front, so the sensor line
         * here follows the same counter live instead of freezing at the moment of leaving Home. */
        if (sensor == null) sensor = new StepCounter.Listener(this, prefs, this::refreshSensorLine);
        sensor.start();
        refreshHcStatus();
        refreshStepDisplay();
    }

    /** Refresh today's steps from both sources whenever settings open; HC is batch-written, so this is the latest pool value. */
    private void refreshStepDisplay() {
        if (sensorStepsText == null) return;
        refreshSensorLine();
        if (!HealthConnectSource.available(this)) {
            hcStepsText.setText(Str.r(R.string.set_health_connect_today_unavailable));
            return;
        }
        hcStepsText.setText(Str.r(R.string.set_health_connect_today_reading));
        HealthConnectSource.queryToday(this, prefs, (steps, err) -> {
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
        TextView t = Ui.text(this, label, 12, Ui.SUB, false);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = Ui.dpi(this, 8);
        t.setLayoutParams(tp);
        parent.addView(t);

        EditText e = new EditText(this);
        e.setText(value);
        e.setInputType(type);
        e.setTextSize(14);
        e.setSingleLine(true);
        e.setBackground(Ui.stroke(Color.WHITE, Color.rgb(220, 224, 218), 10, this));
        e.setPadding(Ui.dpi(this, 10), Ui.dpi(this, 8), Ui.dpi(this, 10), Ui.dpi(this, 8));
        LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ep.topMargin = Ui.dpi(this, 4);
        e.setLayoutParams(ep);
        parent.addView(e);
        return e;
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (sensor != null) sensor.stop();
        String v = host.getText().toString().trim();
        if (!v.isEmpty()) prefs.setHost(v);
    }
}
