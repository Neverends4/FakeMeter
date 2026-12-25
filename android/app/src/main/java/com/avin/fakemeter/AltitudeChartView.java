package com.avin.fakemeter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

/**
 * Minute-resolution altitude chart: the running total of the day's dz, one point per minute,
 * drawn as a filled area like the game's altitude curve.
 *
 * Two sizes. Small (default): the whole day fits the view width, the grid divides it in four.
 * Large (setHourWidthDp > 0): one fixed width per hour for the whole 24 hours, so the view is
 * wider than the screen and the caller scrolls it; every hour gets a line and a label, and the
 * minutes up to "now" are at the right end of the scroll range.
 */
public class AltitudeChartView extends View {

    /** Cumulative altitude at the end of each minute, 1440 entries. */
    private float[] values = new float[0];
    /** Last minute that has already happened (0..1439); later minutes draw nothing. */
    private int endMin = 1439;
    /** Pixel width of one hour; 0 = fit the whole day into the view width. */
    private float hourPx;

    private final Paint fill = new Paint();
    private final Paint line = new Paint();
    private final Paint zero = new Paint();
    private final Paint grid = new Paint();
    private final Paint text = new Paint();

    public AltitudeChartView(Context c) { this(c, null); }

    public AltitudeChartView(Context c, AttributeSet a) {
        super(c, a);
        int color = Color.rgb(52, 120, 176);
        line.setColor(color);
        line.setStrokeWidth(dp(1.8f));
        line.setStyle(Paint.Style.STROKE);
        line.setAntiAlias(true);
        fill.setColor((color & 0x00FFFFFF) | 0x2E000000);
        fill.setStyle(Paint.Style.FILL);
        fill.setAntiAlias(true);
        zero.setColor(Color.rgb(200, 120, 170));
        zero.setStrokeWidth(dp(1));
        zero.setStyle(Paint.Style.STROKE);
        zero.setPathEffect(new DashPathEffect(new float[]{dp(3), dp(3)}, 0));
        grid.setColor(Color.rgb(232, 236, 230));
        grid.setStrokeWidth(dp(1));
        grid.setStyle(Paint.Style.STROKE);
        text.setColor(Color.rgb(130, 136, 128));
        text.setTextSize(dp(9));
    }

    /** v[m] = altitude after minute m; end = last minute that has happened (0..1439). */
    public void setData(float[] v, int end) {
        values = v == null ? new float[0] : v;
        endMin = Math.max(0, Math.min(1439, end));
        invalidate();
    }

    /** Fixed width per hour (24 hours in total); 0 = fit the view width. */
    public void setHourWidthDp(float dp) {
        hourPx = dp <= 0 ? 0 : dp * getResources().getDisplayMetrics().density;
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

    @Override
    protected void onDraw(Canvas canvas) {
        int h = getHeight();
        float left = dp(18), top = dp(6), bottom = h - dp(18);
        boolean hourly = hourPx > 0;
        float right = hourly ? left + 24 * hourPx : getWidth() - dp(6);
        canvas.drawRect(left, top, right, bottom, grid);
        if (hourly) {
            for (int hour = 0; hour <= 24; hour++) {
                float x = left + hour * hourPx;
                if (hour > 0) canvas.drawLine(x, top, x, bottom, grid);
                if (hour < 24) canvas.drawText(String.format(java.util.Locale.US, "%02d", hour),
                        x + dp(3), h - dp(5), text);
            }
        } else {
            for (int i = 1; i < 4; i++) {
                float x = left + (right - left) * i / 4f;
                canvas.drawLine(x, top, x, bottom, grid);
            }
            canvas.drawText("00:00", left, h - dp(5), text);
            canvas.drawText("24:00", right - dp(26), h - dp(5), text);
        }
        if (values.length == 0 || endMin >= values.length) return;

        /* Range always includes 0 so an all-flat day sits on the zero line. */
        float lo = 0, hi = 0;
        for (int m = 0; m <= endMin; m++) {
            lo = Math.min(lo, values[m]);
            hi = Math.max(hi, values[m]);
        }
        if (hi - lo < 2) {                            // tiny days still get a visible band
            if (lo >= 0) hi = lo + 2;
            else if (hi <= 0) lo = hi - 2;
            else { lo -= 1; hi += 1; }
        }

        /* Axis: both ends rounded out to a 1/2/5 step with at most 5 gaps (the top follows the
         * day's current climb). The grid lines stay; only the bottom and top values are numbered
         * (the card title already says Altitude), right-aligned against the frame. */
        float step = MetsChartView.niceStep(hi - lo, 4);
        float axisLo = (float) Math.floor(lo / step) * step;
        float axisHi = (float) Math.ceil(hi / step) * step;
        float span = axisHi - axisLo;
        text.setTextAlign(Paint.Align.RIGHT);
        for (float v = axisLo; v <= axisHi + 0.001f; v += step) {
            float y = yOf(v, axisLo, span, top, bottom);
            canvas.drawLine(left, y, right, y, grid);
            if (v <= axisLo + 0.001f || v >= axisHi - 0.001f) {
                canvas.drawText(String.valueOf(Math.round(v)), left - dp(4), y + dp(3.5f), text);
            }
        }
        text.setTextAlign(Paint.Align.LEFT);

        float zy = yOf(0, axisLo, span, top, bottom);
        canvas.drawLine(left, zy, right, zy, zero);

        Path area = new Path();
        area.moveTo(xOf(0, left, right), zy);
        Path path = new Path();
        for (int m = 0; m <= endMin; m++) {
            float x = xOf(m, left, right), y = yOf(values[m], axisLo, span, top, bottom);
            area.lineTo(x, y);
            if (m == 0) path.moveTo(x, y); else path.lineTo(x, y);
        }
        area.lineTo(xOf(endMin, left, right), zy);
        area.close();
        canvas.drawPath(area, fill);
        canvas.drawPath(path, line);
    }

    private static float yOf(float v, float lo, float span, float top, float bottom) {
        return bottom - (bottom - top) * ((v - lo) / span);
    }

    private float xOf(int m, float left, float right) {
        return left + (right - left) * m / 1439f;
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
