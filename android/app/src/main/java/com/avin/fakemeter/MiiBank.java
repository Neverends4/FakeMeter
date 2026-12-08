package com.avin.fakemeter;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * Mii bitmap: 40x40, 400 B per bank, 2bpp two bit planes (identical after binarisation), column-major 5x40, bit0 = top row, 1 = dark.
 *
 * The local cache is per Wii U account: files/mii/u<account>/bank0..7.bin, so two users'
 * avatars never overwrite each other. The only source is users/u<account>/mii/bankN.bin on the SD card.
 */
public class MiiBank {

    public static final int W = 40, H = 40;
    private static final boolean[][][] BANKS = new boolean[8][H][W];
    private static final boolean[] VALID = new boolean[8];
    private static String sAccount = "";
    private static boolean loaded = false;

    /** Local directory: files/mii/u<account>. */
    public static File localDir(Context c, String account) {
        String a = account == null ? "" : account.trim().toUpperCase();
        return new File(new File(c.getFilesDir(), "mii"), "u" + a);
    }

    /** Reload from the current account's local directory; must be called when switching users. */
    public static void reload(Context c, String account) {
        String a = account == null ? "" : account.trim().toUpperCase();
        sAccount = a;
        for (int i = 0; i < 8; i++) {
            byte[] raw = a.isEmpty() ? null : readLocal(c, a, i);
            boolean ok = raw != null && raw.length == 400;
            if (ok) decode(raw, BANKS[i]);
            VALID[i] = ok;
        }
        loaded = true;
    }

    private static byte[] readLocal(Context c, String account, int i) {
        File f = new File(localDir(c, account), "bank" + i + ".bin");
        if (!f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /** 400 B (already descrambled) -> 40x40 boolean matrix, true = dark. */
    public static void decode(byte[] bank, boolean[][] out) {
        for (int g = 0; g < 5; g++) {
            for (int x = 0; x < W; x++) {
                int v = bank[(g * W + x) * 2] & 0xFF;   // take the first of every 2 bytes (both planes are identical)
                for (int r = 0; r < 8; r++) {
                    out[g * 8 + r][x] = ((v >> r) & 1) == 1;
                }
            }
        }
    }

    /** group: 1..4, frame: 0/1 -> bank (group-1)*2 + frame; null when missing (draws an empty placeholder). */
    public static boolean[][] frame(int group, int frame) {
        if (!hasData()) return null;
        int idx = (group - 1) * 2 + frame;
        if (idx < 0 || idx > 7) idx = 4;
        return BANKS[idx];
    }

    /** All 8 blocks must be present to count as "has an avatar"; otherwise placeholder, so no half face. */
    public static boolean hasData() {
        for (boolean v : VALID) if (!v) return false;
        return true;
    }

    public static int readyCount() {
        int n = 0;
        for (boolean v : VALID) if (v) n++;
        return n;
    }

    /** After a sync, write the console's 400 B banks into the current account's local directory. */
    public static void write(Context c, String account, int index, byte[] data) throws Exception {
        if (index < 0 || index >= 8 || data == null || data.length != 400) return;
        File dir = localDir(c, account);
        if (!dir.exists() && !dir.mkdirs()) throw new Exception(Str.r(R.string.mii_cannot_create_the_mii_directory));
        try (FileOutputStream out = new FileOutputStream(new File(dir, "bank" + index + ".bin"))) {
            out.write(data);
        }
    }

    /**
     * Local 40x40 bitmap of an arbitrary account (for the avatar in the user picker).
     * Does not touch the global BANKS (that is the selected user); null when absent, caller draws "?".
     * The 8 blocks are 4 groups x 2 frames of the same Mii, so any block works; prefer bank0, then bank4.
     */
    public static boolean[][] pixelsFor(Context c, String account) {
        String a = account == null ? "" : account.trim().toUpperCase();
        if (a.isEmpty()) return null;
        for (int idx : new int[]{0, 4}) {
            byte[] raw = readLocal(c, a, idx);
            if (raw != null && raw.length == 400) {
                boolean[][] px = new boolean[H][W];
                decode(raw, px);
                return px;
            }
        }
        return null;
    }

    /** Count the current account's local 400 B banks without relying on in-memory state. */
    public static int countLocal(Context c, String account) {
        String a = account == null ? "" : account.trim().toUpperCase();
        if (a.isEmpty()) return 0;
        int n = 0;
        for (int i = 0; i < 8; i++) {
            File f = new File(localDir(c, a), "bank" + i + ".bin");
            if (f.exists() && f.length() == 400) n++;
        }
        return n;
    }
}
