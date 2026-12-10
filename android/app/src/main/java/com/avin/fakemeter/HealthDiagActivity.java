package com.avin.fakemeter;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.health.connect.client.HealthConnectClient;
import androidx.health.connect.client.PermissionController;
import androidx.health.connect.client.permission.HealthPermission;
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord;
import androidx.health.connect.client.records.DistanceRecord;
import androidx.health.connect.client.records.ElevationGainedRecord;
import androidx.health.connect.client.records.ExerciseSessionRecord;
import androidx.health.connect.client.records.HeartRateRecord;
import androidx.health.connect.client.records.IntervalRecord;
import androidx.health.connect.client.records.Record;
import androidx.health.connect.client.records.SleepSessionRecord;
import androidx.health.connect.client.records.SpeedRecord;
import androidx.health.connect.client.records.StepsRecord;
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord;
import androidx.health.connect.client.request.ReadRecordsRequest;
import androidx.health.connect.client.response.ReadRecordsResponse;
import androidx.health.connect.client.time.TimeRangeFilter;

import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlin.jvm.JvmClassMappingKt;

/**
 * Health Connect record-type health check.
 *
 * Answers one question: **which record types does Health Connect actually hold on this
 * phone, and which app wrote each one** (dataOrigin package name).
 *
 * The usual question: "with only a phone and no band, can we get walking/running
 * breakdowns?" That depends on whether some app writes {@code ExerciseSessionRecord};
 * HC itself only stores data and never classifies activity. So this screen reads all 9
 * record types one by one, then lists the recent exercise sessions with their exerciseType.
 *
 * Read-only: never writes HC, never touches the save, never goes to the network.
 */
public class HealthDiagActivity extends Activity {

    private static final String TAG = "FakeMeterHCDiag";
    private static final int REQ_PERM = 0x9101;
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final int DAYS = 30;

    /** Permissions this check reads; grant the missing ones on HC's own permission page. */
    private static final String[] PERMS = {
            HealthPermission.READ_STEPS,
            HealthPermission.READ_EXERCISE,
            HealthPermission.READ_DISTANCE,
            HealthPermission.READ_TOTAL_CALORIES_BURNED,
            HealthPermission.READ_ACTIVE_CALORIES_BURNED,
            HealthPermission.READ_SPEED,
            HealthPermission.READ_ELEVATION_GAINED,
            HealthPermission.READ_HEART_RATE,
            HealthPermission.READ_SLEEP,
    };

    private LinearLayout col;
    private TextView status;
    private TextView report;
    private Button scanBtn;
    private boolean scanning;

    private final StringBuilder out = new StringBuilder();
    private final List<ExerciseSessionRecord> sessions = new ArrayList<>();
    private final Set<String> allOrigins = new LinkedHashSet<>();

    private static final class Probe {
        final String label;
        final Class<? extends Record> cls;
        final boolean asc;

        Probe(String label, Class<? extends Record> cls, boolean asc) {
            this.label = label;
            this.cls = cls;
            this.asc = asc;
        }
    }

    private static final Probe[] PROBES = {
            /* Steps MUST be descending: 30 days hold >500 step records, and an ascending
             * read takes the OLDEST 500, making "latest" land weeks in the past
             * (2026-12-10 screenshot: latest 11-27 while the true newest was current). */
            new Probe("Steps", StepsRecord.class, false),
            new Probe("Exercise session", ExerciseSessionRecord.class, false),
            new Probe("Distance", DistanceRecord.class, false),
            new Probe("Total kcal", TotalCaloriesBurnedRecord.class, false),
            new Probe("Active kcal", ActiveCaloriesBurnedRecord.class, false),
            new Probe("Speed", SpeedRecord.class, false),
            new Probe("Elevation gained", ElevationGainedRecord.class, false),
            new Probe("Heart rate", HeartRateRecord.class, false),
            new Probe("Sleep", SleepSessionRecord.class, false),
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.BG);
        sv.setFillViewport(true);
        col = Ui.column(this);
        col.setPadding(Ui.dpi(this, 16), Ui.dpi(this, 16), Ui.dpi(this, 16), Ui.dpi(this, 24));
        sv.addView(col);
        setContentView(sv);
        Ui.edgeToEdge(this, sv, 0, 0, 0, 0);

        col.addView(Ui.text(this, Str.r(R.string.diag_health_data_categories), 20, Ui.TEXT, true));
        col.addView(Ui.text(this, Str.r(R.string.diag_read_only_scan_of_what_categories_exist_in), 11, Ui.SUB, false));
        col.addView(Ui.spacer(this, 10));

        status = Ui.text(this, "", 11, Ui.SUB, false);
        col.addView(status);

        scanBtn = Ui.accentButton(this, Str.r(R.string.diag_run_scan));
        scanBtn.setOnClickListener(v -> startScan());
        col.addView(scanBtn);
        col.addView(Ui.spacer(this, 8));

        report = Ui.text(this, "", 11, Ui.TEXT, false);
        report.setLineSpacing(Ui.dp(this, 3), 1f);
        col.addView(report, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        col.addView(Ui.spacer(this, 12));
        Button back = Ui.accentButton(this, Str.r(R.string.diag_back));
        back.setOnClickListener(v -> finish());
        col.addView(back);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    private void refreshStatus() {
        boolean avail = HealthConnectSource.available(this);
        int granted = 0;
        for (String p : PERMS) {
            try {
                if (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) granted++;
            } catch (Throwable ignored) { }
        }
        status.setText(Str.r(R.string.diag_health_connect_permissions_last_days, avail ? Str.r(R.string.diag_available) : Str.r(R.string.diag_unavailable), granted, PERMS.length, DAYS));
    }

    /** Scan directly when all permissions are granted; otherwise show HC's permission page first. */
    private void startScan() {
        if (scanning) return;
        if (!HealthConnectSource.available(this)) {
            report.setText(Str.r(R.string.diag_no_health_connect_on_this_phone_needs_andr));
            return;
        }
        Set<String> missing = new LinkedHashSet<>();
        for (String p : PERMS) {
            try {
                if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
            } catch (Throwable ignored) { }
        }
        if (!missing.isEmpty()) {
            try {
                Intent it = PermissionController.createRequestPermissionResultContract()
                        .createIntent(this, missing);
                startActivityForResult(it, REQ_PERM);
            } catch (Throwable t) {
                Log.w(TAG, "request perms failed", t);
                report.setText(Str.r(R.string.diag_cannot_open_the_permission_screen)
                        + t.getClass().getSimpleName() + " " + t.getMessage()
                        + Str.r(R.string.diag_n_nallow_everything_manually_in_health_con));
            }
            return;
        }
        runScan();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PERM) {
            refreshStatus();
            runScan();          // scan anyway: missing types show as "not granted"
        }
    }

    private void runScan() {
        scanning = true;
        scanBtn.setEnabled(false);
        out.setLength(0);
        sessions.clear();
        allOrigins.clear();
        report.setText(Str.r(R.string.diag_reading));
        scanStep(0);
    }

    private void scanStep(final int idx) {
        if (idx >= PROBES.length) {
            finishReport();
            return;
        }
        final Probe p = PROBES[idx];
        readType(p.cls, p.asc, (rows, more, err) -> {
            appendProbeLine(p, rows, more, err);
            scanStep(idx + 1);
        });
    }

    private interface TypeCb {
        void on(List<Record> rows, boolean more, String err);
    }

    /** Read one record type (the first 500 entries are enough; has-more is flagged separately). */
    private <T extends Record> void readType(final Class<T> cls, final boolean asc, final TypeCb cb) {
        HealthConnectClient client;
        try {
            client = HealthConnectClient.getOrCreate(this);
        } catch (Throwable t) {
            UI.post(() -> cb.on(null, false, Str.r(R.string.diag_init_failed) + t.getClass().getSimpleName()));
            return;
        }
        Instant end = Instant.now();
        Instant start = LocalDate.now().minusDays(DAYS - 1L)
                .atStartOfDay(ZoneId.systemDefault()).toInstant();
        try {
            ReadRecordsRequest<T> req = new ReadRecordsRequest<T>(
                    JvmClassMappingKt.getKotlinClass(cls),
                    TimeRangeFilter.between(start, end),
                    Collections.emptySet(), asc, 500, null);
            client.readRecords(req, new Continuation<ReadRecordsResponse<T>>() {
                @Override
                public CoroutineContext getContext() {
                    return EmptyCoroutineContext.INSTANCE;
                }

                @Override
                @SuppressWarnings("unchecked")
                public void resumeWith(Object result) {
                    if (result instanceof kotlin.Result.Failure) {
                        Throwable t = ((kotlin.Result.Failure) result).exception;
                        Log.w(TAG, "read failed " + cls.getSimpleName(), t);
                        String msg = t instanceof SecurityException
                                ? "perm"
                                : (t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " " + t.getMessage()));
                        UI.post(() -> cb.on(null, false, msg));
                        return;
                    }
                    ReadRecordsResponse<T> resp = (ReadRecordsResponse<T>) result;
                    List<Record> rows = new ArrayList<>();
                    for (T r : resp.getRecords()) rows.add(r);
                    boolean more = resp.getPageToken() != null;
                    UI.post(() -> cb.on(rows, more, null));
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "readRecords launch failed", t);
            UI.post(() -> cb.on(null, false, Str.r(R.string.diag_launch_failed) + t.getClass().getSimpleName()));
        }
    }

    private void appendProbeLine(Probe p, List<Record> rows, boolean more, String err) {
        out.append(Str.r(R.string.diag_text)).append(p.label);
        if (err != null) {
            out.append(err.equals("perm") ? Str.r(R.string.diag_not_granted) : "：" + err);
            out.append('\n');
            return;
        }
        int n = rows == null ? 0 : rows.size();
        out.append(Str.r(R.string.diag_records, n));
        if (more) out.append(Str.r(R.string.diag_more));
        if (n > 0) {
            Set<String> origins = new LinkedHashSet<>();
            Instant latest = null;
            for (Record r : rows) {
                allOrigins.add(pkgOf(r));
                if (origins.size() < 3) origins.add(friendly(pkgOf(r)));
                Instant e = endOf(r);
                if (latest == null || e.isAfter(latest)) latest = e;
            }
            out.append(Str.r(R.string.diag_from)).append(join(origins));
            if (latest != null) out.append(Str.r(R.string.diag_latest)).append(fmt(latest));
        }
        out.append('\n');
        if (p.cls == ExerciseSessionRecord.class && rows != null && !rows.isEmpty()) {
            for (Record r : rows) sessions.add((ExerciseSessionRecord) r);
        }
        report.setText(out.toString());
    }

    private void finishReport() {
        out.append('\n');
        out.append(Str.r(R.string.diag_exercise_sessions)).append('\n');
        if (sessions.isEmpty()) {
            out.append(Str.r(R.string.diag_no_exercisesessionrecord_no_app_is_writing)).append('\n');
        } else {
            java.util.Map<String, Integer> byType = new java.util.TreeMap<>();
            for (ExerciseSessionRecord s : sessions) {
                String k = typeName(s.getExerciseType());
                byType.merge(k, 1, Integer::sum);
            }
            out.append(Str.r(R.string.diag_by_type_last)).append(DAYS)
                    .append(Str.r(R.string.diag_days));
            for (java.util.Map.Entry<String, Integer> e : byType.entrySet()) {
                out.append('\n').append("  · ").append(e.getKey()).append(" × ").append(e.getValue());
            }
            out.append('\n').append(Str.r(R.string.diag_latest_15)).append('\n');
            int shown = 0;
            for (ExerciseSessionRecord s : sessions) {
                if (shown++ >= 15) break;
                long min = Math.max(1, (endOf(s).getEpochSecond() - startOf(s).getEpochSecond()) / 60);
                out.append("  ").append(fmt(startOf(s)))
                        .append("  ").append(typeName(s.getExerciseType()))
                        .append("  ").append(min).append(Str.r(R.string.diag_min))
                        .append("  @").append(friendly(pkgOf(s)));
                String title = s.getTitle();
                if (title != null && !title.isEmpty()) out.append("  ").append(title);
                out.append('\n');
            }
        }

        out.append('\n');
        out.append(Str.r(R.string.diag_data_origins)).append('\n');
        if (allOrigins.isEmpty()) {
            out.append(Str.r(R.string.diag_none));
        } else {
            boolean any = false;
            for (String pkg : allOrigins) {
                out.append("  · ").append(friendly(pkg)).append('\n');
                any = true;
            }
            if (!any) out.append(Str.r(R.string.diag_none));
        }
        report.setText(out.toString());
        scanning = false;
        scanBtn.setEnabled(true);
        refreshStatus();
    }

    private static Instant endOf(Record r) {
        return r instanceof IntervalRecord ? ((IntervalRecord) r).getEndTime() : Instant.EPOCH;
    }

    private static Instant startOf(Record r) {
        return r instanceof IntervalRecord ? ((IntervalRecord) r).getStartTime() : Instant.EPOCH;
    }

    private static String pkgOf(Record r) {
        try {
            return r.getMetadata().getDataOrigin().getPackageName();
        } catch (Throwable t) {
            return "?";
        }
    }

    /** Friendly names for common health apps; unknown packages are shown as-is (that is a finding too). */
    private static String friendly(String pkg) {
        switch (pkg) {
            case "com.google.android.apps.fitness": return "Google Fit (" + pkg + ")";
            case "com.google.android.apps.healthdata": return "Health Connect (" + pkg + ")";
            case "com.sec.android.app.shealth": return "Samsung Health (" + pkg + ")";
            case "com.xiaomi.health": case "com.mi.health": return "Xiaomi Health (" + pkg + ")";
            case "com.huawei.health": return "Huawei Health (" + pkg + ")";
            case "com.oppo.health": case "com.coloros.health": return "OPPO Health (" + pkg + ")";
            case "com.vivo.health": return "vivo Health (" + pkg + ")";
            case "com.avin.fakemeter": return "Fake Meter itself (" + pkg + ")";
            default: return pkg;
        }
    }

    private static String join(Set<String> s) {
        StringBuilder b = new StringBuilder();
        for (String v : s) {
            if (b.length() > 0) b.append(", ");
            b.append(v);
        }
        return b.length() == 0 ? "—" : b.toString();
    }

    private static String fmt(Instant i) {
        return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(i.toEpochMilli()));
    }

    /** exerciseType -> human words. Unknown values keep the raw code so it can be checked against the official table. */
    private static String typeName(int t) {
        switch (t) {
            case ExerciseSessionRecord.EXERCISE_TYPE_WALKING: return Str.r(R.string.diag_walking);
            case ExerciseSessionRecord.EXERCISE_TYPE_RUNNING: return Str.r(R.string.diag_running);
            case ExerciseSessionRecord.EXERCISE_TYPE_HIKING: return Str.r(R.string.diag_hiking);
            case ExerciseSessionRecord.EXERCISE_TYPE_BIKING: return Str.r(R.string.diag_biking);
            case ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY: return Str.r(R.string.diag_biking_stationary);
            case ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING: return Str.r(R.string.diag_strength_training);
            case ExerciseSessionRecord.EXERCISE_TYPE_YOGA: return Str.r(R.string.diag_yoga);
            case ExerciseSessionRecord.EXERCISE_TYPE_PILATES: return Str.r(R.string.diag_pilates);
            case ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING: return Str.r(R.string.diag_stretching);
            case ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL: return Str.r(R.string.diag_elliptical);
            case ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE: return Str.r(R.string.diag_rowing_machine);
            case ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING: return Str.r(R.string.diag_stair_climbing);
            case ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE: return Str.r(R.string.diag_stair_climbing_machine);
            case ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING: return Str.r(R.string.diag_hiit);
            case ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL: return Str.r(R.string.diag_swimming_pool);
            case ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER: return Str.r(R.string.diag_swimming_open_water);
            case ExerciseSessionRecord.EXERCISE_TYPE_DANCING: return Str.r(R.string.diag_dancing);
            case ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT: return Str.r(R.string.diag_other_workout);
            default: return "TYPE#" + t;
        }
    }
}
