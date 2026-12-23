package com.byd.bridge;

import android.app.Activity;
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
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 极薄桥接入口：把 com.byd.guard.CMD 广播翻译成官方进程内的 BtKeyService.onSendBtKeyCmd(int)。
 * 只做转发，不碰 BLE 协议，不持有任何状态。
 * 门禁：预共享 token（getSendingUid 在 Android 9 上是隐藏 API，反射恒得 -1，不可用）。
 * 就绪门禁：下发前必须 isBleConnected && isBleReady && isBtKeyServiceHasSuccess 全为 true，
 *          否则 BtKeyService 内部 writeData 会静默失败（该路径不打日志）。
 * ping(cmd=0)：不走就绪门禁，只读取三布尔并放进回执 extra（connected/ready/success）。
 * conn(cmd=8001)：无界面触发 BLE 建连，反射取运行中的 Activity 后调
 *          BydBleChannelManager.triggerBtConnect(activity,false,false) → triggerBackgroundSilentBtConnect。
 * fg(cmd=8002)：拉起常驻前台服务 BridgeFgService，把进程提到 FOREGROUND_SERVICE，避免息屏扫描被挂起。
 *    (cmd=8003)：停掉前台服务，用于回滚。
 * gate(cmd=8005)：纯诊断。只反射读 BydBleChannelManager.triggerBtConnect 前置门禁的 8 个静态布尔，
 *          不改任何状态、不触发任何连接，把结果写进日志与回执。
 * scan(cmd=8004)：自建**带过滤**扫描（R14：按 SERVICE_UUID 过滤，只收车机广播；filtered scan 不受息屏挂起），
 *          按 MAC 比对后把 ScanResult 交给 BtKeyService.requestConnect 建连；最多 40 s，每设备最多 3 次。
 * v8：ping 前注册车况监听（addOnCarConditionStatusListener），把 getDoorLockStatus() 缓存在内存，
 *          ping 日志/回执尾部追加 lock=<int> lockAge=<ms>，用于"发完 9002 后确认是否真的锁上"。
 * R9：1) 监听器 Proxy 补齐 equals/hashCode/toString（否则官方 contains/remove 拆箱 NPE）；
 *     2) 锁态两字段改为 sLockLock 内成对读写；3) 注册后 500 ms 内的重放帧丢弃；
 *     4) ping 回执真正带上 lock/lockAge/lockSrc（守候端不再只能读日志）；
 *     5) 新增 cmd=8006：读连接态 GATT 链路 RSSI（三条反射入口，绝不注册 BluetoothGattCallback）。
 * R10：新增 cmd=8007：互联网通道查锁态（vehicleRealTimeRequest → AESDecrypt → leftFrontDoorLock），
 *     独立工作线程 + 10 s 超时，回执 lock/lockSrc="http"/age；8006、ping 与车控语义完全不变。
 * R11：8007 改为完全异步（广播接收线程零阻塞）：起工作线程后立即返回，工作线程自己发回执，
 *     看门狗 10 s 抢锁回 http_timeout，同一 AtomicBoolean 保证只回一次。其余 cmd 语义不变。
 * 对官方类全部走反射，编译期不依赖官方 dex。
 */
public class GuardBridge extends BroadcastReceiver {

    private static final String TAG = "BYDBRIDGE";
    private static final String ACTION_CMD = "com.byd.guard.CMD";
    private static final String ACTION_RESULT = "com.byd.guard.RESULT";
    private static final String GUARD_PKG = "com.byd.guard";
    private static final String SVC_CLASS = "com.byd.ble.channel.btkey.connect.BtKeyService";
    private static final String CH_CLASS = "com.byd.ble.channel.BydBleChannelManager";
    private static final String UTIL_CLASS = "com.byd.ble.channel.BtKeyUtils";
    private static final String BASE_CLASS = "com.byd.ble.channel.a";
    private static final String TOKEN = "b7d41c9e5a2f83d6c04b7e19af58c3d2";

    /** 就绪轮询：最多 8 s，每 1 s 一次（广播接收器 10 s 预算内） */
    private static final long READY_TIMEOUT_MS = 8000L;
    private static final long READY_POLL_MS = 1000L;

    /** cmd=8004：目标车机 MAC（静态随机地址，不能走系统级 setDeviceAddress 过滤；收到结果后客户端比对） */
    private static final String TARGET_MAC = "XX:XX:XX:XX:XX:XX";
    /**
     * R14：cmd=8004 改按服务 UUID 过滤（与守候端 BleWatcher.SERVICE_UUID 一致），只收车机广播。
     * R13 用空 ScanFilter 全匹配：周围所有 BLE 设备都进回调并逐条 Log.i（刷屏 + 耗 CPU）；
     * 地址过滤对静态随机地址无效，但车机广播带该服务 UUID，且仍是 filtered scan（息屏不挂起）。
     */
    private static final String SERVICE_UUID = "42594420-4155-544f-e0a9-e50e24dcca9e";
    /** cmd=8004：扫描总时长上限 */
    private static final long SCAN_MAX_MS = 40000L;
    /** cmd=8004：同一设备 requestConnect 最大尝试次数 */
    private static final int MAX_TRY = 3;
    /** cmd=8004：结果新鲜度上限（ms），超过直接丢弃 */
    private static final long FRESH_MS = 3000L;

    /** cmd=8004 扫描状态（跨广播实例，静态） */
    private static final Object SCAN_LOCK = new Object();
    private static boolean sScanning = false;
    private static volatile boolean sStopReq = false;
    private static volatile String sStopReason = null;
    private static volatile BluetoothLeScanner sScanner = null;
    private static volatile ScanCallback sCb = null;

    /**
     * 最近一次车况帧里的锁态与时刻（-1 = 还没收到过）。v8：用于"发完 9002 后确认是否真的锁上"。
     * R9：两个字段必须成对读（否则会读到"新 lock + 旧 lockAt"错配），统一在 sLockLock 内读写。
     */
    private static final Object sLockLock = new Object();
    private static volatile int sLockState = -1;
    private static volatile long sLockAt = 0L;
    private static volatile Object sStatusHook = null;
    /**
     * R9：注册监听后 BtKeyService 会把缓存帧**重放**一次，导致 lockAge≈0 冒充新帧。
     * 注册成功后置为 now+500，该时刻之前的回调一律丢弃（只打日志、不更新锁态）。
     */
    private static volatile long sHookReadyAt = 0L;

    /** R9 cmd=8006：最近一次连接态链路 RSSI（-1000 = 未知）与时刻；sLastRssiReadAt 用于 1 s 节流。 */
    private static volatile int sLastRssi = -1000;
    private static volatile long sLastRssiAt = 0L;
    private static volatile long sLastRssiReadAt = 0L;
    private static final Object sRssiLock = new Object();
    /** 已注册的 com.byd.ble.rssi.c 监听器（幂等，避免重复注册）。 */
    private static volatile Object sRssiListener = null;
    /** 8006 等待一次读结果的最长时间 */
    private static final long RSSI_WAIT_MS = 1500L;
    /** 8006 两次触发读之间最小间隔 */
    private static final long RSSI_THROTTLE_MS = 1000L;

    // ----------------------------------------------------------------------------------
    // R10 cmd=8007：互联网通道查锁态（作为 BLE 通道的备份）
    // POST vehicleInfo/vehicle/vehicleRealTimeRequest，net.c 内部 blockingFirst → 同步阻塞。
    // 只能在独立工作线程跑：R11 起 queryHttpLock 起完线程立即返回（接收线程零阻塞），
    // 由工作线程自回执、看门狗线程 10 s 兜底回 http_timeout，绝不在 ping 分支里同步调。
    // ----------------------------------------------------------------------------------
    /** 8007 等待 HTTP 结果的最长时间；超时回 ok=false, err=http_timeout */
    private static final long HTTP_TIMEOUT_MS = 10000L;
    private static final String NET_B_CLASS = "com.byd.aeri.projectCore.net.b";
    private static final String NET_C_CLASS = "com.byd.aeri.projectCore.net.c";
    /** VIN / energyType / carDcm 的现成来源：appDataUtils.c.getInstance() → car_info.a */
    private static final String APP_DATA_CLASS = "com.byd.aeri.core.util.appDataUtils.c";
    /** 解密：a.AESDecrypt(密文, b0.getEncryptKey()) */
    private static final String AES_CLASS = "com.byd.aeri.core.util.a";
    private static final String KEY_CLASS = "com.byd.aeri.core.util.b0";

    @Override
    public void onReceive(Context ctx, Intent it) {
        if (ctx == null || it == null) {
            return;
        }
        if (!ACTION_CMD.equals(it.getAction())) {
            return;
        }
        // 就绪等待最多 8 s，仍接近广播主线程的 10 s 预算，goAsync 搬到工作线程。
        final PendingResult pr = goAsync();
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        final Intent intent = it;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    handle(app, intent);
                } catch (Throwable t) {
                    Log.e(TAG, "handle failed, " + t.getClass().getName() + ": " + String.valueOf(t.getMessage()), t);
                } finally {
                    try {
                        pr.finish();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "BYDBRIDGE-dispatch").start();
    }

    /**
     * v8：注册车况监听（BtKeyService.addOnCarConditionStatusListener），把回调里的锁态缓存到 sLockState。
     * 只有 ping(cmd=0) 会调用，用于"发完 9002 后确认是否真的锁上"。
     * 幂等；任一步失败只打 warn，绝不让 ping 抛异常。
     */
    private static synchronized void ensureStatusHook() {
        if (sStatusHook != null) {
            return;
        }
        try {
            Class<?> svc = Class.forName(SVC_CLASS);
            Class<?> itf = Class.forName(SVC_CLASS + "$OnCarConditionStatusListener");
            final Object inst = svc.getMethod("getInstance").invoke(null);
            if (inst == null) {
                return;
            }
            Object proxy = java.lang.reflect.Proxy.newProxyInstance(
                    itf.getClassLoader(), new Class<?>[]{itf},
                    new java.lang.reflect.InvocationHandler() {
                        @Override
                        public Object invoke(Object p, Method m, Object[] a) {
                            String name = m.getName();
                            // R9：Object 方法必须给合法返回值，否则官方内部 contains/remove 拆箱会 NPE
                            if ("equals".equals(name)) {
                                return Boolean.valueOf(p == (a != null && a.length > 0 ? a[0] : null));
                            }
                            if ("hashCode".equals(name)) {
                                return Integer.valueOf(System.identityHashCode(p));
                            }
                            if ("toString".equals(name)) {
                                return "GuardBridgeStatusHook";
                            }
                            // 回调方法名固定 onStatusChanged，参数 1 个（CarConditionStatus）
                            if (!"onStatusChanged".equals(name) || a == null || a.length < 1) {
                                return null;
                            }
                            try {
                                long now = SystemClock.elapsedRealtime();
                                // R9：注册瞬间的重放帧不是新帧，直接丢弃（否则 lockAge≈0 会骗过守候端）
                                if (now < sHookReadyAt) {
                                    Log.i(TAG, "status replay ignored");
                                    return null;
                                }
                                Object st = a[0];
                                Integer v = readIntGetter(st, "getDoorLockStatus");
                                if (v == null) {
                                    v = readIntGetter(st, "getCarDoorState");
                                }
                                if (v == null) {
                                    v = aggregateDoorLock(st);
                                }
                                if (v == null) {
                                    Log.w(TAG, "status parse failed: no lock getter");
                                    return null;
                                }
                                boolean first;
                                int lock;
                                synchronized (sLockLock) {
                                    first = sLockAt == 0L;
                                    sLockState = v.intValue();
                                    sLockAt = now;
                                    lock = sLockState;
                                }
                                // 首次带 age=0，之后保持 status lock=<int>
                                Log.i(TAG, first ? "status lock=" + lock + " age=0"
                                        : "status lock=" + lock);
                            } catch (Throwable t) {
                                Log.w(TAG, "status parse failed: " + t);
                            }
                            return null;
                        }
                    });
            svc.getMethod("addOnCarConditionStatusListener", itf).invoke(inst, proxy);
            sStatusHook = proxy;
            // R9：注册后 500 ms 内的回调都是官方重放的缓存帧
            sHookReadyAt = SystemClock.elapsedRealtime() + 500L;
            Log.i(TAG, "status hook installed");
        } catch (Throwable t) {
            Log.w(TAG, "status hook failed: " + t);
        }
    }

    /** 反射读某个 bean 的无参 int/byte getter；方法不存在返回 null（不抛）。 */
    private static Integer readIntGetter(Object o, String name) {
        if (o == null) {
            return null;
        }
        try {
            Method g = o.getClass().getMethod(name);
            Object v = g.invoke(o);
            return v instanceof Number ? Integer.valueOf(((Number) v).intValue()) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 兜底聚合：CarConditionStatus 上没有聚合锁态 getter，只有 5 个分门锁态 byte（0无效/1解锁/2闭锁）。
     * 任一门读到 1 判为解锁，否则有 2 判为闭锁，全为 0 返回 0；一个都读不到返回 null。
     */
    private static Integer aggregateDoorLock(Object st) {
        String[] doors = {"getDoorLockLeftFront", "getDoorLockLeftRear", "getDoorLockRightFront",
                "getDoorLockRightRear", "getDoorLockRearDoor"};
        boolean any = false;
        boolean unlocked = false;
        boolean locked = false;
        for (String d : doors) {
            Integer v = readIntGetter(st, d);
            if (v == null || v.intValue() == 0) {
                continue;
            }
            any = true;
            if (v.intValue() == 1) {
                unlocked = true;
            } else if (v.intValue() == 2) {
                locked = true;
            }
        }
        if (!any) {
            return null;
        }
        return Integer.valueOf(unlocked ? 1 : (locked ? 2 : 0));
    }

    private static void handle(Context ctx, Intent it) {
        int cmd = 0;
        try {
            // 1) 预共享 token 校验
            String t = it.getStringExtra("token");
            if (!TOKEN.equals(t)) {
                Log.w(TAG, "deny: bad token");
                result(ctx, cmd, false, "bad_token", false, false, false);
                return;
            }

            // 2) 只接受 0(ping) / 8001(建连) / 8002(起前台服务) / 8003(停前台服务) / 8004(自建过滤扫描建连)
            //    / 8005(门禁诊断) / 8006(连接态链路 RSSI) / 8007(HTTP 查锁态) / 9001 / 9002
            cmd = it.getIntExtra("cmd", 0);
            if (cmd != 0 && cmd != 8001 && cmd != 8002 && cmd != 8003 && cmd != 8004
                    && cmd != 8005 && cmd != 8006 && cmd != 8007 && cmd != 9001 && cmd != 9002) {
                result(ctx, cmd, false, "bad_cmd:" + cmd, false, false, false);
                return;
            }

            // 3) 8001 = 无界面建连，不走 BtKeyService 就绪门禁（正是为了把门禁打开）
            if (cmd == 8001) {
                connect(ctx);
                return;
            }

            // 3b) 8002/8003 = 前台服务的起停，与 BLE 逻辑完全解耦
            if (cmd == 8002) {
                startFg(ctx);
                return;
            }
            if (cmd == 8003) {
                stopFg(ctx);
                return;
            }
            // 3c) 8005 = 纯诊断，不建连、不改状态
            if (cmd == 8005) {
                preGate(ctx);
                return;
            }

            // 3d) 8004 = 自建带过滤扫描 + requestConnect（独立线程，广播预算内立即返回）
            if (cmd == 8004) {
                startScanConnect(ctx);
                return;
            }

            // 3e) R9 8006 = 读连接态 GATT 链路 RSSI（不注册 BluetoothGattCallback，只复用官方链路）
            if (cmd == 8006) {
                readLinkRssi(ctx);
                return;
            }

            // 3f) R10 8007 = 互联网通道查锁态（R11 起完全异步：本线程立即返回，回执由工作线程/看门狗发回）
            if (cmd == 8007) {
                queryHttpLock(ctx);
                return;
            }

            // 4) 反射句柄先解析（方法不存在会在这里抛 NoSuchMethodException）
            Class<?> k = Class.forName(SVC_CLASS);
            Method mConn = k.getMethod("isBleConnected");
            Method mReady = k.getMethod("isBleReady");
            Method mSucc = k.getMethod("isBtKeyServiceHasSuccess");
            trySetAccessible(mConn);
            trySetAccessible(mReady);
            trySetAccessible(mSucc);

            Object inst = k.getMethod("getInstance").invoke(null);

            // 5) 0 = ping，只读三布尔 + 回执，不下发车控
            if (cmd == 0) {
                ensureStatusHook();
                boolean a = false, b = false, c = false;
                if (inst != null) {
                    a = toBool(mConn, inst);
                    b = toBool(mReady, inst);
                    c = toBool(mSucc, inst);
                }
                // R9：锁态两字段必须原子读，避免 lock 与 lockAge 错配
                int lock;
                long lockAt;
                synchronized (sLockLock) {
                    lock = sLockState;
                    lockAt = sLockAt;
                }
                long lockAge = lockAt == 0L ? -1L : (SystemClock.elapsedRealtime() - lockAt);
                Log.i(TAG, "ping ok connected=" + a + " ready=" + b + " success=" + c
                        + " inst=" + (inst != null) + " lock=" + lock + " lockAge=" + lockAge);
                // R9：回执带上 lock / lockAge / lockSrc，守候端不必再抓日志
                resultPing(ctx, true, inst == null ? "no_instance" : null, a, b, c, lock, lockAge);
                return;
            }

            // 6) 车控命令必须有实例
            if (inst == null) {
                result(ctx, cmd, false, "no_instance", false, false, false);
                return;
            }

            // 7) 轮询就绪（8 s 上限）
            boolean a = false, b = false, c = false;
            long deadline = SystemClock.elapsedRealtime() + READY_TIMEOUT_MS;
            while (true) {
                a = toBool(mConn, inst);
                b = toBool(mReady, inst);
                c = toBool(mSucc, inst);
                Log.i(TAG, "ready? connected=" + a + " ready=" + b + " success=" + c);
                if (a && b && c) {
                    break;
                }
                if (SystemClock.elapsedRealtime() >= deadline) {
                    break;
                }
                SystemClock.sleep(READY_POLL_MS);
            }

            // 8) 不就绪 → 绝不下发
            if (!(a && b && c)) {
                String err = "not_ready:" + a + "/" + b + "/" + c;
                Log.w(TAG, err + " cmd=" + cmd + " not dispatched");
                result(ctx, cmd, false, err, a, b, c);
                return;
            }

            // 9) 就绪，下发一次
            k.getMethod("onSendBtKeyCmd", int.class).invoke(inst, new Object[]{Integer.valueOf(cmd)});
            Log.i(TAG, "dispatch cmd=" + cmd + " ok");
            result(ctx, cmd, true, null, a, b, c);
        } catch (Throwable t) {
            String msg = t.getClass().getName() + ": " + String.valueOf(t.getMessage());
            Log.e(TAG, "dispatch cmd=" + cmd + " failed, " + msg, t);
            result(ctx, cmd, false, msg, false, false, false);
        }
    }

    /**
     * cmd=8001：不依赖界面触发 BLE 建连。
     * BydBleChannelManager.triggerBtConnect(activity,false,false) → triggerBackgroundSilentBtConnect(activity)，
     * 该私有方法第 444 行 activity==null 直接 return，所以必须拿到真实 Activity 实例。
     * 取 Activity：ActivityThread.currentActivityThread() → mActivities → 任一 ActivityClientRecord.activity。
     * 拿不到就如实回执失败原因（不伪造成功）。
     */
    private static void connect(Context ctx) {
        String why = null;
        Object activity = null;
        try {
            activity = pickActivity();
        } catch (Throwable t) {
            why = "activity_reflect:" + t.getClass().getSimpleName() + ":" + String.valueOf(t.getMessage());
        }
        if (activity == null && why == null) {
            why = "no_live_activity";
        }

        // 退一步：把 Application 当 Activity（预期失败，如实记录）
        if (activity == null) {
            try {
                Object app = ctx.getApplicationContext();
                if (app instanceof Activity) {
                    activity = app;
                    why = null;
                } else {
                    why = why + "|app_not_activity:" + (app == null ? "null" : app.getClass().getName());
                }
            } catch (Throwable t) {
                why = why + "|app_cast:" + t.getClass().getSimpleName();
            }
        }

        if (activity == null) {
            String diag = "";
            try {
                diag = "|" + managerDiag();
            } catch (Throwable ignored) {
            }
            Log.w(TAG, "conn 8001 failed: " + why + diag);
            result(ctx, 8001, false, why + diag, false, false, false);
            return;
        }

        try {
            Class<?> ch = Class.forName(CH_CLASS);
            Method gi = ch.getMethod("getInstance");
            trySetAccessible(gi);
            Object mgr = gi.invoke(null);
            if (mgr == null) {
                Log.w(TAG, "conn 8001 failed: no_manager, activity=" + activity.getClass().getName());
                result(ctx, 8001, false, "no_manager", false, false, false);
                return;
            }
            // initFlag==false 时 triggerBtConnect 走的是另一条分支（不建连），必须回执出来
            boolean initFlag = readBoolField(ch, mgr, "initFlag");
            Method tc = ch.getMethod("triggerBtConnect", Activity.class, boolean.class, boolean.class);
            trySetAccessible(tc);
            tc.invoke(mgr, activity, Boolean.FALSE, Boolean.FALSE);
            boolean[] s0 = readTriple();
            SystemClock.sleep(2500L);           // 官方连接超时 10 s，先等 2.5 s 看首个结果
            boolean[] s = readTriple();
            String info = "initFlag=" + initFlag + ",act=" + activity.getClass().getSimpleName()
                    + ",t0=" + s0[0] + "/" + s0[1] + "/" + s0[2];
            Log.i(TAG, "conn 8001 ok activity=" + activity.getClass().getName()
                    + " initFlag=" + initFlag
                    + " connected=" + s[0] + " ready=" + s[1] + " success=" + s[2]);
            resultEx(ctx, 8001, true, null, s[0], s[1], s[2], info);
        } catch (Throwable t) {
            String msg = t.getClass().getName() + ": " + String.valueOf(t.getMessage());
            Log.e(TAG, "conn 8001 invoke failed, " + msg, t);
            result(ctx, 8001, false, msg, false, false, false);
        }
    }

    /**
     * cmd=8005：只诊断，不建连。
     * 对应 BydBleChannelManager.java:471-473 的四道前置门禁（任一为假则静默 return，无日志），
     * 再补 4 项下游条件用于定位到底卡在哪一层。全部静态无参反射，逐个 try/catch 互不影响。
     * 严禁在此调用 triggerBtConnect / requestConnect / doBackgroundConnect 等任何改变连接状态的方法。
     */
    private static void preGate(Context ctx) {
        StringBuilder fails = new StringBuilder();

        // 必读 4 项：任一读不到 → ok=false，但已读到的项照样回执
        Boolean perm = probeBool(UTIL_CLASS, "isNeedPermissionReady", fails);
        Boolean bt = probeBool(BASE_CLASS, "isBluetoothOn", fails);
        Boolean loc = probeBool(BASE_CLASS, "isLocationEnable", fails);
        Boolean auto = probeBool(UTIL_CLASS, "isCanAutomaticConnect", fails);

        // 补充 4 项：只做参考，读不到只记 err，不影响 ok
        Boolean cfg = probeBool(UTIL_CLASS, "isAutoBtConfigOK", fails);
        Boolean ownerNew = probeBool(UTIL_CLASS, "isAutoOwnerAndNewBtKeyNotAvailable", fails);
        Boolean loginAuth = probeBool(UTIL_CLASS, "isLoginTypeOkWithAuth", fails);
        Boolean login = probeBool(BASE_CLASS, "hasLogin", fails);

        boolean mainOk = perm != null && bt != null && loc != null && auto != null;
        boolean vPerm = isTrue(perm), vBt = isTrue(bt), vLoc = isTrue(loc), vAuto = isTrue(auto);
        boolean vCfg = isTrue(cfg), vOwnerNew = isTrue(ownerNew);
        boolean vLoginAuth = isTrue(loginAuth), vLogin = isTrue(login);

        Log.i(TAG, "pre gate perm=" + vPerm + " bt=" + vBt + " loc=" + vLoc + " auto=" + vAuto
                + " | cfg=" + vCfg + " ownerNew=" + vOwnerNew
                + " loginAuth=" + vLoginAuth + " login=" + vLogin
                + (fails.length() > 0 ? " | fail=" + fails : ""));

        String err = fails.length() > 0 ? fails.toString() : null;
        resultGate(ctx, 8005, mainOk, err,
                vPerm, vBt, vLoc, vAuto, vCfg, vOwnerNew, vLoginAuth, vLogin);
    }

    /**
     * 反射调用某个类的静态无参 boolean。失败不抛：把 "方法名:异常类名" 追加进 fails，返回 null。
     * 明确区分「读到 false」与「读不到」，避免把失败伪装成 false。
     */
    private static Boolean probeBool(String cls, String meth, StringBuilder fails) {
        try {
            Object v = Class.forName(cls).getMethod(meth).invoke(null);
            if (v instanceof Boolean) {
                return (Boolean) v;
            }
            note(fails, meth, "not_bool:" + (v == null ? "null" : v.getClass().getSimpleName()));
            return null;
        } catch (Throwable t) {
            Throwable c = t;
            // 反射包装层去掉，露出官方方法真正抛出的异常
            while (c instanceof java.lang.reflect.InvocationTargetException && c.getCause() != null) {
                c = c.getCause();
            }
            note(fails, meth, c.getClass().getName());
            return null;
        }
    }

    private static void note(StringBuilder fails, String key, String why) {
        if (fails.length() > 0) {
            fails.append(',');
        }
        fails.append(key).append(':').append(why);
    }

    private static boolean isTrue(Boolean b) {
        return b != null && b.booleanValue();
    }


    /** cmd=8002：拉起常驻前台服务，提高进程重要级；不改任何 BLE 逻辑。 */
    private static void startFg(Context ctx) {
        try {
            Intent si = new Intent(ctx, BridgeFgService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(si);
            } else {
                ctx.startService(si);
            }
            Log.i(TAG, "fg 8002 startForegroundService ok");
            result(ctx, 8002, true, null, false, false, false);
        } catch (Throwable t) {
            String msg = t.getClass().getName() + ": " + String.valueOf(t.getMessage());
            Log.e(TAG, "fg 8002 start failed, " + msg, t);
            result(ctx, 8002, false, msg, false, false, false);
        }
    }

    /** cmd=8003：停掉前台服务（回滚用）。 */
    private static void stopFg(Context ctx) {
        try {
            boolean stopped = ctx.stopService(new Intent(ctx, BridgeFgService.class));
            Log.i(TAG, "fg 8003 stopService stopped=" + stopped);
            result(ctx, 8003, true, stopped ? null : "not_running", false, false, false);
        } catch (Throwable t) {
            String msg = t.getClass().getName() + ": " + String.valueOf(t.getMessage());
            Log.e(TAG, "fg 8003 stop failed, " + msg, t);
            result(ctx, 8003, false, msg, false, false, false);
        }
    }

    /** cmd=8004：起一条独立线程做带过滤扫描，立即返回，不占广播预算。 */
    private static void startScanConnect(final Context ctx) {
        synchronized (SCAN_LOCK) {
            if (sScanning) {
                Log.w(TAG, "scan busy, cmd=8004 ignored");
                result(ctx, 8004, false, "scan_busy", false, false, false);
                return;
            }
            sScanning = true;
            sStopReq = false;
            sStopReason = null;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                runScanConnect(ctx);
            }
        }, "BYDBRIDGE-scan").start();
    }

    /**
     * cmd=8004 主体：startScan(SERVICE_UUID 过滤, LOW_LATENCY, 0ms) → 按 MAC 比对 →
     * newDirectConnect(device,false,rssi) 构造请求 → BtKeyService.requestConnect 建连。
     * R14：原先空 ScanFilter 全匹配（全设备回调 + 逐条日志刷屏），改为与守候端相同的服务 UUID 过滤；
     * 仍属 filtered scan（息屏不挂起），静态随机地址已由客户端 TARGET_MAC 比对兜底。
     */
    private static void runScanConnect(Context ctx) {
        String reason = "timeout";
        final AtomicInteger tries = new AtomicInteger(0);
        final long deadline = SystemClock.elapsedRealtime() + SCAN_MAX_MS;
        try {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
            if (ad == null) {
                reason = "no_adapter";
            } else if (!ad.isEnabled()) {
                reason = "adapter_off";
            } else {
                sScanner = ad.getBluetoothLeScanner();
                if (sScanner == null) {
                    reason = "no_scanner";
                }
            }

            final BluetoothLeScanner scanner = sScanner;
            if (scanner != null) {
                sCb = new ScanCallback() {
                    @Override
                    public void onScanResult(int callbackType, ScanResult result) {
                        onHit(result, tries);
                    }

                    @Override
                    public void onBatchScanResults(List<ScanResult> results) {
                        if (results != null) {
                            for (ScanResult r : results) {
                                onHit(r, tries);
                            }
                        }
                    }

                    @Override
                    public void onScanFailed(int errorCode) {
                        Log.e(TAG, "scan failed code=" + errorCode);
                        sStopReason = "failed:" + errorCode;
                        sStopReq = true;
                    }
                };
                List<ScanFilter> filters;
                try {
                    filters = Collections.singletonList(new ScanFilter.Builder()
                            .setServiceUuid(ParcelUuid.fromString(SERVICE_UUID)).build());
                } catch (Throwable t) {
                    Log.w(TAG, "scan uuid filter build failed, fallback all-match: " + t);
                    filters = Collections.singletonList(new ScanFilter.Builder().build());
                }
                ScanSettings settings = new ScanSettings.Builder()
                        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                        .setReportDelay(0L)
                        .build();
                Log.i(TAG, "scan start filtered mode=low_latency uuid=" + SERVICE_UUID + " max=" + SCAN_MAX_MS + "ms mac=" + TARGET_MAC);
                result(ctx, 8004, true, "scan_started", false, false, false);
                try {
                    scanner.startScan(filters, settings, sCb);
                } catch (Throwable t) {
                    reason = "start_err:" + t.getClass().getName() + ":" + String.valueOf(t.getMessage());
                    Log.e(TAG, "scan start failed, " + reason, t);
                    sStopReq = true;
                }
                while (!sStopReq && SystemClock.elapsedRealtime() < deadline) {
                    SystemClock.sleep(150L);
                }
                if (sStopReason != null) {
                    reason = sStopReason;
                }
                try {
                    scanner.stopScan(sCb);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            reason = "err:" + t.getClass().getName() + ":" + String.valueOf(t.getMessage());
            Log.e(TAG, "scan err, " + reason, t);
        } finally {
            boolean[] s = readTriple();
            Log.i(TAG, "scan stop reason=" + reason + " tries=" + tries.get()
                    + " conn=" + s[0] + "/" + s[1] + "/" + s[2]);
            resultEx(ctx, 8004, "requestConnect".equals(reason), reason, s[0], s[1], s[2],
                    "tries=" + tries.get());
            synchronized (SCAN_LOCK) {
                sScanning = false;
                sStopReq = false;
                sStopReason = null;
                sScanner = null;
                sCb = null;
            }
        }
    }

    /** 单条扫描结果：先按 MAC 过滤，命中后尝试 requestConnect（同一设备最多 MAX_TRY 次）。 */
    private static void onHit(ScanResult r, AtomicInteger tries) {
        if (r == null) {
            return;
        }
        BluetoothDevice d = r.getDevice();
        String mac = d == null ? null : d.getAddress();
        long age = SystemClock.elapsedRealtime() - (r.getTimestampNanos() / 1000000L);
        if (mac == null || !TARGET_MAC.equalsIgnoreCase(mac)) {
            // R14：非目标设备不再逐条打日志（R13 每条一行导致刷屏 + CPU 偏高）
            return;
        }
        Log.i(TAG, "scan hit target rssi=" + r.getRssi() + " age=" + age + " mac=" + mac);
        if (sStopReq || tries.get() >= MAX_TRY) {
            return;
        }
        int n = tries.incrementAndGet();
        boolean ok = requestConnect(d, r.getRssi(), age);
        Log.i(TAG, "reqConnect ok=" + ok + " try=" + n + " age=" + age);
        if (ok) {
            sStopReason = "requestConnect";
            sStopReq = true;
        }
    }

    /** 照 mod 配方：newDirectConnect(device,false,rssi) → requestConnect(req)；返回值即 Boolean。 */
    private static boolean requestConnect(BluetoothDevice dev, int rssi, long age) {
        if (age < 0 || age > FRESH_MS) {
            Log.w(TAG, "reqConnect skip stale age=" + age);
            return false;
        }
        try {
            Class<?> k = Class.forName(SVC_CLASS);
            Object inst = k.getMethod("getInstance").invoke(null);
            if (inst == null) {
                Log.w(TAG, "reqConnect no_instance");
                return false;
            }
            Method m = findMethod(inst.getClass(), "requestConnect", 1);
            if (m == null) {
                Log.w(TAG, "reqConnect no_method");
                return false;
            }
            Class<?> cls = m.getParameterTypes()[0];
            Method ndc = cls.getMethod("newDirectConnect", BluetoothDevice.class, boolean.class, int.class);
            Object req = ndc.invoke(null, dev, Boolean.FALSE, Integer.valueOf(rssi));
            Object ret = m.invoke(inst, req);
            return Boolean.TRUE.equals(ret);
        } catch (Throwable t) {
            Log.e(TAG, "reqConnect err, " + t.getClass().getName() + ": " + String.valueOf(t.getMessage()));
            return false;
        }
    }

    /** 按方法名 + 形参个数在类层级里找（官方方法可能是继承来的）。 */
    private static Method findMethod(Class<?> k, String name, int params) {
        for (Class<?> c = k; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (name.equals(m.getName()) && m.getParameterTypes().length == params) {
                    trySetAccessible(m);
                    return m;
                }
            }
        }
        return null;
    }

    /** 读官方类私有 boolean 字段；读不到返回 false（不抛）。 */
    private static boolean readBoolField(Class<?> k, Object inst, String name) {
        try {
            Field f = k.getDeclaredField(name);
            trySetAccessible(f);
            Object v = f.get(inst);
            return v instanceof Boolean && ((Boolean) v).booleanValue();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 反射取当前进程内任一活着的 Activity；拿不到返回 null（调用方自带原因兜底）。 */
    private static Object pickActivity() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread;
        try {
            Method cur = at.getDeclaredMethod("currentActivityThread");
            trySetAccessible(cur);
            thread = cur.invoke(null);
        } catch (NoSuchMethodException nsme) {
            Field f = at.getDeclaredField("sCurrentActivityThread");
            trySetAccessible(f);
            thread = f.get(null);
        }
        if (thread == null) {
            return null;
        }
        Field fm = at.getDeclaredField("mActivities");
        trySetAccessible(fm);
        Object map = fm.get(thread);
        if (!(map instanceof Map)) {
            throw new IllegalStateException("mActivities=" + (map == null ? "null" : map.getClass().getName()));
        }
        Map<?, ?> acts = (Map<?, ?>) map;
        for (Object rec : acts.values()) {
            if (rec == null) {
                continue;
            }
            Field fa = rec.getClass().getDeclaredField("activity");
            trySetAccessible(fa);
            Object a = fa.get(rec);
            if (a instanceof Activity) {
                return a;
            }
        }
        return null;
    }

    /** Activity 拿不到时的诊断：把 BydBleChannelManager 里可用的 trigger/connect 方法名列进回执。 */
    private static String managerDiag() {
        StringBuilder sb = new StringBuilder("mgr=");
        try {
            Class<?> ch = Class.forName(CH_CLASS);
            int n = 0;
            for (Method m : ch.getDeclaredMethods()) {
                String nm = m.getName();
                if (nm.contains("trigger") || nm.contains("onnect") || nm.contains("Scan")) {
                    if (n++ > 0) {
                        sb.append(',');
                    }
                    sb.append(nm).append('/').append(m.getParameterTypes().length);
                    if (n >= 8) {
                        break;
                    }
                }
            }
            sb.append(" n=").append(n);
        } catch (Throwable t) {
            sb.append("err:").append(t.getClass().getSimpleName());
        }
        return sb.toString();
    }

    /** 只读三布尔，任何异常都吞掉（仅用于回执参考值）。 */
    private static boolean[] readTriple() {
        boolean[] out = new boolean[]{false, false, false};
        try {
            Class<?> k = Class.forName(SVC_CLASS);
            Object inst = k.getMethod("getInstance").invoke(null);
            if (inst == null) {
                return out;
            }
            Method mConn = k.getMethod("isBleConnected");
            Method mReady = k.getMethod("isBleReady");
            Method mSucc = k.getMethod("isBtKeyServiceHasSuccess");
            trySetAccessible(mConn);
            trySetAccessible(mReady);
            trySetAccessible(mSucc);
            out[0] = toBool(mConn, inst);
            out[1] = toBool(mReady, inst);
            out[2] = toBool(mSucc, inst);
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** R13：每 2 s 由 BridgeFgService 调用一次，心跳回执 cmd=8008。 */
    static void sendHeartbeat(Context ctx) {
        try {
            boolean[] s = readTriple();
            Intent r = new Intent(ACTION_RESULT);
            r.setPackage(GUARD_PKG);
            r.putExtra("cmd", 8008);
            r.putExtra("connected", s[0]);
            r.putExtra("ready", s[1]);
            r.putExtra("success", s[2]);
            synchronized (sLockLock) {
                r.putExtra("lock", sLockState);
                r.putExtra("lockAge", sLockAt == 0L ? -1L : (SystemClock.elapsedRealtime() - sLockAt));
            }
            r.putExtra("t", SystemClock.elapsedRealtime());
            ctx.sendBroadcast(r);
        } catch (Throwable t) {
            Log.w(TAG, "hb send failed: " + t);
        }
    }

    private static void trySetAccessible(Method m) {
        try {
            m.setAccessible(true);
        } catch (Throwable ignored) {
        }
    }

    private static void trySetAccessible(Field f) {
        try {
            f.setAccessible(true);
        } catch (Throwable ignored) {
        }
    }

    private static boolean toBool(Method m, Object inst) throws Exception {
        Object v = m.invoke(inst);
        return v instanceof Boolean && ((Boolean) v).booleanValue();
    }

    // ==================================================================================
    // R9 cmd=8006：读「连接态 GATT 链路 RSSI」
    // 不是广播扫描 RSSI。三条入口全在 App 进程内反射，绝不自己注册 BluetoothGattCallback。
    // 顺序：1) com.byd.ble.rssi.c 监听器  2) BtKeyBleManger.readRssi()（nordicsemi）
    //       3) com.byd.ble.baseble.core.c 的 bluetoothGatt.readRemoteRssi()
    // 成功一条即停；全部失败回 ok=false, err=no_rssi_source（绝不伪造数值）。
    // ==================================================================================

    private static void readLinkRssi(Context ctx) {
        long baseAt;
        long now = SystemClock.elapsedRealtime();
        synchronized (sRssiLock) {
            if (now - sLastRssiReadAt < RSSI_THROTTLE_MS) {
                // 1 s 内不重复触发：直接回最近一次缓存值（未知就如实写 -1000 / -1）
                int v = sLastRssi;
                long at = sLastRssiAt;
                long age = at == 0L ? -1L : (now - at);
                Log.i(TAG, "rssi 8006 throttled rssi=" + v + " age=" + age);
                resultRssi(ctx, v != -1000, v == -1000 ? "throttled" : null, v, age);
                return;
            }
            sLastRssiReadAt = now;
            baseAt = sLastRssiAt;
        }

        String src = null;
        try {
            if (tryRssiSource1()) {
                src = "rssi.c";
            } else if (tryRssiSource2()) {
                src = "readRssi";
            } else if (tryRssiSource3()) {
                src = "gatt";
            }
        } catch (Throwable t) {
            Log.w(TAG, "rssi trigger failed: " + t);
        }

        if (src == null) {
            Log.w(TAG, "rssi 8006 failed: no_rssi_source (none of 3 entries usable)");
            resultRssi(ctx, false, "no_rssi_source", -1000, -1L);
            return;
        }

        // 等一次读结果（链路 RSSI 是异步回调），超时如实回 -1000，不编数
        long deadline = SystemClock.elapsedRealtime() + RSSI_WAIT_MS;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (sLastRssiAt != baseAt) {
                break;
            }
            SystemClock.sleep(50L);
        }
        int v = sLastRssi;
        long at = sLastRssiAt;
        long age = at == 0L ? -1L : (SystemClock.elapsedRealtime() - at);
        if (at == baseAt) {
            Log.w(TAG, "rssi 8006 timeout src=" + src + " cached=" + v);
            resultRssi(ctx, false, "rssi_timeout:" + src, v, age);
            return;
        }
        Log.i(TAG, "rssi 8006 ok src=" + src + " rssi=" + v + " age=" + age);
        resultRssi(ctx, true, null, v, age);
    }

    /**
     * 入口 1：com.byd.ble.rssi.c（OnRssiStateChangedListener）。
     * 该类的 requestSingleRssiRead() 在 isMonitoring==false 时直接 return，所以只在官方
     * RSSI 监控已经开着时才触发；不主动 startMonitoring（那会拉起常驻轮询线程，属于改状态）。
     * 监听器无论如何都注册（幂等），后续官方自己读到的 RSSI 会被缓存。
     */
    private static boolean tryRssiSource1() {
        try {
            final Class<?> c = Class.forName("com.byd.ble.rssi.c");
            Class<?> itf = Class.forName("com.byd.ble.rssi.OnRssiStateChangedListener");
            Object inst = c.getMethod("getInstance").invoke(null);
            if (inst == null) {
                Log.w(TAG, "rssi src1: no instance");
                return false;
            }
            if (sRssiListener == null) {
                Object proxy = java.lang.reflect.Proxy.newProxyInstance(
                        itf.getClassLoader(), new Class<?>[]{itf}, new RssiHandler("rssi.c"));
                Method add = c.getMethod("addOnStateChangedListener", itf);
                trySetAccessible(add);
                add.invoke(inst, proxy);
                sRssiListener = proxy;
                Log.i(TAG, "rssi src1: listener installed");
            }
            boolean monitoring = false;
            try {
                Field f = c.getDeclaredField("isMonitoring");
                trySetAccessible(f);
                Object o = f.get(inst);
                if (o instanceof java.util.concurrent.atomic.AtomicBoolean) {
                    monitoring = ((java.util.concurrent.atomic.AtomicBoolean) o).get();
                } else if (o instanceof Boolean) {
                    monitoring = ((Boolean) o).booleanValue();
                }
            } catch (Throwable ignored) {
            }
            if (!monitoring) {
                Log.i(TAG, "rssi src1: skip (official monitoring off)");
                return false;
            }
            Method read = c.getMethod("requestSingleRssiRead");
            trySetAccessible(read);
            read.invoke(inst);
            Log.i(TAG, "rssi src1: triggered requestSingleRssiRead");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "rssi src1 failed: " + t);
            return false;
        }
    }

    /**
     * 入口 2：BtKeyBleManger.readRssiPublic()（nordicsemi BleManager.readRssi）→ with(RssiCallback) → enqueue()。
     * 实例走 BtKeyService.getBleManager()，退回私有字段 mBleManager。未连接时直接放弃（不会真发读请求）。
     */
    private static boolean tryRssiSource2() {
        try {
            Class<?> svc = Class.forName(SVC_CLASS);
            Object inst = svc.getMethod("getInstance").invoke(null);
            if (inst == null) {
                Log.w(TAG, "rssi src2: no service instance");
                return false;
            }
            Class<?> mgrCls = Class.forName("com.byd.ble.channel.btkey.btcom.BtKeyBleManger");
            Object mgr = null;
            try {
                Method gm = svc.getMethod("getBleManager");
                trySetAccessible(gm);
                Object v = gm.invoke(inst);
                if (mgrCls.isInstance(v)) {
                    mgr = v;
                }
            } catch (Throwable ignored) {
            }
            if (mgr == null) {
                try {
                    Field f = svc.getDeclaredField("mBleManager");
                    trySetAccessible(f);
                    Object v = f.get(inst);
                    if (mgrCls.isInstance(v)) {
                        mgr = v;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (mgr == null) {
                Log.w(TAG, "rssi src2: no ble manager");
                return false;
            }
            Method isConn = findMethod(mgrCls, "isConnected", 0);
            if (isConn == null) {
                Log.w(TAG, "rssi src2: no isConnected");
                return false;
            }
            Object cv = isConn.invoke(mgr);
            if (!(cv instanceof Boolean) || !((Boolean) cv).booleanValue()) {
                Log.i(TAG, "rssi src2: skip (ble not connected)");
                return false;
            }
            Method rd = mgrCls.getMethod("readRssiPublic");
            trySetAccessible(rd);
            Object req = rd.invoke(mgr);
            if (req == null) {
                Log.w(TAG, "rssi src2: null request");
                return false;
            }
            Method with = findOneParamInterfaceMethod(req.getClass(), "with");
            if (with == null) {
                Log.w(TAG, "rssi src2: no with(callback)");
                return false;
            }
            Class<?> cbItf = with.getParameterTypes()[0];
            Object cb = java.lang.reflect.Proxy.newProxyInstance(
                    cbItf.getClassLoader(), new Class<?>[]{cbItf}, new RssiHandler("nordic"));
            with.invoke(req, cb);
            Method enq = findMethod(req.getClass(), "enqueue", 0);
            if (enq == null) {
                Log.w(TAG, "rssi src2: no enqueue");
                return false;
            }
            enq.invoke(req);
            Log.i(TAG, "rssi src2: triggered readRssi().with().enqueue()");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "rssi src2 failed: " + t);
            return false;
        }
    }

    /**
     * 入口 3：com.byd.ble.baseble.core.c。反射把私有 rssiCallback 设成 Proxy，再反射取私有
     * bluetoothGatt 直接调 readRemoteRssi()（绕开官方方法里 API31 BLUETOOTH_CONNECT 的权限分支）。
     * GATT 回调 onReadRemoteRssi 会回调 rssiCallback.onSuccess(rssi)。
     * 实例来源：com.byd.ble.baseble.a 的 lastDeviceMirror，退回 deviceMirrorPool 的 map 里任一 core.c。
     */
    private static boolean tryRssiSource3() {
        try {
            Object mirror = findDeviceMirror();
            if (mirror == null) {
                Log.i(TAG, "rssi src3: skip (no device mirror)");
                return false;
            }
            Class<?> cc = Class.forName("com.byd.ble.baseble.core.c");
            Class<?> itf = Class.forName("com.byd.ble.baseble.callback.IRssiCallback");
            Object cb = java.lang.reflect.Proxy.newProxyInstance(
                    itf.getClassLoader(), new Class<?>[]{itf}, new RssiHandler("core.c"));
            Field fr = cc.getDeclaredField("rssiCallback");
            trySetAccessible(fr);
            fr.set(mirror, cb);
            Field fg = cc.getDeclaredField("bluetoothGatt");
            trySetAccessible(fg);
            Object gatt = fg.get(mirror);
            if (gatt == null) {
                Log.i(TAG, "rssi src3: skip (bluetoothGatt null)");
                return false;
            }
            Method rrr = gatt.getClass().getMethod("readRemoteRssi");
            trySetAccessible(rrr);
            Object ret = rrr.invoke(gatt);
            Log.i(TAG, "rssi src3: triggered gatt.readRemoteRssi ret=" + ret);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "rssi src3 failed: " + t);
            return false;
        }
    }

    /** 找现存的 com.byd.ble.baseble.core.c 实例（lastDeviceMirror 优先，其次 deviceMirrorPool 的 map）。 */
    private static Object findDeviceMirror() {
        try {
            Class<?> aCls = Class.forName("com.byd.ble.baseble.a");
            Class<?> cc = Class.forName("com.byd.ble.baseble.core.c");
            Object a = null;
            try {
                Field cf = aCls.getDeclaredField("Companion");
                trySetAccessible(cf);
                Object comp = cf.get(null);
                if (comp != null) {
                    Method gi = comp.getClass().getMethod("getInstance");
                    trySetAccessible(gi);
                    a = gi.invoke(comp);
                }
            } catch (Throwable ignored) {
            }
            if (a == null) {
                try {
                    a = aCls.getMethod("getInstance").invoke(null);
                } catch (Throwable ignored) {
                }
            }
            if (a == null) {
                return null;
            }
            try {
                Field f = aCls.getDeclaredField("lastDeviceMirror");
                trySetAccessible(f);
                Object v = f.get(a);
                if (cc.isInstance(v)) {
                    return v;
                }
            } catch (Throwable ignored) {
            }
            Object pool = null;
            try {
                Field f = aCls.getDeclaredField("deviceMirrorPool");
                trySetAccessible(f);
                pool = f.get(a);
            } catch (Throwable ignored) {
            }
            if (pool == null) {
                return null;
            }
            for (Class<?> k = pool.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
                for (Field f : k.getDeclaredFields()) {
                    if (!Map.class.isAssignableFrom(f.getType())) {
                        continue;
                    }
                    trySetAccessible(f);
                    Object m = f.get(pool);
                    if (m instanceof Map) {
                        for (Object v : ((Map<?, ?>) m).values()) {
                            if (cc.isInstance(v)) {
                                return v;
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "rssi findDeviceMirror failed: " + t);
        }
        return null;
    }

    // ==================================================================================
    // R10 cmd=8007：互联网通道查锁态（BLE 通道的备份）
    // 链路（全部反射，编译期不依赖官方 dex）：
    //   appDataUtils.c.getInstance() → car_info.a.getVin()/getEnergyType()/getCarDcm()
    //   projectCore.net.b.getInstance() → c.vehicleRealTimeRequest(vin, energyType, carDcm)
    //     → NetworkResult.getNetworkResult() → CloudResult.getRespondData()（AES 密文）
    //     → core.util.a.AESDecrypt(密文, core.util.b0.getEncryptKey()) → JSON
    //     → 取 "leftFrontDoorLock"（1=解锁 / 2=闭锁）
    // vehicleRealTimeRequest 内部 blockingFirst，是同步阻塞调用，必须在独立线程执行；
    // R11：改为完全异步——调用线程（广播接收线程）起线程后立即 return，不 join、不 sleep；
    // 工作线程自己出结果并发回执，另有看门狗线程在 10 s 后抢锁回 ok=false, err=http_timeout
    // （不伪造锁态）。两路用同一个 AtomicBoolean 保证回执只发一次。
    // 绝不轮询、绝不常驻，也不参与 ping 分支。
    // ==================================================================================

    private static void queryHttpLock(Context ctx) {
        final long t0 = SystemClock.elapsedRealtime();
        // 广播接收线程可能很快回收，回执一律用 applicationContext（取不到就退回原 ctx）
        Context ac = null;
        try {
            ac = ctx.getApplicationContext();
        } catch (Throwable ignored) {
        }
        final Context app = ac != null ? ac : ctx;
        // 单槽结果：[0]=ok(Boolean) [1]=err(String) [2]=lock(Integer) [3]=note(String)
        final Object[] box = new Object[]{Boolean.FALSE, null, Integer.valueOf(0), null};
        // 回执闸门：谁先 CAS 成功谁发，另一路什么也不做
        final AtomicBoolean fired = new AtomicBoolean(false);

        // 1) 看门狗：10 s 后仍未出结果就抢锁如实回超时
        Thread dog = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(HTTP_TIMEOUT_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!fired.compareAndSet(false, true)) {
                    return; // 工作线程已回执，静默退出
                }
                long age = SystemClock.elapsedRealtime() - t0;
                Log.w(TAG, "http 8007 timeout age=" + age + (box[3] == null ? "" : " note=" + box[3]));
                resultHttp(app, false, "http_timeout", 0, age, null);
            }
        }, "BYDBRIDGE-http-timeout");
        dog.setDaemon(true);

        // 2) 工作线程：同步反射调用、完成后自己抢锁发回执
        Thread w = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    httpLockWorker(box);
                } catch (Throwable t) {
                    box[0] = Boolean.FALSE;
                    box[1] = "http_ex:" + t.getClass().getSimpleName();
                    Log.w(TAG, "http 8007 worker failed: " + t);
                }
                if (!fired.compareAndSet(false, true)) {
                    // 看门狗已回超时：不再发第二个回执
                    Log.w(TAG, "http 8007 late result dropped");
                    return;
                }
                long age = SystemClock.elapsedRealtime() - t0;
                boolean ok = Boolean.TRUE.equals(box[0]);
                String err = box[1] == null ? null : String.valueOf(box[1]);
                int lock = box[2] instanceof Integer ? ((Integer) box[2]).intValue() : 0;
                String note = box[3] == null ? null : String.valueOf(box[3]);
                Log.i(TAG, "http 8007 ok=" + ok + " err=" + err + " lock=" + lock + " age=" + age
                        + (note == null ? "" : " note=" + note));
                resultHttp(app, ok, err, lock, age, note);
            }
        }, "BYDBRIDGE-http");
        w.setDaemon(true);

        dog.start();
        w.start();
        // 调用线程立即返回：广播接收线程上零阻塞
    }

    /** 8007 主体（跑在 BYDBRIDGE-http 线程）：只写 box，不抛异常到外面。 */
    private static void httpLockWorker(Object[] box) {
        // 1) 三个入参：优先取 App 本地存的值，拿不到传 "" 并记日志
        String vin = "";
        String energyType = "";
        String carDcm = "";
        try {
            Object carInfo = null;
            try {
                Class<?> adc = Class.forName(APP_DATA_CLASS);
                Method gi = adc.getMethod("getInstance");
                trySetAccessible(gi);
                carInfo = gi.invoke(null);
            } catch (Throwable t) {
                Log.w(TAG, "http 8007 vin source failed: " + t);
            }
            if (carInfo != null) {
                String v = strGetter(carInfo, "getVin");
                if (v != null && !v.isEmpty()) {
                    vin = v;
                }
                String e = strGetter(carInfo, "getEnergyType");
                if (e != null) {
                    energyType = e;
                }
                String d = strGetter(carInfo, "getCarDcm");
                if (d != null) {
                    carDcm = d;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "http 8007 args failed: " + t);
        }
        if (vin.isEmpty()) {
            Log.w(TAG, "http 8007 vin_missing");
        }
        box[3] = "vin=" + (vin.isEmpty() ? "-" : "ok") + " energy=" + (energyType.isEmpty() ? "-" : "ok")
                + " dcm=" + (carDcm.isEmpty() ? "-" : "ok");

        // 2) 同步调用（内部 blockingFirst）
        Object result = null;
        String err = null;
        try {
            Class<?> nc = Class.forName(NET_C_CLASS);
            Object netReq = null;
            try {
                Method gi = Class.forName(NET_B_CLASS).getMethod("getInstance");
                trySetAccessible(gi);
                netReq = gi.invoke(null);
            } catch (Throwable t) {
                Log.w(TAG, "http 8007 net.b.getInstance failed: " + t);
            }
            if (netReq == null) {
                // 退一步：无参构造（c 是 public 类）
                try {
                    java.lang.reflect.Constructor<?> ctor = nc.getDeclaredConstructor();
                    try {
                        ctor.setAccessible(true);
                    } catch (Throwable ignored) {
                    }
                    netReq = ctor.newInstance();
                } catch (Throwable t) {
                    Log.w(TAG, "http 8007 new c() failed: " + t);
                }
            }
            if (netReq == null) {
                box[0] = Boolean.FALSE;
                box[1] = "no_net_instance";
                return;
            }
            Method req = null;
            try {
                req = nc.getMethod("vehicleRealTimeRequest", String.class, String.class, String.class);
            } catch (Throwable ignored) {
            }
            if (req == null) {
                req = findMethodDeep(netReq.getClass(), "vehicleRealTimeRequest", 3);
            }
            if (req == null) {
                box[0] = Boolean.FALSE;
                box[1] = "no_method";
                return;
            }
            trySetAccessible(req);
            result = req.invoke(netReq, vin, energyType, carDcm);
        } catch (Throwable t) {
            Log.w(TAG, "http 8007 request failed: " + t);
            box[0] = Boolean.FALSE;
            box[1] = "http_ex:" + t.getClass().getSimpleName();
            return;
        }
        if (result == null) {
            box[0] = Boolean.FALSE;
            box[1] = "null_result";
            return;
        }

        // 3) 取 RebackInfoResult → getRespondData()（AES 密文）
        Object rb = null;
        try {
            Method g = findMethodDeep(result.getClass(), "getNetworkResult", 0);
            if (g != null) {
                trySetAccessible(g);
                rb = g.invoke(result);
            }
        } catch (Throwable t) {
            Log.w(TAG, "http 8007 getNetworkResult failed: " + t);
        }
        // 错误信息（getNetworkErrorInfo() != null 视为失败，但密文仍可尝试解析）
        try {
            Method ge = findMethodDeep(result.getClass(), "getNetworkErrorInfo", 0);
            if (ge != null) {
                trySetAccessible(ge);
                Object ne = ge.invoke(result);
                if (ne != null) {
                    Log.w(TAG, "http 8007 network_error_info=" + ne);
                    err = "net_error";
                }
            }
        } catch (Throwable ignored) {
        }
        if (rb == null) {
            box[0] = Boolean.FALSE;
            box[1] = err != null ? err : "no_result";
            return;
        }

        String cipher = null;
        try {
            Method gd = findMethodDeep(rb.getClass(), "getRespondData", 0);
            if (gd != null) {
                trySetAccessible(gd);
                Object data = gd.invoke(rb);
                if (data != null) {
                    cipher = String.valueOf(data);
                }
            }
            String code = strGetter(rb, "getCode");
            if (code != null && !"0".equals(code)) {
                Log.w(TAG, "http 8007 cloud code=" + code + " msg=" + strGetter(rb, "getMessage"));
                if (err == null) {
                    err = "code:" + code;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "http 8007 getRespondData failed: " + t);
        }
        if (cipher == null || cipher.isEmpty()) {
            box[0] = Boolean.FALSE;
            box[1] = err != null ? err : "no_data";
            return;
        }

        // 4) 解密：a.AESDecrypt(密文, b0.getEncryptKey())；签名不符就把密文当 JSON 试解析
        String json = null;
        try {
            Class<?> ac = Class.forName(AES_CLASS);
            Class<?> kc = Class.forName(KEY_CLASS);
            Method gk = kc.getMethod("getEncryptKey");
            trySetAccessible(gk);
            Object key = gk.invoke(null);
            Method dec = ac.getMethod("AESDecrypt", String.class, String.class);
            trySetAccessible(dec);
            Object out = dec.invoke(null, cipher, key == null ? null : String.valueOf(key));
            if (out instanceof String) {
                json = (String) out;
            }
        } catch (Throwable t) {
            Log.w(TAG, "http 8007 AESDecrypt failed, fallback to raw: " + t);
        }
        if (json == null || json.isEmpty()) {
            json = cipher;
        }

        // 5) 解析 leftFrontDoorLock（1=解锁 / 2=闭锁），取不到记 0
        int lock = parseLockField(json);
        box[0] = Boolean.valueOf(lock != 0);
        box[1] = lock != 0 ? err : (err != null ? err : "no_lock_field");
        box[2] = Integer.valueOf(lock);
    }

    /** 从 JSON 文本里取 "leftFrontDoorLock":N；取不到返回 0（不猜）。 */
    private static int parseLockField(String json) {
        if (json == null) {
            return 0;
        }
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"leftFrontDoorLock\"\\s*:\\s*(-?\\d+)").matcher(json);
            if (m.find()) {
                int v = Integer.parseInt(m.group(1));
                return (v == 1 || v == 2) ? v : 0;
            }
        } catch (Throwable t) {
            Log.w(TAG, "http 8007 parse lock failed: " + t);
        }
        return 0;
    }

    /** 反射调无参 String getter；取不到返回 null（不抛）。 */
    private static String strGetter(Object o, String name) {
        if (o == null) {
            return null;
        }
        try {
            Method g = findMethodDeep(o.getClass(), name, 0);
            if (g == null) {
                return null;
            }
            trySetAccessible(g);
            Object v = g.invoke(o);
            return v instanceof String ? (String) v : (v == null ? null : String.valueOf(v));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 按方法名 + 形参个数在「类层级 + 全部接口」里找（官方方法常来自接口/父类）。 */
    private static Method findMethodDeep(Class<?> k, String name, int params) {
        for (Class<?> c = k; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (name.equals(m.getName()) && m.getParameterTypes().length == params) {
                    trySetAccessible(m);
                    return m;
                }
            }
            Method im = findInInterfaces(c, name, params);
            if (im != null) {
                return im;
            }
        }
        return null;
    }

    private static Method findInInterfaces(Class<?> k, String name, int params) {
        for (Class<?> i : k.getInterfaces()) {
            for (Method m : i.getDeclaredMethods()) {
                if (name.equals(m.getName()) && m.getParameterTypes().length == params) {
                    trySetAccessible(m);
                    return m;
                }
            }
            Method deep = findInInterfaces(i, name, params);
            if (deep != null) {
                return deep;
            }
        }
        return null;
    }

    /** 在类层级里找名为 name、恰好 1 个「接口」形参的方法（nordicsemi 的 with(Callback) 不止一个重载）。 */
    private static Method findOneParamInterfaceMethod(Class<?> k, String name) {
        for (Class<?> c = k; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (name.equals(m.getName()) && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0].isInterface()) {
                    trySetAccessible(m);
                    return m;
                }
            }
        }
        return null;
    }

    /** 回调里取最后一个整型实参当 RSSI（onRssiRead(int,float) / onRssiRead(device,int) / onSuccess(int) 都吃）。 */
    private static Integer lastIntArg(Object[] a) {
        if (a == null) {
            return null;
        }
        for (int i = a.length - 1; i >= 0; i--) {
            Object o = a[i];
            if (o instanceof Integer || o instanceof Short || o instanceof Byte) {
                return Integer.valueOf(((Number) o).intValue());
            }
        }
        return null;
    }

    /** 缓存 RSSI 的通用 Proxy 处理器：不认方法名，认「最后一个整型参数」。异常只打日志。 */
    private static final class RssiHandler implements java.lang.reflect.InvocationHandler {
        private final String src;

        RssiHandler(String src) {
            this.src = src;
        }

        @Override
        public Object invoke(Object p, Method m, Object[] a) {
            String n = m.getName();
            try {
                if ("equals".equals(n)) {
                    return Boolean.valueOf(p == (a != null && a.length > 0 ? a[0] : null));
                }
                if ("hashCode".equals(n)) {
                    return Integer.valueOf(System.identityHashCode(p));
                }
                if ("toString".equals(n)) {
                    return "GuardBridgeRssi(" + src + ")";
                }
                Integer v = lastIntArg(a);
                if (v != null) {
                    sLastRssi = v.intValue();
                    sLastRssiAt = SystemClock.elapsedRealtime();
                    Log.i(TAG, "rssi src=" + src + " " + n + " rssi=" + v);
                }
            } catch (Throwable t) {
                Log.w(TAG, "rssi handler " + n + " err: " + t);
            }
            return null;
        }
    }


    /** 8005 专用回执：在通用字段之上追加 8 个门禁布尔（perm/bt/loc/auto/cfg/ownerNew/loginAuth/login）。 */
    private static void resultGate(Context ctx, int cmd, boolean ok, String err,
                                   boolean perm, boolean bt, boolean loc, boolean auto,
                                   boolean cfg, boolean ownerNew, boolean loginAuth, boolean login) {
        try {
            Intent r = new Intent(ACTION_RESULT);
            r.setPackage(GUARD_PKG);
            r.putExtra("cmd", cmd);
            r.putExtra("ok", ok);
            r.putExtra("err", err);
            r.putExtra("connected", false);
            r.putExtra("ready", false);
            r.putExtra("success", false);
            r.putExtra("perm", perm);
            r.putExtra("bt", bt);
            r.putExtra("loc", loc);
            r.putExtra("auto", auto);
            r.putExtra("cfg", cfg);
            r.putExtra("ownerNew", ownerNew);
            r.putExtra("loginAuth", loginAuth);
            r.putExtra("login", login);
            r.putExtra("t", SystemClock.elapsedRealtime());
            ctx.sendBroadcast(r);
        } catch (Throwable ignored) {
            // 回执失败不影响主流程
        }
    }

    /**
     * R9 ping 专用回执：原有 5 个字段一个不少，只追加 lock / lockAge / lockSrc。
     * lock: -1 未收到过 / 0 无效 / 1 解锁 / 2 已锁；lockAge: 距该帧回调毫秒，未收到写 -1；lockSrc 固定 "ble"。
     */
    private static void resultPing(Context ctx, boolean ok, String err,
                                   boolean connected, boolean ready, boolean success,
                                   int lock, long lockAge) {
        try {
            Intent r = new Intent(ACTION_RESULT);
            r.setPackage(GUARD_PKG);
            r.putExtra("cmd", 0);
            r.putExtra("ok", ok);
            r.putExtra("err", err);
            r.putExtra("connected", connected);
            r.putExtra("ready", ready);
            r.putExtra("success", success);
            r.putExtra("lock", lock);
            r.putExtra("lockAge", lockAge);
            r.putExtra("lockSrc", "ble");
            r.putExtra("t", SystemClock.elapsedRealtime());
            ctx.sendBroadcast(r);
        } catch (Throwable ignored) {
            // 回执失败不影响主流程
        }
    }

    /** R9 8006 专用回执：rssi（int，未知 -1000）、age（ms，未知 -1），不伪造数值。 */
    private static void resultRssi(Context ctx, boolean ok, String err, int rssi, long age) {
        try {
            boolean[] s = readTriple();
            Intent r = new Intent(ACTION_RESULT);
            r.setPackage(GUARD_PKG);
            r.putExtra("cmd", 8006);
            r.putExtra("ok", ok);
            r.putExtra("err", err);
            r.putExtra("connected", s[0]);
            r.putExtra("ready", s[1]);
            r.putExtra("success", s[2]);
            r.putExtra("rssi", rssi);
            r.putExtra("age", age);
            r.putExtra("src", "gatt-link");
            r.putExtra("t", SystemClock.elapsedRealtime());
            ctx.sendBroadcast(r);
        } catch (Throwable ignored) {
            // 回执失败不影响主流程
        }
    }

    /** R10 8007 专用回执：lock（1/2 有效，0 未知）、lockSrc 固定 "http"、age（发起→回执 ms）。 */
    private static void resultHttp(Context ctx, boolean ok, String err, int lock, long age, String note) {
        try {
            boolean[] s = readTriple();
            Intent r = new Intent(ACTION_RESULT);
            r.setPackage(GUARD_PKG);
            r.putExtra("cmd", 8007);
            r.putExtra("ok", ok);
            r.putExtra("err", err);
            r.putExtra("connected", s[0]);
            r.putExtra("ready", s[1]);
            r.putExtra("success", s[2]);
            r.putExtra("lock", lock);
            r.putExtra("lockSrc", "http");
            r.putExtra("age", age);
            if (note != null) {
                r.putExtra("info", note);
            }
            r.putExtra("t", SystemClock.elapsedRealtime());
            ctx.sendBroadcast(r);
        } catch (Throwable ignored) {
            // 回执失败不影响主流程
        }
    }

    private static void result(Context ctx, int cmd, boolean ok, String err,
                               boolean connected, boolean ready, boolean success) {
        resultEx(ctx, cmd, ok, err, connected, ready, success, null);
    }

    /** info 为 8001 专用附加诊断；为 null 时不写入，0/9001/9002 回执与 R2 完全一致。 */
    private static void resultEx(Context ctx, int cmd, boolean ok, String err,
                                 boolean connected, boolean ready, boolean success, String info) {
        try {
            Intent r = new Intent(ACTION_RESULT);
            r.setPackage(GUARD_PKG);
            r.putExtra("cmd", cmd);
            r.putExtra("ok", ok);
            r.putExtra("err", err);
            r.putExtra("connected", connected);
            r.putExtra("ready", ready);
            r.putExtra("success", success);
            if (info != null) {
                r.putExtra("info", info);
            }
            r.putExtra("t", SystemClock.elapsedRealtime());
            ctx.sendBroadcast(r);
        } catch (Throwable ignored) {
            // 回执失败不影响主流程
        }
    }
}
