package com.avin.fakemeter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * Today's METs, drawn the way the game draws them (SetupNewestBarGraph): the day is cut into
 * slots, each slot is one bar as high as the highest METs of its minutes, and the bar takes
 * the colour of that minute's activity tag.
 *
 * Two sizes. Small (default): the whole day fits the view width, 12 minutes per bar, exactly
 * the game's 24-hour view. Large (setHourWidthDp > 0): a fixed width per hour for the whole
 * 24 hours, 5 minutes per bar, one grid line and label per hour; the view is wider than the
 * screen and the caller scrolls it.
 *
 * The values come straight from {@link MeterFile#minuteMets} (net METs x 10) and are drawn
 * the way the console draws them: slot-max + the 1.0 MET basal floor, i.e. the bars show
 * exactly what the game will show after the next sync.
 */
public class MetsChartView extends View {

    private static final int MAX_SLOTS = 288;             /* 24 h / 5 min */
    private static final int MAX_SLOT_MIN = 5;

    /* DAT_1004ccec[tag] -> category, then the game's six colours */
    private static final int REST = Color.rgb(99, 99, 99);
    private static final int RUN = Color.rgb(255, 51, 51);
    private static final int UP = Color.rgb(238, 163, 0);
    private static final int DOWN = Color.rgb(36, 139, 0);
    private static final int WALK = Color.rgb(60, 193, 255);
    private static final int LIGHT = Color.rgb(7, 26, 210);

    private final float[] tops = new float[MAX_SLOTS];    // METs (not x 10), 0 = no data yet
    private final int[] colors = new int[MAX_SLOTS];
    private int slotMin = 12, slotCount = 120, endSlot = -1;
    /** Pixel width of one hour; 0 = fit the whole day into the view width. */
    private float hourPx;

    private DayData day;
    private int endMinStored = -1;

    private final Paint bar = new Paint();
    private final Paint grid = new Paint();
    private final Paint text = new Paint();

    public MetsChartView(Context c) { this(c, null); }

    public MetsChartView(Context c, AttributeSet a) {
        super(c, a);
        bar.setStyle(Paint.Style.FILL);
        bar.setAntiAlias(true);
        grid.setColor(Color.rgb(232, 236, 230));
        grid.setStrokeWidth(dp(1));
        grid.setStyle(Paint.Style.STROKE);
        text.setColor(Color.rgb(130, 136, 128));
        text.setTextSize(dp(9));
    }

    /** day = the day to show; endMin = last minute that has already happened (0..1439). */
    public void setData(DayData day, int endMin) {
        this.day = day;
        endMinStored = Math.max(-1, Math.min(1439, endMin));
        rebuild();
        invalidate();
    }

    /** Fixed width per hour (24 hours in total, 5 minutes per bar); 0 = fit the view width. */
    public void setHourWidthDp(float dp) {
        hourPx = dp <= 0 ? 0 : dp * getResources().getDisplayMetrics().density;
        slotMin = hourPx > 0 ? MAX_SLOT_MIN : 12;
        slotCount = 1440 / slotMin;
        rebuild();
        requestLayout();
        invalidate();
    }

    /** x position of an hour line of the large (hourly) chart, in view pixels. */
    public float hourX(int hour) {
        return dp(18) + hour * hourPx;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        if (hourPx > 0) {
            int w = (int) (dp(18) + 24 * hourPx + dp(6));
            widthSpec = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY);
        }
        super.onMeasure(widthSpec, heightSpec);
    }

    private void rebuild() {
        endSlot = day == null || endMinStored < 0 ? -1 : endMinStored / slotMin;
        for (int s = 0; s < MAX_SLOTS; s++) {
            tops[s] = 0;
            colors[s] = LIGHT;
        }
        if (day == null) return;
        for (int s = 0; s <= endSlot; s++) {
            int last = Math.min(endMinStored, (s + 1) * slotMin - 1);
            int best = -1, bestTag = 2;
            for (int m = s * slotMin; m <= last; m++) {
                int v = MeterFile.minuteMets(day, m);
                if (v > best) {
                    best = v;
                    bestTag = MeterFile.minuteTag(day, m);
                }
            }
            if (best < 0) continue;
            /* The game draws net METs on top of a ~1.0 MET basal floor (verified against the
             * RPX and real-meter screenshots: net 0 -> 1.06, fill 20 -> 3.06), so the bars
             * here match exactly what the console will show after the next sync. */
            tops[s] = (best + 10) / 10f;
            colors[s] = colorOf(bestTag);
        }
    }

    private static int colorOf(int tag) {
        if (tag >= 14 && tag <= 19) return UP;
        if (tag >= 23 && tag <= 29) return DOWN;
        if (tag >= 6 && tag <= 9) return RUN;
        if (tag == 3 || tag == 5 || tag == 13) return WALK;
        if (tag <= 1 || tag == 10 || tag == 11 || tag == 20 || tag == 21) return REST;
        return LIGHT;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int h = getHeight();
        float left = dp(18), top = dp(6), bottom = h - dp(18);
        boolean hourly = hourPx > 0;
        float right = hourly ? left + 24 * hourPx : getWidth() - dp(6);

        float peak = 0;
        for (int s = 0; s <= endSlot && s < MAX_SLOTS; s++) peak = Math.max(peak, tops[s]);
        /* The axis top follows today's tallest bar (the same value the game draws, i.e. net + the
         * 1.0 MET floor); the step keeps at most 5 gaps so the labels never crowd a small card.
         * A day without any bar keeps the old 4 MET frame. */
        float step, max;
        if (peak <= 0) { step = 1; max = 4; }
        else { step = niceStep(peak, 5); max = (float) (Math.ceil(peak / step) * step); }

        canvas.drawRect(left, top, right, bottom, grid);
        if (hourly) {
            for (int hour = 0; hour <= 24; hour++) {
                float x = left + hour * hourPx;
                if (hour > 0) canvas.drawLine(x, top, x, bottom, grid);
                if (hour < 24) canvas.drawText(String.format(java.util.Locale.US, "%02d", hour),
                        x + dp(3), h - dp(5), text);
            }
        } else {
            for (int i = 1; i < 4; i++) {               // one vertical line every six hours
                float x = left + (right - left) * i / 4f;
                canvas.drawLine(x, top, x, bottom, grid);
            }
            canvas.drawText("00:00", left, h - dp(5), text);
            canvas.drawText("24:00", right - dp(26), h - dp(5), text);
        }
        /* Left axis: the grid lines stay, but only the bottom 0 and the top value are numbered
         * (the card title already says METs); numbers sit right-aligned against the frame. */
        text.setTextAlign(Paint.Align.RIGHT);
        for (float v = 0; v <= max + 0.001f; v += step) {
            float y = bottom - (bottom - top) * v / max;
            canvas.drawLine(left, y, right, y, grid);
            if (v <= 0.001f || v >= max - 0.001f) {
                canvas.drawText(String.valueOf(Math.round(v)), left - dp(4), y + dp(3.5f), text);
            }
        }
        text.setTextAlign(Paint.Align.LEFT);

        float bw = (right - left) / slotCount;
        float gap = bw > dp(2) ? dp(1) : 0;             // gaps only when the bars are wide enough
        RectF r = new RectF();
        for (int s = 0; s <= endSlot && s < MAX_SLOTS; s++) {
            if (tops[s] <= 0) continue;
            r.left = left + s * bw;
            r.right = r.left + Math.max(1, bw - gap);
            r.bottom = bottom;
            r.top = bottom - (bottom - top) * tops[s] / max;
            bar.setColor(colors[s]);
            canvas.drawRect(r, bar);
        }
    }

    /** Smallest 1/2/5 x 10^k step that splits span into at most maxGaps intervals. */
    static float niceStep(float span, int maxGaps) {
        float mag = 1f;
        while (true) {
            for (float m : new float[]{1f, 2f, 5f}) {
                float s = m * mag;
                if (Math.ceil(span / s) <= maxGaps) return s;
            }
            mag *= 10f;
        }
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
