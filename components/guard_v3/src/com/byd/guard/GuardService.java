package com.byd.guard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.os.SystemClock;

public class GuardService extends Service implements GuardFsm.Listener {
    public static final String ACTION_ARM_NOW = "com.byd.guard.action.ARM_NOW";
    public static final String ACTION_DIAG_RELEASE = "com.byd.guard.action.DIAG_RELEASE";
    public static final String ACTION_DIAG_SCAN = "com.byd.guard.action.DIAG_SCAN";
    public static final String ACTION_LAUNCH_NOW = "com.byd.guard.action.LAUNCH_NOW";
    public static final String ACTION_START = "com.byd.guard.action.START";
    public static final String ACTION_STOP = "com.byd.guard.action.STOP";
    private static final String CH_ID = "guard";
    private static final int NOTIF_ID = 1001;
    private static final int NOTIF_ID_LOCK = 1002;
    public static volatile boolean RUNNING = false;
    public static volatile long STARTED_AT = 0;
    public static volatile String STATE_TEXT = "未启动";
    private DiagScanner diag;
    private GuardFsm fsm;
    private NotificationManager nm;

    @Override // android.app.Service
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override // android.app.Service
    public void onCreate() {
        super.onCreate();
        Trace.init(this);
        Thresholds.load(this);
        this.nm = (NotificationManager) getSystemService("notification");
        NotificationChannel notificationChannel = new NotificationChannel(CH_ID, "守候", NotificationManager.IMPORTANCE_LOW);
        notificationChannel.setShowBadge(false);
        notificationChannel.setDescription("BydGuard 守候状态");
        this.nm.createNotificationChannel(notificationChannel);
        GuardFsm guardFsm = new GuardFsm(this, this);
        this.fsm = guardFsm;
        guardFsm.registerBridge();
        startForeground(NOTIF_ID, buildNotification("初始化中"));
        RUNNING = true;
        STARTED_AT = SystemClock.elapsedRealtime();
        Trace.i("Service: onCreate");
    }

    
    
    @Override // android.app.Service
    public int onStartCommand(Intent intent, int i, int i2) {
        byte b;
        String action = intent == null ? ACTION_START : intent.getAction();
        if (action == null) {
            action = ACTION_START;
        }
        Trace.i("Service: onStartCommand action=" + action);
        switch (action) {
            case "com.byd.guard.action.DIAG_RELEASE":
                b = 3;
                break;
            case "com.byd.guard.action.LAUNCH_NOW":
                b = 1;
                break;
            case "com.byd.guard.action.DIAG_SCAN":
                b = 4;
                break;
            case "com.byd.guard.action.START":
                b = 5;
                break;
            case "com.byd.guard.action.STOP":
                b = 0;
                break;
            case "com.byd.guard.action.ARM_NOW":
                b = 2;
                break;
            default:
                b = -1;
                break;
        }
        if (b == 0) {
            DiagScanner diagScanner = this.diag;
            if (diagScanner != null) {
                diagScanner.stop("stop action");
            }
            GuardFsm guardFsm = this.fsm;
            if (guardFsm != null) {
                guardFsm.stop();
            }
            RUNNING = false;
            STATE_TEXT = "已停止";
            Trace.i("Service: stopSelf by action");
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (b == 1) {
            GuardFsm guardFsm2 = this.fsm;
            if (guardFsm2 != null) {
                if (!guardFsm2.isStarted()) {
                    this.fsm.start();
                }
                this.fsm.manualLaunch();
            }
        } else if (b == 2) {
            GuardFsm guardFsm3 = this.fsm;
            if (guardFsm3 != null) {
                if (!guardFsm3.isStarted()) {
                    this.fsm.start();
                }
                Trace.i("Service: ARM_NOW -> simulate motion");
                this.fsm.onMotion();
            }
        } else if (b == 3) {
            GuardFsm guardFsm4 = this.fsm;
            if (guardFsm4 == null) {
                Trace.w("Service: DIAG_RELEASE ignored (fsm null)");
            } else {
                guardFsm4.diagRelease();
            }
        } else if (b == 4) {
            GuardFsm guardFsm5 = this.fsm;
            if (guardFsm5 != null && guardFsm5.isStarted()) {
                Trace.i("DIAG: stopping normal fsm scan for diagnostic window");
                this.fsm.stop();
            }
            if (this.diag == null) {
                DiagScanner diagScanner2 = new DiagScanner(this);
                this.diag = diagScanner2;
                diagScanner2.setStopListener(new DiagScanner.StopListener() {@Override // com.byd.guard.DiagScanner.StopListener
                    public void onDiagStopped(String str) {
                        Trace.i("DIAG: end (" + str + ") -> resume normal scan");
                        if (GuardService.this.fsm == null) {
                            return;
                        }
                        if (!GuardService.this.fsm.isStarted()) {
                            GuardService.this.fsm.start();
                        }
                        GuardService.this.fsm.ensureScan("diag end");
                    }
                });
            }
            this.diag.start();
        } else {
            GuardFsm guardFsm6 = this.fsm;
            if (guardFsm6 != null) {
                if (!guardFsm6.isStarted()) {
                    this.fsm.start();
                }
                this.fsm.ensureScan("service start");
            }
        }
        updateNotification();
        return START_STICKY;
    }

    @Override // android.app.Service
    public void onDestroy() {
        Trace.i("Service: onDestroy");
        // v12b42（B9）：先置 RUNNING=false 并最终 cancel 通知，避免 fsm.stop() 回调 onState 时把常驻通知重新贴回去
        RUNNING = false;
        STATE_TEXT = "已停止";
        DiagScanner diagScanner = this.diag;
        if (diagScanner != null) {
            diagScanner.stop("service destroy");
            this.diag = null;
        }
        GuardFsm guardFsm = this.fsm;
        if (guardFsm != null) {
            guardFsm.stop();
        }
        if (this.nm != null) {
            this.nm.cancel(NOTIF_ID);
        }
        super.onDestroy();
    }

    @Override // com.byd.guard.GuardFsm.Listener
    public void onState(GuardFsm.State state, String str) {
        String str2;
        StringBuilder sb = new StringBuilder();
        sb.append(state.name());
        if (str == null) {
            str2 = "";
        } else {
            str2 = " · " + str;
        }
        sb.append(str2);
        STATE_TEXT = sb.toString();
        updateNotification();
    }

    @Override // com.byd.guard.GuardFsm.Listener
    public void onLockResult(int i) {
        notifyLockResult(i);
    }

    public void notifyLockResult(int i) {
        String str;
        String str2;
        if (i == GuardFsm.LOCK_RESULT_LOCKED) {
            Trace.i("Service: lock result = locked, no notification");
            return;
        }
        if (i == GuardFsm.LOCK_RESULT_NOT_LOCKED) {
            str = "上锁未成功";
            str2 = "本次离车未上锁，请手动锁车";
        } else if (i == GuardFsm.LOCK_RESULT_UNKNOWN) {
            str = "上锁结果未确认";
            str2 = "未收到车辆锁态，请检查车辆";
        } else {
            if (i != GuardFsm.LOCK_RESULT_UNLOCK_UNCONFIRMED) {
                Trace.w("Service: notifyLockResult unknown kind=" + i);
                return;
            }
            str = "解锁未确认";
            str2 = "未收到解锁回执，请手动解锁";
        }
        NotificationManager notificationManager = this.nm;
        if (notificationManager == null) {
            return;
        }
        try {
            notificationManager.notify(NOTIF_ID_LOCK, buildLockNotification(str, str2));
            Trace.i("Service: lock notification kind=" + i + " title=" + str);
        } catch (Throwable th) {
            Trace.e("Service: notifyLockResult threw " + th);
        }
    }

    private Notification buildLockNotification(String str, String str2) {
        Intent intent = new Intent(this, (Class<?>) SelfCheckActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return new Notification.Builder(this, CH_ID).setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(str).setContentText(str2).setOngoing(false).setAutoCancel(true).setOnlyAlertOnce(false).setShowWhen(true).setContentIntent(PendingIntent.getActivity(this, NOTIF_ID_LOCK, intent, PendingIntent.FLAG_UPDATE_CURRENT)).build();
    }

    private void updateNotification() {
        if (this.nm == null || !RUNNING) {
            return;
        }
        // STATE_TEXT 形如 "ARMED · service start"（已含状态名），v12b40 不再重复拼 state
        this.nm.notify(NOTIF_ID, buildNotification("BydGuard " + STATE_TEXT));
    }

    private Notification buildNotification(String str) {
        Intent intent = new Intent(this, (Class<?>) SelfCheckActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return new Notification.Builder(this, CH_ID).setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("BydGuard 守候中").setContentText(str).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false).setContentIntent(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT)).build();
    }

    public static void start(Context context) {
        Intent intent = new Intent(context, (Class<?>) GuardService.class);
        intent.setAction(ACTION_START);
        context.startForegroundService(intent);
    }

    public static void stop(Context context) {
        Intent intent = new Intent(context, (Class<?>) GuardService.class);
        intent.setAction(ACTION_STOP);
        try {
            context.startService(intent);
        } catch (Throwable unused) {
        }
        context.stopService(new Intent(context, (Class<?>) GuardService.class));
    }
}
