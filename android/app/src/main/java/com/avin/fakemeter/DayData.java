package com.avin.fakemeter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** One day of data: steps, kcal, per-minute deltas, hike ranges. */
public class DayData {

    public String date;              // YYYY-MM-DD
    public int steps;
    public int kcal;
    public int[] stepsMin = new int[1440];
    /**
     * Sleep minutes from a Health Connect sleep session of the selected data source (Tier 2).
     * Null = no real sleep data; the chart falls back to the quiet-hours heuristic.
     * Minutes where an awake stage covers the minute are false (grey rest band still applies
     * through the quiet-hours check being skipped -- see MeterFile.minute).
     */
    public boolean[] sleepMin;
    /** Exercise windows (Tier 3): {startMinute, endMinute(inclusive), mets x 10, tag}. */
    public final List<long[]> exercise = new ArrayList<>();
    /**
     * Minute-average speed in cm/s from the selected data source: Health Connect SpeedRecord
     * samples (GB writes minute averages from distance differencing) or, failing those,
     * DistanceRecord metres spread over the record interval (metres/minute -> cm/s). Null =
     * no speed data. Minutes below 50 cm/s are treated as "no locomotion" by consumers.
     */
    public int[] speedCm;
    /** kcal was integrated from the METs curve (Tier 2); DayStore.applyKcal must not overwrite it. */
    public boolean kcalFromMets;
    /**
     * Sensor-only copy of {@link #stepsMin}, null until the day first gets sensor steps. In
     * Health Connect mode {@code stepsMin} becomes "sensor minutes before the first HC record
     * + HC minutes after it", so the sensor part has to be kept somewhere; see
     * HealthConnectSource.apply and DayStore.addSteps.
     */
    public int[] stepsSensor;
    public int[] dz = new int[1440];
    public boolean altBuilt;
    public int altV;               // altitude algorithm version; below DayStore.ALT_V it is recomputed
    public int altSteps;           // steps when dz was generated; rebuild when steps differ

    /**
     * Version of the minute-bucket semantics. 2 = the index of {@code stepsMin} is **local** minute-of-day.
     * 1 and earlier used UTC minute-of-day, 8 h off in UTC+8 -- see DayStore.migrateToLocalMinutes.
     */
    public static final int MV_LOCAL_MINUTES = 2;
    public int mv = MV_LOCAL_MINUTES;

    /** Segment b: {startMinute, endMinute, dh, startAlt, endAlt, startEpochMs, endEpochMs}.
     *  endEpochMs==0 means only the start point was recorded; legacy 3-element saves use endEpochMs=1. */
    public final List<long[]> hikes = new ArrayList<>();

    public DayData(String date) {
        this.date = date;
    }

    public JSONObject toJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("date", date);
        o.put("steps", steps);
        o.put("kcal", kcal);
        o.put("alt", altBuilt);
        o.put("altV", altV);
        o.put("altSteps", altSteps);
        o.put("mv", mv);
        o.put("sm", toArray(stepsMin));
        if (stepsSensor != null) o.put("ss", toArray(stepsSensor));
        if (sleepMin != null) {
            int[] sl = new int[1440];
            for (int m = 0; m < 1440; m++) sl[m] = sleepMin[m] ? 1 : 0;
            o.put("sl", toArray(sl));
        }
        if (!exercise.isEmpty()) {
            JSONArray ex = new JSONArray();
            for (long[] w : exercise) {
                JSONArray a = new JSONArray();
                for (long v : w) a.put(v);
                ex.put(a);
            }
            o.put("ex", ex);
        }
        o.put("kfm", kcalFromMets);
        if (speedCm != null) o.put("sc", toArray(speedCm));
        o.put("dz", toArray(dz));
        JSONArray hs = new JSONArray();
        for (long[] h : hikes) {
            JSONArray a = new JSONArray();
            for (long v : h) a.put(v);
            hs.put(a);
        }
        o.put("hikes", hs);
        return o;
    }

    private static JSONArray toArray(int[] a) {
        JSONArray arr = new JSONArray();
        for (int v : a) arr.put(v);
        return arr;
    }

    public static DayData fromJson(JSONObject o) throws Exception {
        DayData d = new DayData(o.getString("date"));
        d.steps = o.optInt("steps");
        d.kcal = o.optInt("kcal");
        d.altBuilt = o.optBoolean("alt", false);
        d.altV = o.optInt("altV", 0);
        d.altSteps = o.optInt("altSteps", 0);
        d.mv = o.optInt("mv", 1);          // missing field = legacy save, treat as v1
        JSONArray sm = o.optJSONArray("sm");
        JSONArray dz = o.optJSONArray("dz");
        if (sm != null) for (int i = 0; i < Math.min(1440, sm.length()); i++) d.stepsMin[i] = sm.getInt(i);
        JSONArray ss = o.optJSONArray("ss");
        if (ss != null) {
            d.stepsSensor = new int[1440];
            for (int i = 0; i < Math.min(1440, ss.length()); i++) d.stepsSensor[i] = ss.getInt(i);
        }
        JSONArray sl = o.optJSONArray("sl");
        if (sl != null) {
            d.sleepMin = new boolean[1440];
            for (int i = 0; i < Math.min(1440, sl.length()); i++) d.sleepMin[i] = sl.getInt(i) != 0;
        }
        JSONArray ex = o.optJSONArray("ex");
        if (ex != null) {
            for (int i = 0; i < ex.length(); i++) {
                JSONArray a = ex.getJSONArray(i);
                long[] w = new long[Math.min(4, a.length())];
                for (int j = 0; j < w.length; j++) w[j] = a.getLong(j);
                if (w.length == 4) d.exercise.add(w);
            }
        }
        d.kcalFromMets = o.optBoolean("kfm", false);
        JSONArray sc = o.optJSONArray("sc");
        if (sc != null) {
            d.speedCm = new int[1440];
            for (int i = 0; i < Math.min(1440, sc.length()); i++) d.speedCm[i] = sc.getInt(i);
        }
        if (dz != null) for (int i = 0; i < Math.min(1440, dz.length()); i++) d.dz[i] = dz.getInt(i);
        JSONArray hs = o.optJSONArray("hikes");
        if (hs != null) {
            for (int i = 0; i < hs.length(); i++) {
                JSONArray a = hs.getJSONArray(i);
                long[] h = new long[8];
                for (int j = 0; j < Math.min(8, a.length()); j++) h[j] = a.getLong(j);
                if (a.length() <= 3) h[6] = 1;      // legacy save: consider it finished
                d.hikes.add(h);
            }
        }
        return d;
    }
}
