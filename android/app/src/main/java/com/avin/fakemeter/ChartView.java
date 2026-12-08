package com.avin.fakemeter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

/** 24-hour line chart, shared by kcal and altitude. */
public class ChartView extends View {

    private float[] values = new float[24];
    private final Paint line = new Paint();
    private final Paint grid = new Paint();
    private final Paint text = new Paint();
    private final Paint goalPen = new Paint();
    private boolean showGoal = false;
    private float goalValue = 0;
    private String unit = "";
    /** Last hour that has already happened: later slots draw no line, only a dashed baseline. */
    private int endIndex = 23;
    private final Paint futurePen = new Paint();

    public ChartView(Context c) { this(c, null); }

    public ChartView(Context c, AttributeSet a) {
        super(c, a);
        line.setStrokeWidth(dp(2.2f));
        line.setStyle(Paint.Style.STROKE);
        line.setAntiAlias(true);
        grid.setColor(Color.rgb(232, 236, 230));
        grid.setStrokeWidth(dp(1));
        grid.setStyle(Paint.Style.STROKE);
        text.setColor(Color.rgb(130, 136, 128));
        text.setTextSize(dp(9));
        goalPen.setColor(Color.rgb(180, 196, 160));
        goalPen.setStrokeWidth(dp(1.5f));
        goalPen.setStyle(Paint.Style.STROKE);
        goalPen.setPathEffect(new DashPathEffect(new float[]{dp(4), dp(4)}, 0));
        futurePen.setStrokeWidth(dp(1.6f));
        futurePen.setStyle(Paint.Style.STROKE);
        futurePen.setAntiAlias(true);
        futurePen.setPathEffect(new DashPathEffect(new float[]{dp(3), dp(3)}, 0));
    }

    public void setColor(int color) {
        line.setColor(color);
        futurePen.setColor((color & 0x00FFFFFF) | 0x66000000);   // same colour, lower alpha
    }

    public void setUnit(String u) { unit = u; }

    public void setData(float[] v) { setData(v, 23); }

    /** end = last hour that has already happened (0..23). Default 23 = draw the whole day. */
    public void setData(float[] v, int end) {
        values = v;
        endIndex = Math.max(0, Math.min(23, end));
        invalidate();
    }

    public void setGoal(boolean show, float value) {
        showGoal = show;
        goalValue = value;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        float left = dp(6), right = w - dp(6), top = dp(6), bottom = h - dp(18);

        canvas.drawRect(left, top, right, bottom, grid);   // frame
        // vertical grid
        for (int i = 1; i < 4; i++) {
            float x = left + (right - left) * i / 4f;
            canvas.drawLine(x, top, x, bottom, grid);
        }
        float max = 1;
        for (int i = 0; i <= endIndex && i < values.length; i++) max = Math.max(max, values[i]);
        if (showGoal) max = Math.max(max, goalValue);
        max = niceMax(max);

        if (showGoal && goalValue > 0) {
            float gy = bottom - (bottom - top) * (goalValue / max);
            canvas.drawLine(left, gy, right, gy, goalPen);
        }

        Path path = new Path();
        for (int i = 0; i <= endIndex; i++) {
            float x = left + (right - left) * i / 23f;
            float y = bottom - (bottom - top) * (values[i] / max);
            if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
        }
        canvas.drawPath(path, line);

        /* Future slots: no line, just a dashed baseline in the same colour */
        if (endIndex < 23) {
            float xs = left + (right - left) * endIndex / 23f + dp(2);
            canvas.drawLine(xs, bottom - dp(1), right, bottom - dp(1), futurePen);
        }

        canvas.drawText("00:00", left, h - dp(5), text);
        canvas.drawText("24:00", right - dp(26), h - dp(5), text);
        if (!unit.isEmpty()) {
            canvas.drawText(max + unit, left + dp(2), top + dp(10), text);
        }
    }

    private static float niceMax(float v) {
        if (v <= 1) return 1;
        float step = Math.max(1, (float) Math.pow(10, Math.floor(Math.log10(v))));
        return (float) Math.ceil(v / step) * step;
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
