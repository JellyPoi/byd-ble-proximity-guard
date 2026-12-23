package com.byd.guard;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.SparseArray;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class DiagScanner {
    private static final long DURATION_MS = 60000;
    private int count;
    private final Context ctx;
    private boolean running;
    private BluetoothLeScanner scanner;
    private volatile StopListener stopListener;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable stopper = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            Trace.i("DIAG scan window ended, total=" + DiagScanner.this.count);
            if (DiagScanner.this.count == 0) {
                Trace.i("DIAG no result in 60s");
            }
            DiagScanner.this.stop("timeout");
        }
    };
    private final ScanCallback cb = new ScanCallback() {@Override // android.bluetooth.le.ScanCallback
        public void onScanResult(int i, ScanResult scanResult) {
            if (DiagScanner.this.running) {
                DiagScanner.this.count++;
                Trace.i(DiagScanner.format(scanResult));
            }
        }

        @Override // android.bluetooth.le.ScanCallback
        public void onBatchScanResults(List<ScanResult> list) {
            if (!DiagScanner.this.running || list == null) {
                return;
            }
            for (ScanResult scanResult : list) {
                DiagScanner.this.count++;
                Trace.i(DiagScanner.format(scanResult));
            }
        }

        @Override // android.bluetooth.le.ScanCallback
        public void onScanFailed(int i) {
            Trace.i("DIAG scanFailed code=" + i);
            DiagScanner.this.stop("scanFailed");
        }
    };

    interface StopListener {
        void onDiagStopped(String str);
    }

    DiagScanner(Context context) {
        this.ctx = context.getApplicationContext();
    }

    boolean isRunning() {
        return this.running;
    }

    void setStopListener(StopListener stopListener) {
        this.stopListener = stopListener;
    }

    boolean start() {
        if (this.running) {
            Trace.i("DIAG already running, ignore start");
            return true;
        }
        if (this.ctx.checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") != 0) {
            Trace.e("DIAG missing ACCESS_FINE_LOCATION");
            return false;
        }
        BluetoothManager bluetoothManager = (BluetoothManager) this.ctx.getSystemService("bluetooth");
        BluetoothAdapter adapter = bluetoothManager == null ? null : bluetoothManager.getAdapter();
        if (adapter == null) {
            Trace.e("DIAG no bluetooth adapter");
            return false;
        }
        if (!adapter.isEnabled()) {
            Trace.e("DIAG adapter disabled");
            return false;
        }
        BluetoothLeScanner bluetoothLeScanner = adapter.getBluetoothLeScanner();
        this.scanner = bluetoothLeScanner;
        if (bluetoothLeScanner == null) {
            Trace.e("DIAG no BluetoothLeScanner");
            return false;
        }
        ScanSettings scanSettingsBuild = new ScanSettings.Builder().setScanMode(2).setReportDelay(0L).build();
        this.count = 0;
        try {
            this.scanner.startScan((List<ScanFilter>) null, scanSettingsBuild, this.cb);
            this.running = true;
            Trace.i("DIAG scan started: no filter, 60s, LOW_LATENCY");
            this.h.postDelayed(this.stopper, DURATION_MS);
            return true;
        } catch (Throwable th) {
            Trace.e("DIAG startScan threw " + th);
            this.scanner = null;
            return false;
        }
    }

    void stop(String str) {
        if (this.running) {
            this.running = false;
            this.h.removeCallbacks(this.stopper);
            BluetoothLeScanner bluetoothLeScanner = this.scanner;
            this.scanner = null;
            if (bluetoothLeScanner != null) {
                try {
                    bluetoothLeScanner.stopScan(this.cb);
                } catch (Throwable th) {
                    Trace.w("DIAG stopScan threw " + th);
                }
            }
            Trace.i("DIAG scan stopped (" + str + "), total=" + this.count);
            StopListener stopListener = this.stopListener;
            if (stopListener != null) {
                try {
                    stopListener.onDiagStopped(str);
                } catch (Throwable th2) {
                    Trace.e("DIAG stopListener threw " + th2);
                }
            }
        }
    }

    
    public static String format(ScanResult scanResult) {
        if (scanResult == null) {
            return "DIAG null-result";
        }
        BluetoothDevice device = scanResult.getDevice();
        String strValueOf = device == null ? "?" : String.valueOf(device.getAddress());
        ScanRecord scanRecord = scanResult.getScanRecord();
        String deviceName = scanRecord == null ? null : scanRecord.getDeviceName();
        StringBuilder sb = new StringBuilder(192);
        sb.append("DIAG addr=");
        sb.append(strValueOf);
        sb.append(" rssi=");
        sb.append(scanResult.getRssi());
        sb.append(" name=");
        sb.append(deviceName != null ? deviceName.replace(' ', '_') : "?");
        sb.append(" uuids=");
        sb.append(uuidList(scanRecord));
        sb.append(" mfr=");
        sb.append(mfrList(scanRecord));
        sb.append(" svcData=");
        sb.append(svcDataList(scanRecord));
        return sb.toString();
    }

    private static String uuidList(ScanRecord scanRecord) {
        ArrayList arrayList = new ArrayList();
        if (scanRecord != null) {
            List<ParcelUuid> serviceUuids = scanRecord.getServiceUuids();
            if (serviceUuids != null) {
                for (ParcelUuid parcelUuid : serviceUuids) {
                    if (parcelUuid != null && !arrayList.contains(parcelUuid.toString())) {
                        arrayList.add(parcelUuid.toString());
                    }
                }
            }
            Map<ParcelUuid, byte[]> serviceData = scanRecord.getServiceData();
            if (serviceData != null) {
                for (ParcelUuid parcelUuid2 : serviceData.keySet()) {
                    if (parcelUuid2 != null && !arrayList.contains(parcelUuid2.toString())) {
                        arrayList.add(parcelUuid2.toString());
                    }
                }
            }
        }
        return "[" + join(arrayList) + "]";
    }

    private static String mfrList(ScanRecord scanRecord) {
        SparseArray<byte[]> manufacturerSpecificData;
        ArrayList arrayList = new ArrayList();
        if (scanRecord != null && (manufacturerSpecificData = scanRecord.getManufacturerSpecificData()) != null) {
            for (int i = 0; i < manufacturerSpecificData.size(); i++) {
                arrayList.add(manufacturerSpecificData.keyAt(i) + ":" + hex(manufacturerSpecificData.valueAt(i), 40));
            }
        }
        return "[" + join(arrayList) + "]";
    }

    private static String svcDataList(ScanRecord scanRecord) {
        Map<ParcelUuid, byte[]> serviceData;
        ArrayList arrayList = new ArrayList();
        if (scanRecord != null && (serviceData = scanRecord.getServiceData()) != null) {
            for (Map.Entry<ParcelUuid, byte[]> entry : serviceData.entrySet()) {
                if (entry.getKey() != null) {
                    arrayList.add(entry.getKey() + ":" + hex(entry.getValue(), 20));
                }
            }
        }
        return "[" + join(arrayList) + "]";
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static String hex(byte[] bArr, int i) {
        if (bArr == null || bArr.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(bArr.length * 2);
        for (byte b : bArr) {
            if (sb.length() >= i) {
                break;
            }
            int i2 = b & 255;
            if (i2 < 16) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(i2));
        }
        return sb.toString();
    }
}
