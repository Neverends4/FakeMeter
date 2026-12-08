package com.avin.fakemeter;

import android.content.Context;

import java.util.Locale;

/**
 * Text entry point: every UI string lives in res/values/strings.xml (English) and
 * res/values-zh/strings.xml (Chinese); code fetches them with {@link #r(int)} /
 * {@link #r(int, Object...)}.
 *
 * <p>Strings used to be an inline {@code t(zh, en)} table spread over the Java files.
 * They now live in resources. {@link #t} survives only for {@link #appName()} and a few
 * error prefixes that are matched with {@code contains}: those prefixes must be built from
 * the same constant as the message, so they cannot come from resources.
 */
public final class Str {

    private Str() { }

    private static Context sCtx;

    /** Called once from Application.onCreate. */
    public static void init(Context c) {
        if (c != null) sCtx = c.getApplicationContext();
    }

    /** Fetch a string (no arguments). */
    public static String r(int id) {
        return sCtx == null ? "" : sCtx.getString(id);
    }

    /** Fetch a string and fill its format arguments (the %1$s/%2$d placeholders come from the resource). */
    public static String r(int id, Object... args) {
        return sCtx == null ? "" : sCtx.getString(id, args);
    }

    /** Whether the system language is Chinese (simplified, traditional, Singapore...), matching res/values-zh. */
    public static final boolean ZH = isZh(Locale.getDefault());

    private static boolean isZh(Locale l) {
        if (l == null) return false;
        String lang = l.getLanguage();
        return "zh".equalsIgnoreCase(lang);
    }

    /** Plain text (no variables); a literal {@code %} in Chinese is fine. */
    public static String t(String zh, String en) {
        return ZH ? zh : en;
    }

    /**
     * Text with variables. zh/en use standard specifiers such as {@code %s}/{@code %d},
     * and both must have the same specifiers in the same order. */
    public static String f(String zh, String en, Object... args) {
        return String.format(Locale.getDefault(), ZH ? zh : en, args);
    }

    /** App name (shared with the launcher through @string/app_name so the two never diverge). */
    public static String appName() {
        return r(R.string.app_name);
    }

    /**
     * Prefix of the "this user is bound" error. SyncManager builds the message with it and
     * MainActivity classifies the error with contains(); both must use this constant. */
    public static final String ERR_BOUND_PREFIX = t("该用户已绑定", "This user is bound to ");

    /* ---- The constants below are used both to build error messages and, through
       startsWith/contains, to classify them. Both languages need their own entry and the
       message must reference the same constant, or a wording change breaks classification. ---- */

    /** personal.bin / ids.bin missing (first pairing never completed on the console). */
    public static final String ERR_MISSING_PROFILE = t("缺少资料", "Missing personal.bin");
    /** Mii bitmap incomplete. */
    public static final String ERR_MII_INCOMPLETE = t("Mii 点阵不完整", "Mii bitmap incomplete");
    /** FTP service is off. */
    public static final String ERR_FTP_OFF = t("FTP 服务未开", "FTP service is off");
    /** Login rejected. */
    public static final String ERR_AUTH = t("登录被拒", "Login rejected");
    /** Size check after upload failed. */
    public static final String ERR_SIZE_CHECK = t("大小校验失败", "Size check failed");
    /** Header check after upload failed. */
    public static final String ERR_HEADER_CHECK = t("头部校验失败", "Header check failed");
}
