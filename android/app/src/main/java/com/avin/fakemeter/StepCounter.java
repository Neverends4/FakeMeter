package com.avin.fakemeter;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;

/**
 * One place for the hardware step counter, shared by every screen that shows or stores steps.
 *
 * <p>The phone's step counter is cumulative since boot. Every event is compared with the last
 * value seen ({@link Prefs#stepCum()}), and the difference is today's new steps. Because the
 * counter never goes backwards, steps taken while the app is closed are not lost: the first
 * event after the app reopens carries them. (A reboot resets the counter; a negative
 * difference is treated as a new baseline.)
 *
 * <p>Only one listener is registered at a time: Home registers in onResume and unregisters
 * in onPause, Settings does the same, so the two never count the same event twice.
 */
public final class StepCounter {

    private StepCounter() { }

    /** Listener bound to one activity; call {@link #start} / {@link #stop} from onResume / onPause. */
    public static final class Listener implements SensorEventListener {
        private final Context ctx;
        private final Prefs prefs;
        private final Runnable onChanged;     // runs on the main thread after new steps were stored
        private SensorManager manager;
        private long lastUi;

        public Listener(Context ctx, Prefs prefs, Runnable onChanged) {
            this.ctx = ctx;
            this.prefs = prefs;
            this.onChanged = onChanged;
        }

        /** Needs the activity-recognition permission; without it nothing is registered. */
        public void start() {
            if (ctx.checkSelfPermission(android.Manifest.permission.ACTIVITY_RECOGNITION)
                    != PackageManager.PERMISSION_GRANTED) return;
            if (manager == null) manager = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
            Sensor s = manager == null ? null : manager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);
            if (s != null) manager.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL);
        }

        public void stop() {
            if (manager != null) manager.unregisterListener(this);
        }

        @Override
        public void onSensorChanged(SensorEvent e) {
            if (e.sensor.getType() != Sensor.TYPE_STEP_COUNTER) return;
            if (ingest(ctx, prefs, (long) e.values[0], System.currentTimeMillis()) <= 0 || onChanged == null) return;
            /* Sensor mode stores every delta; the screens need not redraw more often than this. */
            long now = SystemClock.uptimeMillis();
            if (now - lastUi >= 5000) {
                lastUi = now;
                onChanged.run();
            }
        }

        @Override
        public void onAccuracyChanged(Sensor s, int a) { }
    }

    /**
     * Store the steps since the last call; returns that number (0 = nothing new).
     * The sensor tally of today ({@link Prefs#addSensorSteps}) is kept in both modes. In sensor
     * mode the day's minute table, kcal and altitude are updated as well; in Health Connect
     * mode the day belongs to HC (see HealthConnectSource.apply).
     */
    public static int ingest(Context ctx, Prefs p, long cum, long now) {
        long baseline = p.stepCum();
        if (baseline < 0) {                           // first ever event: only remember the start
            p.setStepCum(cum);
            p.setStepAt(now);
            return 0;
        }
        long delta = cum - baseline;
        if (delta < 0) {
            /* The counter restarted (phone reboot). The value seen now counts steps from the
             * boot to here; if the boot happened today they are all of today, so credit them
             * in one go instead of losing the walk before the app was reopened. */
            p.setStepCum(cum);
            p.setStepAt(now);
            long bootAt = System.currentTimeMillis() - SystemClock.elapsedRealtime();
            long midnight = java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault())
                    .toInstant().toEpochMilli();
            int credit = bootAt >= midnight ? (int) Math.min(cum, 60000) : 0;
            if (credit > 0) {
                p.addSensorSteps(DayStore.today(), credit);
                if (p.stepSource() == Prefs.SRC_SENSOR) {
                    DayData d = DayStore.today(ctx, p);
                    DayStore.addSteps(d, credit, now, p);
                    DayStore.applyKcal(d, p, true);
                    DayStore.save(ctx, d);
                }
            }
            return credit;
        }
        if (delta == 0) return 0;
        p.addSensorSteps(DayStore.today(), (int) delta);
        p.setStepCum(cum);
        p.setStepAt(now);
        if (p.stepSource() != Prefs.SRC_SENSOR) return (int) delta;
        DayData d = DayStore.today(ctx, p);
        DayStore.addSteps(d, (int) delta, now, p);
        DayStore.applyKcal(d, p, true);
        DayStore.save(ctx, d);
        return (int) delta;
    }
}
