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
import androidx.health.connect.client.records.StepsRecord;
import androidx.health.connect.client.request.ReadRecordsRequest;
import androidx.health.connect.client.response.ReadRecordsResponse;
import androidx.health.connect.client.time.TimeRangeFilter;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlin.jvm.JvmClassMappingKt;

/**
 * Health Connect step source: reads StepsRecord for a time range and spreads it into
 * per-minute buckets. Today is overwritten from HC (old sensor deltas are dropped); past
 * days are only gap-filled. The API is suspend-based, so from Java we pass a Continuation
 * and resumeWith receives either the value or Result.Failure.
 */
public class HealthConnectSource {

    private static final String TAG = "FakeMeterHC";
    public static final String READ_STEPS = HealthPermission.READ_STEPS;
    private static final Handler UI = new Handler(Looper.getMainLooper());

    public interface Cb {
        /** error == null means success; "perm" means not granted; otherwise a readable message. */
        void onDone(String error);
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
        try {
            it = PermissionController.createRequestPermissionResultContract()
                    .createIntent(a, Collections.singleton(READ_STEPS));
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

    /** Read the last 7 days of StepsRecord and persist them; callback on the main thread. */
    public static void refresh(Context ctx, Prefs p, Cb cb) {
        if (p.stepSource() != Prefs.SRC_HC) {
            UI.post(() -> cb.onDone(null));
            return;
        }
        readBuckets(ctx, (buckets, err) -> {
            if (err != null) {
                cb.onDone(err);
                return;
            }
            cb.onDone(apply(ctx, p, buckets));
        });
    }

    public interface TodayCb {
        /** steps = today's HC steps; error == null success, "perm" not granted, else readable. */
        void onDone(int steps, String error);
    }

    /** For the settings page: read today's total only, never write DayStore (sensor mode stays intact). */
    public static void queryToday(Context ctx, Prefs p, TodayCb cb) {
        readBuckets(ctx, (buckets, err) -> {
            if (err != null) {
                cb.onDone(0, err);
                return;
            }
            int[] arr = buckets.get(DayStore.today());
            int sum = 0;
            if (arr != null) for (int v : arr) sum += v;
            p.setHcToday(sum, System.currentTimeMillis());
            cb.onDone(sum, null);
        });
    }

    private interface BucketsCb {
        void onDone(Map<String, int[]> buckets, String error);
    }

    private static void readBuckets(Context ctx, BucketsCb cb) {
        if (!available(ctx)) {
            UI.post(() -> cb.onDone(null, Str.r(R.string.hc_health_connect_is_unavailable_requires_and)));
            return;
        }
        HealthConnectClient client;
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
        Map<String, int[]> buckets = new HashMap<>();
        try {
            readPage(client, start, end, null, buckets, cb);
        } catch (Throwable t) {
            Log.w(TAG, "readRecords launch failed", t);
            UI.post(() -> cb.onDone(null, Str.r(R.string.hc_health_connect_read_failed)
                    + t.getClass().getSimpleName() + " " + t.getMessage()));
        }
    }

    private static void readPage(HealthConnectClient client, Instant start, Instant end,
                                 String pageToken, Map<String, int[]> buckets, BucketsCb cb) {
        ReadRecordsRequest<StepsRecord> req = new ReadRecordsRequest<>(
                JvmClassMappingKt.getKotlinClass(StepsRecord.class),
                TimeRangeFilter.between(start, end),
                Collections.emptySet(), true, 1000, pageToken);
        client.readRecords(req, new Continuation<ReadRecordsResponse<StepsRecord>>() {
            @Override
            public CoroutineContext getContext() {
                return EmptyCoroutineContext.INSTANCE;
            }

            @Override
            public void resumeWith(Object result) {
                if (result instanceof kotlin.Result.Failure) {
                    Throwable t = ((kotlin.Result.Failure) result).exception;
                    Log.w(TAG, "readRecords failed", t);
                    String msg = t instanceof SecurityException
                            ? "perm" : Str.r(R.string.hc_health_connect_read_failed) + t.getMessage();
                    UI.post(() -> cb.onDone(null, msg));
                    return;
                }
                @SuppressWarnings("unchecked")
                ReadRecordsResponse<StepsRecord> resp =
                        (ReadRecordsResponse<StepsRecord>) result;
                for (StepsRecord r : resp.getRecords()) addRecord(r, buckets);
                String next = resp.getPageToken();
                if (next != null) {
                    try {
                        readPage(client, start, end, next, buckets, cb);
                    } catch (Throwable t) {
                        UI.post(() -> cb.onDone(null, Str.r(R.string.hc_health_connect_paging_failed) + t.getMessage()));
                    }
                    return;
                }
                UI.post(() -> cb.onDone(buckets, null));
            }
        });
    }

    /** Spread one record's steps over the minutes it covers [start,end), splitting across midnight. */
    private static void addRecord(StepsRecord r, Map<String, int[]> buckets) {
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
            java.time.ZonedDateTime zt = Instant.ofEpochSecond(epochMin * 60).atZone(zone);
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

    private static String apply(Context ctx, Prefs p, Map<String, int[]> buckets) {
        String today = DayStore.today();
        int todaySum = 0;
        for (Map.Entry<String, int[]> e : buckets.entrySet()) {
            boolean isToday = e.getKey().equals(today);
            int[] hc = e.getValue();
            int sum = 0;
            for (int v : hc) sum += v;
            DayData d = DayStore.load(ctx, e.getKey());
            if (!isToday) {
                if (d == null) d = new DayData(e.getKey());
                else continue;                       // past days never overwrite old sensor data
                d.stepsMin = hc;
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
            DayStore.ensureAltitude(d);         // steps changed: recompute altitude for the new table
            DayStore.applyKcal(d, p, isToday);
            DayStore.save(ctx, d);
            if (isToday) todaySum = sum;
        }
        p.setHcToday(todaySum, System.currentTimeMillis());
        return null;
    }
}