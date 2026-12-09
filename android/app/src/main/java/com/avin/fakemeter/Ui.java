package com.avin.fakemeter;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Typeface;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Minimal UI helpers: rounded cards, text, spacing (no AndroidX). */
public class Ui {

    public static final int BG = Color.rgb(244, 246, 243);
    public static final int CARD = Color.WHITE;
    public static final int TEXT = Color.rgb(26, 28, 26);
    public static final int SUB = Color.rgb(120, 126, 118);
    public static final int MUTED = Color.rgb(168, 174, 164);

    /* ---- theme ----
     * Every "green" element (sync button, settings action buttons, week arrows, today's bar,
     * the active tab dot) paints with ACCENT. It is a mutable field read at view-build time:
     * Ui.applyTheme() sets it from the stored theme, and the caller rebuilds the visible UI
     * right after, so a theme switch never needs an app restart. */
    public static final int THEME_GREEN = 0;
    public static final int THEME_BLACK = 1;
    public static final int THEME_RED = 2;

    /** Not final on purpose: see applyTheme(). */
    public static int ACCENT = Color.rgb(122, 193, 67);

    /** Theme palette: green (default), graphite black #383C41, soft red #FB7D77. */
    public static int themeColor(int mode) {
        if (mode == THEME_BLACK) return Color.rgb(0x38, 0x3C, 0x41);
        if (mode == THEME_RED) return Color.rgb(0xFB, 0x7D, 0x77);
        return Color.rgb(122, 193, 67);
    }

    /** Read the stored theme and update ACCENT; call again after every theme change. */
    public static void applyTheme(Context c) {
        int mode = c.getSharedPreferences("fakemeter", Context.MODE_PRIVATE)
                .getInt("theme", THEME_GREEN);
        ACCENT = themeColor(mode);
    }

    public static float dp(Context c, float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    public static int dpi(Context c, float v) {
        return (int) Math.round(dp(c, v));
    }

    public static GradientDrawable rounded(int color, float radiusDp, Context c) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    public static GradientDrawable stroke(int fill, int strokeColor, float radiusDp, Context c) {
        GradientDrawable g = rounded(fill, radiusDp, c);
        g.setStroke(dpi(c, 1), strokeColor);
        return g;
    }

    /**
     * Accent action button: the same look as the home "Sync" button — theme-colour rounded
     * fill, white bold label. Used by every option button on the settings page and the
     * sub-pages, so one theme change restyles them all. A 10 dp top margin keeps consecutive
     * buttons apart; callers that place buttons side by side override the LayoutParams and
     * add their own gap.
     */
    public static Button accentButton(Context c, String label) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.WHITE);
        b.setPadding(dpi(c, 6), dpi(c, 7), dpi(c, 6), dpi(c, 7));
        b.setMinHeight(0);
        b.setMinimumWidth(0);
        b.setBackground(accentButtonBackground(c));
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dpi(c, 10);
        b.setLayoutParams(p);
        return b;
    }

    /** Grey the disabled accent buttons fall back to (a logged start/end point). */
    private static final int DISABLED_GREY = Color.rgb(198, 203, 195);

    /**
     * State-aware accent background: theme colour normally, slightly darker while pressed,
     * plain grey when disabled — so setEnabled(false) is actually visible to the user.
     */
    public static android.graphics.drawable.Drawable accentButtonBackground(Context c) {
        android.graphics.drawable.StateListDrawable s = new android.graphics.drawable.StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed}, rounded(shade(ACCENT, 0.85f), 10, c));
        s.addState(new int[]{-android.R.attr.state_enabled}, rounded(DISABLED_GREY, 10, c));
        s.addState(new int[0], rounded(ACCENT, 10, c));
        return s;
    }

    /** Multiply each channel by f (f < 1 darkens). */
    private static int shade(int color, float f) {
        return Color.rgb(Math.max(0, (int) (Color.red(color) * f)),
                Math.max(0, (int) (Color.green(color) * f)),
                Math.max(0, (int) (Color.blue(color) * f)));
    }

    public static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    public static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    public static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    public static View spacer(Context c, int heightDp) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dpi(c, heightDp)));
        return v;
    }

    public static View hspacer(Context c, int widthDp, float weight) {
        View v = new View(c);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dpi(c, widthDp), 1);
        p.weight = weight;
        v.setLayoutParams(p);
        return v;
    }

    public static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    public static LinearLayout.LayoutParams lpW(float weight, int h) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, h);
        p.weight = weight;
        return p;
    }

    /**
     * Edge-to-edge: force the layout under the system bars, then pad the root by the
     * status bar / navigation bar / cutout insets. Fixes content drawing over the status
     * bar icons on Android 15+. base* are the paddings the layout already had.
     */
    public static void edgeToEdge(Activity a, View root, int baseL, int baseT, int baseR, int baseB) {
        Window w = a.getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(mask, mask);
            }
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            w.setStatusBarColor(Color.TRANSPARENT);
        }
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                l = i.left; t = i.top; r = i.right; b = i.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft();
                t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight();
                b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(baseL + l, baseT + t, baseR + r, baseB + b);
            return insets;
        });
        root.requestApplyInsets();
    }

    /** Add a top margin equal to the system bar height (px) to a view (bottom navigation etc.). */
    public static int statusBarHeight(Context c) {
        int id = c.getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? c.getResources().getDimensionPixelSize(id) : dpi(c, 24);
    }
}
