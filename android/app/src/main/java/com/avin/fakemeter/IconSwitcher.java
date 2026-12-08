package com.avin.fakemeter;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

/**
 * Launcher icon: the Chinese one (飞) or the English one (Fake). The manifest declares two
 * launcher entries (activity-aliases pointing at MainActivity), one per icon, and exactly one
 * of them is enabled at a time. Which one depends on the setting: follow the system language,
 * or force one of the two.
 *
 * "Follow the system language" is evaluated once per app start, so it also runs on the first
 * start after installing. Launchers cache icons to different degrees, so a new icon may show
 * up only after the launcher redraws it.
 */
public class IconSwitcher {

    public static final int MODE_AUTO = 0;
    public static final int MODE_ZH = 1;
    public static final int MODE_EN = 2;

    private static final String ALIAS_ZH = "com.avin.fakemeter.LauncherZh";
    private static final String ALIAS_EN = "com.avin.fakemeter.LauncherEn";

    /** Enables the alias for the configured icon and disables the other. */
    public static void apply(Context c) {
        int mode = new Prefs(c).iconMode();
        boolean zh = mode == MODE_ZH || (mode == MODE_AUTO && Str.ZH);
        PackageManager pm = c.getPackageManager();
        /* Enable the wanted entry first, so there is never a moment without a launcher entry. */
        setEnabled(pm, c, zh ? ALIAS_ZH : ALIAS_EN, true);
        setEnabled(pm, c, zh ? ALIAS_EN : ALIAS_ZH, false);
    }

    private static void setEnabled(PackageManager pm, Context c, String cls, boolean on) {
        try {
            ComponentName cn = new ComponentName(c, cls);
            int want = on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
            if (pm.getComponentEnabledSetting(cn) != want) {
                pm.setComponentEnabledSetting(cn, want, PackageManager.DONT_KILL_APP);
            }
        } catch (Throwable ignored) {
            /* Never let an icon decision keep the app from starting. */
        }
    }
}
