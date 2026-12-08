package com.avin.fakemeter;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;

/**
 * Horizontal swipe recognition for a view that sits inside a vertical ScrollView.
 *
 * While the finger is down the parent is asked not to intercept, so the scroll view cannot
 * take the gesture away before the horizontal distance is reached (which is why a swipe used
 * to work only now and then). As soon as the movement is clearly vertical the parent gets the
 * gesture back and the page scrolls normally.
 */
public class SwipeListener implements View.OnTouchListener {

    public interface Cb {
        /** dir < 0 = swipe left, dir > 0 = swipe right */
        void onSwipe(int dir);
    }

    private final Cb cb;
    private final float slop, min;
    private float downX, downY;
    private boolean swiping, tracking;

    public SwipeListener(Context c, Cb cb) {
        this.cb = cb;
        float d = c.getResources().getDisplayMetrics().density;
        slop = 18 * d;
        min = 40 * d;
    }

    @Override
    public boolean onTouch(View v, MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                downY = e.getY();
                swiping = false;
                tracking = true;
                v.getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (!tracking) return true;
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (!swiping && Math.abs(dy) > slop && Math.abs(dy) > Math.abs(dx)) {
                    tracking = false;                                  /* vertical: let the page scroll */
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                } else if (Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                    swiping = true;
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (tracking) {
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                    float dx = e.getX() - downX;
                    if (swiping && Math.abs(dx) > min) cb.onSwipe(dx < 0 ? -1 : 1);
                }
                tracking = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (tracking) v.getParent().requestDisallowInterceptTouchEvent(false);
                tracking = false;
                return true;
            default:
                return false;
        }
    }
}
