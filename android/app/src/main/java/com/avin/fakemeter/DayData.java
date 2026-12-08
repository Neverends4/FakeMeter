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
