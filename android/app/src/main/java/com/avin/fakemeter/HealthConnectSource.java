package com.avin.fakemeter;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.health.connect.client.HealthConnectClient;
import androidx.health.connect.client.PermissionController;
import androidx.health.connect.client.permission.HealthPermission;
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord;
import androidx.health.connect.client.records.DistanceRecord;
import androidx.health.connect.client.records.ExerciseSessionRecord;
import androidx.health.connect.client.records.Record;
import androidx.health.connect.client.records.SleepSessionRecord;
import androidx.health.connect.client.records.SpeedRecord;
import androidx.health.connect.client.records.StepsRecord;
import androidx.health.connect.client.request.ReadRecordsRequest;
import androidx.health.connect.client.response.ReadRecordsResponse;
import androidx.health.connect.client.time.TimeRangeFilter;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlin.jvm.JvmClassMappingKt;

/**
 * Health Connect step source (v1.2: tiered data-source decision flow).
 *
 * <p>One snapshot read collects everything the decision flow needs:
 * <ul>
 *   <li>StepsRecord grouped by dataOrigin (writing app). Steps are NEVER summed across
 *       origins -- a second origin (usually the phone itself) would double every count.</li>
 *   <li>SleepSessionRecord / ActiveCaloriesBurnedRecord presence per origin: an origin that
 *       writes them is "rich" and unlocks Tier 2 (real sleep band + METs-integrated kcal).</li>
 *   <li>ExerciseSessionRecord (any origin): Tier 3 -- those time windows are overlaid silently.</li>
 * </ul>
 *
 * <p>Origin choice: the user's override wins, otherwise the richest source (rich origins
 * first, then the highest step total). The chosen origin feeds the whole pipeline; the
 * settings page can switch origins, which takes effect at the next sync.
 *
 * <p>Today is overwritten from HC (old sensor deltas are dropped); past days are only
 * gap-filled. The API is suspend-based, so from Java we pass a Continuation and resumeWith
 * receives either the value or Result.Failure.
 */
public class HealthConnectSource {

    private static final String TAG = "FakeMeterHC";
    public static final String READ_STEPS = HealthPermission.READ_STEPS;
    public static final String READ_SLEEP = HealthPermission.READ_SLEEP;
    public static final String READ_ACTIVE_CALORIES = HealthPermission.READ_ACTIVE_CALORIES_BURNED;
    public static final String READ_EXERCISE = HealthPermission.READ_EXERCISE;
    public static final String READ_SPEED = HealthPermission.READ_SPEED;
    /** Permissions the tier flow needs beyond steps. The manifest already declares them all. */
    public static final Set<String> EXTRA_PERMS = Collections.unmodifiableSet(new java.util.LinkedHashSet<>(java.util.Arrays.asList(
            READ_SLEEP, READ_ACTIVE_CALORIES, READ_EXERCISE, READ_SPEED)));
    private static final Handler UI = new Handler(Looper.getMainLooper());

    public interface Cb {
        /** error == null means success; "perm" means not granted; otherwise a readable message. */
        void onDone(String error);
    }

    /** Everything one sync needs, grouped so no decision ever mixes origins. */
    static class Snapshot {
        /** origin -> (date -> minute steps). */
        final Map<String, Map<String, int[]>> stepsByOrigin = new LinkedHashMap<>();
        /** origin -> that origin also writes sleep sessions. */
        final Map<String, Boolean> hasSleep = new HashMap<>();
        /** origin -> that origin also writes active-calorie records. */
        final Map<String, Boolean> hasKcal = new HashMap<>();
        final List<SleepSess> sleeps = new ArrayList<>();
        /** raw exercise windows {startMs, endMs, exerciseType} of all origins. */
        final List<long[]> exercises = new ArrayList<>();
        boolean hasExercise;
        /** origin -> date -> per-minute summed speed (m/s), SpeedRecord samples bucketed by minute. */
        final Map<String, Map<String, double[]>> speedSum = new HashMap<>();
        /** origin -> date -> per-minute sample count for speedSum. */
        final Map<String, Map<String, int[]>> speedCnt = new HashMap<>();
        /** origin -> date -> per-minute metres, DistanceRecord spread over the record interval. */
        final Map<String, Map<String, double[]>> distByOrigin = new HashMap<>();
    }

    /** A sleep session reduced to what the mask needs. */
    static class SleepSess {
        final long startMs, endMs;
        final String origin;
        /** stages {startMs, endMs, stageConstant}; empty when the session has no stage detail. */
        final List<long[]> stages = new ArrayList<>();

        SleepSess(long startMs, long endMs, String origin) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.origin = origin;
        }
    }

    public static boolean available(Context c) {
        try {
            return HealthConnectClient.getSdkStatus(c) == HealthConnectClient.SDK_AVAILABLE;
        } catch (Throwable t) {
            Log.w(TAG, "getSdkStatus failed", t);
            return false;
        }
    }

    public static boolean hasPermission(Context c) {
        try {
            return c.checkSelfPermission(READ_STEPS) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** True when steps are granted and at least one extra tier permission is missing (re-prompt). */
    public static boolean missingExtraPermissions(Context c) {
        if (!hasPermission(c)) return false;
        for (String perm : EXTRA_PERMS) {
            try {
                if (c.checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) return true;
            } catch (Throwable ignored) { }
        }
        return false;
    }

    /** Diagnostics for the settings page: show the real device state without adb. */
    public static String statusDetail(Context c) {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append(Str.r(R.string.hc_sdk_status)).append(HealthConnectClient.getSdkStatus(c));
        } catch (Throwable t) {
            sb.append(Str.r(R.string.hc_sdk_status_error)).append(t.getClass().getSimpleName());
        }
        sb.append(Str.r(R.string.hc_service)).append(c.getSystemService("healthconnect") != null ? Str.r(R.string.hc_yes) : Str.r(R.string.hc_no));
        try {
            c.getPackageManager().getPermissionInfo(READ_STEPS, 0);
            sb.append(Str.r(R.string.hc_permission_declared));
        } catch (Throwable t) {
            sb.append(Str.r(R.string.hc_permission_not_declared_no_hc_module));
        }
        sb.append(Str.r(R.string.hc_step_permission)).append(hasPermission(c) ? Str.r(R.string.hc_granted) : Str.r(R.string.hc_not_granted));
        String[] pkgs = {"com.google.android.apps.healthdata",
                "com.google.android.healthconnect.controller",
                "com.android.healthconnect.controller"};
        StringBuilder found = new StringBuilder();
        for (String p : pkgs) {
            try {
                c.getPackageManager().getPackageInfo(p, 0);
                if (found.length() > 0) found.append(",");
                found.append(p);
            } catch (Throwable ignored) { }
        }
        sb.append(Str.r(R.string.hc_provider)).append(found.length() > 0 ? found.toString() : Str.r(R.string.hc_absent));
        return sb.toString();
    }

    public static Set<String> parsePermissionResult(int resultCode, Intent data) {
        try {
            return PermissionController.createRequestPermissionResultContract()
                    .parseResult(resultCode, data);
        } catch (Throwable t) {
            return Collections.emptySet();
        }
    }

    /** null = the permission UI was launched; otherwise a readable error. Never throws at callers. */
    public static String requestPermission(Activity a, int requestCode) {
        Intent it;
        java.util.LinkedHashSet<String> wanted = new java.util.LinkedHashSet<>();
        wanted.add(READ_STEPS);
        wanted.addAll(EXTRA_PERMS);
        try {
            it = PermissionController.createRequestPermissionResultContract()
                    .createIntent(a, wanted);
        } catch (Throwable t) {
            Log.w(TAG, "createIntent failed", t);
            return Str.r(R.string.hc_failed_to_build_permission_request) + t.getClass().getSimpleName() + " " + t.getMessage();
        }
        try {
            if (it.resolveActivity(a.getPackageManager()) == null) {
                // Some ROMs' permission dialog ignores health permissions, so open the HC controller directly
                String[] ctrl = {"com.android.healthconnect.controller",
                        "com.google.android.healthconnect.controller"};
                boolean ok = false;
                for (String p : ctrl) {
                    try {
                        Intent alt = new Intent(it).setPackage(p);
                        if (alt.resolveActivity(a.getPackageManager()) != null) {
                            it = alt;
                            ok = true;
                            break;
                        }
                    } catch (Throwable ignored) { }
                }
                if (!ok) return openHcSettings(a);
            }
            a.startActivityForResult(it, requestCode);
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "startActivityForResult failed", t);
            String err = openHcSettings(a);
            return err != null ? err
                    : Str.r(R.string.hc_cannot_open_the_permission_screen) + t.getClass().getSimpleName() + " " + t.getMessage();
        }
    }

    /** Fallback: open the Health Connect home screen so the user can grant access manually. */
    public static String openHcSettings(Context c) {
        String[] actions = android.os.Build.VERSION.SDK_INT >= 34
                ? new String[]{"android.health.connect.action.HEALTH_HOME_SETTINGS",
                        "androidx.health.ACTION_HEALTH_CONNECT_SETTINGS"}
                : new String[]{"androidx.health.ACTION_HEALTH_CONNECT_SETTINGS",
                        "android.health.connect.action.HEALTH_HOME_SETTINGS"};
        for (String action : actions) {
            try {
                Intent it = new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (it.resolveActivity(c.getPackageManager()) != null) {
                    c.startActivity(it);
                    return null;
                }
            } catch (Throwable ignored) { }
        }
        try {
            Intent market = new Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse("market://details?id=com.google.android.apps.healthdata"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(market);
            return null;
        } catch (Throwable ignored) { }
        return Str.r(R.string.hc_no_health_connect_ui_on_this_phone_the_rom);
    }

    // ---------------------------------------------------------------- sync entry points

    /** Read the last 7 days and persist them; callback on the main thread. */
    public static void refresh(Context ctx, Prefs p, Cb cb) {
        if (p.stepSource() != Prefs.SRC_HC) {
            UI.post(() -> cb.onDone(null));
            return;
        }
        readSnapshot(ctx, (snap, err) -> {
            if (err != null) {
                cb.onDone(err);
                return;
            }
            cb.onDone(applySnapshot(ctx, p, snap));
        });
    }

    public interface TodayCb {
        /** steps = today's HC steps; error == null success, "perm" not granted, else readable. */
        void onDone(int steps, String error);
    }

    /** For the settings page: read today's total only, never write DayStore (sensor mode stays intact). */
    public static void queryToday(Context ctx, Prefs p, TodayCb cb) {
        readSnapshot(ctx, (snap, err) -> {
            if (err != null) {
                cb.onDone(0, err);
                return;
            }
            int sum = 0;
            String chosen = p.hcOrigin();
            Map<String, int[]> buckets = chosen.isEmpty() ? null : snap.stepsByOrigin.get(chosen);
            int[] arr = buckets != null ? buckets.get(DayStore.today()) : null;
            if (arr != null) {
                for (int v : arr) sum += v;
            } else if (chosen.isEmpty()) {
                /* No origin chosen yet: fall back to the honest total of everything. */
                for (Map<String, int[]> b : snap.stepsByOrigin.values()) {
                    int[] a = b.get(DayStore.today());
                    if (a != null) for (int v : a) sum += v;
                }
            }
            p.setHcToday(sum, System.currentTimeMillis());
            cb.onDone(sum, null);
        });
    }

    // ---------------------------------------------------------------- snapshot reading

    private interface SnapCb {
        void onDone(Snapshot snap, String error);
    }

    private interface RowsCb {
        void onDone(List<Record> rows, String error);
    }

    private static void readSnapshot(Context ctx, final SnapCb cb) {
        if (!available(ctx)) {
            UI.post(() -> cb.onDone(null, Str.r(R.string.hc_health_connect_is_unavailable_requires_and)));
            return;
        }
        final HealthConnectClient client;
        try {
            client = HealthConnectClient.getOrCreate(ctx);
        } catch (Throwable t) {
            Log.w(TAG, "getOrCreate failed", t);
            UI.post(() -> cb.onDone(null, Str.r(R.string.hc_health_connect_init_failed)
                    + t.getClass().getSimpleName() + " " + t.getMessage()));
            return;
        }
        Instant end = Instant.now();
        Instant start = LocalDate.now().minusDays(6)
                .atStartOfDay(ZoneId.systemDefault()).toInstant();
        final Snapshot snap = new Snapshot();
        try {
            readAll(client, StepsRecord.class, start, end, (rows, err) -> {
                if (err != null) {
                    UI.post(() -> cb.onDone(null, err));
                    return;
                }
                for (Record r : rows) addStepsRecord((StepsRecord) r, snap);
                /* Sleep / calories / exercise are optional: a "perm" failure just means
                 * Tier 1 for now; any other failure also degrades instead of failing the sync. */
                readAll(client, SleepSessionRecord.class, start, end, (rows2, err2) -> {
                    for (Record r : orEmpty(rows2)) addSleepSession((SleepSessionRecord) r, snap);
                    readAll(client, ExerciseSessionRecord.class, start, end, (rows3, err3) -> {
                        for (Record r : orEmpty(rows3)) addExerciseSession((ExerciseSessionRecord) r, snap);
                        readAll(client, ActiveCaloriesBurnedRecord.class, start, end, (rows4, err4) -> {
                            for (Record r : orEmpty(rows4)) {
                                String o = originOf(r);
                                snap.hasKcal.put(o, Boolean.TRUE);
                            }
                            /* Speed (level 1: real samples) and distance (level 2: inferred
                             * speed) are optional too -- a "perm" failure just keeps the
                             * cadence model as the fallback. */
                            readAll(client, SpeedRecord.class, start, end, (rows5, err5) -> {
                                for (Record r : orEmpty(rows5)) addSpeedRecord((SpeedRecord) r, snap);
                                readAll(client, DistanceRecord.class, start, end, (rows6, err6) -> {
                                    for (Record r : orEmpty(rows6)) addDistanceRecord((DistanceRecord) r, snap);
                                    UI.post(() -> cb.onDone(snap, null));
                                });
                            });
                        });
                    });
                });
            });
        } catch (Throwable t) {
            Log.w(TAG, "readRecords launch failed", t);
            UI.post(() -> cb.onDone(null, Str.r(R.string.hc_health_connect_read_failed)
                    + t.getClass().getSimpleName() + " " + t.getMessage()));
        }
    }

    private static List<Record> orEmpty(List<Record> rows) {
        return rows != null ? rows : Collections.<Record>emptyList();
    }

    /** Paged read of one record type over the window; all pages collected before the callback. */
    private static <T extends Record> void readAll(final HealthConnectClient client, final Class<T> cls,
                                                   final Instant start, final Instant end, final RowsCb cb) {
        try {
            readPage(client, cls, start, end, null, new ArrayList<Record>(), cb);
        } catch (Throwable t) {
            Log.w(TAG, "readRecords launch failed " + cls.getSimpleName(), t);
            UI.post(() -> cb.onDone(null, Str.r(R.string.hc_health_connect_read_failed)
                    + t.getClass().getSimpleName() + " " + t.getMessage()));
        }
    }

    private static <T extends Record> void readPage(final HealthConnectClient client, final Class<T> cls,
                                                    final Instant start, final Instant end, final String pageToken,
                                                    final List<Record> acc, final RowsCb cb) {
        ReadRecordsRequest<T> req = new ReadRecordsRequest<>(
                JvmClassMappingKt.getKotlinClass(cls),
                TimeRangeFilter.between(start, end),
                Collections.emptySet(), true, 1000, pageToken);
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
                    Log.w(TAG, "readRecords failed " + cls.getSimpleName(), t);
                    String msg = t instanceof SecurityException
                            ? "perm" : Str.r(R.string.hc_health_connect_read_failed) + t.getMessage();
                    UI.post(() -> cb.onDone(null, msg));
                    return;
                }
                ReadRecordsResponse<T> resp = (ReadRecordsResponse<T>) result;
                for (T r : resp.getRecords()) acc.add(r);
                String next = resp.getPageToken();
                if (next != null) {
                    try {
                        readPage(client, cls, start, end, next, acc, cb);
                    } catch (Throwable t) {
                        UI.post(() -> cb.onDone(null, Str.r(R.string.hc_health_connect_paging_failed) + t.getMessage()));
                    }
                    return;
                }
                UI.post(() -> cb.onDone(acc, null));
            }
        });
    }

    private static String originOf(Record r) {
        try {
            return r.getMetadata().getDataOrigin().getPackageName();
        } catch (Throwable t) {
            return "?";
        }
    }

    /** Spread one record's steps over the minutes it covers [start,end), splitting across midnight. */
    private static void addStepsRecord(StepsRecord r, Snapshot snap) {
        String origin = originOf(r);
        Map<String, int[]> buckets = snap.stepsByOrigin.get(origin);
        if (buckets == null) {
            buckets = new HashMap<>();
            snap.stepsByOrigin.put(origin, buckets);
        }
        ZoneId zone = ZoneId.systemDefault();
        long m0 = Math.floorDiv(r.getStartTime().getEpochSecond(), 60);
        long m1 = (r.getEndTime().getEpochSecond() + 59) / 60;
        long n = m1 - m0;
        if (n <= 0 || n > 7 * 1440 || r.getCount() <= 0) return;
        long base = r.getCount() / n;
        long rem = r.getCount() % n;
        for (long i = 0; i < n; i++) {
            long epochMin = m0 + i;
            /* The index must be **local** minute-of-day: DayData.stepsMin and MeterFile's
             * baseMin(local midnight) + index both rely on it. floorMod(epochMin,1440) (UTC
             * minutes) is 8 h off in UTC+8 and breaks the kcal curve and the hike window. */
            ZonedDateTime zt = Instant.ofEpochSecond(epochMin * 60).atZone(zone);
            String date = zt.toLocalDate().toString();
            int minute = zt.getHour() * 60 + zt.getMinute();
            int[] arr = buckets.get(date);
            if (arr == null) {
                arr = new int[1440];
                buckets.put(date, arr);
            }
            arr[minute] += (int) (base + (i < rem ? 1 : 0));
        }
    }

    private static void addSleepSession(SleepSessionRecord r, Snapshot snap) {
        try {
            long s0 = r.getStartTime().toEpochMilli();
            long s1 = r.getEndTime().toEpochMilli();
            if (s1 <= s0 || s1 - s0 > 36 * 3600_000L) return;
            SleepSess sess = new SleepSess(s0, s1, originOf(r));
            snap.hasSleep.put(sess.origin, Boolean.TRUE);
            try {
                for (SleepSessionRecord.Stage st : r.getStages()) {
                    sess.stages.add(new long[]{st.getStartTime().toEpochMilli(),
                            st.getEndTime().toEpochMilli(), st.getStage()});
                }
            } catch (Throwable ignored) { }
            snap.sleeps.add(sess);
        } catch (Throwable t) {
            Log.w(TAG, "sleep session parse failed", t);
        }
    }

    private static void addExerciseSession(ExerciseSessionRecord r, Snapshot snap) {
        try {
            long s0 = r.getStartTime().toEpochMilli();
            long s1 = r.getEndTime().toEpochMilli();
            if (s1 <= s0) return;
            snap.exercises.add(new long[]{s0, s1, r.getExerciseType()});
            snap.hasExercise = true;
        } catch (Throwable t) {
            Log.w(TAG, "exercise session parse failed", t);
        }
    }

    /** Level 1: SpeedRecord point samples bucketed into their local minute (averaged). */
    private static void addSpeedRecord(SpeedRecord r, Snapshot snap) {
        try {
            String origin = originOf(r);
            Map<String, double[]> sum = snap.speedSum.get(origin);
            Map<String, int[]> cnt = snap.speedCnt.get(origin);
            if (sum == null) {
                sum = new HashMap<>();
                snap.speedSum.put(origin, sum);
            }
            if (cnt == null) {
                cnt = new HashMap<>();
                snap.speedCnt.put(origin, cnt);
            }
            ZoneId zone = ZoneId.systemDefault();
            for (SpeedRecord.Sample s : r.getSamples()) {
                double mps = s.getSpeed().getMetersPerSecond();
                if (mps <= 0 || mps > 20) continue;          // noise guard
                ZonedDateTime zt = s.getTime().atZone(zone);
                String date = zt.toLocalDate().toString();
                int minute = zt.getHour() * 60 + zt.getMinute();
                double[] sm = sum.get(date);
                int[] cm = cnt.get(date);
                if (sm == null) {
                    sm = new double[1440];
                    sum.put(date, sm);
                }
                if (cm == null) {
                    cm = new int[1440];
                    cnt.put(date, cm);
                }
                sm[minute] += mps;
                cm[minute] += 1;
            }
        } catch (Throwable t) {
            Log.w(TAG, "speed record parse failed", t);
        }
    }

    /** Level 2: DistanceRecord metres spread over the covered minutes (speed = metres / 60 s). */
    private static void addDistanceRecord(DistanceRecord r, Snapshot snap) {
        try {
            double meters = r.getDistance().getMeters();
            if (meters <= 0) return;
            String origin = originOf(r);
            Map<String, double[]> dist = snap.distByOrigin.get(origin);
            if (dist == null) {
                dist = new HashMap<>();
                snap.distByOrigin.put(origin, dist);
            }
            ZoneId zone = ZoneId.systemDefault();
            long m0 = Math.floorDiv(r.getStartTime().getEpochSecond(), 60);
            long m1 = (r.getEndTime().getEpochSecond() + 59) / 60;
            long n = m1 - m0;
            if (n <= 0 || n > 7 * 1440) return;
            double perMin = meters / n;
            for (long i = 0; i < n; i++) {
                ZonedDateTime zt = Instant.ofEpochSecond((m0 + i) * 60).atZone(zone);
                String date = zt.toLocalDate().toString();
                int minute = zt.getHour() * 60 + zt.getMinute();
                double[] dm = dist.get(date);
                if (dm == null) {
                    dm = new double[1440];
                    dist.put(date, dm);
                }
                dm[minute] += perMin;
            }
        } catch (Throwable t) {
            Log.w(TAG, "distance record parse failed", t);
        }
    }

    /**
     * Level 1 > level 2 merge for one day of the chosen origin: SpeedRecord minute averages
     * win, minutes without one fall back to the distance-derived speed (metres/minute ->
     * cm/s), everything else stays 0 (no locomotion known). Note: gap-filled minutes of the
     * source carry a uniform-assumption speed, not a measured one -- consumers cannot tell
     * them apart, that is the best the pool offers.
     */
    private static int[] buildSpeedCm(Snapshot s, String origin, String date) {
        int[] out = new int[1440];
        boolean any = false;
        Map<String, double[]> sum = s.speedSum.get(origin);
        Map<String, int[]> cnt = s.speedCnt.get(origin);
        if (sum != null && cnt != null) {
            double[] sm = sum.get(date);
            int[] cm = cnt.get(date);
            if (sm != null && cm != null) {
                for (int m = 0; m < 1440; m++) {
                    if (cm[m] > 0) {
                        out[m] = (int) Math.round(sm[m] / cm[m] * 100.0);
                        any = true;
                    }
                }
            }
        }
        Map<String, double[]> dist = s.distByOrigin.get(origin);
        if (dist != null) {
            double[] dm = dist.get(date);
            if (dm != null) {
                for (int m = 0; m < 1440; m++) {
                    if (out[m] > 0 || dm[m] <= 0) continue;
                    out[m] = (int) Math.round(dm[m] * 100.0 / 60.0);
                    if (out[m] > 0) any = true;
                }
            }
        }
        return any ? out : null;
    }

    // ---------------------------------------------------------------- origin choice & apply

    /** Total steps of one origin across the window. */
    private static long totalOf(Map<String, int[]> buckets) {
        long total = 0;
        for (int[] arr : buckets.values()) for (int v : arr) total += v;
        return total;
    }

    /**
     * The user's manual override wins; otherwise the richest source: origins that also write
     * sleep and/or calories outrank pure step counters, then the higher step total wins.
     */
    private static String chooseOrigin(Prefs p, Snapshot s) {
        String override = p.hcOriginOverride();
        if (!override.isEmpty() && s.stepsByOrigin.containsKey(override)) return override;
        String best = null;
        long bestScore = Long.MIN_VALUE;
        for (Map.Entry<String, Map<String, int[]>> e : s.stepsByOrigin.entrySet()) {
            boolean rich = Boolean.TRUE.equals(s.hasSleep.get(e.getKey()))
                    || Boolean.TRUE.equals(s.hasKcal.get(e.getKey()));
            long score = (rich ? 1L << 40 : 0) + totalOf(e.getValue());
            if (score > bestScore) {
                bestScore = score;
                best = e.getKey();
            }
        }
        return best;
    }

    private static String applySnapshot(Context ctx, Prefs p, Snapshot s) {
        ZoneId zone = ZoneId.systemDefault();
        StringBuilder ob = new StringBuilder();
        for (String o : s.stepsByOrigin.keySet()) {
            if (ob.length() > 0) ob.append(",");
            ob.append(o);
        }
        p.setHcOrigins(ob.toString());
        String origin = chooseOrigin(p, s);
        boolean tier2Enabled = p.hcTier2Enabled();
        if (origin == null) {
            /* Nothing to sync (no steps at all): keep the state flags honest anyway. */
            p.setHcTier2Avail(false);
            p.setHcHasExercise(s.hasExercise);
            p.setHcTier2Stale(tier2Enabled);
            p.setHcToday(0, System.currentTimeMillis());
            return null;
        }
        p.setHcOrigin(origin);
        boolean avail = Boolean.TRUE.equals(s.hasSleep.get(origin))
                || Boolean.TRUE.equals(s.hasKcal.get(origin));
        p.setHcTier2Avail(avail);
        p.setHcHasExercise(s.hasExercise);
        boolean tier2 = tier2Enabled && avail;
        p.setHcTier2Stale(tier2Enabled && !avail);

        Map<String, int[]> buckets = s.stepsByOrigin.get(origin);
        Map<String, boolean[]> sleepMasks = tier2
                ? buildSleepMasks(sleepsOf(s, origin), zone)
                : Collections.<String, boolean[]>emptyMap();
        Map<String, List<long[]>> exWindows = buildExerciseWindows(s.exercises, zone);

        String today = DayStore.today();
        int todaySum = 0;
        for (Map.Entry<String, int[]> e : buckets.entrySet()) {
            boolean isToday = e.getKey().equals(today);
            int[] hc = e.getValue();
            int sum = 0;
            for (int v : hc) sum += v;
            DayData d = DayStore.load(ctx, e.getKey());
            if (!isToday) {
                if (d == null) {
                    d = new DayData(e.getKey());
                    d.stepsMin = hc;
                } else if (!tier2 && (d.kcalFromMets || d.sleepMin != null)) {
                    /* Tier 2 was switched off: undo its kcal/mask on days it owned. */
                    d.sleepMin = null;
                    d.kcalFromMets = false;
                    DayStore.applyKcal(d, p, false);
                    DayStore.save(ctx, d);
                    continue;
                } else {
                    continue;                        // past days never overwrite old sensor data
                }
            } else {
                /* HC usually only holds records written after the app was granted access, so
                 * replacing the whole day with HC dropped every step taken before that. Today is
                 * merged instead: minutes before HC's first record of the day keep the sensor
                 * steps, minutes from that record on take HC. Neither period is counted twice.
                 * With no HC record today the sensor data stays as it is. */
                /* A stray one- or two-step record must not count as "HC has started": the
                 * boundary is the first minute with a real amount of steps (falling back to
                 * the first non-zero minute on a very quiet day). */
                int since = -1, firstAny = -1;
                for (int m = 0; m < 1440; m++) {
                    if (hc[m] <= 0) continue;
                    if (firstAny < 0) firstAny = m;
                    if (hc[m] >= 10) { since = m; break; }
                }
                if (since < 0) since = firstAny;
                if (since < 0) continue;
                if (d == null) d = new DayData(e.getKey());
                if (d.stepsSensor == null) d.stepsSensor = d.stepsMin.clone();
                int[] merged = new int[1440];
                sum = 0;
                for (int m = 0; m < 1440; m++) {
                    merged[m] = m < since ? d.stepsSensor[m] : hc[m];
                    sum += merged[m];
                }
                d.stepsMin = merged;
            }
            d.steps = sum;
            /* Speed of the chosen source (SpeedRecord > distance-derived), used by the curve
             * whenever present and by the Tier 2 kcal integral. */
            d.speedCm = buildSpeedCm(s, origin, e.getKey());
            /* Tier 2: real sleep minutes of the chosen source replace the quiet-hours guess.
             * Tier 3 windows (any origin) are always overlaid, Tier 2 switch or not. */
            if (tier2) {
                boolean[] mask = sleepMasks.get(e.getKey());
                if (mask != null) d.sleepMin = mask;
            } else {
                d.sleepMin = null;
            }
            List<long[]> windows = exWindows.get(e.getKey());
            d.exercise.clear();
            if (windows != null) d.exercise.addAll(windows);
            DayStore.ensureAltitude(d);         // steps changed: recompute altitude for the new table
            if (tier2) {
                /* Tier 2 owns this day's kcal: integrated from the METs curve so calories and
                 * the curve can never disagree. applyKcalFromMets marks the day accordingly. */
                DayStore.applyKcalFromMets(d, p, isToday);
            } else {
                if (d.kcalFromMets) d.kcalFromMets = false;   // switch-off: recompute from steps
                DayStore.applyKcal(d, p, isToday);
            }
            DayStore.save(ctx, d);
            if (isToday) todaySum = sum;
        }
        p.setHcToday(todaySum, System.currentTimeMillis());
        return null;
    }

    private static List<SleepSess> sleepsOf(Snapshot s, String origin) {
        List<SleepSess> out = new ArrayList<>();
        for (SleepSess sess : s.sleeps) if (origin.equals(sess.origin)) out.add(sess);
        return out;
    }

    /** Real sleep stage, in the constants of SleepSessionRecord. */
    private static boolean isSleepStage(int stage) {
        return stage == SleepSessionRecord.STAGE_TYPE_SLEEPING
                || stage == SleepSessionRecord.STAGE_TYPE_LIGHT
                || stage == SleepSessionRecord.STAGE_TYPE_DEEP
                || stage == SleepSessionRecord.STAGE_TYPE_REM;
    }

    /**
     * Per-local-day minute masks of one origin's sleep sessions. Minutes inside a sleeping
     * stage are true; awake stages and gaps are false; a session without stage detail is
     * sleeping throughout.
     */
    private static Map<String, boolean[]> buildSleepMasks(List<SleepSess> sessions, ZoneId zone) {
        Map<String, boolean[]> out = new HashMap<>();
        for (SleepSess sess : sessions) {
            long m0 = Math.floorDiv(sess.startMs, 60000L);
            long m1 = Math.floorDiv(sess.endMs + 59999, 60000L);       // exclusive end minute
            long span = m1 - m0;
            if (span <= 0 || span > 36 * 60L) continue;
            for (long em = m0; em < m1; em++) {
                ZonedDateTime zt = Instant.ofEpochMilli(em * 60000L).atZone(zone);
                String date = zt.toLocalDate().toString();
                int minute = zt.getHour() * 60 + zt.getMinute();
                boolean[] mask = out.get(date);
                if (mask == null) {
                    mask = new boolean[1440];
                    out.put(date, mask);
                }
                mask[minute] = sleepAt(sess, em * 60000L);
            }
        }
        return out;
    }

    /** Does the minute starting at ms belong to a sleeping stage? */
    private static boolean sleepAt(SleepSess sess, long ms) {
        if (sess.stages.isEmpty()) return true;
        for (long[] st : sess.stages) {
            if (ms >= st[0] && ms < st[1]) return isSleepStage((int) st[2]);
        }
        return false;                       // inside the session but no stage: treat as awake
    }

    /** METs x 10 and chart tag of an exercise type, in the same units MeterFile carries. */
    private static long[] exerciseProfile(int type) {
        switch (type) {
            case ExerciseSessionRecord.EXERCISE_TYPE_WALKING:
                return new long[]{3200, 3};
            case ExerciseSessionRecord.EXERCISE_TYPE_RUNNING:
                return new long[]{7800, 6};
            case ExerciseSessionRecord.EXERCISE_TYPE_HIKING:
                return new long[]{4500, 3};
            case ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL:
            case ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER:
                return new long[]{6500, 6};
            case ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING:
                return new long[]{8000, 6};
            case ExerciseSessionRecord.EXERCISE_TYPE_BIKING:
            case ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY:
                return new long[]{5500, 2};
            case ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING:
                return new long[]{4000, 2};
            case ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL:
            case ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE:
            case ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE:
                return new long[]{5000, 2};
            default:
                return new long[]{3500, 2};
        }
    }

    /** Split the raw exercise windows into per-local-day minute windows {startMin, endMin, metsX10, tag}. */
    private static Map<String, List<long[]>> buildExerciseWindows(List<long[]> raw, ZoneId zone) {
        Map<String, List<long[]>> out = new HashMap<>();
        for (long[] e : raw) {
            long[] prof = exerciseProfile((int) e[2]);
            long s0 = e[0];
            long s1 = e[1];
            if (s1 - s0 <= 0) continue;
            if (s1 - s0 > 24 * 3600_000L) s1 = s0 + 24 * 3600_000L;    // cap nonsense windows
            long cursor = s0;
            while (cursor < s1) {
                LocalDate ld = Instant.ofEpochMilli(cursor).atZone(zone).toLocalDate();
                long dayEnd = ld.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
                long segEnd = Math.min(s1, dayEnd);
                int startMin = minuteOfMs(cursor, zone);
                int endMin = minuteOfMs(segEnd - 1, zone);              // inclusive end minute
                if (endMin < startMin) endMin = 1439;
                addWindow(out, ld.toString(), new long[]{startMin, endMin, prof[0], prof[1]});
                cursor = segEnd;
            }
        }
        return out;
    }

    private static int minuteOfMs(long ms, ZoneId zone) {
        ZonedDateTime zt = Instant.ofEpochMilli(ms).atZone(zone);
        return zt.getHour() * 60 + zt.getMinute();
    }

    /** Keep the first window; later overlapping ones are dropped so lookups stay unambiguous. */
    private static void addWindow(Map<String, List<long[]>> out, String date, long[] w) {
        List<long[]> list = out.get(date);
        if (list == null) {
            list = new ArrayList<>();
            out.put(date, list);
        }
        for (long[] v : list) {
            if (w[0] <= v[1] && v[0] <= w[1]) return;
        }
        list.add(w);
    }
}
