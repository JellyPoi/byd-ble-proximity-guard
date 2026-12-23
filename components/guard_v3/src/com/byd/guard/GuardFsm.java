package com.byd.guard;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.Arrays;

public class GuardFsm implements ArmGate.Callback, BleWatcher.Callback {
    private static final long COARSE_PULL_MIN_GAP_MS = 60000;
    private static final int CONNECT_MAX_TRIES = 8;
    private static final long CONNECT_MIN_INTERVAL_MS = 15000;
    private static final long CONNECT_REPLY_FRESH_MS = 2000;
    private static final long COOLDOWN_MS = 60000;
    private static final long FAR_RELEASE_MS = 60000;
    private static final long FAR_STAGE2_EVAL_MS = 300;
    private static final int FAR_STAGE2_MARGIN_DB = 7;
    private static final int FAR_STAGE2_MIN_SAMPLES = 3;
    private static final long FAR_STAGE2_POLL_MS = 750;
    private static final long FAR_STAGE2_REPLY_FRESH_MS = 2000;
    private static final long FAR_STAGE2_TIMEOUT_MS = 10000;
    private static final long HOLD_MAX_MS = 180000;
    private static final long ISSUED_PERSIST_MS = 600000;
    private static final String KEY_ISSUED_ELAPSED = "issued_elapsed";
    private static final String KEY_ISSUED_WALL = "issued_wall";
    /** v12b44：episode 结束后不 stopService——车控 App 常驻内存（交给系统冻结/省电策略管），下次拉起只需解冻，免冷启 4~9s */
    public static final String KEY_KEEP_APP_ALIVE = "keep_app_alive";
    private static final long LINK_CONN_FRESH_MS = 3000;
    private static final long LINK_EVAL_MS = 300;
    private static final long LINK_IDLE_POLL_MS = 2000;
    private static final int LINK_NEAR_MIN_SAMPLES = 3;
    private static final long LINK_NEAR_SPAN_MS = 3000;
    private static final long LINK_PING_POLL_MS = 1000;
    private static final long LINK_REPLY_FRESH_MS = 2000;
    private static final long LINK_RSSI_POLL_MS = 750;
    private static final long LINK_POLL_MS = 1000;
    private static final long LINK_POLL_EVAL_MS = 300;
    private static final int LINK_POLL_EVAL_RETRIES = 2;
    private static final int LINK_POLL_MAX_FAIL = 3;
    private static final long LINK_POLL_STALE_MS = 10000;
    /** v12b44：WATCH_FAR 连接态判远时，链路样本（8006 回包）的新鲜度上限 */
    private static final long LINK_POLL_FRESH_MS = 5000;
    private static final long LINK_POLL_PAUSE_MS = 5000;
    private static final int LINK_SAMPLE_MAX = 5;
    private static final long LINK_WARM_WINDOW_MS = 600000;
    private static final long LOCK_ACK_CHECK_MS = 5000;
    private static final long LOCK_BASE_FRESH_MS = 5000;
    private static final long LOCK_HTTP_FRESH_MS = 2000;
    private static final long LOCK_HTTP_POLL_MS = 500;
    private static final long LOCK_HTTP_WAIT_MS = 12000;
    private static final long LOCK_MIN_AFTER_UNLOCK_MS = 10000;
    private static final long LOCK_PING_WAIT_MS = 1500;
    private static final long LOCK_PULL_POLL_MS = 500;
    private static final long LOCK_PULL_WAIT_MS = 15000;
    /** v12b51（P1）：lock pull 拉起后尚未连接时，补发 8004 的间隔 */
    private static final long LOCK_PULL_CONNECT_RETRY_MS = 2000;
    /** v12b51（P0）：WATCH_FAR 断链自愈——重试间隔与次数上限 */
    private static final long RELINK_RETRY_MS = 2000;
    private static final int RELINK_MAX_ATTEMPTS = 8;
    // v12b52（借鉴官方：失败退避而不是永久放弃）：一批 8 次退避用完后再等 20s 重开一批，直到 WATCH_FAR 3 分钟结束
    private static final long RELINK_GIVEUP_COOLDOWN_MS = 20000;
    // v12b52（借鉴官方 TRANSITION_AREA 滞回：不因过渡带单点抖动清零连击；确认仍要求当前样本 >= 阈值）
    private static final int NEAR_HYST_DB = 5;
    private static final int STRONG_HYST_DB = 5;
    // v12b52（借鉴官方：非 result==1 / 超时都重发一次，只有确认成功才算完）
    private static final int ACK_RETRY_MAX = 1;
    private static final long LOCK_REPLY_FRESH_MS = 3000;
    public static final int LOCK_RESULT_LOCKED = 0;
    public static final int LOCK_RESULT_NOT_LOCKED = 1;
    public static final int LOCK_RESULT_UNKNOWN = 2;
    public static final int LOCK_RESULT_UNLOCK_UNCONFIRMED = 3;
    private static final long LOCK_VERIFY_FRESH_MS = 3000;
    private static final long LOCK_VERIFY_POLL_MS = 500;
    private static final long LOCK_VERIFY_TIMEOUT_MS = 8000;
    private static final int MAX_LAUNCH_PER_SESSION = 2;
    private static final long NEAR_COOLDOWN_MS = 10000;
    private static final long PREDICT_STILL_MS = 600000;
    private static final long PREPARE_MIN_GAP_MS = 30000;
    private static final long PRE_CONNECT_GAP_MS = 30000;
    private static final long PRE_SEND_SEEN_MS = 30000;
    private static final int READY_NO_REPLY_ROUNDS = 25;
    private static final long READY_ROUND_MS = 1000;
    private static final long READY_WINDOW_MS = 120000;
    private static final long REPLY_FRESH_MS = 5000;
    private static final String STATE_PREFS = "guard_state";
    private static final long UNLOCK_ACK_CHECK_MS = 5000;
    /** v12b50：ack 快速轮询间隔（9001 回执通常 ~10ms 就回；拿到即立刻进 WATCH_FAR） */
    private static final long UNLOCK_ACK_POLL_MS = 300;
    private static final long UNLOCK_SEND_FRESH_MS = 1000;
    private static final long WAKE_LOCK_MS = 600000;
    private static final long WALL_SKEW_MS = 300000;
    private static final long WATCH_FAR_POLL_MS = 500;
    private static final long WATCH_SILENT_MS = 10000;
    private final ArmGate armGate;
    private final BleWatcher ble;
    private final BridgeClient bridge;
    private final Context ctx;
    private final boolean keepAppAlive;
    private long farLastRepAt;
    private long lastFarIgnoreLogAt;
    private boolean farReleasePending;
    private volatile boolean farStage2;
    private int farStreak;
    private int farWinLen;
    private int holdLinkMiss;
    // v12b49（借鉴 MOD armed）：允许解锁位。解锁 ack ok 后置 false；"判远确认"或"静默60s（扫描中/未连接/无样本）"重新置 true。
    private volatile boolean unlockArmed = true;
    private long quietSince;
    private long lastNearUnarmedLogAt;
    private boolean issueRetried;
    // v12b52：解锁/上锁回执重发计数（0/1；不与 not_ready 的 issueRetried 混用）
    private boolean unlockAckRetried;
    private int lockAckRetries;
    private volatile long lastAbortAt;
    private volatile long lastIssueAt;
    private long lastLaunchAt;
    private long lastMotionAt;
    private volatile Outcome lastOutcome;
    private volatile long lastPreConnectAt;
    private volatile long lastPreheatAt;
    private int launchCount;
    private volatile boolean launching;
    private long linkLastRepAt;
    private boolean linkMode;
    private volatile long linkNearAt;
    private long linkRunStartAt;
    private int linkStreak;
    /** v12b47：强信号（>= 锚点+3dB）连击与起点（MOD strongNear 快速确认档） */
    private int strongStreak;
    private long strongRunStartAt;
    private int linkTick;
    private int linkWinLen;
    private volatile long lastLinkOkAt;
    private volatile int lastLinkRssi = BridgeClient.RSSI_UNKNOWN;
    private int linkPollFail;
    private int linkPollEvalTries;
    private long linkPollLastRepAt;
    // v12b53：链路 RSSI 源样本去重（reply.at - rssiAge）与 stage2 独立计时起点
    private long lastLinkPollSampleAt = -1L;
    private long lastFarSampleAt = -1L;
    private long farStage2StartAt = 0L;
    private long linkPollLogAt;
    private long linkPollPausedUntil;
    private volatile boolean linkPollOn;
    private final int[] linkPollWin = new int[LINK_SAMPLE_MAX];
    private int linkPollWinLen;
    /** v12b44：WATCH_FAR 期间由 linkPoll 维护的"连续弱链路样本"计数（<= LOCK_FIRE） */
    private int watchLinkWeakStreak;
    private final Listener listener;
    private volatile long lockCmdAt;
    private volatile long lockHttpAt;
    private volatile boolean lockIssued;
    private volatile long lockPullAt;
    private volatile boolean lockPullStarted;
    // v12b51（P0）：WATCH_FAR 断链自愈（系统杀/冻结 App 时立刻 root 拉起 + 8004 重连，不等走远判远）
    private boolean watchLinked;
    private int relinkAttempts;
    private long relinkNextAt;
    private volatile boolean relinkPending;
    private long relinkGaveUpLogAt;
    // v12b51（P1）：lock pull 未连接时补发 8004 的节拍
    private long lockPullLastConnectAt;
    private volatile boolean lockResultFired;
    private volatile long lockSentAt;
    private volatile boolean lockVerifyDone;
    private volatile long nearDecidedAt;
    private boolean preConnectRetried;
    private volatile boolean preheating;
    private boolean started;
    private volatile boolean unlockIssued;
    private volatile long unlockSentAt;
    private PowerManager.WakeLock wakeLock;
    private long watchDepartSince;
    private long watchLogAt;
    private final Handler h = new Handler(Looper.getMainLooper());
    private volatile State state = State.IDLE;
    private volatile long lockBaseAge = -1;
    private final int[] linkWin = new int[LINK_SAMPLE_MAX];
    private volatile boolean appReleased = true;
    private final int[] farWin = new int[LINK_SAMPLE_MAX];
    private String comp = Launcher.DEFAULT_COMP;
    private final Runnable unlockAckCheck = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (!GuardFsm.this.started || !GuardFsm.this.unlockIssued || GuardFsm.this.state != State.LAUNCHED) {
                return;
            }
            BridgeClient.Reply replyLastUnlockWithin = GuardFsm.this.bridge.lastUnlockWithin(5000L);
            if (replyLastUnlockWithin == null || replyLastUnlockWithin.at < GuardFsm.this.unlockSentAt) {
                // v12b50：快速轮询——9001 回执通常 ~10ms 就回（05:13 实测发/收同一毫秒）。每 300ms 查一次，
                // 最多等到 5s 再判 missing/stale；拿到 ok 立即转 WATCH_FAR（原先固定等 5s：解锁后立刻走开会晚 5s 才判远）。
                long jWait = SystemClock.elapsedRealtime() - GuardFsm.this.unlockSentAt;
                if (GuardFsm.this.unlockSentAt > 0 && jWait < UNLOCK_ACK_CHECK_MS) {
                    GuardFsm.this.h.removeCallbacks(this);
                    GuardFsm.this.h.postDelayed(this, UNLOCK_ACK_POLL_MS);
                    return;
                }
                if (replyLastUnlockWithin == null) {
                    if (retryUnlockAck("missing")) {
                        return;
                    }
                    Trace.w("FSM: unlock ack missing twice (no retry left)");
                    GuardFsm.this.unlockUnconfirmed("ack missing");
                } else {
                    if (retryUnlockAck("stale")) {
                        return;
                    }
                    Trace.w("FSM: unlock ack stale twice (no retry left)");
                    GuardFsm.this.unlockUnconfirmed("ack stale");
                }
                return;
            }
            if (replyLastUnlockWithin.ok) {
                Trace.i("FSM: unlock ack ok=" + replyLastUnlockWithin.ok + " err=" + replyLastUnlockWithin.err);
                GuardFsm.this.unlockArmed = false;
                GuardFsm.this.quietSince = 0L;
                Trace.i("FSM: unlock armed=false (ack ok)");
                GuardFsm.this.h.removeCallbacks(GuardFsm.this.unlockAckWatchdog);
                GuardFsm.this.releaseApp("unlock_sent_ok");
                GuardFsm.this.enterWatchFar("unlock_sent_ok");
                return;
            }
            String str = replyLastUnlockWithin.err == null ? "" : replyLastUnlockWithin.err;
            if (str.contains("not_ready")) {
                GuardFsm.this.unlockIssued = false;
                GuardFsm.this.lastIssueAt = 0L;
                GuardFsm.this.clearIssuedState();
                if (!GuardFsm.this.issueRetried) {
                    GuardFsm.this.issueRetried = true;
                    Trace.w("FSM: unlock rejected (" + str + ") -> reset issued flag, retry once");
                    GuardFsm.this.doLaunch("retry not_ready");
                    return;
                }
                Trace.e("FSM: fail: not_ready twice (" + str + "), release app, no HOLD");
                GuardFsm.this.unlockUnconfirmed("not_ready twice (" + str + ")");
                return;
            }
            Trace.w("FSM: unlock ack ok=false err=" + replyLastUnlockWithin.err);
            GuardFsm.this.unlockUnconfirmed("ack ok=false err=" + replyLastUnlockWithin.err);
        }
    };
    private final Runnable unlockAckWatchdog = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (GuardFsm.this.started && GuardFsm.this.unlockIssued && GuardFsm.this.state == State.LAUNCHED) {
                Trace.w("FSM: unlock ack window lost (state=" + GuardFsm.this.state + ") -> treat as unconfirmed");
                GuardFsm.this.unlockUnconfirmed("ack window lost");
            }
        }
    };
    private final Runnable lockPingCheck = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (!GuardFsm.this.started || GuardFsm.this.lockIssued) {
                return;
            }
            BridgeClient.Reply replyLastWithin = GuardFsm.this.bridge.lastWithin(BleWatcher.DEPART_DWELL_MS);
            if (replyLastWithin != null && replyLastWithin.connected) {
                GuardFsm.this.issueLockNow();
                return;
            }
            StringBuilder sb = new StringBuilder("FSM: lock skipped, no fresh link (");
            sb.append(replyLastWithin == null ? "no_reply" : replyLastWithin.brief());
            sb.append(")");
            Trace.w(sb.toString());
        }
    };
    private final Runnable lockAckCheck = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            BridgeClient.Reply replyLastLockWithin = GuardFsm.this.bridge.lastLockWithin(5000L);
            // v12b53：回执时间必须 >= 本次 lockSentAt（原来不查 at，5s 窗口可能读到上一次 9002 的旧 ok 回执）
            if (replyLastLockWithin == null || replyLastLockWithin.at < GuardFsm.this.lockSentAt) {
                String why = replyLastLockWithin == null ? "missing" : "stale";
                if (retryLockAck(why)) {
                    return;
                }
                Trace.w("FSM: lock ack " + why + " twice (no retry left)");
                return;
            }
            if (replyLastLockWithin.ok) {
                Trace.i("FSM: lock ack ok");
                return;
            }
            if (retryLockAck("ok=false err=" + replyLastLockWithin.err)) {
                return;
            }
            Trace.w("FSM: lock ack ok=false twice err=" + replyLastLockWithin.err);
        }
    };

    /** v12b52：9001 回执缺失/陈旧时重发一次（官方 ack 重发思路）。真正成功仍以 ack ok 为准。 */
    private boolean retryUnlockAck(String why) {
        if (this.unlockAckRetried || this.state != State.LAUNCHED || !this.unlockIssued) {
            return false;
        }
        this.unlockAckRetried = true;
        long now = SystemClock.elapsedRealtime();
        Trace.w("FSM: unlock ack " + why + " -> resend 9001 once");
        this.lastIssueAt = now;
        this.unlockSentAt = now;
        this.bridge.sendUnlock();
        this.h.removeCallbacks(this.unlockAckCheck);
        this.h.postDelayed(this.unlockAckCheck, UNLOCK_ACK_POLL_MS);
        this.h.removeCallbacks(this.unlockAckWatchdog);
        this.h.postDelayed(this.unlockAckWatchdog, 8000L);
        return true;
    }

    /** v12b52：9002 回执缺失/失败且尚未验到锁态时重发一次。 */
    private boolean retryLockAck(String why) {
        if (this.lockAckRetries >= ACK_RETRY_MAX || this.lockResultFired || this.lockVerifyDone
                || this.state != State.WATCH_FAR || !this.lockIssued) {
            return false;
        }
        this.lockAckRetries++;
        Trace.w("FSM: lock ack " + why + " -> resend 9002 once");
        issueLockNow();
        return true;
    }
    private final Runnable lockVerify = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (!GuardFsm.this.lockIssued || GuardFsm.this.lockVerifyDone) {
                return;
            }
            long jElapsedRealtime = SystemClock.elapsedRealtime();
            BridgeClient.Reply replyLastPingWithin = GuardFsm.this.bridge.lastPingWithin(BleWatcher.DEPART_DWELL_MS);
            if (replyLastPingWithin != null && replyLastPingWithin.lockSrc != null && replyLastPingWithin.lockAge >= 0) {
                long j = jElapsedRealtime - replyLastPingWithin.lockAge;
                if (j > GuardFsm.this.lockCmdAt) {
                    Trace.i("FSM: lock frame new (frameAt=" + j + " > cmdAt=" + GuardFsm.this.lockCmdAt + ", age=" + replyLastPingWithin.lockAge + "ms, src=" + replyLastPingWithin.lockSrc + ") lock=" + replyLastPingWithin.lock);
                    if (replyLastPingWithin.lock == 2) {
                        GuardFsm.this.fireLockResult(0, "lock=2 new frame after " + (j - GuardFsm.this.lockCmdAt) + "ms");
                        return;
                    }
                    if (replyLastPingWithin.lock == 1) {
                        GuardFsm.this.fireLockResult(1, "lock=1 new frame after " + (j - GuardFsm.this.lockCmdAt) + "ms");
                        return;
                    }
                    Trace.w("FSM: lock frame inconclusive lock=" + replyLastPingWithin.lock + ", keep waiting");
                } else {
                    Trace.i("FSM: lock frame stale (frameAt=" + j + " <= cmdAt=" + GuardFsm.this.lockCmdAt + ", age=" + replyLastPingWithin.lockAge + "ms, lock=" + replyLastPingWithin.lock + "), keep waiting");
                }
            }
            GuardFsm.this.bridge.sendPing();
            GuardFsm.this.h.removeCallbacks(GuardFsm.this.lockVerify);
            GuardFsm.this.h.postDelayed(GuardFsm.this.lockVerify, 500L);
        }
    };
    private final Runnable lockVerifyTimeout = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (!GuardFsm.this.lockIssued || GuardFsm.this.lockVerifyDone) {
                return;
            }
            GuardFsm.this.h.removeCallbacks(GuardFsm.this.lockVerify);
            long jElapsedRealtime = SystemClock.elapsedRealtime();
            GuardFsm.this.lockHttpAt = jElapsedRealtime;
            Trace.i("FSM: lock http query (no new ble frame in 8s, t=" + jElapsedRealtime + ")");
            GuardFsm.this.bridge.sendHttpLock();
            GuardFsm.this.h.removeCallbacks(GuardFsm.this.lockHttpPoll);
            GuardFsm.this.h.removeCallbacks(GuardFsm.this.lockHttpTimeout);
            GuardFsm.this.h.postDelayed(GuardFsm.this.lockHttpPoll, 500L);
            GuardFsm.this.h.postDelayed(GuardFsm.this.lockHttpTimeout, GuardFsm.LOCK_HTTP_WAIT_MS);
        }
    };
    private final Runnable lockHttpPoll = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            String str;
            if (!GuardFsm.this.lockIssued || GuardFsm.this.lockVerifyDone) {
                return;
            }
            BridgeClient.Reply replyLastHttpLockWithin = GuardFsm.this.bridge.lastHttpLockWithin(2000L);
            if (replyLastHttpLockWithin != null && replyLastHttpLockWithin.at >= GuardFsm.this.lockHttpAt) {
                StringBuilder sb = new StringBuilder("FSM: lock http result lock=");
                sb.append(replyLastHttpLockWithin.lock);
                sb.append(" src=");
                sb.append(replyLastHttpLockWithin.lockSrc);
                sb.append(" ok=");
                sb.append(replyLastHttpLockWithin.ok);
                sb.append(" age=");
                sb.append(replyLastHttpLockWithin.rssiAge);
                sb.append("ms");
                if (replyLastHttpLockWithin.httpErr == null) {
                    str = "";
                } else {
                    str = " err=" + replyLastHttpLockWithin.httpErr;
                }
                sb.append(str);
                Trace.i(sb.toString());
                if (!replyLastHttpLockWithin.ok) {
                    GuardFsm guardFsm = GuardFsm.this;
                    StringBuilder sb2 = new StringBuilder("http query failed: ");
                    sb2.append(replyLastHttpLockWithin.httpErr == null ? "unknown" : replyLastHttpLockWithin.httpErr);
                    guardFsm.fireLockResult(2, sb2.toString());
                    return;
                }
                if (replyLastHttpLockWithin.lock == 2) {
                    GuardFsm.this.fireLockResult(0, "http lock=2");
                    return;
                } else {
                    if (replyLastHttpLockWithin.lock == 1) {
                        GuardFsm.this.fireLockResult(1, "http lock=1");
                        return;
                    }
                    Trace.w("FSM: lock http inconclusive lock=" + replyLastHttpLockWithin.lock + ", keep waiting");
                }
            }
            GuardFsm.this.h.removeCallbacks(GuardFsm.this.lockHttpPoll);
            GuardFsm.this.h.postDelayed(GuardFsm.this.lockHttpPoll, 500L);
        }
    };
    private final Runnable lockHttpTimeout = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (!GuardFsm.this.lockIssued || GuardFsm.this.lockVerifyDone) {
                return;
            }
            GuardFsm.this.fireLockResult(2, "no usable http lock reply within 12s");
        }
    };
    private final Runnable holdLinkPoll = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (GuardFsm.this.state != State.HOLD) {
                return;
            }
            GuardFsm.this.bridge.sendPing();
            GuardFsm.this.h.removeCallbacks(GuardFsm.this.holdLinkEval);
            GuardFsm.this.h.postDelayed(GuardFsm.this.holdLinkEval, GuardFsm.LOCK_PING_WAIT_MS);
            GuardFsm.this.h.postDelayed(this, 5000L);
        }
    };
    private final Runnable holdLinkEval = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (GuardFsm.this.state != State.HOLD) {
                return;
            }
            BridgeClient.Reply replyLastWithin = GuardFsm.this.bridge.lastWithin(BleWatcher.DEPART_DWELL_MS);
            if (replyLastWithin != null) {
                GuardFsm.this.holdLinkMiss = 0;
                GuardFsm.this.ble.setLinkConnected(replyLastWithin.connected);
                if (!replyLastWithin.connected) {
                    Trace.i("FSM: hold link lost -> IDLE");
                    GuardFsm.this.toIdleFromHold("link lost");
                }
            } else {
                GuardFsm.this.holdLinkMiss++;
                Trace.w("FSM: hold link unknown (" + GuardFsm.this.holdLinkMiss + "/2)");
            }
            if (GuardFsm.this.holdLinkMiss >= 2) {
                GuardFsm.this.holdLinkMiss = 0;
                Trace.w("FSM: hold link unknown for 2 rounds, keep last known state");
            }
        }
    };
    private final Runnable preConnectRetry = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (GuardFsm.this.preConnectRetried || GuardFsm.this.launching || GuardFsm.this.state == State.HOLD) {
                return;
            }
            GuardFsm.this.preConnectRetried = true;
            BridgeClient.Reply replyLastConnectWithin = GuardFsm.this.bridge.lastConnectWithin(6000L);
            if (replyLastConnectWithin != null && replyLastConnectWithin.ok) {
                Trace.i("FSM: pre-connect already ok, no retry");
                return;
            }
            StringBuilder sb = new StringBuilder("FSM: pre-connect retry (");
            sb.append(replyLastConnectWithin == null ? "no_reply" : replyLastConnectWithin.brief());
            sb.append(")");
            Trace.i(sb.toString());
            GuardFsm.this.bridge.sendConnect();
        }
    };
    private final Runnable linkProbe = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (GuardFsm.this.started) {
                // v12b49（借鉴 MOD tick 静默武装）：未武装时——扫描中 & 未连接 & 无样本≥15s 持续 60s → 重新武装
                long jNowArmed = SystemClock.elapsedRealtime();
                if (GuardFsm.this.unlockArmed) {
                    GuardFsm.this.quietSince = 0L;
                } else {
                    boolean zConnNow = GuardFsm.this.bridge.hbConnected() && !GuardFsm.this.bridge.isHeartbeatDead();
                    long jAge = GuardFsm.this.ble.msSinceLastSeen();
                    if (!GuardFsm.this.ble.isRunning() || zConnNow || jAge < 15000L) {
                        GuardFsm.this.quietSince = 0L;
                    } else if (GuardFsm.this.quietSince == 0L) {
                        GuardFsm.this.quietSince = jNowArmed;
                    } else if (jNowArmed - GuardFsm.this.quietSince >= 60000L) {
                        GuardFsm.this.unlockArmed = true;
                        GuardFsm.this.quietSince = 0L;
                        Trace.i("FSM: unlock armed=true (silence 60s, age=" + jAge + "ms)");
                    }
                }
                if (GuardFsm.this.state != State.ARMED || !GuardFsm.this.ble.isRunning()) {
                    GuardFsm.this.resetLinkState("state=" + GuardFsm.this.state);
                    GuardFsm.this.h.postDelayed(this, 2000L);
                    return;
                }
                long jElapsedRealtime = SystemClock.elapsedRealtime();
                if (GuardFsm.this.appReleased) {
                    GuardFsm.this.resetLinkState("app released");
                    GuardFsm.this.h.postDelayed(this, 2000L);
                    return;
                }
                if (!((GuardFsm.this.lastPreheatAt > 0 && jElapsedRealtime - GuardFsm.this.lastPreheatAt <= 600000) || (GuardFsm.this.lastLaunchAt > 0 && jElapsedRealtime - GuardFsm.this.lastLaunchAt <= 600000))) {
                    GuardFsm.this.resetLinkState("not warmed yet");
                    GuardFsm.this.h.postDelayed(this, 2000L);
                    return;
                }
                BridgeClient.Reply replyLastWithin = GuardFsm.this.bridge.lastWithin(BleWatcher.DEPART_DWELL_MS);
                if (!(replyLastWithin != null && replyLastWithin.connected)) {
                    if (GuardFsm.this.linkMode) {
                        GuardFsm.this.resetLinkState("link lost");
                        GuardFsm.this.ble.setLinkConnected(false);
                    }
                    GuardFsm.this.bridge.sendPing();
                    GuardFsm.this.h.postDelayed(this, 1000L);
                    return;
                }
                if (!GuardFsm.this.linkMode) {
                    GuardFsm.this.linkMode = true;
                    GuardFsm.this.linkWinLen = 0;
                    GuardFsm.this.linkStreak = 0;
                    GuardFsm.this.linkRunStartAt = 0L;
                    GuardFsm.this.strongStreak = 0;
                    GuardFsm.this.strongRunStartAt = 0L;
                    GuardFsm.this.linkLastRepAt = 0L;
                    GuardFsm.this.linkTick = 0;
                    GuardFsm.this.ble.setLinkConnected(true);
                    Trace.i("FSM: link mode on (connected=true) state=" + GuardFsm.this.state);
                }
                GuardFsm.this.linkTick++;
                GuardFsm.this.bridge.sendRssi();
                if ((GuardFsm.this.linkTick & 1) == 0) {
                    GuardFsm.this.bridge.sendPing();
                }
                GuardFsm.this.h.removeCallbacks(GuardFsm.this.linkRssiEval);
                GuardFsm.this.h.postDelayed(GuardFsm.this.linkRssiEval, 300L);
                // v12b47：强信号连击中加快链路采样 750→500ms（对齐 MOD activeSampleInterval=500），让强档 1s 内凑齐 3 样本
                GuardFsm.this.h.postDelayed(this, GuardFsm.this.strongStreak > 0 ? 500L : 750L);
            }
        }
    };
    private final Runnable linkRssiEval = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            BridgeClient.Reply replyLastRssiWithin;
            if (GuardFsm.this.started && GuardFsm.this.linkMode && GuardFsm.this.state == State.ARMED && (replyLastRssiWithin = GuardFsm.this.bridge.lastRssiWithin(2000L)) != null && replyLastRssiWithin.at != GuardFsm.this.linkLastRepAt) {
                GuardFsm.this.linkLastRepAt = replyLastRssiWithin.at;
                if (replyLastRssiWithin.rssi != -1000) {
                    GuardFsm.this.onLinkSample(replyLastRssiWithin.rssi, SystemClock.elapsedRealtime());
                    return;
                }
                Trace.w("FSM: link rssi unknown (age=" + replyLastRssiWithin.rssiAge + "ms), sample dropped");
            }
        }
    };
    private final Runnable holdMaxEnd = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (GuardFsm.this.state != State.HOLD) {
                return;
            }
            Trace.i("FSM: HOLD timeout 3min -> IDLE, unlock reset");
            GuardFsm.this.toIdleFromHold("hold timeout");
        }
    };
    private final Runnable cooldownEnd = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (GuardFsm.this.state == State.COOLDOWN) {
                GuardFsm.this.unlockIssued = false;
                GuardFsm.this.issueRetried = false;
                GuardFsm.this.lockIssued = false;
                GuardFsm.this.resetLockVerify();
                GuardFsm.this.clearIssuedState();
                GuardFsm.this.resumeScan("cooldown done");
            }
        }
    };
    private final Runnable farReleaseCheck = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            GuardFsm.this.farReleasePending = false;
            if (GuardFsm.this.state != State.NEAR && GuardFsm.this.state != State.LAUNCHED && GuardFsm.this.state != State.HOLD && GuardFsm.this.state != State.WATCH_FAR) {
                GuardFsm.this.releaseApp("far_60s_no_event");
                return;
            }
            Trace.i("FSM: far release skipped (session active, state=" + GuardFsm.this.state + ")");
        }
    };
    private final Runnable watchFarPoll = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            boolean z = false;
            String str;
            if (!GuardFsm.this.started || GuardFsm.this.state != State.WATCH_FAR || GuardFsm.this.lockIssued || GuardFsm.this.lockPullStarted) {
                return;
            }
            long jElapsedRealtime = SystemClock.elapsedRealtime();
            long jMsSinceLastSeen = GuardFsm.this.ble.msSinceLastSeen();
            // v12b51（P0）：先做断链判定与自愈——GATT 断（系统杀/冻结 App 时最常见）且此前连过 → 立刻 root 拉起 + 8004
            boolean hbFreshNow = GuardFsm.this.bridge.hbConnected() && !GuardFsm.this.bridge.isHeartbeatDead();
            if (!hbFreshNow && GuardFsm.this.ble.isLinkConnected()) {
                GuardFsm.this.ble.setLinkConnected(false);
            }
            boolean linkNow = hbFreshNow || GuardFsm.this.ble.isLinkConnected();
            GuardFsm.this.maybeRelink(jElapsedRealtime, linkNow);
            // 判远前置：最近 10s 内 8006 回过包且不弱于 LOCK_PREP(-78) -> 不判远（优先于下面三行表，含"无广播>=10s"）
            if (GuardFsm.this.lastLinkOkAt > 0L && jElapsedRealtime - GuardFsm.this.lastLinkOkAt <= LINK_POLL_STALE_MS && GuardFsm.this.lastLinkRssi > Thresholds.LOCK_PREP) {
                GuardFsm.this.watchDepartSince = 0L;
                if (jElapsedRealtime - GuardFsm.this.watchLogAt >= 5000) {
                    GuardFsm.this.watchLogAt = jElapsedRealtime;
                    Trace.i("FSM: far ignored (recent link " + GuardFsm.this.lastLinkRssi + ")");
                }
                GuardFsm.this.h.removeCallbacks(GuardFsm.this.watchFarPoll);
                GuardFsm.this.h.postDelayed(GuardFsm.this.watchFarPoll, 500L);
                return;
            }
            boolean z2 = jMsSinceLastSeen <= 10000;
            int iDecisionRssi = GuardFsm.this.ble.decisionRssi();
            // v12b53：原条件 !farSuppressed() || z2 在 z2（10s 内有广播）为真时恒真，使 abort 后 30s 抑制对广播判远失效；
            // 改为真正只在非抑制期判远（覆盖下面链路/广播/无广播全部判远分支）。
            if (!GuardFsm.this.farSuppressed()) {
                // GATT 已连上 -> 车端停止广播是协议行为，"无广播"不能作为判远证据；此时只认链路 rssi（DESIGN-v6 §11.2）。
                // v12b44：① 连接态改用"新鲜心跳"刷新（心跳死或 conn=false 即视为已断开，并清掉残留的 linkConnected 标志，
                //            否则 GATT 断了以后会被旧标志一直卡在 connected 分支）；
                //        ② 链路判远数据改用 linkPoll 实采的 lastLinkRssi / linkPollWin / watchLinkWeakStreak
                //           （原式用 linkStreak：它只统计 >=-75 的强样本、且仅 ARMED 阶段的 linkProbe 更新，条件恒假 → 死分支）。
                boolean hbFresh = hbFreshNow;
                boolean zLink = linkNow;
                if (zLink) {
                    boolean linkFresh = GuardFsm.this.lastLinkOkAt > 0L && jElapsedRealtime - GuardFsm.this.lastLinkOkAt <= LINK_POLL_FRESH_MS;
                    int iLinkMed = GuardFsm.this.linkPollMedian();
                    boolean farByLink = linkFresh && GuardFsm.this.watchLinkWeakStreak >= 3
                            && iLinkMed != Integer.MIN_VALUE && iLinkMed <= Thresholds.LOCK_FIRE;
                    if (!farByLink) {
                        GuardFsm.this.watchDepartSince = 0L;
                        if (jElapsedRealtime - GuardFsm.this.watchLogAt >= 5000) {
                            GuardFsm.this.watchLogAt = jElapsedRealtime;
                            Trace.i("FSM: far ignored (connected, no advert)");
                        }
                        GuardFsm.this.h.removeCallbacks(GuardFsm.this.watchFarPoll);
                        GuardFsm.this.h.postDelayed(GuardFsm.this.watchFarPoll, 500L);
                        return;
                    }
                    Trace.i("FSM: far by link (connected, rssi=" + GuardFsm.this.lastLinkRssi + " med=" + iLinkMed + " n=" + GuardFsm.this.watchLinkWeakStreak + ")");
                    z = true;
                    str = "connected link n=" + GuardFsm.this.watchLinkWeakStreak + " med=" + iLinkMed + " <= " + Thresholds.LOCK_FIRE;
                } else if (z2) {
                    if (iDecisionRssi == Integer.MIN_VALUE) {
                        GuardFsm.this.watchDepartSince = 0L;
                        str = "no sample yet";
                    } else if (iDecisionRssi <= Thresholds.LOCK_PREP) {
                        if (GuardFsm.this.watchDepartSince == 0) {
                            GuardFsm.this.watchDepartSince = jElapsedRealtime;
                        }
                        long j = jElapsedRealtime - GuardFsm.this.watchDepartSince;
                        z = j >= BleWatcher.DEPART_DWELL_MS;
                        str = "rssi=" + iDecisionRssi + " <= " + Thresholds.LOCK_PREP + " held " + j + "ms";
                    } else {
                        GuardFsm.this.watchDepartSince = 0L;
                        str = "rssi=" + iDecisionRssi + " still near";
                    }
                    // v12b53（审计修复 P0）：原此处有一行孤立的 z = false，把上面算好的广播判远结论无条件覆盖成 false，
                    // 导致断链但 10s 内仍有广播时广播 RSSI 判远是死代码。删除该覆盖。
                } else {
                    GuardFsm.this.watchDepartSince = 0L;
                    z = jMsSinceLastSeen >= 10000;
                    str = "no advert " + jMsSinceLastSeen + "ms";
                }
                if (z) {
                    GuardFsm.this.watchDepartSince = 0L;
                    Trace.i("FSM: far confirmed (broadcast) -> pull app for lock (" + str + ")");
                    GuardFsm.this.beginLockPull(str);
                    return;
                }
                if (jElapsedRealtime - GuardFsm.this.watchLogAt >= 5000) {
                    GuardFsm.this.watchLogAt = jElapsedRealtime;
                    Trace.i("FSM: watch far poll " + str);
                }
                GuardFsm.this.h.removeCallbacks(GuardFsm.this.watchFarPoll);
                GuardFsm.this.h.postDelayed(GuardFsm.this.watchFarPoll, 500L);
                return;
            }
            if (jElapsedRealtime - GuardFsm.this.watchLogAt >= 5000) {
                GuardFsm.this.watchLogAt = jElapsedRealtime;
                Trace.i("FSM: far suppressed 30s after abort");
            }
            GuardFsm.this.h.removeCallbacks(GuardFsm.this.watchFarPoll);
            GuardFsm.this.h.postDelayed(GuardFsm.this.watchFarPoll, 500L);
        }
    };
    private final Runnable watchFarEnd = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (GuardFsm.this.state != State.WATCH_FAR || GuardFsm.this.lockIssued || GuardFsm.this.lockPullStarted) {
                return;
            }
            Trace.i("FSM: WATCH_FAR timeout 3min -> IDLE");
            GuardFsm.this.toIdleFromWatch("watch timeout");
        }
    };
    private final Runnable lockPullRetry = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (!GuardFsm.this.started || GuardFsm.this.state != State.WATCH_FAR || GuardFsm.this.lockIssued || GuardFsm.this.lockPullStarted) {
                return;
            }
            GuardFsm.this.beginLockPull("cooldown elapsed");
        }
    };
    private final Runnable lockPullPoll = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (GuardFsm.this.started && GuardFsm.this.state == State.WATCH_FAR && !GuardFsm.this.lockIssued) {
                long jElapsedRealtime = SystemClock.elapsedRealtime() - GuardFsm.this.lockPullAt;
                BridgeClient.Reply replyLastWithin = GuardFsm.this.bridge.lastWithin(BleWatcher.DEPART_DWELL_MS);
                if ((replyLastWithin != null && replyLastWithin.at >= GuardFsm.this.lockPullAt) && replyLastWithin.connected) {
                    GuardFsm.this.h.removeCallbacks(GuardFsm.this.lockPullPoll);
                    Trace.i("FSM: lock pull connected=true (waited=" + jElapsedRealtime + "ms " + replyLastWithin.brief() + ")");
                    GuardFsm.this.beginFarStage2(jElapsedRealtime);
                    return;
                }
                if (jElapsedRealtime < LOCK_PULL_WAIT_MS) {
                    // v12b51（P1）：GATT 断了桥接不会自己连车——没连接时每 2s 补发 8004 让它扫描 + requestConnect
                    boolean linkLooksUp = (GuardFsm.this.bridge.hbConnected() && !GuardFsm.this.bridge.isHeartbeatDead())
                            || GuardFsm.this.ble.isLinkConnected();
                    if (!linkLooksUp && (GuardFsm.this.lockPullLastConnectAt == 0L
                            || SystemClock.elapsedRealtime() - GuardFsm.this.lockPullLastConnectAt >= LOCK_PULL_CONNECT_RETRY_MS)) {
                        GuardFsm.this.lockPullLastConnectAt = SystemClock.elapsedRealtime();
                        GuardFsm.this.bridge.sendConnect();
                        Trace.i("FSM: lock pull send 8004 (waited=" + jElapsedRealtime + "ms, not connected)");
                    }
                    GuardFsm.this.bridge.sendPing();
                    GuardFsm.this.h.removeCallbacks(GuardFsm.this.lockPullPoll);
                    GuardFsm.this.h.postDelayed(GuardFsm.this.lockPullPoll, LOCK_PULL_POLL_MS);
                    return;
                }
                StringBuilder sb = new StringBuilder("FSM: lock pull timeout (");
                sb.append(jElapsedRealtime);
                sb.append("ms, ");
                sb.append(replyLastWithin == null ? "no_reply" : replyLastWithin.brief());
                sb.append(")");
                Trace.e(sb.toString());
                GuardFsm.this.h.removeCallbacks(GuardFsm.this.lockPullPoll);
                GuardFsm.this.fireLockResult(2, "lock pull timeout");
            }
        }
    };
    private final Runnable farLinkPoll = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (GuardFsm.this.started && GuardFsm.this.farStage2 && GuardFsm.this.state == State.WATCH_FAR && !GuardFsm.this.lockIssued) {
                long jElapsedRealtime = SystemClock.elapsedRealtime();
                // v12b53：stage2 的 10s 窗口从 stage2 开始时刻计（原从 lockPullAt 计，lockPull 等连接耗时过长会吃掉 stage2 预算）
                if (jElapsedRealtime - GuardFsm.this.farStage2StartAt < 10000) {
                    GuardFsm.this.bridge.sendRssi();
                    GuardFsm.this.h.removeCallbacks(GuardFsm.this.farLinkEval);
                    GuardFsm.this.h.postDelayed(GuardFsm.this.farLinkEval, 300L);
                    GuardFsm.this.h.removeCallbacks(GuardFsm.this.farLinkPoll);
                    GuardFsm.this.h.postDelayed(GuardFsm.this.farLinkPoll, 500L);
                    return;
                }
                Trace.e("FSM: far stage2 timeout (" + (jElapsedRealtime - GuardFsm.this.farStage2StartAt) + "ms in stage2) -> lock unconfirmed");
                GuardFsm.this.farStage2 = false;
                GuardFsm.this.h.removeCallbacks(GuardFsm.this.farLinkEval);
                GuardFsm.this.fireLockResult(2, "far stage2 timeout");
            }
        }
    };
    private final Runnable farLinkEval = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            BridgeClient.Reply replyLastRssiWithin;
            if (!GuardFsm.this.started || !GuardFsm.this.farStage2 || GuardFsm.this.state != State.WATCH_FAR || GuardFsm.this.lockIssued || (replyLastRssiWithin = GuardFsm.this.bridge.lastRssiWithin(2000L)) == null || replyLastRssiWithin.at == GuardFsm.this.farLastRepAt) {
                return;
            }
            GuardFsm.this.farLastRepAt = replyLastRssiWithin.at;
            // v12b53：非 ok / rssi_timeout 样本不计入 stage2；节流缓存回放（同一源样本时刻）去重
            if (!replyLastRssiWithin.ok || (replyLastRssiWithin.err != null && replyLastRssiWithin.err.startsWith("rssi_timeout"))) {
                Trace.w("FSM: far stage2 rssi not ok err=" + replyLastRssiWithin.err + ", sample dropped");
                return;
            }
            long srcSampleAt = replyLastRssiWithin.rssiAge >= 0L ? replyLastRssiWithin.at - replyLastRssiWithin.rssiAge : replyLastRssiWithin.at;
            if (srcSampleAt == GuardFsm.this.lastFarSampleAt) {
                return;
            }
            GuardFsm.this.lastFarSampleAt = srcSampleAt;
            if (replyLastRssiWithin.rssi != -1000) {
                GuardFsm.this.onFarLinkSample(replyLastRssiWithin.rssi, SystemClock.elapsedRealtime());
                return;
            }
            Trace.w("FSM: far stage2 link rssi unknown (age=" + replyLastRssiWithin.rssiAge + "ms), sample dropped");
        }
    };
    /* 链路轮询：GATT 连接期间每 1000ms 读一次 8006，作为"判远"的主证据。
       起：hbConnected()==true，或 lastLinkOkAt 仍在 10s 内；
       停：连续 3 次无回包，或 lastLinkOkAt 超 10s 未更新（不看 unlockIssued）。 */
    private final Runnable linkPoll = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            if (!GuardFsm.this.started) {
                if (GuardFsm.this.linkPollOn) {
                    GuardFsm.this.linkPollOn = false;
                    Trace.i("FSM: link poll stop (fsm stopped)");
                }
                return;
            }
            long jElapsedRealtime = SystemClock.elapsedRealtime();
            if (jElapsedRealtime < GuardFsm.this.linkPollPausedUntil) {
                GuardFsm.this.h.removeCallbacks(this);
                GuardFsm.this.h.postDelayed(this, LINK_POLL_MS);
                return;
            }
            // v12b50：心跳停了（app 被冻/死）时 hbConnected 会残留 true → 改为还要"心跳未死"，否则冻结期 linkPoll 还会每 ~13s 空转一轮 no reply
            boolean zHb = GuardFsm.this.bridge.hbConnected() && !GuardFsm.this.bridge.isHeartbeatDead();
            boolean zFresh = GuardFsm.this.lastLinkOkAt > 0L && jElapsedRealtime - GuardFsm.this.lastLinkOkAt <= LINK_POLL_STALE_MS;
            // v12b44 修死锁：原式 zStop 含 (lastLinkOkAt 超 10s) 且不看 zHb——一旦曾经超时，之后每轮都进 stop 分支、
            // 再也不发 8006（03:55 真车实测：linkPoll 自 03:38 后一次 8006 都没发 → 连接态无链路样本 → 没上锁）。
            // 现在：心跳说 GATT 还连着（zHb）就继续轮询；只有"心跳没连、且 lastLinkOkAt 也超时"才停。
            boolean zStop = GuardFsm.this.linkPollFail >= LINK_POLL_MAX_FAIL
                    || (!zHb && GuardFsm.this.lastLinkOkAt > 0L && jElapsedRealtime - GuardFsm.this.lastLinkOkAt > LINK_POLL_STALE_MS);
            if (!(zHb || zFresh) || zStop) {
                if (GuardFsm.this.linkPollOn) {
                    GuardFsm.this.linkPollOn = false;
                    Trace.i("FSM: link poll stop (hb=" + zHb + " lastOkAge=" + (GuardFsm.this.lastLinkOkAt == 0L ? -1L : jElapsedRealtime - GuardFsm.this.lastLinkOkAt) + "ms fail=" + GuardFsm.this.linkPollFail + ")");
                }
                if (zStop) {
                    GuardFsm.this.linkPollPausedUntil = jElapsedRealtime + LINK_POLL_PAUSE_MS;
                }
                GuardFsm.this.linkPollFail = 0;
                GuardFsm.this.h.removeCallbacks(this);
                GuardFsm.this.h.postDelayed(this, LINK_POLL_MS);
                return;
            }
            if (GuardFsm.this.linkMode) {
                // v12b48：ARMED 链路采样已由 linkProbe 独占（750/500ms 发 8006）；linkPoll 不再重复发 8006，
                // 避免桥接 1s 节流把一半回包变成陈旧缓存值（04:51 实测大量 "8006 throttled age=300~800ms"）。
                if (GuardFsm.this.linkPollOn) {
                    GuardFsm.this.linkPollOn = false;
                    Trace.i("FSM: link poll pause (linkProbe active)");
                }
                GuardFsm.this.h.removeCallbacks(this);
                GuardFsm.this.h.postDelayed(this, LINK_POLL_MS);
                return;
            }
            if (!GuardFsm.this.linkPollOn) {
                GuardFsm.this.linkPollOn = true;
                Trace.i("FSM: link poll start (hb=" + zHb + " state=" + GuardFsm.this.state + ")");
            }
            GuardFsm.this.linkPollEvalTries = 0;
            GuardFsm.this.bridge.sendRssi();
            GuardFsm.this.h.removeCallbacks(GuardFsm.this.linkPollEval);
            GuardFsm.this.h.postDelayed(GuardFsm.this.linkPollEval, LINK_POLL_EVAL_MS);
            GuardFsm.this.h.removeCallbacks(this);
            GuardFsm.this.h.postDelayed(this, LINK_POLL_MS);
        }
    };
    private final Runnable linkPollEval = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            BridgeClient.Reply replyLastRssiWithin = GuardFsm.this.bridge.lastRssiWithin(2000L);
            if (replyLastRssiWithin == null || replyLastRssiWithin.at == GuardFsm.this.linkPollLastRepAt) {
                if (GuardFsm.this.linkPollEvalTries < LINK_POLL_EVAL_RETRIES) {
                    GuardFsm.this.linkPollEvalTries++;
                    GuardFsm.this.h.postDelayed(this, LINK_POLL_EVAL_MS);
                    return;
                }
                GuardFsm.this.linkPollFail++;
                Trace.w("FSM: link poll no reply (" + GuardFsm.this.linkPollFail + "/" + LINK_POLL_MAX_FAIL + ")");
                return;
            }
            GuardFsm.this.linkPollLastRepAt = replyLastRssiWithin.at;
            GuardFsm.this.linkPollEvalTries = 0;
            // v12b53：rssi_timeout（ok=false 但带缓存旧值，GuardBridge L983）不当有效样本
            if (replyLastRssiWithin.err != null && replyLastRssiWithin.err.startsWith("rssi_timeout")) {
                GuardFsm.this.linkPollFail++;
                Trace.w("FSM: link poll rssi timeout err=" + replyLastRssiWithin.err + " (" + GuardFsm.this.linkPollFail + "/" + LINK_POLL_MAX_FAIL + ")");
                return;
            }
            // v12b53：桥接 1s 节流会回放缓存值；按样本产生时刻(reply.at - rssiAge)去重，避免同一读数重复累加弱连击/中值
            long srcSampleAt = replyLastRssiWithin.rssiAge >= 0L ? replyLastRssiWithin.at - replyLastRssiWithin.rssiAge : replyLastRssiWithin.at;
            if (srcSampleAt == GuardFsm.this.lastLinkPollSampleAt) {
                return;
            }
            GuardFsm.this.lastLinkPollSampleAt = srcSampleAt;
            if (replyLastRssiWithin.rssi == BridgeClient.RSSI_UNKNOWN) {
                GuardFsm.this.linkPollFail++;
                Trace.w("FSM: link poll rssi unknown age=" + replyLastRssiWithin.rssiAge + "ms (" + GuardFsm.this.linkPollFail + "/" + LINK_POLL_MAX_FAIL + ")");
                return;
            }
            GuardFsm.this.linkPollFail = 0;
            GuardFsm.this.lastLinkRssi = replyLastRssiWithin.rssi;
            GuardFsm.this.lastLinkOkAt = SystemClock.elapsedRealtime();
            GuardFsm.this.onPollLinkSample(replyLastRssiWithin.rssi);
            // v12b44：WATCH_FAR 连接态判远用——连续 <= LOCK_FIRE 的 8006 样本计数（> LOCK_FIRE 即清零）
            if (replyLastRssiWithin.rssi <= Thresholds.LOCK_FIRE) {
                GuardFsm.this.watchLinkWeakStreak++;
            } else {
                GuardFsm.this.watchLinkWeakStreak = 0;
            }
            long jElapsedRealtime = SystemClock.elapsedRealtime();
            if (jElapsedRealtime - GuardFsm.this.linkPollLogAt >= 5000) {
                GuardFsm.this.linkPollLogAt = jElapsedRealtime;
                Trace.i("FSM: link poll rssi=" + replyLastRssiWithin.rssi + " med=" + GuardFsm.this.linkPollMedText());
            }
        }
    };

    public interface Listener {
        void onLockResult(int i);

        void onState(State state, String str);
    }

    public enum Outcome {
        SENT,
        FAIL_LAUNCH,
        FAIL_NOT_READY,
        FAIL_SEND
    }

    public enum State {
        IDLE,
        ARMED,
        NEAR,
        LAUNCHED,
        HOLD,
        COOLDOWN,
        WATCH_FAR
    }

    
    
    public void unlockUnconfirmed(String str) {
        this.h.removeCallbacks(this.unlockAckCheck);
        this.h.removeCallbacks(this.unlockAckWatchdog);
        this.h.removeCallbacks(this.holdLinkPoll);
        this.h.removeCallbacks(this.holdLinkEval);
        this.h.removeCallbacks(this.holdMaxEnd);
        this.h.removeCallbacks(this.watchFarPoll);
        this.h.removeCallbacks(this.watchFarEnd);
        this.h.removeCallbacks(this.lockPullRetry);
        this.h.removeCallbacks(this.lockPullPoll);
        Trace.w("FSM: unlock unconfirmed (" + str + ") -> notify + release app, no HOLD");
        Listener listener = this.listener;
        if (listener != null) {
            try {
                listener.onLockResult(3);
            } catch (Throwable th) {
                Trace.e("FSM: listener.onLockResult threw " + th);
            }
        }
        this.unlockIssued = false;
        this.issueRetried = false;
        // v12b53：解锁未确认退出后重新允许下一次解锁（配合后续 onMotion 恢复 ARMED）
        this.unlockArmed = true;
        this.lockIssued = false;
        resetLockVerify();
        clearIssuedState();
        // v12b50：先 ble.stop() 再 setLinkConnected(false)——否则会先触发 resumeScanFromLink 起扫、紧接着又被 stop（日志抖动）
        this.ble.stop();
        this.ble.setLinkConnected(false);
        releaseApp("unlock unconfirmed");
        releaseWake();
        setState(State.IDLE, "unlock unconfirmed");
    }

    @Override // com.byd.guard.BleWatcher.Callback
    public void onLeaving(int i) {
        if (this.started && this.unlockIssued && !this.lockIssued) {
            if (this.state == State.WATCH_FAR || this.appReleased) {
                cancelFarRelease("leaving");
                Trace.i("FSM: leaving rssi=" + i + " (app released) -> pull app for lock");
                StringBuilder sb = new StringBuilder("ble leaving rssi=");
                sb.append(i);
                beginLockPull(sb.toString());
                return;
            }
            cancelFarRelease("leaving");
            long jElapsedRealtime = SystemClock.elapsedRealtime() - this.unlockSentAt;
            if (jElapsedRealtime < 10000) {
                long j = 10000 - jElapsedRealtime;
                Trace.i("FSM: leaving too early (" + (jElapsedRealtime / 1000) + "s < 10s), re-check in " + j + "ms");
                this.h.removeCallbacks(this.lockPingCheck);
                this.h.postDelayed(this.lockPingCheck, j);
                return;
            }
            Trace.i("FSM: leaving rssi=" + i + " -> ping then lock");
            this.bridge.sendPing();
            this.h.removeCallbacks(this.lockPingCheck);
            this.h.postDelayed(this.lockPingCheck, LOCK_PING_WAIT_MS);
        }
    }

    
    public void issueLockNow() {
        String str;
        this.lockIssued = true;
        this.lockSentAt = SystemClock.elapsedRealtime();
        this.lockCmdAt = this.lockSentAt;
        BridgeClient.Reply replyLastPingWithin = this.bridge.lastPingWithin(5000L);
        this.lockBaseAge = (replyLastPingWithin == null || replyLastPingWithin.lockAge < 0) ? -1L : replyLastPingWithin.lockAge;
        this.lockVerifyDone = false;
        this.lockResultFired = false;
        this.lockHttpAt = 0L;
        StringBuilder sb = new StringBuilder("FSM: lock cmd at t=");
        sb.append(this.lockCmdAt);
        sb.append(", lockAge base=");
        if (this.lockBaseAge < 0) {
            str = "none";
        } else {
            str = this.lockBaseAge + "ms";
        }
        sb.append(str);
        Trace.i(sb.toString());
        this.bridge.sendLock();
        this.h.removeCallbacks(this.lockAckCheck);
        this.h.postDelayed(this.lockAckCheck, 5000L);
        this.h.removeCallbacks(this.lockVerify);
        this.h.removeCallbacks(this.lockVerifyTimeout);
        this.h.removeCallbacks(this.lockHttpPoll);
        this.h.removeCallbacks(this.lockHttpTimeout);
        this.h.postDelayed(this.lockVerify, 500L);
        this.h.postDelayed(this.lockVerifyTimeout, 8000L);
    }

    
    public void fireLockResult(int i, String str) {
        if (this.lockResultFired) {
            return;
        }
        this.lockResultFired = true;
        this.lockVerifyDone = true;
        this.h.removeCallbacks(this.lockVerify);
        this.h.removeCallbacks(this.lockVerifyTimeout);
        this.h.removeCallbacks(this.lockHttpPoll);
        this.h.removeCallbacks(this.lockHttpTimeout);
        Trace.i("FSM: lock verify done kind=" + i + " (" + str + ")");
        releaseApp("lock_verify_done");
        Listener listener = this.listener;
        if (listener != null) {
            try {
                listener.onLockResult(i);
            } catch (Throwable th) {
                Trace.e("FSM: listener.onLockResult threw " + th);
            }
        }
        if (this.state == State.WATCH_FAR) {
            toIdleFromWatch("lock flow done kind=" + i);
        }
    }

    
    public void resetLockVerify() {
        this.h.removeCallbacks(this.lockVerify);
        this.h.removeCallbacks(this.lockVerifyTimeout);
        this.h.removeCallbacks(this.lockHttpPoll);
        this.h.removeCallbacks(this.lockHttpTimeout);
        this.h.removeCallbacks(this.lockPullPoll);
        this.h.removeCallbacks(this.lockPullRetry);
        this.h.removeCallbacks(this.farLinkPoll);
        this.h.removeCallbacks(this.farLinkEval);
        this.farStage2 = false;
        this.farWinLen = 0;
        this.farStreak = 0;
        this.farLastRepAt = 0L;
        this.lockPullStarted = false;
        this.lockPullAt = 0L;
        this.lockAckRetries = 0;
        this.lockVerifyDone = false;
        this.lockResultFired = false;
        this.lockBaseAge = -1L;
        this.lockHttpAt = 0L;
    }

    
    public void onLinkSample(int i, long j) {
        int i2 = this.linkWinLen;
        int[] iArr = this.linkWin;
        if (i2 < iArr.length) {
            this.linkWinLen = i2 + 1;
            iArr[i2] = i;
        } else {
            iArr[0] = iArr[1];
            iArr[1] = iArr[2];
            iArr[2] = iArr[3];
            iArr[3] = iArr[4];
            iArr[4] = i;
        }
        // v12b52：过渡带滞回——跌破阈值不到 NEAR_HYST_DB 的抖动不清零连击（官方 TRANSITION_AREA 不改缓存）
        if (i >= Thresholds.UNLOCK_FIRE) {
            int i3 = this.linkStreak;
            if (i3 == 0) {
                this.linkRunStartAt = j;
            }
            this.linkStreak = i3 + 1;
        } else if (i < Thresholds.UNLOCK_FIRE - NEAR_HYST_DB) {
            this.linkStreak = 0;
            this.linkRunStartAt = 0L;
        }
        // v12b47（借鉴 MOD strongNear）：强信号连击（>= 锚点+3dB）单独计数，用于 1 秒快速确认档
        int iStrongThr = Thresholds.UNLOCK_FIRE + BleWatcher.STRONG_MARGIN;
        if (i >= iStrongThr) {
            if (this.strongStreak == 0) {
                this.strongRunStartAt = j;
            }
            this.strongStreak++;
        } else if (i < iStrongThr - STRONG_HYST_DB) {
            this.strongStreak = 0;
            this.strongRunStartAt = 0L;
        }
        int iLinkMedian = linkMedian();
        boolean zNormal = false;
        if (this.linkWinLen >= 3 && this.linkStreak >= 3) {
            long j2 = this.linkRunStartAt;
            // 普通档：>= 锚点，连续 3 样本、驻留 1.5s（MOD NEAR_DWELL_MS）
            if (j2 != 0 && j - j2 >= BleWatcher.NEAR_DWELL_MS && i >= Thresholds.UNLOCK_FIRE && iLinkMedian >= Thresholds.UNLOCK_FIRE) {
                zNormal = true;
            }
        }
        boolean zStrong = false;
        if (this.linkWinLen >= 3 && this.strongStreak >= 3) {
            long j3 = this.strongRunStartAt;
            // 快速档：>= 锚点+3，连续 3 样本、驻留 1.0s（MOD FAST_NEAR_DWELL_MS / strongNearConfirmed）
            if (j3 != 0 && j - j3 >= BleWatcher.STRONG_DWELL_MS && i >= iStrongThr && iLinkMedian >= iStrongThr) {
                zStrong = true;
            }
        }
        if (zNormal || zStrong) {
            Trace.i("FSM: link near rssi=" + i + " med=" + iLinkMedian + " n=" + this.linkStreak + " strong=" + this.strongStreak
                    + " span=" + (j - this.linkRunStartAt) + "ms" + (zStrong ? " fast(strong)" : ""));
            this.linkNearAt = j;
            onNear(i);
        }
    }

    private int linkMedian() {
        int i = this.linkWinLen;
        if (i <= 0) {
            return Integer.MIN_VALUE;
        }
        int[] iArr = new int[i];
        System.arraycopy(this.linkWin, 0, iArr, 0, i);
        Arrays.sort(iArr);
        return iArr[this.linkWinLen / 2];
    }

    
    public void onPollLinkSample(int i) {
        int i2 = this.linkPollWinLen;
        int[] iArr = this.linkPollWin;
        if (i2 < iArr.length) {
            this.linkPollWinLen = i2 + 1;
            iArr[i2] = i;
            return;
        }
        iArr[0] = iArr[1];
        iArr[1] = iArr[2];
        iArr[2] = iArr[3];
        iArr[3] = iArr[4];
        iArr[4] = i;
    }

    private int linkPollMedian() {
        int i = this.linkPollWinLen;
        if (i <= 0) {
            return Integer.MIN_VALUE;
        }
        int[] iArr = new int[i];
        System.arraycopy(this.linkPollWin, 0, iArr, 0, i);
        Arrays.sort(iArr);
        return iArr[this.linkPollWinLen / 2];
    }

    private String linkPollMedText() {
        int i = linkPollMedian();
        return i == Integer.MIN_VALUE ? "-" : String.valueOf(i);
    }

    
    public void resetLinkState(String str) {
        if (this.linkMode || this.linkWinLen != 0) {
            Trace.i("FSM: link mode off (" + str + ") n=" + this.linkStreak);
            this.linkMode = false;
            this.linkWinLen = 0;
            this.linkStreak = 0;
            this.linkRunStartAt = 0L;
            this.strongStreak = 0;
            this.strongRunStartAt = 0L;
            this.linkLastRepAt = 0L;
            this.linkTick = 0;
        }
    }

    private void cancelFarRelease(String str) {
        if (!this.farReleasePending) {
            this.h.removeCallbacks(this.farReleaseCheck);
            return;
        }
        this.farReleasePending = false;
        this.h.removeCallbacks(this.farReleaseCheck);
        Trace.i("FSM: far release timer cancelled (" + str + ")");
    }

    
    public void enterWatchFar(String str) {
        if (this.started) {
            if (this.lockIssued) {
                Trace.i("FSM: watch far skipped (lock already issued)");
                return;
            }
            this.watchDepartSince = 0L;
            this.watchLinkWeakStreak = 0;
            this.lastLinkPollSampleAt = -1L;
            this.linkPollWinLen = 0;
            this.lockPullStarted = false;
            this.lockPullAt = 0L;
            // v12b51（P0/P1）：进入 WATCH_FAR 时记录"当前是否连着"；只有"连过之后断开"才算断链自愈的触发条件
            this.watchLinked = (this.bridge.hbConnected() && !this.bridge.isHeartbeatDead()) || this.ble.isLinkConnected();
            this.relinkAttempts = 0;
            this.relinkNextAt = 0L;
            this.relinkPending = false;
            this.relinkGaveUpLogAt = 0L;
            this.lockPullLastConnectAt = 0L;
            Trace.i("FSM: watch far init watchLinked=" + this.watchLinked);
            setState(State.WATCH_FAR, str);
            acquireWake();
            this.ble.start();
            this.h.removeCallbacks(this.watchFarPoll);
            this.h.postDelayed(this.watchFarPoll, 500L);
            // GATT 还连着就继续读链路 RSSI（不因 unlockIssued 停）
            this.h.removeCallbacks(this.linkPoll);
            this.h.postDelayed(this.linkPoll, 0L);
            this.h.removeCallbacks(this.watchFarEnd);
            this.h.postDelayed(this.watchFarEnd, HOLD_MAX_MS);
            Trace.i("FSM: watch far (broadcast, depart<=" + Thresholds.LOCK_PREP + "dBm/3s) after release, why=" + str);
        }
    }

    
    public void beginLockPull(String str) {
        if (!this.started || this.lockIssued || this.lockPullStarted) {
            return;
        }
        if (this.farSuppressed()) {
            Trace.i("FSM: lock pull suppressed (within 30s after abort), why=" + str);
            return;
        }
        if (this.state != State.WATCH_FAR) {
            Trace.i("FSM: lock pull skipped (state=" + this.state + ")");
            return;
        }
        if (!this.unlockArmed) {
            this.unlockArmed = true;
            Trace.i("FSM: unlock armed=true (far confirmed)");
        }
        this.quietSince = 0L;
        long jElapsedRealtime = SystemClock.elapsedRealtime();
        Trace.i("FSM: far stage1 broadcast (" + str + ") rssi_depart=-78 -> 预备拉起（二级链路未判，先别发 9002）");
        long j = this.lastIssueAt <= 0 ? Long.MAX_VALUE : jElapsedRealtime - this.lastIssueAt;
        if (j < 10000) {
            long j2 = 10000 - j;
            Trace.i("FSM: lock pull deferred " + j2 + "ms (unlock " + (j / 1000) + "s ago < 10s)");
            this.h.removeCallbacks(this.lockPullRetry);
            this.h.postDelayed(this.lockPullRetry, j2);
            return;
        }
        this.lockPullStarted = true;
        this.lockPullAt = jElapsedRealtime;
        this.lockPullLastConnectAt = 0L;
        this.watchDepartSince = 0L;
        this.h.removeCallbacks(this.watchFarPoll);
        this.h.removeCallbacks(this.lockPullRetry);
        Thread thread = new Thread(new Runnable() {@Override // java.lang.Runnable
            public void run() {
                Launcher.Result resultLaunchBgPreferred;
                try {
                    resultLaunchBgPreferred = Launcher.launchBgPreferred(GuardFsm.this.ctx, GuardFsm.this.comp);
                } catch (Throwable th) {
                    Trace.w("FSM: lock pull launch threw " + th);
                    resultLaunchBgPreferred = null;
                }
                final boolean z = resultLaunchBgPreferred != null && resultLaunchBgPreferred.ok;
                final String str2 = resultLaunchBgPreferred == null ? "none" : resultLaunchBgPreferred.via;
                Trace.i("FSM: lock pull launch ok=" + z + " via=" + str2 + " ms=" + (resultLaunchBgPreferred == null ? 0L : resultLaunchBgPreferred.ms));
                GuardFsm.this.h.post(new Runnable() {@Override // java.lang.Runnable
                    public void run() {
                        if (GuardFsm.this.started && GuardFsm.this.state == State.WATCH_FAR && !GuardFsm.this.lockIssued) {
                            if (z) {
                                GuardFsm.this.h.removeCallbacks(GuardFsm.this.lockPullPoll);
                                GuardFsm.this.h.postDelayed(GuardFsm.this.lockPullPoll, 500L);
                                return;
                            }
                            Trace.e("FSM: lock pull connected=false (launch failed via=" + str2 + ")");
                            GuardFsm.this.fireLockResult(2, "lock pull launch failed");
                        }
                    }
                });
            }
        }, "guard-lock-pull");
        thread.setDaemon(true);
        thread.start();
        Trace.i("FSM: lock pull started (why=" + str + "), wait connected up to " + (LOCK_PULL_WAIT_MS / 1000) + "s");
    }

    
    public void beginFarStage2(long j) {
        this.farStage2 = true;
        this.farStage2StartAt = SystemClock.elapsedRealtime();
        this.lastFarSampleAt = -1L;
        this.farWinLen = 0;
        this.farStreak = 0;
        this.farLastRepAt = 0L;
        this.ble.setLinkConnected(true);
        Trace.i("FSM: far stage2 link start (pull waited=" + j + "ms, need rssi&med <= " + Thresholds.LOCK_FIRE + "dBm x3, timeout 10s)");
        this.h.removeCallbacks(this.farLinkPoll);
        this.h.removeCallbacks(this.farLinkEval);
        this.h.postDelayed(this.farLinkPoll, 500L);
    }

    
    public void onFarLinkSample(int i, long j) {
        int i2 = this.farWinLen;
        int[] iArr = this.farWin;
        if (i2 < iArr.length) {
            this.farWinLen = i2 + 1;
            iArr[i2] = i;
        } else {
            iArr[0] = iArr[1];
            iArr[1] = iArr[2];
            iArr[2] = iArr[3];
            iArr[3] = iArr[4];
            iArr[4] = i;
        }
        if (i <= Thresholds.LOCK_FIRE) {
            this.farStreak++;
        } else {
            this.farStreak = 0;
        }
        int iFarMedian = farMedian();
        Trace.i("FSM: far stage2 link rssi=" + i + " med=" + iFarMedian + " n=" + this.farStreak + " thr=" + Thresholds.LOCK_FIRE + " (t=" + j + ")");
        if (i > Thresholds.LOCK_PREP) {
            abortLockPull(i, iFarMedian);
            return;
        }
        if (this.farWinLen < 3 || this.farStreak < 3 || i > Thresholds.LOCK_FIRE || iFarMedian > Thresholds.LOCK_FIRE) {
            return;
        }
        this.farStage2 = false;
        this.h.removeCallbacks(this.farLinkPoll);
        this.h.removeCallbacks(this.farLinkEval);
        Trace.i("FSM: far stage2 confirmed rssi=" + i + " med=" + iFarMedian + " n=" + this.farStreak + " -> lock");
        issueLockNow();
    }

    private int farMedian() {
        int i = this.farWinLen;
        if (i <= 0) {
            return Integer.MIN_VALUE;
        }
        int[] iArr = new int[i];
        System.arraycopy(this.farWin, 0, iArr, 0, i);
        Arrays.sort(iArr);
        return iArr[this.farWinLen / 2];
    }

    private void abortLockPull(int i, int i2) {
        this.farStage2 = false;
        this.farWinLen = 0;
        this.farStreak = 0;
        this.farLastRepAt = 0L;
        this.h.removeCallbacks(this.farLinkPoll);
        this.h.removeCallbacks(this.farLinkEval);
        this.h.removeCallbacks(this.lockPullPoll);
        this.h.removeCallbacks(this.lockPullRetry);
        this.lockPullStarted = false;
        this.lockPullAt = 0L;
        if (this.lockIssued) {
            return;
        }
        Trace.i("FSM: lock aborted (rssi=" + i + " med=" + i2 + " > " + Thresholds.LOCK_PREP + "dBm) stay connected");
        this.lastAbortAt = SystemClock.elapsedRealtime();
        enterWatchFar("lock aborted");
    }

    
    public boolean farSuppressed() {
        return this.lastAbortAt != 0 && SystemClock.elapsedRealtime() - this.lastAbortAt < Thresholds.ABORT_SUPPRESS_MS;
    }

    
    public void toIdleFromWatch(String str) {
        this.h.removeCallbacks(this.watchFarPoll);
        this.h.removeCallbacks(this.watchFarEnd);
        this.h.removeCallbacks(this.lockPullRetry);
        this.h.removeCallbacks(this.lockPullPoll);
        this.h.removeCallbacks(this.farLinkPoll);
        this.h.removeCallbacks(this.farLinkEval);
        this.farStage2 = false;
        this.farWinLen = 0;
        this.farStreak = 0;
        this.h.removeCallbacks(this.holdLinkPoll);
        this.h.removeCallbacks(this.holdLinkEval);
        this.h.removeCallbacks(this.holdMaxEnd);
        this.h.removeCallbacks(this.unlockAckCheck);
        this.h.removeCallbacks(this.unlockAckWatchdog);
        this.lockPullStarted = false;
        this.lockPullAt = 0L;
        this.watchDepartSince = 0L;
        this.unlockIssued = false;
        this.issueRetried = false;
        // v12b53：退出 WATCH_FAR 收尾统一恢复解锁武装（原只 WATCH_FAR 超时路径会带着 unlockArmed=false 退到 IDLE 导致后续近忽略）
        this.unlockArmed = true;
        this.lockIssued = false;
        resetLockVerify();
        clearIssuedState();
        this.holdLinkMiss = 0;
        this.ble.stop();
        this.ble.setLinkConnected(false);
        releaseWake();
        if (!this.appReleased) {
            releaseApp("watch_exit");
        }
        setState(State.IDLE, str);
    }

    
    public void releaseApp(String str) {
        long jLastSeenAge = this.bridge.lastSeenAge();
        if (jLastSeenAge <= 6000) {
            if (this.bridge.hbConnected()) {
                Trace.i("FSM: release skipped (app in use) age=" + jLastSeenAge + " why=" + str);
                return;
            }
            cancelFarRelease("release app");
            this.h.removeCallbacks(this.holdLinkPoll);
            this.h.removeCallbacks(this.holdLinkEval);
            this.h.removeCallbacks(this.lockVerify);
            this.h.removeCallbacks(this.lockVerifyTimeout);
            this.h.removeCallbacks(this.lockHttpPoll);
            this.h.removeCallbacks(this.lockHttpTimeout);
            this.h.removeCallbacks(this.unlockAckCheck);
            this.h.removeCallbacks(this.preConnectRetry);
            this.h.removeCallbacks(this.lockPingCheck);
            this.h.removeCallbacks(this.unlockAckWatchdog);
            this.h.removeCallbacks(this.lockPullPoll);
            this.h.removeCallbacks(this.lockPullRetry);
            this.h.removeCallbacks(this.watchFarPoll);
            this.h.removeCallbacks(this.watchFarEnd);
            this.h.removeCallbacks(this.farLinkPoll);
            this.h.removeCallbacks(this.farLinkEval);
            this.farStage2 = false;
            this.farWinLen = 0;
            this.farStreak = 0;
            this.farLastRepAt = 0L;
            this.lockPullStarted = false;
            this.lastPreheatAt = 0L;
            this.appReleased = true;
            this.ble.setLinkConnected(false);
            resetLinkState("app released");
            if (this.keepAppAliveNow()) {
                // v12b44：常驻模式——不 stopService，BridgeFgService 与进程留在内存（系统会冻结它，不耗 CPU），
                // 下次 preheat/doLaunch 的 root am start 只需解冻（~0.2s），免去 4~9s 冷启
                Trace.i("FSM: release app (why=" + str + ") keep-alive, stopService skipped");
                return;
            }
            try {
                Intent intent = new Intent();
                intent.setComponent(new ComponentName(Launcher.PKG, Launcher.FG_SERVICE));
                Trace.i("FSM: release app (why=" + str + ") stopService=" + this.ctx.stopService(intent) + " pollStopped=true");
                return;
            } catch (Throwable th) {
                Trace.w("FSM: release app (why=" + str + ") threw " + th + " pollStopped=true");
                return;
            }
        }
        Trace.i("FSM: release skipped (app presumed dead) age=" + jLastSeenAge + " why=" + str);
        this.appReleased = true;
    }

    /** v12b45：每次释放时实时读取 keep_app_alive（设置页改了立即生效，无需重启守候端） */
    private boolean keepAppAliveNow() {
        try {
            return this.ctx.getSharedPreferences("guard_prefs", 0).getBoolean(KEY_KEEP_APP_ALIVE, true);
        } catch (Throwable th) {
            return this.keepAppAlive;
        }
    }

    public GuardFsm(Context context, Listener listener) {
        Context applicationContext = context.getApplicationContext();
        this.ctx = applicationContext;
        this.listener = listener;
        this.armGate = new ArmGate(applicationContext, this);
        this.ble = new BleWatcher(applicationContext, this);
        this.bridge = new BridgeClient(applicationContext);
        boolean zKeep = true;
        try {
            zKeep = applicationContext.getSharedPreferences("guard_prefs", 0).getBoolean(KEY_KEEP_APP_ALIVE, true);
        } catch (Throwable th) {
            Trace.w("FSM: read keep_app_alive failed, assume on: " + th);
        }
        this.keepAppAlive = zKeep;
        Trace.i("FSM: keep_app_alive=" + this.keepAppAlive);
    }

    public Outcome lastOutcome() {
        return this.lastOutcome;
    }

    public State state() {
        return this.state;
    }

    public boolean isStarted() {
        return this.started;
    }

    public String bleMode() {
        return this.ble.mode();
    }

    public String component() {
        return this.comp;
    }

    public void start() {
        if (this.started) {
            Trace.w("FSM: start ignored, already started");
            return;
        }
        this.started = true;
        this.launchCount = 0;
        this.lockIssued = false;
        resetLockVerify();
        this.issueRetried = false;
        this.unlockAckRetried = false;
        restoreIssued();
        this.unlockArmed = !this.unlockIssued;
        this.quietSince = 0L;
        Trace.i("FSM: unlock armed=" + this.unlockArmed + " (start)");
        this.armGate.start();
        this.linkPollFail = 0;
        this.linkPollPausedUntil = 0L;
        if (this.unlockIssued) {
            // v12b53：进程在已解锁未上锁会话中被杀重启——恢复 WATCH_FAR 继续判远上锁（原退回 ARMED 且 unlockArmed=false 会失去该会话上锁）
            Trace.i("FSM: restored active unlock session -> enter WATCH_FAR instead of ARMED");
            enterWatchFar("restore issued");
            Trace.i("FSM: started, comp=" + this.comp);
            return;
        }
        setState(State.ARMED, "service start");
        this.h.removeCallbacks(this.linkProbe);
        this.h.postDelayed(this.linkProbe, 2000L);
        this.h.removeCallbacks(this.linkPoll);
        this.h.postDelayed(this.linkPoll, 500L);
        Trace.i("FSM: started, comp=" + this.comp);
    }

    public void stop() {
        this.started = false;
        this.unlockArmed = true;
        this.quietSince = 0L;
        this.watchLinked = false;
        this.relinkAttempts = 0;
        this.relinkNextAt = 0L;
        this.relinkPending = false;
        this.h.removeCallbacks(this.linkProbe);
        this.h.removeCallbacks(this.linkRssiEval);
        this.h.removeCallbacks(this.linkPoll);
        this.h.removeCallbacks(this.linkPollEval);
        this.linkPollOn = false;
        this.linkPollFail = 0;
        resetLinkState("service stop");
        this.h.removeCallbacks(this.holdLinkPoll);
        this.h.removeCallbacks(this.holdLinkEval);
        this.h.removeCallbacks(this.preConnectRetry);
        this.h.removeCallbacksAndMessages(null);
        this.ble.stop();
        this.armGate.stop();
        this.bridge.unregister();
        releaseWake();
        setState(State.IDLE, "service stop");
        Trace.i("FSM: stopped");
    }

    /**
     * v12b51（P0）：WATCH_FAR 断链自愈。链路lost（心跳死/连接断）且本轮 WATCH_FAR 曾连过 → root 拉起 App + 8004 重连，
     * 2s 一次最多 8 次。恢复后 linkPoll 自动续 8006 采样，继续 far by link 主路径。
     */
    private void maybeRelink(long jNow, boolean linkNow) {
        if (linkNow) {
            if (this.relinkAttempts > 0) {
                Trace.i("FSM: relink ok (link back after " + this.relinkAttempts + " attempts)");
            }
            this.watchLinked = true;
            this.relinkAttempts = 0;
            this.relinkNextAt = 0L;
            this.relinkPending = false;
            this.relinkGaveUpLogAt = 0L;
            return;
        }
        if (!this.watchLinked || this.relinkPending) {
            return;
        }
        if (this.relinkAttempts >= RELINK_MAX_ATTEMPTS) {
            if (this.relinkGaveUpLogAt == 0L) {
                this.relinkGaveUpLogAt = jNow;
                Trace.i("FSM: relink give up (" + RELINK_MAX_ATTEMPTS + " attempts, link still down), cooldown "
                        + (RELINK_GIVEUP_COOLDOWN_MS / 1000) + "s");
                return;
            }
            if (jNow - this.relinkGaveUpLogAt < RELINK_GIVEUP_COOLDOWN_MS) {
                return;
            }
            // v12b52：一批用完后不永久放弃，冷却 20s 再开一批（官方 30s/1m/2m/4m 退避直到 WATCH_FAR 结束）
            Trace.i("FSM: relink batch retry (after " + (RELINK_GIVEUP_COOLDOWN_MS / 1000) + "s cooldown)");
            this.relinkAttempts = 0;
            this.relinkGaveUpLogAt = 0L;
        }
        if (jNow < this.relinkNextAt) {
            return;
        }
        this.relinkAttempts++;
        this.relinkNextAt = jNow + RELINK_RETRY_MS;
        this.relinkPending = true;
        Trace.i("FSM: relink #" + this.relinkAttempts + " (link lost in WATCH_FAR) -> root am + 8004");
        Thread thread = new Thread(new Runnable() {@Override // java.lang.Runnable
            public void run() {
                Launcher.Result resultLaunchBgPreferred;
                try {
                    resultLaunchBgPreferred = Launcher.launchBgPreferred(GuardFsm.this.ctx, GuardFsm.this.comp);
                } catch (Throwable th) {
                    Trace.w("FSM: relink launch threw " + th);
                    resultLaunchBgPreferred = null;
                }
                final boolean zOk = resultLaunchBgPreferred != null && resultLaunchBgPreferred.ok;
                Trace.i("FSM: relink launch ok=" + zOk + " via=" + (resultLaunchBgPreferred == null ? "none" : resultLaunchBgPreferred.via)
                        + " ms=" + (resultLaunchBgPreferred == null ? 0L : resultLaunchBgPreferred.ms));
                GuardFsm.this.h.post(new Runnable() {@Override // java.lang.Runnable
                    public void run() {
                        GuardFsm.this.relinkPending = false;
                        if (GuardFsm.this.started && GuardFsm.this.state == State.WATCH_FAR
                                && !GuardFsm.this.lockIssued && !GuardFsm.this.lockPullStarted) {
                            GuardFsm.this.bridge.sendConnect();
                            Trace.i("FSM: relink 8004 sent");
                        }
                    }
                });
            }
        }, "guard-relink");
        thread.setDaemon(true);
        thread.start();
    }

    public void ensureScan(String str) {
        if (!this.started) {
            Trace.w("FSM: ensure scan ignored (not started) why=" + str);
            return;
        }
        acquireWake();
        this.ble.start();
        Trace.i("FSM: ensure scan (" + str + ") running=" + this.ble.isRunning() + " mode=" + this.ble.mode() + " state=" + this.state);
    }

    public void registerBridge() {
        this.bridge.register();
    }

    public void diagRelease() {
        Trace.i("FSM: diag release start");
        releaseApp("diag_release");
    }

    public void manualLaunch() {
        Trace.i("FSM: manual launch requested");
        this.unlockArmed = true;
        this.quietSince = 0L;
        this.unlockIssued = false;
        this.lockIssued = false;
        resetLockVerify();
        this.issueRetried = false;
        if (this.state == State.IDLE && this.started) {
            setState(State.ARMED, "manual");
        }
        doLaunch("manual");
    }

    @Override // com.byd.guard.ArmGate.Callback
    public void onMotion() {
        if (this.started) {
            long jElapsedRealtime = SystemClock.elapsedRealtime();
            long j = this.lastMotionAt;
            long j2 = j == 0 ? -1L : jElapsedRealtime - j;
            this.lastMotionAt = jElapsedRealtime;
            if (this.state == State.IDLE || this.state == State.ARMED || this.state == State.COOLDOWN) {
                if (j2 < 0 || j2 >= 600000) {
                    preheatByAnchor(j2);
                }
                Trace.i("FSM: motion -> start BLE scan");
                acquireWake();
                this.ble.start();
                if (this.state != State.ARMED) {
                    setState(State.ARMED, "motion");
                }
            }
        }
    }

    @Override // com.byd.guard.ArmGate.Callback
    public void onStill(long j) {
        if (this.started) {
            StringBuilder sb = new StringBuilder("FSM: still ");
            long j2 = j / 1000;
            sb.append(j2);
            sb.append("s -> disarm & stop scan");
            Trace.i(sb.toString());
            if (this.state == State.HOLD || this.state == State.NEAR || this.state == State.LAUNCHED || this.state == State.WATCH_FAR) {
                Trace.w("FSM: session active, disarm deferred");
                return;
            }
            this.ble.stop();
            releaseWake();
            setState(State.IDLE, "still " + j2 + "s");
        }
    }

    @Override // com.byd.guard.BleWatcher.Callback
    public void onSessionStart(int i) {
        if (this.started) {
            this.launchCount = 0;
            cancelFarRelease("session start");
            Trace.i("FSM: session start rssi=" + i + " -> record only, no launch");
        }
    }

    @Override // com.byd.guard.BleWatcher.Callback
    public void onSessionEnd() {
        Trace.i("FSM: session end (state=" + this.state + ", unlockIssued=" + this.unlockIssued + ")");
    }

    @Override // com.byd.guard.BleWatcher.Callback
    public void onNear(int i) {
        if (this.started) {
            if (this.state == State.WATCH_FAR) {
                if (!this.lockIssued && this.lockPullStarted) {
                    this.lockPullStarted = false;
                    this.lockPullAt = 0L;
                    this.h.removeCallbacks(this.lockPullPoll);
                    this.h.removeCallbacks(this.lockPullRetry);
                    releaseApp("near_again");
                    Trace.i("FSM: near again while watching far, cancel lock pull (rssi=" + i + ")");
                }
                if (this.lockIssued) {
                    return;
                }
                this.watchDepartSince = 0L;
                this.h.removeCallbacks(this.lockPullRetry);
                this.h.removeCallbacks(this.watchFarPoll);
                this.h.postDelayed(this.watchFarPoll, 500L);
                return;
            }
            if (this.state == State.HOLD || this.state == State.LAUNCHED) {
                Trace.i("FSM: near again but session active, ignore");
                return;
            }
            if (!this.unlockArmed) {
                // v12b49：解锁后未重新武装（MOD armed 语义）——防止"站车边超时后一动又解锁"
                long jNow0 = SystemClock.elapsedRealtime();
                if (jNow0 - this.lastNearUnarmedLogAt >= 5000) {
                    this.lastNearUnarmedLogAt = jNow0;
                    Trace.i("FSM: near ignored (unlock not armed) rssi=" + i);
                }
                return;
            }
            long jElapsedRealtime = SystemClock.elapsedRealtime();
            if (this.lastIssueAt > 0 && jElapsedRealtime - this.lastIssueAt < 10000) {
                Trace.i("FSM: near ignored, cooldown");
                return;
            }
            this.nearDecidedAt = jElapsedRealtime;
            cancelFarRelease("near");
            this.lockIssued = false;
            resetLockVerify();
            setState(State.NEAR, "rssi=" + i);
            doLaunch("near");
        }
    }

    @Override // com.byd.guard.BleWatcher.Callback
    public void onFar(int i) {
        // 自证矛盾拦截：广播超时回调可能带一个很强的 rssi 却宣称"远"
        if (i > Thresholds.LOCK_PREP) {
            long jNow = SystemClock.elapsedRealtime();
            if (jNow - this.lastFarIgnoreLogAt >= 5000) {
                this.lastFarIgnoreLogAt = jNow;
                Trace.i("FSM: far ignored (ble rssi " + i + ")");
            }
            return;
        }
        if (this.started) {
            Trace.w("FSM: far rssi=" + i + " state=" + this.state);
            if (!this.unlockArmed) {
                this.unlockArmed = true;
                Trace.i("FSM: unlock armed=true (far callback)");
            }
            this.quietSince = 0L;
            if (this.state == State.WATCH_FAR) {
                // 判远前置：链路刚回过包且不弱 -> 不判远（保留链路样本，交给 stage2 复核）
                if (this.lastLinkOkAt > 0L && SystemClock.elapsedRealtime() - this.lastLinkOkAt <= LINK_POLL_STALE_MS && this.lastLinkRssi > Thresholds.LOCK_PREP) {
                    Trace.i("FSM: far ignored (recent link " + this.lastLinkRssi + ")");
                    return;
                }
                Trace.i("FSM: far confirmed (broadcast) -> pull app for lock (ble far rssi=" + i + ")");
                StringBuilder sb = new StringBuilder("ble far rssi=");
                sb.append(i);
                beginLockPull(sb.toString());
                return;
            }
            this.farReleasePending = true;
            this.h.removeCallbacks(this.farReleaseCheck);
            this.h.postDelayed(this.farReleaseCheck, 60000L);
            Trace.i("FSM: far release scheduled in 60s");
            if (this.state == State.HOLD) {
                Trace.i("FSM: hold far -> IDLE (unlock reset, scan stopped)");
                toIdleFromHold("hold far");
            } else if (this.state == State.NEAR || this.state == State.LAUNCHED) {
                toCooldown();
            }
        }
    }

    @Override // com.byd.guard.BleWatcher.Callback
    public void onPrepare(int i) {
        if (!this.started || this.unlockIssued || this.state == State.HOLD || this.state == State.LAUNCHED) {
            return;
        }
        long jElapsedRealtime = SystemClock.elapsedRealtime();
        boolean z = this.lastPreheatAt == 0 || jElapsedRealtime - this.lastPreheatAt >= 30000;
        cancelFarRelease("prepare");
        if (z) {
            Trace.i("FSM: prepare rssi=" + i + " -> early preheat");
            preheat();
        }
        if (this.lastPreConnectAt == 0 || jElapsedRealtime - this.lastPreConnectAt >= 30000) {
            this.lastPreConnectAt = jElapsedRealtime;
            this.bridge.sendConnect();
            Trace.i("FSM: pre-connect sent rssi=" + i + " preheat=" + z);
            this.preConnectRetried = false;
            this.h.removeCallbacks(this.preConnectRetry);
            this.h.postDelayed(this.preConnectRetry, 4000L);
            return;
        }
        Trace.i("FSM: prepare rssi=" + i + " ignored (pre-connect " + ((jElapsedRealtime - this.lastPreConnectAt) / 1000) + "s ago)");
    }

    @Override // com.byd.guard.BleWatcher.Callback
    public void onScanError(String str) {
        Trace.e("FSM: scan error: " + str);
        Listener listener = this.listener;
        if (listener != null) {
            try {
                listener.onState(this.state, "scan error: " + str);
            } catch (Throwable th) {
                Trace.e("FSM: listener.onState threw in onScanError " + th);
            }
        }
    }

    private void preheatByAnchor(long j) {
        String str;
        if (this.preheating || this.launching) {
            Trace.i("FSM: anchor gate skipped (preheat/launch in progress)");
            return;
        }
        StringBuilder sb = new StringBuilder("FSM: anchor gate start (idle=");
        if (j < 0) {
            str = "unknown";
        } else {
            str = (j / 1000) + "s";
        }
        sb.append(str);
        sb.append(")");
        Trace.i(sb.toString());
        Thread thread = new Thread(new Runnable() {@Override // java.lang.Runnable
            public void run() {
                try {
                    if (LocationAnchor.shouldPreheat(GuardFsm.this.ctx, "motion")) {
                        Trace.i("FSM: anchor gate passed -> predictive preheat");
                        GuardFsm.this.preheat();
                    }
                } catch (Throwable th) {
                    Trace.w("FSM: anchor gate threw " + th);
                }
            }
        }, "guard-anchor-gate");
        thread.setDaemon(true);
        thread.start();
    }

    
    public void preheat() {
        if (this.preheating || this.launching) {
            Trace.i("FSM: preheat skipped (launch already in progress)");
            return;
        }
        this.lastPreheatAt = SystemClock.elapsedRealtime();
        this.appReleased = false;
        this.preheating = true;
        try {
            Thread thread = new Thread(new Runnable() {@Override // java.lang.Runnable
                public void run() {
                    try {
                        Launcher.Result resultLaunchBgPreferred = Launcher.launchBgPreferred(GuardFsm.this.ctx, Launcher.DEFAULT_COMP);
                        Trace.i("FSM: preheat done ok=" + resultLaunchBgPreferred.ok + " via=" + resultLaunchBgPreferred.via + " ms=" + resultLaunchBgPreferred.ms);
                    } catch (Throwable th) {
                        Trace.w("FSM: preheat threw " + th);
                    } finally {
                        // v12b40：成功路径也必须复位（原先只在 catch 里复位，导致首次预热后永久 "launch already in progress"）
                        GuardFsm.this.preheating = false;
                    }
                }
            }, "guard-preheat");
            thread.setDaemon(true);
            thread.start();
        } catch (Throwable th) {
            this.preheating = false;
            Trace.w("FSM: preheat thread start threw " + th);
        }
    }

    
    public void doLaunch(final String str) {
        if (this.launching) {
            Trace.w("FSM: launch already in flight, skip (" + str + ")");
            return;
        }
        this.launching = true;
        this.appReleased = false;
        cancelFarRelease("launch");
        this.h.removeCallbacks(this.holdMaxEnd);
        setState(State.LAUNCHED, str);
        Thread thread = new Thread(new Runnable() {@Override // java.lang.Runnable
            public void run() {
                Launcher.Result result = null;
                Object th;
                String strWaitReadyToSend = null;
                Outcome outcome = null;
                try {
                    result = Launcher.launch(GuardFsm.this.ctx, Launcher.DEFAULT_COMP);
                    try {
                        if (result.ok) {
                            if (!GuardFsm.this.unlockIssued) {
                                if (GuardFsm.this.state != State.COOLDOWN) {
                                    strWaitReadyToSend = GuardFsm.this.waitReadyToSend();
                                    if (strWaitReadyToSend == null) {
                                        if (GuardFsm.this.state == State.COOLDOWN) {
                                            strWaitReadyToSend = "aborted: far";
                                        } else {
                                            GuardFsm.this.unlockIssued = true;
                                            GuardFsm.this.unlockAckRetried = false;
                                            GuardFsm.this.lastIssueAt = SystemClock.elapsedRealtime();
                                            GuardFsm guardFsm = GuardFsm.this;
                                            guardFsm.unlockSentAt = guardFsm.lastIssueAt;
                                            GuardFsm.this.persistIssued();
                                            LocationAnchor.recordAsync(GuardFsm.this.ctx, "pre-unlock");
                                            GuardFsm.this.bridge.sendUnlock();
                                            outcome = Outcome.SENT;
                                            strWaitReadyToSend = "sent (ack async)";
                                            GuardFsm.this.h.removeCallbacks(GuardFsm.this.unlockAckCheck);
                                            GuardFsm.this.h.postDelayed(GuardFsm.this.unlockAckCheck, UNLOCK_ACK_POLL_MS);
                                        }
                                    } else {
                                        outcome = Outcome.FAIL_NOT_READY;
                                    }
                                } else {
                                    strWaitReadyToSend = "aborted: far";
                                }
                            } else {
                                Trace.w("FSM: unlock already issued this session, monitoring only");
                                strWaitReadyToSend = "";
                            }
                        } else {
                            outcome = Outcome.FAIL_LAUNCH;
                            strWaitReadyToSend = result.detail;
                        }
                    } catch (Throwable th2) {
                        th = th2;
                        Outcome outcome2 = Outcome.FAIL_LAUNCH;
                        String str2 = "thread threw " + th;
                        Trace.e("FSM: launch thread threw " + th);
                        if (result == null) {
                            result = new Launcher.Result();
                            result.ok = false;
                            result.via = "none";
                            result.detail = str2;
                        }
                        outcome = outcome2;
                        strWaitReadyToSend = str2;
                    }
                } catch (Throwable th3) {
                    result = null;
                    th = th3;
                }
                final Launcher.Result resultF = result;
                final String detailF = strWaitReadyToSend;
                final Outcome outcomeF = outcome;
                GuardFsm.this.h.post(new Runnable() {@Override // java.lang.Runnable
                    public void run() {
                        GuardFsm.this.onLaunchDone(str, Launcher.DEFAULT_COMP, resultF, outcomeF, detailF);
                    }
                });
            }
        }, "guard-launch");
        thread.setDaemon(true);
        thread.start();
    }

    
    private String waitReady() {
        boolean z;
        long jElapsedRealtime = SystemClock.elapsedRealtime();
        long j = -15000;
        int i = 0;
        int i2 = 0;
        int i3 = 0;
        int i4 = 0;
        long j2 = 0;
        while (true) {
            long jElapsedRealtime2 = SystemClock.elapsedRealtime();
            long j3 = j;
            long j4 = jElapsedRealtime2 - jElapsedRealtime;
            if (j4 >= READY_WINDOW_MS) {
                break;
            }
            i++;
            long j5 = jElapsedRealtime;
            BridgeClient.Reply replyLastWithin = this.bridge.lastWithin(5000L);
            BridgeClient.Reply replyLastWithin2 = this.bridge.lastWithin(1000L);
            if (replyLastWithin2 != null && replyLastWithin2.allReady()) {
                Trace.i("FSM: ready at t=" + j4 + "ms round=" + i + " connects=" + i3 + " " + replyLastWithin2.brief());
                return null;
            }
            if (!this.bridge.hasAnyReply()) {
                i2++;
                if (i2 >= READY_NO_REPLY_ROUNDS) {
                    Trace.w("FSM: " + i2 + " rounds without any reply at all (t=" + j4 + "ms rounds=" + i + " connects=" + i3 + "), give up early, 9001 not sent");
                    return "no_reply_at_all";
                }
            } else if (replyLastWithin == null) {
                i4++;
                if (i4 >= READY_NO_REPLY_ROUNDS) {
                    Trace.w("FSM: " + i4 + " rounds without fresh reply at t=" + j4 + "ms (rounds=" + i + " connects=" + i3 + "), give up early, 9001 not sent");
                    return "no_fresh_reply";
                }
            } else {
                i4 = 0;
            }
            this.bridge.sendPing();
            long jElapsedRealtime3 = SystemClock.elapsedRealtime();
            BridgeClient.Reply replyLastConnectWithin = this.bridge.lastConnectWithin(2000L);
            if (replyLastConnectWithin == null) {
                z = false;
            } else {
                String str = replyLastConnectWithin.err == null ? "" : replyLastConnectWithin.err;
                if (str.contains("scan_busy") || str.contains("scan_started") || replyLastConnectWithin.at == j2) {
                    z = false;
                } else {
                    j2 = replyLastConnectWithin.at;
                    if (!replyLastConnectWithin.ok && i3 < CONNECT_MAX_TRIES) {
                        i3++;
                        this.bridge.sendConnect();
                        Trace.i("FSM: connect re-issued right after scan end (" + replyLastConnectWithin.brief() + ") try=" + i3);
                        j3 = jElapsedRealtime3;
                    } else {
                        Trace.i("FSM: scan ended, no resend needed (" + replyLastConnectWithin.brief() + ")");
                    }
                    z = true;
                }
            }
            boolean z2 = replyLastWithin != null && replyLastWithin.connected;
            if (z || z2 || i3 >= CONNECT_MAX_TRIES || jElapsedRealtime3 - j3 < 15000) {
                j = j3;
            } else {
                i3++;
                this.bridge.sendConnect();
                StringBuilder sb = new StringBuilder("FSM: connect try=");
                sb.append(i3);
                sb.append(" sent (last=");
                sb.append(replyLastWithin != null ? replyLastWithin.brief() : "no_fresh_reply");
                sb.append(")");
                Trace.i(sb.toString());
                j = jElapsedRealtime3;
            }
            long jElapsedRealtime4 = SystemClock.elapsedRealtime() - jElapsedRealtime2;
            long jElapsedRealtime5 = READY_WINDOW_MS - (SystemClock.elapsedRealtime() - j5);
            if (jElapsedRealtime5 <= 0) {
                break;
            }
            sleepQuietly(Math.min(Math.max(0L, 1000 - jElapsedRealtime4), jElapsedRealtime5));
            jElapsedRealtime = j5;
        }
        Trace.w("FSM: wait timeout after 120000ms (rounds=" + i + " connects=" + i3 + "), 9001 not sent");
        return "window_timeout";
    }

    
    public String waitReadyToSend() {
        for (int i = 0; i < 4; i++) {
            String strWaitReady = waitReady();
            if (strWaitReady != null) {
                return strWaitReady;
            }
            BridgeClient.Reply replyLastWithin = this.bridge.lastWithin(1000L);
            if (replyLastWithin != null && replyLastWithin.allReady()) {
                String strPositionStillNear = positionStillNear();
                if (strPositionStillNear == null) {
                    return null;
                }
                Trace.w("FSM: pre-send position check failed: " + strPositionStillNear);
                return strPositionStillNear;
            }
            StringBuilder sb = new StringBuilder("FSM: ready but pre-send fresh check failed (");
            sb.append(replyLastWithin == null ? "no 1s-fresh reply" : replyLastWithin.brief());
            sb.append("), keep waiting");
            Trace.w(sb.toString());
        }
        return "not_fresh_at_send";
    }

    private String positionStillNear() {
        long jMsSinceLastSeen = this.ble.msSinceLastSeen();
        long jElapsedRealtime = SystemClock.elapsedRealtime() - this.nearDecidedAt;
        if (this.ble.isNear()) {
            if (jMsSinceLastSeen > 30000) {
                return "stale_position(seen=" + jMsSinceLastSeen + "ms, ttl=" + jElapsedRealtime + "ms)";
            }
            Trace.i("FSM: pre-send position ok rssi=" + this.ble.lastRssi() + " seen=" + jMsSinceLastSeen + "ms ttl=" + jElapsedRealtime + "ms");
            return null;
        }
        long jElapsedRealtime2 = this.linkNearAt == 0 ? -1L : SystemClock.elapsedRealtime() - this.linkNearAt;
        if (this.linkNearAt > 0 && jElapsedRealtime2 <= 30000) {
            Trace.i("FSM: pre-send position ok via link near (link=" + jElapsedRealtime2 + "ms seen=" + jMsSinceLastSeen + "ms ttl=" + jElapsedRealtime + "ms)");
            return null;
        }
        return "left_before_send(near=false, seen=" + jMsSinceLastSeen + "ms, ttl=" + jElapsedRealtime + "ms)";
    }

    private static void sleepQuietly(long j) {
        try {
            Thread.sleep(j);
        } catch (InterruptedException unused) {
            Thread.currentThread().interrupt();
        }
    }

    
    public void persistIssued() {
        try {
            this.ctx.getSharedPreferences(STATE_PREFS, 0).edit().putLong(KEY_ISSUED_ELAPSED, this.lastIssueAt).putLong(KEY_ISSUED_WALL, System.currentTimeMillis()).commit();
        } catch (Throwable th) {
            Trace.w("FSM: persist issued failed: " + th);
        }
    }

    
    public void clearIssuedState() {
        try {
            this.ctx.getSharedPreferences(STATE_PREFS, 0).edit().remove(KEY_ISSUED_ELAPSED).remove(KEY_ISSUED_WALL).commit();
        } catch (Throwable th) {
            Trace.w("FSM: clear issued state failed: " + th);
        }
    }

    private void restoreIssued() {
        long j;
        long j2;
        boolean z = false;
        try {
            SharedPreferences sharedPreferences = this.ctx.getSharedPreferences(STATE_PREFS, 0);
            j = sharedPreferences.getLong(KEY_ISSUED_ELAPSED, 0L);
            try {
                j2 = sharedPreferences.getLong(KEY_ISSUED_WALL, 0L);
            } catch (Throwable th) {
                Trace.w("FSM: read issued state failed: " + th);
                j2 = 0L;
            }
        } catch (Throwable th2) {
            Trace.w("FSM: read issued state failed: " + th2);
            j = 0;
            j2 = 0;
        }
        long jElapsedRealtime = SystemClock.elapsedRealtime();
        long jCurrentTimeMillis = System.currentTimeMillis();
        if (j > 0 && jElapsedRealtime >= j && jElapsedRealtime - j < 600000 && Math.abs(jCurrentTimeMillis - j2) < WALL_SKEW_MS) {
            z = true;
        }
        this.unlockIssued = z;
        if (z) {
            this.lastIssueAt = j;
            Trace.w("FSM: unlockIssued restored from disk (issued " + ((jElapsedRealtime - j) / 1000) + "s ago, <10min) -> will not resend 9001");
            return;
        }
        if (j > 0) {
            Trace.i("FSM: stale issued state on disk (elapsed=" + j + ", wall skew=" + Math.abs(jCurrentTimeMillis - j2) + "ms) -> cleared");
        }
        clearIssuedState();
    }

    
    public void onLaunchDone(String str, String str2, Launcher.Result result, Outcome outcome, String str3) {
        this.launching = false;
        this.comp = str2;
        this.launchCount++;
        this.lastLaunchAt = SystemClock.elapsedRealtime();
        this.lastOutcome = outcome;
        Trace.i("FSM: launch #" + this.launchCount + " ok=" + result.ok + " via=" + result.via + " ms=" + result.ms + " outcome=" + outcome + " why=" + str);
        if (this.state == State.COOLDOWN) {
            Trace.w("FSM: launch finished but state=COOLDOWN, hold skipped (outcome=" + outcome + ")");
            return;
        }
        if (outcome == Outcome.SENT) {
            acquireWake();
            this.h.removeCallbacks(this.holdLinkPoll);
            this.h.removeCallbacks(this.holdLinkEval);
            this.h.removeCallbacks(this.holdMaxEnd);
            this.h.removeCallbacks(this.unlockAckCheck);
            this.h.postDelayed(this.unlockAckCheck, UNLOCK_ACK_POLL_MS);
            this.h.removeCallbacks(this.unlockAckWatchdog);
            this.h.postDelayed(this.unlockAckWatchdog, 8000L);
            Trace.i("FSM: unlock sent, wait ack 5s (no HOLD), scan kept (near=" + this.ble.isNear() + ", mode=" + this.ble.mode() + ")");
            return;
        }
        if (outcome == null) {
            acquireWake();
            BridgeClient.Reply replyLastWithin = this.bridge.lastWithin(5000L);
            if (replyLastWithin != null) {
                this.ble.setLinkConnected(replyLastWithin.connected);
                Trace.i("FSM: hold entry link=" + replyLastWithin.connected + " " + replyLastWithin.brief());
            }
            setState(State.HOLD, "already sent, monitoring");
            this.h.removeCallbacks(this.holdMaxEnd);
            this.h.postDelayed(this.holdMaxEnd, HOLD_MAX_MS);
            this.holdLinkMiss = 0;
            this.h.removeCallbacks(this.holdLinkPoll);
            this.h.removeCallbacks(this.holdLinkEval);
            this.h.postDelayed(this.holdLinkPoll, LOCK_PING_WAIT_MS);
            Trace.i("FSM: hold with scan kept alive (near=" + this.ble.isNear() + ", mode=" + this.ble.mode() + ")");
            return;
        }
        Trace.e("FSM: " + outcome + " detail=" + str3);
        toCooldown(outcome.name() + ": " + str3);
    }

    
    public void resumeScan(String str) {
        this.h.removeCallbacks(this.holdLinkPoll);
        this.h.removeCallbacks(this.holdLinkEval);
        this.h.removeCallbacks(this.holdMaxEnd);
        this.h.removeCallbacks(this.cooldownEnd);
        this.h.removeCallbacks(this.watchFarPoll);
        this.h.removeCallbacks(this.watchFarEnd);
        this.h.removeCallbacks(this.lockPullRetry);
        this.h.removeCallbacks(this.lockPullPoll);
        this.h.removeCallbacks(this.farLinkPoll);
        this.h.removeCallbacks(this.farLinkEval);
        this.farStage2 = false;
        this.lockPullStarted = false;
        this.watchDepartSince = 0L;
        acquireWake();
        this.ble.resetNear();
        this.ble.start();
        setState(State.ARMED, str);
    }

    
    public void toIdleFromHold(String str) {
        this.h.removeCallbacks(this.holdLinkPoll);
        this.h.removeCallbacks(this.holdLinkEval);
        this.h.removeCallbacks(this.holdMaxEnd);
        this.h.removeCallbacks(this.unlockAckCheck);
        this.unlockIssued = false;
        this.issueRetried = false;
        // v12b53：HOLD 退出同样恢复解锁武装
        this.unlockArmed = true;
        this.lockIssued = false;
        resetLockVerify();
        clearIssuedState();
        this.holdLinkMiss = 0;
        this.ble.stop();
        this.ble.setLinkConnected(false);
        releaseWake();
        releaseApp("hold_exit");
        setState(State.IDLE, str);
    }

    private void toCooldown() {
        toCooldown("cooling down");
    }

    private void toCooldown(String str) {
        this.h.removeCallbacks(this.holdLinkPoll);
        this.h.removeCallbacks(this.holdLinkEval);
        this.h.removeCallbacks(this.holdMaxEnd);
        this.h.removeCallbacks(this.unlockAckCheck);
        this.h.removeCallbacks(this.preConnectRetry);
        this.h.removeCallbacks(this.watchFarPoll);
        this.h.removeCallbacks(this.watchFarEnd);
        this.h.removeCallbacks(this.lockPullRetry);
        this.h.removeCallbacks(this.lockPullPoll);
        this.h.removeCallbacks(this.farLinkPoll);
        this.h.removeCallbacks(this.farLinkEval);
        this.farStage2 = false;
        this.lockPullStarted = false;
        this.watchDepartSince = 0L;
        this.ble.stop();
        this.ble.resetNear();
        this.ble.setLinkConnected(false);
        releaseWake();
        setState(State.COOLDOWN, str);
        this.h.postDelayed(this.cooldownEnd, 60000L);
    }

    private void setState(State state, String str) {
        State state2 = this.state;
        this.state = state;
        Trace.i("FSM: " + state2 + " -> " + state + " (" + str + ")");
        Listener listener = this.listener;
        if (listener != null) {
            try {
                listener.onState(state, str);
            } catch (Throwable th) {
                Trace.e("FSM: listener.onState threw " + th);
            }
        }
    }

    private void acquireWake() {
        try {
            if (this.wakeLock == null) {
                PowerManager powerManager = (PowerManager) this.ctx.getSystemService("power");
                if (powerManager == null) {
                    return;
                }
                PowerManager.WakeLock wakeLockNewWakeLock = powerManager.newWakeLock(1, "BydGuard:scan");
                this.wakeLock = wakeLockNewWakeLock;
                wakeLockNewWakeLock.setReferenceCounted(false);
            }
            if (this.wakeLock.isHeld()) {
                return;
            }
            this.wakeLock.acquire(600000L);
            Trace.i("FSM: wake lock acquired for scanning (600s)");
        } catch (Throwable th) {
            Trace.w("FSM: wake lock failed: " + th);
        }
    }

    private void releaseWake() {
        try {
            PowerManager.WakeLock wakeLock = this.wakeLock;
            if (wakeLock == null || !wakeLock.isHeld()) {
                return;
            }
            this.wakeLock.release();
            Trace.i("FSM: wake lock released");
        } catch (Throwable unused) {
        }
    }
}
