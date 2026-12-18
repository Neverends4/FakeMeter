package com.avin.fakemeter;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** FTP interaction: scan console users, pick a profile, fetch personal/Mii, upload meter_data.txt. */
public class SyncManager {

    private static final String TAG = "FakeMeterSync";

    public interface L {
        void onProgress(String msg);
        void onDone(boolean ok, String msg);
    }

    public interface P {
        void onDone(List<Profile> profiles, String error);
    }

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final int MAX_TRY = 6;
    private static final Pattern USER_DIR = Pattern.compile("^u([0-9A-Fa-f]{8})/?$");

    private static void post(L l, String s) {
        if (l != null) UI.post(() -> l.onProgress(s));
    }

    private static void finish(L l, boolean ok, String s) {
        if (l != null) UI.post(() -> l.onDone(ok, s));
    }

    private static void profilesDone(P cb, List<Profile> profiles, String error) {
        if (cb != null) UI.post(() -> cb.onDone(profiles, error));
    }

    // ------------------------------------------------------------ connection test
    /** One shot: green on success, red on failure, never poll in the background. */
    public static void test(Context ctx, Prefs p, L l) {
        POOL.execute(() -> {
            post(l, Str.r(R.string.sync_connecting_to) + p.host() + ":" + Prefs.PORT + " …");
            long t0 = System.currentTimeMillis();
            try (FtpClient ftp = new FtpClient(p.host(), Prefs.PORT, 8000)) {
                ftp.connect();
                ftp.login(p.user(), p.pass());
                List<Profile> list = scanProfiles(ctx, p, ftp);
                finish(l, true, Str.r(R.string.sync_connected));
            } catch (Exception e) {
                finish(l, false, classify(e, System.currentTimeMillis() - t0));
            }
        });
    }

    // ------------------------------------------------------------ user scan
    public static void listProfiles(Context ctx, Prefs p, P cb) {
        POOL.execute(() -> {
            long t0 = System.currentTimeMillis();
            try (FtpClient ftp = new FtpClient(p.host(), Prefs.PORT, 10000)) {
                ftp.connect();
                ftp.login(p.user(), p.pass());
                List<Profile> list = scanProfiles(ctx, p, ftp);
                profilesDone(cb, list, null);
            } catch (Exception e) {
                profilesDone(cb, new ArrayList<>(), classify(e, System.currentTimeMillis() - t0));
            }
        });
    }

    /** Scan users/uXXXXXXXX; current.txt marks the console's current user; Mii names are display only. */
    private static List<Profile> scanProfiles(Context ctx, Prefs p, FtpClient ftp) throws IOException {
        Map<String, Profile> map = new TreeMap<>();
        List<String> raw = ftp.list(p.usersPath());
        for (String line : raw) {
            String account = accountFromListLine(line);
            /* 00000000 is the console's default-user placeholder, never a real player */
            if (account == null || "00000000".equals(account) || map.containsKey(account)) continue;
            Profile pf = readProfile(ftp, account);
            pf.accountId = account;
            map.put(account, pf);
        }

        String current = readCurrentAccount(ftp, p);
        List<Profile> out = new ArrayList<>(map.values());
        for (Profile pf : out) {
            pf.current = pf.accountId.equals(current);
            /* Piggyback the Mii download on the user scan: previously only "select this user and
             * fetch" downloaded it, so a freshly paired account showed up as "?" in the
             * picker and users thought pairing had failed. 8 x 400 B, and skipped when the
             * 8 blocks are already local, so the cost is negligible. */
            if (pf.paired) prefetchMii(ctx, ftp, pf.accountId);
        }
        out.sort(Comparator.comparing((Profile x) -> !x.current)
                .thenComparing(x -> x.accountId));
        return out;
    }

    private static String accountFromListLine(String line) {
        if (line == null) return null;
        String t = line.trim();
        if (t.isEmpty() || t.startsWith("total")) return null;
        String[] parts = t.split("\\s+");
        String name = parts[parts.length - 1];
        Matcher m = USER_DIR.matcher(name);
        if (!m.matches()) return null;
        return m.group(1).toUpperCase(Locale.US);
    }

    private static Profile readProfile(FtpClient ftp, String account) {
        Profile pf = new Profile();
        pf.accountId = account;
        String base = Prefs.REMOTE_ROOT + "/users/u" + account;

        byte[] pj = safeHead(ftp, base + "/profile.json", 1024);
        if (pj.length > 0) {
            try {
                JSONObject o = new JSONObject(new String(pj, StandardCharsets.UTF_8));
                pf.saveDataId = jsonLong(o, "save_data_id");
                pf.samuId = jsonLong(o, "samu_id");
                pf.name = o.optString("mii_name", "");
            } catch (Exception ignored) {
            }
        }

        byte[] ids = safeHead(ftp, base + "/ids.bin", 16);
        pf.paired = false;                       // no ids.bin = never paired (or already wiped)
        if (ids.length >= 9) {
            long uid = be32(ids, 0);
            long sid = be32(ids, 4);
            /* After "delete pedometer" / "unpair" the plugin writes ids.bin as 9xFF: an explicit unpaired signal. */
            pf.paired = !(uid == 0xFFFFFFFFL && sid == 0xFFFFFFFFL);
            if (uid != 0xFFFFFFFFL) pf.saveDataId = uid;
            if (sid != 0xFFFFFFFFL) pf.samuId = sid;
        }

        /* pairstate.bin (plugin >= three-state build) is authoritative: it also knows about
         * *physical* meters, which have no ids.bin on our side at all.
         * 0 = not paired, 1 = physical meter paired, 2 = fake meter paired. */
        byte[] ps = safeHead(ftp, base + "/pairstate.bin", 4);
        if (ps.length >= 1) {
            int st = ps[0] & 0xFF;
            pf.paired = st != 0;
            pf.physical = st == 1;
        }

        byte[] info = safeHead(ftp, base + "/miiinfo.bin", 128);
        String nm = parseMiiName(info);
        if (!nm.isEmpty()) pf.name = nm;
        pf.banks = countBanks(ftp, base);
        return pf;
    }

    private static String readCurrentAccount(FtpClient ftp, Prefs p) {
        byte[] cur = safeHead(ftp, p.currentPath(), 512);
        if (cur.length == 0) return "";
        String s = new String(cur, StandardCharsets.UTF_8);
        long v = parseLongKeyHex(s, "account_id=");
        return v <= 0 ? "" : String.format(Locale.US, "%08X", v);
    }

    private static int countBanks(FtpClient ftp, String base) {
        try {
            List<String> raw = ftp.list(base + "/mii");
            int n = 0;
            for (String line : raw) {
                String t = line.trim();
                if (t.matches(".*bank[0-7]\\.bin/?$")) n++;
            }
            return Math.min(8, n);
        } catch (Exception e) {
            return 0;
        }
    }

    /** Copy an account's 8 Mii blocks into the local cache (skip what is there). Absolute paths, cwd untouched. */
    private static void prefetchMii(Context ctx, FtpClient ftp, String account) {
        if (account == null || account.isEmpty()) return;
        if (MiiBank.countLocal(ctx, account) >= 8) return;
        String base = Prefs.REMOTE_ROOT + "/users/u" + account;
        for (int i = 0; i < 8; i++) {
            try {
                byte[] b = ftp.head(base + "/mii/bank" + i + ".bin", 400);
                if (b.length == 400) MiiBank.write(ctx, account, i, b);
            } catch (Exception ignored) {
            }
        }
    }

    // ------------------------------------------------------------ fetch profile
    public static void pullProfile(Context ctx, Prefs p, L l) {
        POOL.execute(() -> {
            post(l, Str.r(R.string.sync_reading_profile_from_console));
            long t0 = System.currentTimeMillis();
            try (FtpClient ftp = new FtpClient(p.host(), Prefs.PORT, 10000)) {
                ftp.connect();
                ftp.login(p.user(), p.pass());
                boolean gotPersonal = fetchExtras(ctx, p, ftp, true);
                int banks = MiiBank.countLocal(ctx, p.selectedAccount());
                if (!gotPersonal || !p.personalSynced()) {
                    throw new IOException(Str.ERR_MISSING_PROFILE + Str.r(R.string.sync_the_console_has_not_completed_its_first_pa));
                }
                if (banks < 8) {
                    throw new IOException(Str.r(R.string.sync_8_blocks, Str.ERR_MII_INCOMPLETE, banks));
                }
                finish(l, true, Str.r(R.string.sync_got) + who(p) + Str.r(R.string.sync_metabolism) + p.metabolism() + Str.r(R.string.sync_mii_8_8));
            } catch (Exception e) {
                String m = e.getMessage();
                if (m != null && (m.startsWith(Str.ERR_MISSING_PROFILE) || m.startsWith(Str.ERR_MII_INCOMPLETE)
                        || m.startsWith(Str.ERR_BOUND_PREFIX))) {
                    finish(l, false, m);
                } else {
                    finish(l, false, classify(e, System.currentTimeMillis() - t0));
                }
            }
        });
    }

    // ------------------------------------------------------------ upload
    public static void upload(Context ctx, Prefs p, L l) {
        POOL.execute(() -> {
            if (p.selectedAccount().isEmpty()) {
                finish(l, false, Str.r(R.string.sync_select_a_console_user_first));
                return;
            }

            // 1) fetch the profile first: metabolism must come from the current user, not a stale cache
            post(l, Str.r(R.string.sync_connecting_to) + p.host() + ":" + Prefs.PORT + " …");
            String pullErr = null;
            long tp = System.currentTimeMillis();
            try (FtpClient ftp = new FtpClient(p.host(), Prefs.PORT, 10000)) {
                ftp.connect();
                ftp.login(p.user(), p.pass());
                post(l, Str.r(R.string.sync_reading_profile_from_console));
                fetchExtras(ctx, p, ftp, false);
            } catch (Exception e) {
                String m = e.getMessage();
                if (m != null && m.startsWith(Str.ERR_BOUND_PREFIX)) {
                    finish(l, false, m);       // owner lock: a stale cache must not bypass it
                    return;
                }
                pullErr = classify(e, System.currentTimeMillis() - tp);
            }
            if (!p.personalSynced() || p.deviceUserId() == 0 || p.deviceSamuId() == 0) {
                finish(l, false, Str.r(R.string.sync_fetch_the_current_user_s_profile_from_the)
                        + (pullErr == null ? "" : "（" + pullErr + "）"));
                return;
            }

            // 2) metabolism changed: recompute today + the last 6 days, then build the payload
            DayStore.recomputeAll(ctx, p);
            byte[] data;
            try {
                data = MeterFile.build(ctx, p).getBytes(StandardCharsets.UTF_8);
            } catch (Exception e) {
                finish(l, false, e.getMessage() == null ? Str.r(R.string.sync_failed_to_build_meter_data) : e.getMessage());
                return;
            }

            String last = Str.r(R.string.sync_upload_failed);
            for (int attempt = 1; attempt <= MAX_TRY; attempt++) {
                post(l, attempt == 1 ? Str.r(R.string.sync_uploading) + (data.length / 1024) + " KB…"
                        : Str.r(R.string.sync_retry) + attempt + Str.r(R.string.sync_text));
                long t0 = System.currentTimeMillis();
                String stage = Str.r(R.string.sync_connect);
                try (FtpClient ftp = new FtpClient(p.host(), Prefs.PORT, 10000)) {
                    ftp.connect();
                    ftp.login(p.user(), p.pass());
                    String base = p.userBase();
                    String abs = p.remotePath();
                    String name = "meter_data.txt";
                    boolean rel = false;
                    String used = abs;
                    stage = "CWD";
                    try {
                        ftp.cwd(base);
                        rel = true;
                        used = name;
                    } catch (IOException ignored) {
                        Log.w(TAG, "CWD failed, fallback absolute: " + base);
                    }

                    Log.i(TAG, "upload path=" + abs + " bytes=" + data.length + " rel=" + rel);
                    stage = "STOR";
                    if (rel) {
                        try {
                            ftp.stor(name, data);
                        } catch (IOException e) {
                            Log.w(TAG, "relative STOR failed, retry absolute", e);
                            ftp.stor(abs, data);
                            used = abs;
                            rel = false;
                        }
                    } else {
                        ftp.stor(abs, data);
                    }

                    stage = "SIZE";
                    long size = -1;
                    IOException sizeErr = null;
                    for (int i = 0; i < 3; i++) {
                        try {
                            size = ftp.size(used);
                        } catch (IOException e) {
                            try {
                                size = ftp.size(abs);
                            } catch (IOException e2) {
                                sizeErr = e2;
                            }
                        }
                        if (size == data.length) break;
                        if (i < 2) {
                            try { Thread.sleep(250); } catch (InterruptedException ignored) { }
                        }
                    }
                    if (size != data.length) {
                        throw new IOException(Str.ERR_SIZE_CHECK + ": " + size + " != " + data.length
                                + "（" + abs + "）"
                                + (sizeErr == null ? "" : " / " + sizeErr.getMessage()));
                    }
                    stage = "HEAD";
                    byte[] head;
                    try {
                        head = ftp.head(used, 128);
                    } catch (IOException e) {
                        head = ftp.head(abs, 128);
                    }
                    String h = new String(head, StandardCharsets.UTF_8);
                    if (!h.contains("rev=")) throw new IOException(Str.ERR_HEADER_CHECK + ": " + h + Str.r(R.string.sync_text_2) + abs + Str.r(R.string.hike_text));

                    // Success is reported before the refresh: the user hears the chime right
                    // after the upload, the profile refresh below is a silent side effect.
                    p.setLastSync(System.currentTimeMillis());
                    finish(l, true, Str.r(R.string.sync_data_uploaded));

                    // The upload already passed STOR/SIZE/HEAD; refreshing Mii/goal is a side
                    // effect and must not turn "file uploaded" into a failure.
                    try {
                        fetchExtras(ctx, p, ftp, false);
                    } catch (Exception e) {
                        Log.w(TAG, "post-upload fetchExtras failed (ignored)", e);
                    }
                    return;
                } catch (Exception e) {
                    last = stage + "：" + classify(e, System.currentTimeMillis() - t0)
                            + Str.r(R.string.sync_target) + p.remotePath() + Str.r(R.string.hike_text);
                    Log.e(TAG, "upload attempt " + attempt + " failed: " + p.remotePath(), e);
                    if (last.contains(Str.ERR_FTP_OFF) || last.contains(Str.ERR_AUTH)
                            || last.contains(Str.ERR_BOUND_PREFIX)) break;
                }
                if (attempt < MAX_TRY) sleep(attempt);
            }
            finish(l, false, last);
        });
    }

    // ------------------------------------------------------------ read one profile
    /** Read ids/personal/mii/miiinfo/owner; returns whether personal was read.
     *  full=false keeps the call to the minimum the upload needs (ids, personal, owner):
     *  each ftp head is a PASV round trip, and 8 mii banks + miiinfo turned the quiet
     *  phase before the first progress message into a 5+ second wait. */
    private static boolean fetchExtras(Context ctx, Prefs p, FtpClient ftp, boolean full) throws IOException {
        String account = p.selectedAccount();
        if (account.isEmpty()) throw new IOException(Str.r(R.string.sync_no_console_user_selected));
        String base = p.userBase();
        boolean gotPersonal = false;
        boolean rel = false;
        try {
            ftp.cwd(base);
            rel = true;
        } catch (IOException e) {
            Log.w(TAG, "fetch CWD failed, use absolute: " + base);
        }

        /* A physical pedometer has no fake-meter artefacts: no ids.bin/personal.bin, and
         * nothing to upload. Fail fast with the correct explanation. ERR_MISSING_PROFILE
         * prefix = business state (FTP works), not a connection failure. */
        byte[] ps = safeHead(ftp, relPath(rel, base, "pairstate.bin"), 4);
        if (ps.length >= 1 && (ps[0] & 0xFF) == 1) {
            throw new IOException(Str.ERR_MISSING_PROFILE + Str.r(R.string.sync_physical_meter_selected));
        }

        byte[] ids = ftp.head(relPath(rel, base, "ids.bin"), 16);
        if (ids.length >= 9) {
            long uid = be32(ids, 0);
            long sid = be32(ids, 4);
            if (uid == 0xFFFFFFFFL || sid == 0xFFFFFFFFL) {
                p.setSelectedPaired(false);      // the main screen title follows and shows "not paired"
                /* ERR_MISSING_PROFILE prefix: a pairing state, not an FTP failure -- the user
                 * list was just read over the same connection. */
                throw new IOException(Str.ERR_MISSING_PROFILE + Str.r(R.string.sync_this_user_has_not_paired_a_pedometer_yet));
            }
            p.setSelectedPaired(true);
            p.setDeviceIds(uid, sid);
            p.setSelectedProfile(uid, sid, p.selectedName());
        }

        /* Prefer the raw 15 B PersonalData: byte0=metabolism(u8), byte2..3=goal, byte13..14=avg_kcal. */
        try {
            byte[] raw = ftp.head(relPath(rel, base, "personal.bin"), 32);
            if (raw.length >= 15) {
                int met = raw[0] & 0xFF;
                /* Layout verified against the real meter capture (0x85 SetPersonalData):
                 * byte0 metabolism, byte1..2 daily calorie goal (BE, 0xFFFF when unset),
                 * byte13..14 avg. The old u16(raw, 2) read across the goal's low byte
                 * and the first 0xFF flag (0xB2FF=45823) -- one byte off. */
                int goal = u16(raw, 1);
                if (met > 0 && met <= 254) {
                    p.setMetabolism(met);
                    if (goal > 0 && goal < 0xFFFF) p.setGoal(goal);   /* 0xFFFF = game has no goal set */
                    p.setPersonalSynced(true);
                    gotPersonal = true;
                }
            }
        } catch (Exception ignored) {
        }

        if (!gotPersonal) {
            try {
                byte[] per = ftp.head(relPath(rel, base, "personal.txt"), 2048);   // legacy fallback
                if (per.length > 0) {
                    String s = new String(per, StandardCharsets.UTF_8);
                    int met = parseIntKey(s, "metabolism=");
                    int goal = parseIntKey(s, "calorie_goal=");
                    if (met > 0 && met <= 254) p.setMetabolism(met);
                    if (goal >= 0) p.setGoal(goal);
                    p.setPersonalSynced(true);
                    gotPersonal = true;
                }
            } catch (Exception ignored) {
            }
        }

        /* Mii blocks only matter for the first fetch of a user; skip what is already local,
         * otherwise every sync pays 8 PASV round trips for data that never changes. */
        if (full && MiiBank.countLocal(ctx, account) < 8) {
            for (int i = 0; i < 8; i++) {
                try {
                    byte[] b = ftp.head(relPath(rel, base, "mii/bank" + i + ".bin"), 400);
                    if (b.length == 400) MiiBank.write(ctx, account, i, b);
                } catch (Exception ignored) {
                }
            }
        }

        if (full) {
            try {
                byte[] info = ftp.head(relPath(rel, base, "miiinfo.bin"), 128);
                String nm = parseMiiName(info);
                if (!nm.isEmpty()) p.setSelectedName(nm);
            } catch (Exception ignored) {
            }
        }

        ensureOwner(p, ftp, base, rel);
        /* When metabolism changes, historical kcal must be recomputed immediately: kcal is a
         * stored value and only the pre-upload recomputeAll used to fix it, so a day whose
         * met had once been zeroed kept showing the old value (0). */
        if (gotPersonal) DayStore.recomputeAll(ctx, p);
        return gotPersonal;
    }

    // ------------------------------------------------------------ rebind
    /** Take over the owner lock: after the user confirms the conflict dialog, overwrite owner.json.
     *  The key is a per-install UUID: reinstall / clear data / new phone all change it. */
    public static void rebind(Context ctx, Prefs p, L l) {
        POOL.execute(() -> {
            if (p.selectedAccount().isEmpty()) {
                finish(l, false, Str.r(R.string.sync_select_a_console_user_first));
                return;
            }
            post(l, Str.r(R.string.sync_rebinding));
            long t0 = System.currentTimeMillis();
            try (FtpClient ftp = new FtpClient(p.host(), Prefs.PORT, 10000)) {
                ftp.connect();
                ftp.login(p.user(), p.pass());
                String base = p.userBase();
                boolean rel = false;
                try {
                    ftp.cwd(base);
                    rel = true;
                } catch (IOException ignored) {
                }
                JSONObject o = new JSONObject();
                o.put("phone_id", p.phoneId());
                o.put("phone_name", p.phoneName());
                o.put("bound_at", System.currentTimeMillis() / 1000L);
                ftp.stor(relPath(rel, base, "owner.json"),
                        (o.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                finish(l, true, Str.r(R.string.sync_rebound_to_this_phone) + p.phoneName() + Str.r(R.string.hike_text));
            } catch (Exception e) {
                finish(l, false, classify(e, System.currentTimeMillis() - t0));
            }
        });
    }

    /** Simple owner lock: write when empty or ours; refuse to select/write when someone else holds it. */
    private static void ensureOwner(Prefs p, FtpClient ftp, String base, boolean rel) throws IOException {
        String path = relPath(rel, base, "owner.json");
        byte[] raw = safeHead(ftp, path, 512);
        String ownerId = "";
        String ownerName = "";
        if (raw.length > 0) {
            try {
                JSONObject o = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                ownerId = o.optString("phone_id", "");
                ownerName = o.optString("phone_name", "");
            } catch (Exception ignored) {
            }
        }

        if (!ownerId.isEmpty() && !ownerId.equals(p.phoneId())) {
            throw new IOException(Str.ERR_BOUND_PREFIX + Str.r(R.string.sync_another_phone)
                    + (ownerName.isEmpty() ? "" : "（" + ownerName + "）")
                    + Str.r(R.string.sync_choose_rebind_to_this_phone_in_the_dialog));
        }
        if (ownerId.isEmpty()) {
            JSONObject o = new JSONObject();
            try {
                o.put("phone_id", p.phoneId());
                o.put("phone_name", p.phoneName());
                o.put("bound_at", System.currentTimeMillis() / 1000L);
            } catch (Exception ignored) {
            }
            ftp.stor(path, (o.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    // ------------------------------------------------------------ helpers
    private static String relPath(boolean rel, String base, String name) {
        return rel ? name : base + "/" + name;
    }

    private static byte[] safeHead(FtpClient ftp, String path, int n) {
        try {
            return ftp.head(path, n);
        } catch (Exception e) {
            return new byte[0];
        }
    }

    private static long jsonLong(JSONObject o, String key) {
        Object v = o.opt(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            String s = (String) v;
            try {
                return s.startsWith("0x") || s.matches("[0-9A-Fa-f]{8}")
                        ? Long.parseLong(s.replace("0x", ""), 16)
                        : Long.parseLong(s);
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    private static long be32(byte[] b, int off) {
        if (off + 3 >= b.length) return 0;
        return ((long) (b[off] & 0xFF) << 24) | ((long) (b[off + 1] & 0xFF) << 16)
                | ((long) (b[off + 2] & 0xFF) << 8) | (long) (b[off + 3] & 0xFF);
    }

    private static int u16(byte[] b, int off) {
        if (off + 1 >= b.length) return -1;
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int parseIntKey(String s, String key) {
        int i = s.indexOf(key);
        if (i < 0) return -1;
        int j = i + key.length();
        StringBuilder sb = new StringBuilder();
        while (j < s.length() && Character.isDigit(s.charAt(j))) sb.append(s.charAt(j++));
        if (sb.length() == 0) return -1;
        try { return Integer.parseInt(sb.toString()); } catch (Exception e) { return -1; }
    }

    private static long parseLongKeyHex(String s, String key) {
        int i = s.indexOf(key);
        if (i < 0) return -1;
        int j = i + key.length();
        StringBuilder sb = new StringBuilder();
        while (j < s.length() && Character.digit(s.charAt(j), 16) >= 0) sb.append(s.charAt(j++));
        if (sb.length() == 0) return -1;
        try { return Long.parseLong(sb.toString(), 16); } catch (Exception e) { return -1; }
    }

    /** The UTF-16LE name in miiinfo.bin starts at 0x1A; it is cosmetic and can be renamed. */
    private static String parseMiiName(byte[] b) {
        if (b == null || b.length < 0x1A + 2) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0x1A; i + 1 < b.length && sb.length() < 10; i += 2) {
            int u = (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8);
            if (u == 0) break;
            if (u >= 0x20 && u <= 0xD7FF) sb.append((char) u);
        }
        return sb.toString().trim();
    }

    private static String who(Prefs p) {
        String n = p.selectedName();
        if (n == null || n.trim().isEmpty()) n = Str.r(R.string.main_user) + p.selectedAccount();
        return n;
    }

    // ------------------------------------------------------------ error translation
    private static String classify(Exception e, long elapsedMs) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        if (m.contains("421")) return Str.ERR_FTP_OFF + Str.r(R.string.sync_the_aroma_ftp_plugin_is_not_enabled);
        if (m.contains("530") || m.contains("login")) return Str.ERR_AUTH + Str.r(R.string.sync_ftpiiu_should_use_anonymous_access_check_t);
        if (m.contains("connection closed") && elapsedMs < 4000) {
            return Str.r(R.string.sync_the_console_is_starting_or_exiting_a_game);
        }
        if (e instanceof ConnectException) return Str.r(R.string.sync_console_is_off_or_the_ip_is_wrong);
        if (e instanceof SocketTimeoutException) return Str.r(R.string.sync_console_is_off_or_the_ip_is_wrong_timeout);
        if (m.contains(Str.ERR_SIZE_CHECK)) return Str.r(R.string.sync_upload_was_truncated) + m;
        if (m.contains(Str.ERR_HEADER_CHECK)) return Str.r(R.string.sync_uploaded_content_is_incomplete) + m;
        if (m.contains(Str.ERR_BOUND_PREFIX)) return m;
        if (m.contains("list") || m.contains("550")) return Str.r(R.string.sync_sd_user_directory_is_unreadable_check_the);
        return Str.r(R.string.sync_connection_failed) + m;
    }

    private static void sleep(int attempt) {
        try {
            Thread.sleep(Math.min(5000, attempt * 1000L));
        } catch (InterruptedException ignored) { }
    }
}
