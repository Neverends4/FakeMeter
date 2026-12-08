package com.avin.fakemeter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/** 40x40 dot-matrix avatar; one dot is one integer pixel cell, never interpolated. */
public class MiiView extends View {

    /** LCD background of the real meter's screen; the home card uses the same colour. */
    public static final int BG = Color.rgb(222, 226, 205);     // #DEE2CD

    private final Paint bg = new Paint();
    private final Paint dot = new Paint();
    private boolean[][] pixels;

    public MiiView(Context c) { this(c, null); }

    public MiiView(Context c, AttributeSet a) {
        super(c, a);
        bg.setColor(BG);
        dot.setColor(Color.rgb(26, 26, 26));       // #1A1A1A
        bg.setStyle(Paint.Style.FILL);
        dot.setStyle(Paint.Style.FILL);
        dot.setAntiAlias(false);
        setLayerType(LAYER_TYPE_SOFTWARE, null);
    }

    public void setPixels(boolean[][] px) {
        pixels = px;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        canvas.drawRect(0, 0, w, h, bg);
        if (pixels == null) return;
        int cell = Math.min(w, h) / 40;
        if (cell <= 0) return;
        int ox = (w - cell * 40) / 2, oy = (h - cell * 40) / 2;
        for (int y = 0; y < 40; y++) {
            for (int x = 0; x < 40; x++) {
                if (pixels[y][x]) {
                    canvas.drawRect(ox + x * cell, oy + y * cell,
                            ox + (x + 1) * cell, oy + (y + 1) * cell, dot);
                }
            }
        }
    }
}
