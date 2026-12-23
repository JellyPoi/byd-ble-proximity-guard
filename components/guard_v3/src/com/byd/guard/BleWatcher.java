package com.byd.guard;

import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class BleWatcher {
    private static final long[] BACKOFF_MS = {5000, 10000, 20000};
    private static final long BT_ON_SETTLE_MS = 3000;
    public static final String CAR_MAC_DEFAULT = "XX:XX:XX:XX:XX:XX";
    public static final String CAR_SERVICE_UUID = null;
    public static final long DEPART_DWELL_MS = 3000;
    private static final long FAR_DWELL_MS = 3000;
    public static volatile BleWatcher INSTANCE = null;
    public static final String KEY_USE_PENDING_SCAN = "use_pending_scan";
    /** v12b47：普通靠近确认驻留（对齐 MOD ProximityPolicy.NEAR_DWELL_MS=1500ms；原 2000ms） */
    public static final long NEAR_DWELL_MS = 1500;
    private static final long POLL_MS = 500;
    public static final String PREFS = "guard_prefs";
    private static final long RESULT_TIMEOUT_MS = 60000;
    private static final long SAMPLE_MIN_GAP_MS = 500;
    private static final int TREND_MAX = 40;
    private static final int TREND_MIN_N = 4;
    private static final long TREND_LOG_GAP_MS = 5000;
    public static final String SERVICE_UUID = "42594420-4155-544f-e0a9-e50e24dcca9e";
    private static final long SESSION_GAP_MS = 60000;
    /** v12b47：强信号快速靠近确认驻留（对齐 MOD FAST_NEAR_DWELL_MS=1000ms） */
    public static final long STRONG_DWELL_MS = 1000;
    /** v12b47：强信号判定=阈值+3dB（对齐 MOD strongNear: near+3） */
    public static final int STRONG_MARGIN = 3;
    public static final boolean USE_UUID_FILTER = true;
    private long aboveSince;
    private boolean adapterOff;
    private long belowDepartSince;
    private long belowSince;
    private boolean btReceiverRegistered;
    private final Callback cb;
    private final Context ctx;
    private boolean desired;
    private long lastAcceptAt;
    private long lastLogAt;
    private long lastResultAt;
    private long lastSeenAt;
    private boolean leavingFired;
    private volatile boolean linkConnected;
    /** v12b49（借鉴 MOD LinkScanPolicy）：链路连上时物理停扫，running 保持 true（FSM linkProbe 语义不变） */
    private boolean linkPaused;
    private boolean near;
    private boolean pendingMode;
    private int prepareCount;
    private long prepareLastAt;
    private int resultCount;
    private int retry;
    private int rssiWinLen;
    private int trendLen;
    private long trendLogAt;
    private volatile boolean running;
    private PendingIntent scanIntent;
    private BluetoothLeScanner scanner;
    private boolean sessionOpen;
    private long strongSince;
    private final Handler h = new Handler(Looper.getMainLooper());
    private int lastRssi = Integer.MIN_VALUE;
    private final int[] rssiWin = new int[3];
    private final int[] trendRssi = new int[TREND_MAX];
    private final long[] trendAt = new long[TREND_MAX];
    private String mode = "unset";
    private final Runnable restart = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            BleWatcher.this.begin();
        }
    };
    private final Runnable poll = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (BleWatcher.this.running) {
                if (BleWatcher.this.linkPaused) {
                    BleWatcher.this.h.postDelayed(this, 500L);
                    return;
                }
                long jElapsedRealtime = SystemClock.elapsedRealtime() - BleWatcher.this.lastResultAt;
                if (jElapsedRealtime < 60000) {
                    BleWatcher.this.evaluate();
                    BleWatcher.this.h.postDelayed(this, 500L);
                    return;
                }
                Trace.w("BLE: no scan result for " + (jElapsedRealtime / BleWatcher.STRONG_DWELL_MS) + "s, re-register scan");
                BleWatcher.this.retry = 0;
                BleWatcher.this.stop();
                BleWatcher.this.start();
            }
        }
    };
    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {@Override // android.content.BroadcastReceiver
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !"android.bluetooth.adapter.action.STATE_CHANGED".equals(intent.getAction())) {
                return;
            }
            int intExtra = intent.getIntExtra("android.bluetooth.adapter.extra.STATE", Integer.MIN_VALUE);
            Trace.i("BLE: adapter state changed -> " + intExtra);
            if (intExtra == 13 || intExtra == 10) {
                BleWatcher.this.adapterOff = true;
                BleWatcher.this.retry = 0;
                BleWatcher.this.h.removeCallbacks(BleWatcher.this.restart);
                boolean z = BleWatcher.this.running;
                BleWatcher.this.teardown();
                if (z) {
                    BleWatcher.this.cb.onScanError("adapter turned off");
                    return;
                }
                return;
            }
            if (intExtra == 12) {
                BleWatcher.this.adapterOff = false;
                if (BleWatcher.this.desired) {
                    BleWatcher.this.retry = 0;
                    BleWatcher.this.h.removeCallbacks(BleWatcher.this.restart);
                    BleWatcher.this.h.postDelayed(BleWatcher.this.restart, BleWatcher.DEPART_DWELL_MS);
                    Trace.i("BLE: adapter on, re-register scan in 3000ms");
                }
            }
        }
    };
    private final ScanCallback scanCallback = new ScanCallback() {@Override // android.bluetooth.le.ScanCallback
        public void onScanResult(int i, ScanResult scanResult) {
            BleWatcher.this.handleResult(scanResult);
        }

        @Override // android.bluetooth.le.ScanCallback
        public void onScanFailed(int i) {
            Trace.e("BLE: onScanFailed code=" + i);
            BleWatcher.this.teardown();
            BleWatcher.this.cb.onScanError("onScanFailed code=" + i);
            BleWatcher.this.scheduleRetry();
        }
    };

    public interface Callback {
        void onFar(int i);

        void onLeaving(int i);

        void onNear(int i);

        void onPrepare(int i);

        void onScanError(String str);

        void onSessionEnd();

        void onSessionStart(int i);
    }

    public static final class Trend {
        public float k;
        public int n;
        public boolean ok;
        public int rise;
        public long span;
    }

    public void handleResult(ScanResult scanResult) {
        BluetoothDevice device;
        String str;
        if (!this.running || scanResult == null || (device = scanResult.getDevice()) == null || !CAR_MAC_DEFAULT.equalsIgnoreCase(device.getAddress())) {
            return;
        }
        int rssi = scanResult.getRssi();
        long jElapsedRealtime = SystemClock.elapsedRealtime();
        if (!this.sessionOpen || jElapsedRealtime - this.lastSeenAt >= 60000) {
            this.sessionOpen = true;
            StringBuilder sb = new StringBuilder("BLE: session start rssi=");
            sb.append(rssi);
            if (this.lastSeenAt == 0) {
                str = " (first)";
            } else {
                str = " (gap=" + (jElapsedRealtime - this.lastSeenAt) + "ms)";
            }
            sb.append(str);
            Trace.i(sb.toString());
            this.cb.onSessionStart(rssi);
        }
        this.lastSeenAt = jElapsedRealtime;
        this.lastRssi = rssi;
        this.lastResultAt = jElapsedRealtime;
        if (jElapsedRealtime - this.lastAcceptAt >= 500) {
            this.lastAcceptAt = jElapsedRealtime;
            pushRssi(rssi);
        }
        this.resultCount++;
        if (jElapsedRealtime - this.lastLogAt >= STRONG_DWELL_MS) {
            this.lastLogAt = jElapsedRealtime;
            Trace.i("BLE: " + device.getAddress() + " rssi=" + rssi + " med=" + medianText());
        }
        evaluate();
    }

    public BleWatcher(Context context, Callback callback) {
        Context applicationContext = context.getApplicationContext();
        this.ctx = applicationContext;
        this.cb = callback;
        try {
            this.pendingMode = applicationContext.getSharedPreferences("guard_prefs", 0).getBoolean(KEY_USE_PENDING_SCAN, false);
        } catch (Throwable th) {
            this.pendingMode = false;
            Trace.w("BLE: read use_pending_scan failed, assume false: " + th);
        }
        INSTANCE = this;
    }

    public boolean isNear() {
        return this.near;
    }

    public long msSinceLastSeen() {
        if (this.lastSeenAt == 0) {
            return Long.MAX_VALUE;
        }
        return SystemClock.elapsedRealtime() - this.lastSeenAt;
    }

    public int lastRssi() {
        return this.lastRssi;
    }

    public int decisionRssi() {
        return rssiValue();
    }

    public void setLinkConnected(boolean z) {
        boolean changed = this.linkConnected != z;
        this.linkConnected = z;
        if (!changed) {
            return;
        }
        if (z) {
            pauseScanForLink();
        } else {
            // v12b51：连接期车停广播、扫描暂停 → lastSeen 一直是旧值；断开瞬间会被当成"无广播 N 秒"误判远。
            // 断链时把 lastSeen 重置为现在，给 10s 宽限等广播恢复。
            this.lastSeenAt = SystemClock.elapsedRealtime();
            resumeScanFromLink();
        }
    }

    /** 链路已连上 → 车端停广播、扫描空转 → 物理停扫省电（逻辑 running 保持 true） */
    private void pauseScanForLink() {
        if (!this.running || this.linkPaused) {
            return;
        }
        this.h.removeCallbacks(this.poll);
        BluetoothLeScanner sc = this.scanner;
        this.scanner = null;
        if (sc != null) {
            try {
                if (this.pendingMode && this.scanIntent != null) {
                    sc.stopScan(this.scanIntent);
                } else {
                    sc.stopScan(this.scanCallback);
                }
            } catch (Throwable th) {
                Trace.w("BLE: stopScan (pause) threw " + th);
            }
        }
        this.scanIntent = null;
        this.linkPaused = true;
        Trace.i("BLE: scan paused (link connected)");
    }

    /** 链路断开 → 恢复广播扫描（若仍需扫描 desired） */
    private void resumeScanFromLink() {
        if (!this.linkPaused) {
            return;
        }
        this.linkPaused = false;
        if (!this.desired) {
            return;
        }
        teardown();
        begin();
    }

    public boolean isLinkConnected() {
        return this.linkConnected;
    }

    public String mode() {
        return this.mode;
    }

    public boolean isRunning() {
        return this.running;
    }

    public void start() {
        this.desired = true;
        registerBtReceiver();
        if (this.running) {
            return;
        }
        this.retry = 0;
        begin();
    }

    
    public void begin() {
        if (this.running || !this.desired) {
            return;
        }
        if (!hasPermission()) {
            Trace.e("BLE: missing ACCESS_FINE_LOCATION, scan not started");
            this.cb.onScanError("missing ACCESS_FINE_LOCATION");
            return;
        }
        BluetoothManager bluetoothManager = (BluetoothManager) this.ctx.getSystemService("bluetooth");
        BluetoothAdapter adapter = bluetoothManager == null ? null : bluetoothManager.getAdapter();
        if (adapter == null) {
            Trace.e("BLE: no bluetooth adapter");
            fail("no adapter");
            return;
        }
        if (!adapter.isEnabled()) {
            this.adapterOff = true;
            Trace.w("BLE: adapter disabled, waiting for STATE_ON");
            teardown();
            this.cb.onScanError("adapter disabled");
            return;
        }
        this.adapterOff = false;
        BluetoothLeScanner bluetoothLeScanner = adapter.getBluetoothLeScanner();
        this.scanner = bluetoothLeScanner;
        if (bluetoothLeScanner == null) {
            Trace.e("BLE: no BluetoothLeScanner");
            fail("no scanner");
            return;
        }
        this.linkPaused = false;
        List<ScanFilter> listBuildFilters = buildFilters();
        ScanSettings scanSettingsBuild = new ScanSettings.Builder().setScanMode(2).setReportDelay(this.pendingMode ? 500L : 0L).build();
        try {
            if (this.pendingMode) {
                PendingIntent pendingIntentBuildScanIntent = buildScanIntent();
                this.scanIntent = pendingIntentBuildScanIntent;
                this.scanner.startScan(listBuildFilters, scanSettingsBuild, pendingIntentBuildScanIntent);
                Trace.i("BLE: scan mode=pendingintent reportDelay=500");
            } else {
                this.scanner.startScan(listBuildFilters, scanSettingsBuild, this.scanCallback);
                Trace.i("BLE: scan mode=callback");
            }
            this.running = true;
            this.near = false;
            this.lastRssi = Integer.MIN_VALUE;
            this.rssiWinLen = 0;
            this.aboveSince = 0L;
            this.belowSince = 0L;
            this.leavingFired = false;
            this.belowDepartSince = 0L;
            this.lastAcceptAt = 0L;
            this.strongSince = 0L;
            this.prepareCount = 0;
            this.prepareLastAt = 0L;
            this.lastResultAt = SystemClock.elapsedRealtime();
            this.resultCount = 0;
            this.lastLogAt = 0L;
            this.h.postDelayed(this.poll, 500L);
            Trace.i("BLE: scan started, mode=" + this.mode + ", filters=" + listBuildFilters.size());
        } catch (Throwable th) {
            Trace.e("BLE: startScan threw " + th);
            fail("startScan threw " + th);
        }
    }

    private void fail(String str) {
        teardown();
        this.cb.onScanError(str);
        scheduleRetry();
    }

    
    public void scheduleRetry() {
        if (!this.desired || this.adapterOff) {
            return;
        }
        int i = this.retry;
        long[] jArr = BACKOFF_MS;
        if (i >= jArr.length) {
            Trace.e("BLE: scan gave up after " + this.retry + " retries, waiting for motion/BT event");
            this.cb.onScanError("scan gave up after " + this.retry + " retries");
            return;
        }
        long j = jArr[i];
        this.retry = i + 1;
        this.h.removeCallbacks(this.restart);
        this.h.postDelayed(this.restart, j);
        Trace.w("BLE: retry #" + this.retry + " in " + j + "ms");
    }

    private List<ScanFilter> buildFilters() {
        ArrayList arrayList = new ArrayList();
        try {
            arrayList.add(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(UUID.fromString(SERVICE_UUID))).build());
            this.mode = "service-uuid + client-side filter";
            return arrayList;
        } catch (Throwable th) {
            Trace.w("BLE: uuid filter build threw " + th + ", fallback to all-match");
            arrayList.clear();
            arrayList.add(new ScanFilter.Builder().build());
            this.mode = "all-match + client-side filter";
            return arrayList;
        }
    }

    private void pushRssi(int i) {
        int i2 = this.rssiWinLen;
        int[] iArr = this.rssiWin;
        if (i2 < iArr.length) {
            this.rssiWinLen = i2 + 1;
            iArr[i2] = i;
        } else {
            iArr[0] = iArr[1];
            iArr[1] = iArr[2];
            iArr[2] = i;
        }
        pushTrend(i, SystemClock.elapsedRealtime());
    }

    private void pushTrend(int i, long j) {
        if (this.trendLen >= TREND_MAX) {
            int[] iArr = this.trendRssi;
            System.arraycopy(iArr, 1, iArr, 0, 39);
            long[] jArr = this.trendAt;
            System.arraycopy(jArr, 1, jArr, 0, 39);
            this.trendLen = 39;
        }
        int[] iArr2 = this.trendRssi;
        int i2 = this.trendLen;
        iArr2[i2] = i;
        this.trendAt[i2] = j;
        this.trendLen = i2 + 1;
    }

    public Trend approachTrend() {
        int i;
        Trend trend = new Trend();
        long jElapsedRealtime = SystemClock.elapsedRealtime();
        int i2 = this.trendLen;
        boolean z = false;
        int i3 = 0;
        while (true) {
            i = this.trendLen;
            if (i3 >= i) {
                break;
            }
            if (jElapsedRealtime - this.trendAt[i3] <= Thresholds.HB_DEAD_MS) {
                i2 = i3;
                break;
            }
            i3++;
        }
        int i4 = i - i2;
        trend.n = i4;
        if (i4 < TREND_MIN_N) {
            logTrend(trend);
            return trend;
        }
        long[] jArr = this.trendAt;
        trend.span = jArr[this.trendLen - 1] - jArr[i2];
        int i5 = this.trendRssi[this.trendLen - 1];
        int iMin = Integer.MAX_VALUE;
        for (int i6 = i2; i6 < this.trendLen; i6++) {
            iMin = Math.min(iMin, this.trendRssi[i6]);
        }
        trend.rise = i5 - iMin;
        trend.k = trend.span > 0 ? (trend.rise * 1000.0f) / trend.span : 0.0f;
        boolean z2 = iMin < Thresholds.LOCK_FIRE && i5 >= Thresholds.LOCK_FIRE;
        int[] iArr = new int[i4];
        int i7 = 0;
        while (i7 < i4) {
            int i8 = this.trendRssi[Math.max(0, i7 - 1) + i2];
            int[] iArr2 = this.trendRssi;
            int i9 = iArr2[i2 + i7];
            int i10 = i7 + 1;
            int i11 = iArr2[Math.min(i4 - 1, i10) + i2];
            iArr[i7] = (((i8 + i9) + i11) - Math.max(i8, Math.max(i9, i11))) - Math.min(i8, Math.min(i9, i11));
            i7 = i10;
        }
        int i12 = 0;
        int i13 = 0;
        for (int iMax = Math.max(1, i4 - 4); iMax < i4; iMax++) {
            i12++;
            if (iArr[iMax] - iArr[iMax - 1] >= -2) {
                i13++;
            }
        }
        boolean z3 = i12 >= 3 && i13 >= 3;
        if (z2 && trend.rise >= 9 && z3) {
            z = true;
        }
        trend.ok = z;
        logTrend(trend);
        return trend;
    }

    private void logTrend(Trend trend) {
        long jElapsedRealtime = SystemClock.elapsedRealtime();
        if (jElapsedRealtime - this.trendLogAt < TREND_LOG_GAP_MS) {
            return;
        }
        this.trendLogAt = jElapsedRealtime;
        Trace.i("BLE: trend n=" + trend.n + " span=" + trend.span + " rise=" + trend.rise + " k=" + trend.k + " ok=" + trend.ok);
    }

    private int median() {
        int i = this.rssiWinLen;
        int[] iArr = this.rssiWin;
        if (i < iArr.length) {
            return Integer.MIN_VALUE;
        }
        int i2 = iArr[0];
        int i3 = iArr[1];
        int i4 = iArr[2];
        int iMax = Math.max(i2, Math.max(i3, i4));
        return (((i2 + i3) + i4) - iMax) - Math.min(i2, Math.min(i3, i4));
    }

    private int rssiValue() {
        int iMedian = median();
        return iMedian == Integer.MIN_VALUE ? this.lastRssi : iMedian;
    }

    private String medianText() {
        int iMedian = median();
        return iMedian == Integer.MIN_VALUE ? "-" : String.valueOf(iMedian);
    }

    
    public void evaluate() {
        long jElapsedRealtime = SystemClock.elapsedRealtime();
        if (this.sessionOpen) {
            long j = this.lastSeenAt;
            if (j != 0 && jElapsedRealtime - j >= 60000) {
                this.sessionOpen = false;
                Trace.i("BLE: session end (no advertisement for " + ((jElapsedRealtime - this.lastSeenAt) / STRONG_DWELL_MS) + "s)");
                this.cb.onSessionEnd();
            }
        }
        int iRssiValue = rssiValue();
        if (iRssiValue == Integer.MIN_VALUE || jElapsedRealtime - this.lastResultAt > 10000) {
            if (this.linkConnected) {
                this.aboveSince = 0L;
                this.belowSince = 0L;
                return;
            }
            if (this.near) {
                this.near = false;
                Trace.i("BLE: no advertisement for 10s -> FAR");
                this.cb.onFar(iRssiValue);
            }
            this.aboveSince = 0L;
            this.belowSince = 0L;
            this.strongSince = 0L;
            this.rssiWinLen = 0;
            this.prepareCount = 0;
            this.prepareLastAt = 0L;
            return;
        }
        int iStrongThr = Thresholds.UNLOCK_FIRE + STRONG_MARGIN;
        boolean z = this.lastRssi >= iStrongThr && iRssiValue >= iStrongThr;
        if (!z) {
            this.strongSince = 0L;
        } else if (this.strongSince == 0) {
            this.strongSince = jElapsedRealtime;
        }
        boolean z2 = this.near;
        if (!z2 && z) {
            long j2 = this.strongSince;
            if (j2 != 0 && jElapsedRealtime - j2 >= STRONG_DWELL_MS) {
                this.near = true;
                this.aboveSince = 0L;
                this.belowSince = 0L;
                this.leavingFired = false;
                this.belowDepartSince = 0L;
                Trace.i("BLE: NEAR-FAST (rssi=" + this.lastRssi + " med=" + medianText() + " strong " + (jElapsedRealtime - this.strongSince) + "ms)");
                this.cb.onNear(iRssiValue);
                return;
            }
        }
        if (iRssiValue >= Thresholds.UNLOCK_FIRE) {
            this.belowSince = 0L;
            long j3 = this.aboveSince;
            if (j3 == 0) {
                this.aboveSince = jElapsedRealtime;
            } else if (!z2 && jElapsedRealtime - j3 >= NEAR_DWELL_MS) {
                this.near = true;
                this.leavingFired = false;
                this.belowDepartSince = 0L;
                Trace.i("BLE: NEAR (rssi=" + iRssiValue + " med=" + medianText() + " held " + (jElapsedRealtime - this.aboveSince) + "ms)");
                this.cb.onNear(iRssiValue);
            }
        } else if (iRssiValue <= Thresholds.UNLOCK_FIRE - 8) {
            this.aboveSince = 0L;
            long j4 = this.belowSince;
            if (j4 == 0) {
                this.belowSince = jElapsedRealtime;
            } else if (z2 && jElapsedRealtime - j4 >= DEPART_DWELL_MS) {
                this.near = false;
                Trace.i("BLE: FAR (rssi=" + iRssiValue + " med=" + medianText() + " held " + (jElapsedRealtime - this.belowSince) + "ms)");
                this.cb.onFar(iRssiValue);
            }
        } else {
            this.aboveSince = 0L;
            this.belowSince = 0L;
        }
        boolean z3 = this.near;
        if (!z3 || this.leavingFired) {
            if (!z3) {
                this.belowDepartSince = 0L;
            }
        } else if (iRssiValue <= Thresholds.LOCK_PREP) {
            if (this.belowDepartSince == 0) {
                this.belowDepartSince = jElapsedRealtime;
            }
            if (jElapsedRealtime - this.belowDepartSince >= DEPART_DWELL_MS) {
                this.leavingFired = true;
                Trace.i("BLE: LEAVING (rssi=" + iRssiValue + " med=" + medianText() + " held " + (jElapsedRealtime - this.belowDepartSince) + "ms)");
                this.cb.onLeaving(iRssiValue);
            }
        } else {
            this.belowDepartSince = 0L;
        }
        if (!this.near && this.lastRssi >= Thresholds.PULL_ABS && iRssiValue >= Thresholds.PULL_ABS) {
            long j5 = this.prepareLastAt;
            if (j5 == 0 || jElapsedRealtime - j5 >= 500) {
                this.prepareCount++;
                this.prepareLastAt = jElapsedRealtime;
            }
            if (this.prepareCount >= 2) {
                this.prepareCount = 0;
                Trace.i("BLE: PREPARE rssi=" + this.lastRssi + " med=" + medianText() + " thr=" + Thresholds.PULL_ABS);
                this.cb.onPrepare(iRssiValue);
                return;
            }
            return;
        }
        this.prepareCount = 0;
        this.prepareLastAt = 0L;
    }

    public void resetNear() {
        if (this.near || this.aboveSince != 0 || this.belowSince != 0) {
            Trace.i("BLE: near state reset (was near=" + this.near + ")");
        }
        this.near = false;
        this.aboveSince = 0L;
        this.belowSince = 0L;
        this.leavingFired = false;
        this.belowDepartSince = 0L;
        this.lastRssi = Integer.MIN_VALUE;
        this.rssiWinLen = 0;
        this.lastAcceptAt = 0L;
        this.strongSince = 0L;
        this.prepareCount = 0;
        this.prepareLastAt = 0L;
    }

    public void stop() {
        this.desired = false;
        this.linkPaused = false;
        this.linkConnected = false;
        this.retry = 0;
        this.h.removeCallbacks(this.restart);
        unregisterBtReceiver();
        boolean z = this.running;
        teardown();
        if (this.near) {
            this.near = false;
        }
        this.strongSince = 0L;
        this.prepareCount = 0;
        this.prepareLastAt = 0L;
        this.lastAcceptAt = 0L;
        Trace.i("BLE: scan stopped (wasRunning=" + z + ")");
    }

    
    public void teardown() {
        PendingIntent pendingIntent;
        this.running = false;
        this.h.removeCallbacks(this.poll);
        BluetoothLeScanner bluetoothLeScanner = this.scanner;
        this.scanner = null;
        if (bluetoothLeScanner != null) {
            try {
                if (this.pendingMode && (pendingIntent = this.scanIntent) != null) {
                    bluetoothLeScanner.stopScan(pendingIntent);
                } else {
                    bluetoothLeScanner.stopScan(this.scanCallback);
                }
            } catch (Throwable th) {
                Trace.w("BLE: stopScan threw " + th);
            }
        }
        this.scanIntent = null;
    }

    private PendingIntent buildScanIntent() {
        Intent intent = new Intent(this.ctx, (Class<?>) ScanResultReceiver.class);
        intent.setAction(ScanResultReceiver.ACTION_SCAN_RESULT);
        return PendingIntent.getBroadcast(this.ctx, 4348210, intent, Build.VERSION.SDK_INT >= 31 ? 167772160 : 134217728);
    }

    public void applyMode(boolean z) {
        if (this.pendingMode == z) {
            return;
        }
        boolean zIsRunning = isRunning();
        if (zIsRunning) {
            teardown();
        }
        this.pendingMode = z;
        if (zIsRunning) {
            begin();
        }
        Trace.i("BLE: scan mode switch to ".concat(z ? "pendingintent" : "callback"));
    }

    public boolean isPendingMode() {
        return this.pendingMode;
    }

    private void registerBtReceiver() {
        if (this.btReceiverRegistered) {
            return;
        }
        try {
            this.ctx.registerReceiver(this.btReceiver, new IntentFilter("android.bluetooth.adapter.action.STATE_CHANGED"));
            this.btReceiverRegistered = true;
        } catch (Throwable th) {
            Trace.w("BLE: registerReceiver failed: " + th);
        }
    }

    private void unregisterBtReceiver() {
        if (this.btReceiverRegistered) {
            try {
                this.ctx.unregisterReceiver(this.btReceiver);
            } catch (Throwable th) {
                Trace.w("BLE: unregisterReceiver failed: " + th);
            }
            this.btReceiverRegistered = false;
        }
    }

    private boolean hasPermission() {
        return this.ctx.checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") == 0;
    }
}
