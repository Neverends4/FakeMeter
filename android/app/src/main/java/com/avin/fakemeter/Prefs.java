package com.avin.fakemeter;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.UUID;

/**
 * Configurable items: only the console IP comes from the user.
 * The port is fixed at 21 with anonymous login (ftpiiu offers nothing else).
 * metabolism / kcal goal / Mii all come from the game -- the app caches them, no input.
 *
 * The console directory is per Wii U account:
 *   /fs/vol/external01/wiiu/fake_meter/users/u<account_id>/
 * The app does not write active.txt; on every appstart the plugin routes with
 * nn::act + Step0.dat.
 */
public class Prefs {

    public static final int GOAL_UNSET = 0xFFFF;
    public static final int PORT = 21;
    /** Taken from Gradle's versionName at build time: bump the version in app/build.gradle only. */
    public static final String APP_VERSION = BuildConfig.VERSION_NAME;
    public static final int SRC_SENSOR = 0;
    public static final int SRC_HC = 1;
    public static final String REMOTE_ROOT = "/fs/vol/external01/wiiu/fake_meter";

    private final SharedPreferences sp;

    public Prefs(Context c) {
        sp = c.getSharedPreferences("fakemeter", Context.MODE_PRIVATE);
    }

    // ---------------- FTP ----------------
    public String host() { return sp.getString("host", ""); }

    public void setHost(String v) {
        sp.edit().putString("host", v).putBoolean("hostSet", !v.isEmpty()).apply();
    }

    public boolean hostSet() { return sp.getBoolean("hostSet", false) && !host().isEmpty(); }

    public int port() { return PORT; }
    public String user() { return ""; }
    public String pass() { return ""; }

    public String usersPath() { return REMOTE_ROOT + "/users"; }
    public String currentPath() { return REMOTE_ROOT + "/current.txt"; }

    // ---------------- current profile ----------------
    /** 8 hex digit account id; empty = no user selected yet. */
    public String selectedAccount() {
        String a = sp.getString("selectedAccount", "");
        a = a == null ? "" : a.trim().toUpperCase();
        if (a.startsWith("U")) a = a.substring(1);
        return a.matches("[0-9A-F]{8}") ? a : "";
    }

    /** When switching users, drop the previous user's metabolism/goal/device id so A never counts as B. */
    public void setSelectedAccount(String account) {
        String a = account == null ? "" : account.trim().toUpperCase();
        if (a.startsWith("U")) a = a.substring(1);
        if (!a.matches("[0-9A-F]{8}")) a = "";
        if (a.equals(selectedAccount())) return;
        sp.edit()
                .putString("selectedAccount", a)
                .putBoolean("personalSynced", false)
                .putInt("metabolism", 0)
                .putInt("goal", GOAL_UNSET)
                .putLong("deviceUserId", 0)
                .putLong("deviceSamuId", 0)
                .putString("selectedName", "")
                .putBoolean("selectedPaired", true)
                .apply();
    }

    public void clearSelectedAccount() { setSelectedAccount(""); }

    public String selectedName() { return sp.getString("selectedName", ""); }

    /** Whether the current account still has a pedometer registered on the SD card; false renders "not paired". */
    public boolean selectedPaired() { return sp.getBoolean("selectedPaired", true); }

    public void setSelectedPaired(boolean v) { sp.edit().putBoolean("selectedPaired", v).apply(); }

    public void setSelectedName(String name) {
        sp.edit().putString("selectedName", name == null ? "" : name).apply();
    }

    public void setSelectedProfile(long saveDataId, long samuId, String name) {
        sp.edit()
                .putLong("selectedSaveDataId", saveDataId)
                .putLong("deviceUserId", saveDataId)
                .putLong("deviceSamuId", samuId)
                .putString("selectedName", name == null ? "" : name)
                .apply();
    }

    public long selectedSaveDataId() { return sp.getLong("selectedSaveDataId", 0); }
    public long deviceUserId() { return sp.getLong("deviceUserId", 0); }
    public long deviceSamuId() { return sp.getLong("deviceSamuId", 0); }

    public void setDeviceIds(long userId, long samuId) {
        sp.edit().putLong("deviceUserId", userId).putLong("deviceSamuId", samuId).apply();
    }

    public String userBase() {
        String a = selectedAccount();
        if (a.isEmpty()) a = "00000000";
        return REMOTE_ROOT + "/users/u" + a;
    }

    /** Full FTP path of the selected user's meter_data.txt. */
    public String remotePath() { return userBase() + "/meter_data.txt"; }

    // ---------------- pushed by the game, cached here ----------------
    /** metabolism; 0 until it has been read from the current user. */
    public int metabolism() { return sp.getInt("metabolism", 0); }

    public void setMetabolism(int v) { sp.edit().putInt("metabolism", v).apply(); }

    public int goal() { return sp.getInt("goal", GOAL_UNSET); }

    public void setGoal(int v) { sp.edit().putInt("goal", v).apply(); }

    public boolean personalSynced() { return sp.getBoolean("personalSynced", false); }

    public void setPersonalSynced(boolean v) { sp.edit().putBoolean("personalSynced", v).apply(); }

    // ---------------- altitude reference ----------------
    /**
     * Geoid offset (m) from WGS84 ellipsoid height to mean sea level. Learned on Android 14+ the
     * first time MSL is available, then reused as "ellipsoid + offset" so start and end stay in one
     * frame. A single frame matters: MSL at the start and ellipsoid at the end would be off by N.
     */
    public float geoidOffset() { return sp.getFloat("geoidOff", 0f); }

    public void setGeoidOffset(float v) {
        if (Math.abs(v - geoidOffset()) < 0.5f) return;   // avoid a disk write on every frame
        sp.edit().putFloat("geoidOff", v).apply();
    }

    // ---------------- step source ----------------
    public int stepSource() { return sp.getInt("stepSource", SRC_SENSOR); }

    public void setStepSource(int v) { sp.edit().putInt("stepSource", v).commit(); }

    // ---------------- HC origin choice and data tiers ----------------
    /** Origins (writing apps) seen in the last HC read, comma-joined. Empty = nothing read yet. */
    public String hcOrigins() { return sp.getString("hcOrigins", ""); }

    public void setHcOrigins(String v) { sp.edit().putString("hcOrigins", v == null ? "" : v).apply(); }

    /** The origin whose steps are used (auto-picked or overridden). Empty = not chosen yet. */
    public String hcOrigin() { return sp.getString("hcOrigin", ""); }

    public void setHcOrigin(String v) { sp.edit().putString("hcOrigin", v == null ? "" : v).apply(); }

    /** Manual origin override; empty = auto (richest source wins). */
    public String hcOriginOverride() { return sp.getString("hcOriginOverride", ""); }

    public void setHcOriginOverride(String v) { sp.edit().putString("hcOriginOverride", v == null ? "" : v).apply(); }

    /** The selected origin also writes sleep and/or activity-calorie records (Tier 2 is possible). */
    public boolean hcTier2Avail() { return sp.getBoolean("hcTier2Avail", false); }

    public void setHcTier2Avail(boolean v) { sp.edit().putBoolean("hcTier2Avail", v).apply(); }

    /** User's Tier 2 switch; effective tier = enabled && avail, otherwise Tier 1. */
    public boolean hcTier2Enabled() { return sp.getBoolean("hcTier2Enabled", false); }

    public void setHcTier2Enabled(boolean v) { sp.edit().putBoolean("hcTier2Enabled", v).apply(); }

    /** Tier 2 was enabled but the records disappeared; the UI shows a warning and Tier 1 is used. */
    public boolean hcTier2Stale() { return sp.getBoolean("hcTier2Stale", false); }

    public void setHcTier2Stale(boolean v) { sp.edit().putBoolean("hcTier2Stale", v).apply(); }

    /** ExerciseSessionRecord exists somewhere in the pool (Tier 3 windows are applied silently). */
    public boolean hcHasExercise() { return sp.getBoolean("hcHasExercise", false); }

    public void setHcHasExercise(boolean v) { sp.edit().putBoolean("hcHasExercise", v).apply(); }

    // ---------------- launcher icon: 0 follow the system language, 1 Chinese, 2 English ----------------
    public int iconMode() { return sp.getInt("iconMode", 0); }

    public void setIconMode(int v) { sp.edit().putInt("iconMode", v).commit(); }

    // ---------------- theme: 0 green, 1 black (#383C41), 2 red (#FB7D77); see Ui.applyTheme ----------------
    public int theme() { return sp.getInt("theme", Ui.THEME_GREEN); }

    public void setTheme(int v) { sp.edit().putInt("theme", v).commit(); }

    // ---------------- today's steps from both sources ----------------
    public int sensorSteps() { return sp.getInt("sensorSteps", 0); }
    public String sensorStepsDate() { return sp.getString("sensorStepsDate", ""); }
    public void addSensorSteps(String date, int delta) {
        int base = date.equals(sensorStepsDate()) ? sensorSteps() : 0;
        sp.edit().putInt("sensorSteps", base + delta).putString("sensorStepsDate", date).apply();
    }

    public int hcTodaySteps() { return sp.getInt("hcTodaySteps", 0); }
    public long hcReadAt() { return sp.getLong("hcReadAt", 0); }
    public void setHcToday(int steps, long at) {
        sp.edit().putInt("hcTodaySteps", steps).putLong("hcReadAt", at).apply();
    }

    // ---------------- step baseline ----------------
    public long stepCum() { return sp.getLong("stepCum", -1); }
    public void setStepCum(long v) { sp.edit().putLong("stepCum", v).apply(); }

    public long stepAt() { return sp.getLong("stepAt", 0); }
    public void setStepAt(long v) { sp.edit().putLong("stepAt", v).apply(); }

    // ---------------- file revision (A') ----------------
    public long rev() { return sp.getLong("rev", 0); }
    public void setRev(long v) { sp.edit().putLong("rev", v).apply(); }

    public long lastSync() { return sp.getLong("lastSync", 0); }
    public void setLastSync(long v) { sp.edit().putLong("lastSync", v).apply(); }

    // ---------------- phone identity (simple owner lock) ----------------
    public String phoneId() {
        String v = sp.getString("phoneId", "");
        if (v.isEmpty()) {
            v = UUID.randomUUID().toString();
            sp.edit().putString("phoneId", v).apply();
        }
        return v;
    }

    public String phoneName() {
        String v = Build.MODEL;
        return v == null || v.trim().isEmpty() ? "Android" : v.trim();
    }
}
