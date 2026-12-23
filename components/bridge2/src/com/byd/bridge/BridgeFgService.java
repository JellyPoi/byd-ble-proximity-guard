package com.byd.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * 常驻前台服务：唯一目的是把宿主进程提到 FOREGROUND_SERVICE 级别，
 * 让系统在息屏时不再挂起该 App 的 BLE 扫描（实测息屏 Suspended Time≈100%、0 results）。
 * 不做任何 BLE 操作，不持有状态，可随时 stopService 回滚。
 */
public class BridgeFgService extends Service {

    private static final String TAG = "BYDBRIDGE";
    private static final String CH_ID = "byd_bridge_fg";
    private static final int NOTIF_ID = 8002;

    // R13：心跳保活线程（服务存活期间每 2 s 一条 cmd=8008 回执）
    private volatile boolean hbRun = true;
    private Thread hbThread;

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                        CH_ID, "钥匙守候", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                if (nm != null) {
                    nm.createNotificationChannel(ch);
                }
                b = new Notification.Builder(this, CH_ID);
            } else {
                b = new Notification.Builder(this).setPriority(Notification.PRIORITY_LOW);
            }
            Notification n = b.setContentTitle("钥匙守候")
                    .setContentText("保持连接就绪")
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setOngoing(true)
                    .setShowWhen(false)
                    .build();
            startForeground(NOTIF_ID, n);
            Log.i(TAG, "BridgeFgService foreground started id=" + NOTIF_ID);
        } catch (Throwable t) {
            Log.e(TAG, "startForeground failed, " + t.getClass().getName()
                    + ": " + String.valueOf(t.getMessage()), t);
        }

        // R13：心跳线程（在 startForeground 之后）
        hbThread = new Thread(new Runnable() {
            public void run() {
                while (hbRun) {
                    try { GuardBridge.sendHeartbeat(BridgeFgService.this); } catch (Throwable ignored) {}
                    try { Thread.sleep(2000L); } catch (InterruptedException e) { return; }
                }
            }
        }, "BYDBRIDGE-hb");
        hbThread.setDaemon(true);
        hbThread.start();
        Log.i(TAG, "BridgeFgService heartbeat thread started 2000ms");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        hbRun = false;
        if (hbThread != null) hbThread.interrupt();
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        Log.i(TAG, "BridgeFgService destroyed");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
