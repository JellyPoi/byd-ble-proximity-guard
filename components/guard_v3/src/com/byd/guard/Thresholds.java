package com.byd.guard;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 阈值（v12b46：按 DESIGN-v6 §6 锚点化——只保留 2 个可调锚点 UNLOCK_FIRE / LOCK_FIRE，
 * 其余全部由这两个锚点加/减偏移量派生，设置页只让调这两个）。
 * 说明：RSSI 单位 dBm，数值越大表示信号越强（例如 -75 比 -85 强）。
 *
 * 锚点化公式（默认值）：
 *   UNLOCK_PREP = UNLOCK_FIRE - 10  (-85)
 *   UNLOCK_DROP = UNLOCK_PREP - 7   (-92)   // 亦用于 提前拉起阈值 PULL_ABS
 *   LOCK_PREP   = LOCK_FIRE   + 7   (-78)
 *   PULL_ABS    = UNLOCK_FIRE - 17  (-92)
 */
public final class Thresholds {
    public static final long ABORT_SUPPRESS_MS = 30000;
    public static final long ARMED_ABSENCE_MS = 60000;
    public static final long HB_DEAD_MS = 6000;
    public static final float K_SLOPE = 1.5f;
    public static final int RISE_DB = 9;

    // ---- 可调锚点（guard_prefs，设置页）----
    public static final String PREFS = "guard_prefs";
    public static final String KEY_UNLOCK_FIRE = "thr_unlock_fire";
    public static final String KEY_LOCK_FIRE = "thr_lock_fire";
    /** v12b45 旧键（已废弃，仅用于清理） */
    public static final String KEY_OLD_LOCK_PREP = "thr_lock_prep";
    public static final String KEY_OLD_PULL_ABS = "thr_pull_abs";
    public static final int DEF_UNLOCK_FIRE = -75;
    public static final int DEF_LOCK_FIRE = -85;
    /** 取值合法范围（dBm） */
    public static final int MIN_RSSI = -100;
    public static final int MAX_RSSI = -30;

    // ---- 偏移量（锚点化公式，改这里即改全局联动）----
    /** UNLOCK_PREP = UNLOCK_FIRE + OFFSET_UNLOCK_PREP */
    public static final int OFFSET_UNLOCK_PREP = -10;
    /** UNLOCK_DROP = UNLOCK_PREP + OFFSET_UNLOCK_DROP */
    public static final int OFFSET_UNLOCK_DROP = -7;
    /** LOCK_PREP = LOCK_FIRE + OFFSET_LOCK_PREP */
    public static final int OFFSET_LOCK_PREP = 7;
    /** PULL_ABS = UNLOCK_FIRE + OFFSET_PULL_ABS（= 与 UNLOCK_DROP 同值） */
    public static final int OFFSET_PULL_ABS = -17;

    // ---- 运行时值（load 后生效；volatile：同进程设置页保存即生效）----
    /** 锚点：靠近解锁触发阈值（广播/链路 RSSI >= 此值持续一段时间判“近”） */
    public static volatile int UNLOCK_FIRE = DEF_UNLOCK_FIRE;
    /** 锚点：离开上锁触发阈值（链路 RSSI <= 此值连续 3 样本判“远”） */
    public static volatile int LOCK_FIRE = DEF_LOCK_FIRE;
    /** 派生：解锁预备 = UNLOCK_FIRE - 10 */
    public static volatile int UNLOCK_PREP = DEF_UNLOCK_FIRE + OFFSET_UNLOCK_PREP;
    /** 派生：解锁迟滞退出 = UNLOCK_PREP - 7 */
    public static volatile int UNLOCK_DROP = DEF_UNLOCK_FIRE + OFFSET_UNLOCK_PREP + OFFSET_UNLOCK_DROP;
    /** 派生：走远预备 = LOCK_FIRE + 7（广播 <= 此值 3s 判离开；链路回升 > 此值中止上锁） */
    public static volatile int LOCK_PREP = DEF_LOCK_FIRE + OFFSET_LOCK_PREP;
    /** 派生：提前拉起 = UNLOCK_FIRE - 17（广播 >= 此值 2 次→预热/预连接） */
    public static volatile int PULL_ABS = DEF_UNLOCK_FIRE + OFFSET_PULL_ABS;

    private Thresholds() {
    }

    /** 锚点是否合法：范围合法，且满足 提前拉起 <= 离开上锁 <= 走远预备 <= 靠近解锁 */
    public static boolean validAnchors(int unlockFire, int lockFire) {
        if (unlockFire < MIN_RSSI || unlockFire > MAX_RSSI || lockFire < MIN_RSSI || lockFire > MAX_RSSI) {
            return false;
        }
        return lockFire >= unlockFire + OFFSET_PULL_ABS && lockFire <= unlockFire - OFFSET_LOCK_PREP;
    }

    /** 以两个锚点重算全部派生阈值；不合法则整体回默认（避免半截生效） */
    public static void applyAnchors(int unlockFire, int lockFire) {
        int u = clamp(unlockFire);
        int l = clamp(lockFire);
        if (!validAnchors(u, l)) {
            Trace.w("Thresholds: invalid anchors unlock=" + u + " lock=" + l + " -> defaults");
            u = DEF_UNLOCK_FIRE;
            l = DEF_LOCK_FIRE;
        }
        UNLOCK_FIRE = u;
        LOCK_FIRE = l;
        UNLOCK_PREP = u + OFFSET_UNLOCK_PREP;
        UNLOCK_DROP = UNLOCK_PREP + OFFSET_UNLOCK_DROP;
        PULL_ABS = UNLOCK_DROP; // UNLOCK_FIRE + OFFSET_PULL_ABS（−17），与 UNLOCK_DROP 同值
        LOCK_PREP = l + OFFSET_LOCK_PREP;
        Trace.i("Thresholds: anchors unlock=" + u + " lock=" + l
                + " | derived lock_prep=" + LOCK_PREP + " pull_abs=" + PULL_ABS
                + " unlock_prep=" + UNLOCK_PREP + " unlock_drop=" + UNLOCK_DROP);
    }

    /** 从 guard_prefs 读两个锚点；缺省/异常回默认；旧键（b45 的 prep/pull）忽略 */
    public static void load(Context ctx) {
        int u = DEF_UNLOCK_FIRE;
        int l = DEF_LOCK_FIRE;
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, 0);
            u = sp.getInt(KEY_UNLOCK_FIRE, DEF_UNLOCK_FIRE);
            l = sp.getInt(KEY_LOCK_FIRE, DEF_LOCK_FIRE);
        } catch (Throwable th) {
            Trace.w("Thresholds: load failed, use defaults: " + th);
        }
        applyAnchors(u, l);
    }

    private static int clamp(int v) {
        if (v < MIN_RSSI) {
            return MIN_RSSI;
        }
        if (v > MAX_RSSI) {
            return MAX_RSSI;
        }
        return v;
    }
}
