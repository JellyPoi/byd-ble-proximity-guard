package com.byd.guard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机广播：BOOT_COMPLETED → 启动守候前台服务。
 * v12b43（B11）：删除旧的“开机首启车控 App + 回桌面”逻辑（会闪前台，违反零前台硬判据；OEM 也拦 BOOT_COMPLETED）。
 */
public class BootReceiver extends BroadcastReceiver {
    public static final String PREFS = "guard_prefs";

    @Override
    public void onReceive(Context context, Intent intent) {
        if ("android.intent.action.BOOT_COMPLETED".equals(intent == null ? null : intent.getAction())) {
            Trace.init(context);
            Trace.i("Boot: BOOT_COMPLETED -> start foreground service");
            try {
                GuardService.start(context);
            } catch (Throwable th) {
                Trace.e("Boot: start service failed: " + th);
            }
        }
    }
}
