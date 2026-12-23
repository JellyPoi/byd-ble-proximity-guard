package com.byd.guard;

import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import java.util.ArrayList;

public class ScanResultReceiver extends BroadcastReceiver {
    public static final String ACTION_SCAN_RESULT = "com.byd.guard.SCAN_RESULT";
    private static final String EXTRA_ERROR = "android.bluetooth.le.extra.ERROR_CODE";
    private static final String EXTRA_LIST = "android.bluetooth.le.extra.LIST_SCAN_RESULT";

    @Override // android.content.BroadcastReceiver
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        try {
            int intExtra = intent.getIntExtra(EXTRA_ERROR, 0);
            if (intExtra != 0) {
                Trace.w("BLE: scan failed:" + intExtra);
                return;
            }
            ArrayList<ScanResult> parcelableArrayListExtra = intent.getParcelableArrayListExtra(EXTRA_LIST);
            if (parcelableArrayListExtra == null) {
                return;
            }
            BleWatcher bleWatcher = BleWatcher.INSTANCE;
            if (bleWatcher == null) {
                Trace.w("BLE: scan receiver no watcher");
                return;
            }
            for (ScanResult scanResult : parcelableArrayListExtra) {
                if (scanResult != null) {
                    bleWatcher.handleResult(scanResult);
                }
            }
        } catch (Throwable th) {
            Trace.w("BLE: scan receiver ex " + th);
        }
    }
}
