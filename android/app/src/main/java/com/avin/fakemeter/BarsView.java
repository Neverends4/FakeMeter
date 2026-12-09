package com.avin.fakemeter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/** Seven bars per page (one week); missing days get an empty placeholder. Tap a bar for that day. */
public class BarsView extends View {

    public interface OnBarClick { void onClick(int index); }

    /** Horizontal swipe to page weeks: dir = -1 older week, +1 newer week. */
    public interface OnWeekSwipe { void onSwipe(int dir); }

    private OnBarClick clickCb;
    private OnWeekSwipe swipeCb;
    private float downX, downY;
    private boolean swiping;
    private int[] values = new int[7];
    private String[] labels = {Str.r(R.string.bar_mon), Str.r(R.string.bar_tue), Str.r(R.string.bar_wed), Str.r(R.string.bar_thu), Str.r(R.string.bar_fri), Str.r(R.string.bar_sat), Str.r(R.string.bar_sun)};
    private int accentIndex = -1;

    private final Paint bar = new Paint();
    private final Paint accent = new Paint();
    private final Paint empty = new Paint();
    private final Paint text = new Paint();

    public BarsView(Context c) { this(c, null); }

    public BarsView(Context c, AttributeSet a) {
        super(c, a);
        bar.setColor(Color.rgb(203, 216, 186));
        accent.setColor(Ui.ACCENT);
        empty.setColor(Color.rgb(236, 240, 232));
        text.setColor(Color.rgb(120, 126, 118));
        text.setTextSize(dp(10));
        text.setTextAlign(Paint.Align.CENTER);
    }

    public void setOnBarClick(OnBarClick cb) { clickCb = cb; }

    /** Re-paint the today bar when the theme changes without rebuilding the whole home screen. */
    public void setAccentColor(int color) {
        accent.setColor(color);
        invalidate();
    }

    public void setOnWeekSwipe(OnWeekSwipe cb) { swipeCb = cb; }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (clickCb == null && swipeCb == null) return super.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                downY = e.getY();
                swiping = false;
                /* Keep the page's ScrollView from taking the gesture before the swipe is recognisable */
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getX() - downX, dy = e.getY() - downY;
                /* Treat it as a swipe only when horizontal movement clearly dominates, so vertical scrolling still works */
                if (Math.abs(dx) > dp(18) && Math.abs(dx) > Math.abs(dy) * 1.5f) swiping = true;
                else if (Math.abs(dy) > dp(18) && Math.abs(dy) > Math.abs(dx))
                    getParent().requestDisallowInterceptTouchEvent(false);   /* vertical: hand it back */
                return true;
            }
            case MotionEvent.ACTION_UP: {
                getParent().requestDisallowInterceptTouchEvent(false);
                float dx = e.getX() - downX;
                if (swiping && Math.abs(dx) > dp(40) && swipeCb != null) {
                    swipeCb.onSwipe(dx < 0 ? -1 : 1);   /* dir follows the finger: < 0 = swiped left, > 0 = swiped right */
                    return true;
                }
                if (clickCb != null) {
                    int w = getWidth();
                    if (w > 0) {
                        int i = (int) (e.getX() / (w / 7f));
                        i = Math.max(0, Math.min(6, i));
                        performClick();
                        clickCb.onClick(i);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
        }
        return true;
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    public void setData(int[] v, String[] l, int accent) {
        values = v;
        if (l != null && l.length == 7) labels = l;
        accentIndex = accent;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        float bottom = h - dp(20), top = dp(6);
        float slot = (float) w / 7f;
        float bw = slot * 0.58f;

        int max = 1;
        for (int v : values) max = Math.max(max, v);

        for (int i = 0; i < 7; i++) {
            float cx = slot * i + slot / 2f;
            float left = cx - bw / 2f;
            if (values[i] <= 0) {
                RectF r = new RectF(left, bottom - dp(6), left + bw, bottom);
                canvas.drawRoundRect(r, dp(3), dp(3), empty);
                canvas.drawText("–", cx, bottom - dp(8), text);
            } else {
                float bh = (bottom - top) * values[i] / (float) max;
                RectF r = new RectF(left, bottom - bh, left + bw, bottom);
                canvas.drawRoundRect(r, dp(4), dp(4), (i == accentIndex) ? accent : bar);
            }
            canvas.drawText(labels[i], cx, h - dp(6), text);
        }
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
