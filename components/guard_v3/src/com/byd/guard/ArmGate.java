package com.byd.guard;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

public class ArmGate extends TriggerEventListener implements SensorEventListener {
    private static final int STEP_DELTA_MOTION = 3;
    private static final long STILL_TIMEOUT_MS = 600000;
    private static final long TICK_MS = 60000;
    private final Callback cb;
    private final Context ctx;
    private long lastMotionUptime;
    private long lastStillNotified;
    private boolean running;
    private Sensor significant;
    private final SensorManager sm;
    private Sensor stepCounter;
    private final Handler h = new Handler(Looper.getMainLooper());
    private long lastStepValue = -1;
    private final Runnable tick = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (ArmGate.this.running) {
                long jElapsedRealtime = SystemClock.elapsedRealtime();
                long j = jElapsedRealtime - ArmGate.this.lastMotionUptime;
                if (j >= ArmGate.STILL_TIMEOUT_MS && jElapsedRealtime - ArmGate.this.lastStillNotified >= ArmGate.STILL_TIMEOUT_MS) {
                    ArmGate.this.lastStillNotified = jElapsedRealtime;
                    Trace.i("ArmGate: still " + (j / 1000) + "s -> disarm");
                    ArmGate.this.cb.onStill(j);
                }
                ArmGate.this.h.postDelayed(this, ArmGate.TICK_MS);
            }
        }
    };

    public interface Callback {
        void onMotion();

        void onStill(long j);
    }

    @Override // android.hardware.SensorEventListener
    public void onAccuracyChanged(Sensor sensor, int i) {
    }

    public ArmGate(Context context, Callback callback) {
        Context applicationContext = context.getApplicationContext();
        this.ctx = applicationContext;
        this.cb = callback;
        this.sm = (SensorManager) applicationContext.getSystemService("sensor");
    }

    public void start() {
        if (this.running || this.sm == null) {
            StringBuilder sb = new StringBuilder("ArmGate: start skipped (running=");
            sb.append(this.running);
            sb.append(", sm=");
            sb.append(this.sm != null);
            sb.append(")");
            Trace.w(sb.toString());
            return;
        }
        this.running = true;
        this.lastMotionUptime = SystemClock.elapsedRealtime();
        this.lastStillNotified = 0L;
        // v12b40：停机期间累计步数不应算作当前运动，重启时复位步数基线
        this.lastStepValue = -1;
        this.significant = this.sm.getDefaultSensor(17);
        this.stepCounter = this.sm.getDefaultSensor(19);
        armSignificant();
        Sensor sensor = this.stepCounter;
        if (sensor != null) {
            this.sm.registerListener(this, sensor, 3, 60000000);
        }
        this.h.postDelayed(this.tick, TICK_MS);
        StringBuilder sb2 = new StringBuilder("ArmGate: started (significant=");
        sb2.append(this.significant != null);
        sb2.append(", stepCounter=");
        sb2.append(this.stepCounter != null);
        sb2.append(")");
        Trace.i(sb2.toString());
    }

    private void armSignificant() {
        Sensor sensor = this.significant;
        if (sensor == null || this.sm.requestTriggerSensor(this, sensor)) {
            return;
        }
        Trace.w("ArmGate: requestTriggerSensor(significant motion) returned false");
    }

    public void stop() {
        if (this.running) {
            this.running = false;
            this.h.removeCallbacks(this.tick);
            SensorManager sensorManager = this.sm;
            if (sensorManager != null) {
                Sensor sensor = this.significant;
                if (sensor != null) {
                    sensorManager.cancelTriggerSensor(this, sensor);
                }
                try {
                    this.sm.unregisterListener(this);
                } catch (Throwable unused) {
                }
            }
            Trace.i("ArmGate: stopped");
        }
    }

    public boolean isRunning() {
        return this.running;
    }

    @Override // android.hardware.SensorEventListener
    public void onSensorChanged(SensorEvent sensorEvent) {
        if (this.running) {
            long jElapsedRealtime = SystemClock.elapsedRealtime();
            if (sensorEvent.sensor.getType() == 17) {
                this.lastMotionUptime = jElapsedRealtime;
                this.lastStillNotified = 0L;
                Trace.i("ArmGate: significant motion");
                this.cb.onMotion();
                armSignificant();
                return;
            }
            if (sensorEvent.sensor.getType() == 19) {
                long j = (long) sensorEvent.values[0];
                long j2 = this.lastStepValue;
                if (j2 < 0) {
                    this.lastStepValue = j;
                    return;
                }
                long j3 = j - j2;
                this.lastStepValue = j;
                if (j3 >= 3) {
                    this.lastMotionUptime = jElapsedRealtime;
                    this.lastStillNotified = 0L;
                    Trace.i("ArmGate: steps +" + j3 + " -> motion");
                    this.cb.onMotion();
                }
            }
        }
    }

    @Override // android.hardware.TriggerEventListener
    public void onTrigger(TriggerEvent triggerEvent) {
        if (this.running) {
            this.lastMotionUptime = SystemClock.elapsedRealtime();
            this.lastStillNotified = 0L;
            Trace.i("ArmGate: significant motion (trigger)");
            this.cb.onMotion();
            armSignificant();
        }
    }
}
