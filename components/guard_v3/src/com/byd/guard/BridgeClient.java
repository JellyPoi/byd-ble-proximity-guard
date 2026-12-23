package com.byd.guard;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemClock;

public final class BridgeClient {
    public static final String ACTION_CMD = "com.byd.guard.CMD";
    public static final String ACTION_RESULT = "com.byd.guard.RESULT";
    public static final ComponentName BRIDGE = new ComponentName(Launcher.PKG, "com.byd.bridge.GuardBridge");
    public static final int CMD_CONNECT = 8004;
    public static final int CMD_HEARTBEAT = 8008;
    public static final int CMD_HTTP_LOCK = 8007;
    public static final int CMD_LOCK = 9002;
    public static final int CMD_PING = 0;
    public static final int CMD_RSSI = 8006;
    public static final int CMD_UNLOCK = 9001;
    public static final int LOCK_INVALID = 0;
    public static final int LOCK_LOCKED = 2;
    public static final int LOCK_UNKNOWN = -1;
    public static final int LOCK_UNLOCKED = 1;
    public static final int RSSI_UNKNOWN = -1000;
    public static final String TOKEN = "b7d41c9e5a2f83d6c04b7e19af58c3d2";
    private final Context ctx;
    private volatile Reply last;
    private volatile long lastAt;
    private volatile Reply lastConnect;
    private volatile long lastConnectAt;
    private volatile Reply lastHttpLock;
    private volatile long lastHttpLockAt;
    private volatile Reply lastLock;
    private volatile long lastLockAt;
    private volatile Reply lastPing;
    private volatile long lastPingAt;
    private volatile Reply lastRssiRep;
    private volatile long lastRssiRepAt;
    private volatile Reply lastUnlock;
    private volatile long lastUnlockAt;
    private boolean registered;
    private BroadcastReceiver rx;
    private volatile long lastSeenAt = 0;
    private volatile boolean hbConnected = false;

    public static final class Reply {
        public long at;
        public int cmd;
        public boolean connected;
        public String err;
        public String httpErr;
        public String lockSrc;
        public boolean ok;
        public boolean ready;
        public boolean success;
        public int lock = -1;
        public long lockAge = -1;
        public int rssi = BridgeClient.RSSI_UNKNOWN;
        public long rssiAge = -1;

        public boolean allReady() {
            return this.ok && this.connected && this.ready && this.success;
        }

        public String brief() {
            String str;
            String str2;
            StringBuilder sb = new StringBuilder("cmd=");
            sb.append(this.cmd);
            sb.append(" ok=");
            sb.append(this.ok);
            sb.append(" c/r/s=");
            sb.append(this.connected);
            sb.append("/");
            sb.append(this.ready);
            sb.append("/");
            sb.append(this.success);
            String str3 = "";
            if (this.err == null) {
                str = "";
            } else {
                str = " err=" + this.err;
            }
            sb.append(str);
            if (this.httpErr == null) {
                str2 = "";
            } else {
                str2 = " httpErr=" + this.httpErr;
            }
            sb.append(str2);
            int i = this.cmd;
            if (i == 0 || i == 8007) {
                str3 = " lock=" + this.lock + " src=" + this.lockSrc;
            }
            sb.append(str3);
            return sb.toString();
        }
    }

    public BridgeClient(Context context) {
        this.ctx = context.getApplicationContext();
    }

    public synchronized void register() {
        if (this.registered) {
            return;
        }
        BroadcastReceiver broadcastReceiver = new BroadcastReceiver() {@Override // android.content.BroadcastReceiver
            public void onReceive(Context context, Intent intent) {
                BridgeClient.this.onResult(intent);
            }
        };
        this.rx = broadcastReceiver;
        try {
            this.ctx.registerReceiver(broadcastReceiver, new IntentFilter(ACTION_RESULT));
            this.registered = true;
            Trace.i("Bridge: receiver registered");
        } catch (Throwable th) {
            this.rx = null;
            this.registered = false;
            Trace.e("Bridge: receiver register failed " + th.getClass().getSimpleName());
        }
    }

    public synchronized void unregister() {
        BroadcastReceiver broadcastReceiver = this.rx;
        if (broadcastReceiver == null) {
            this.registered = false;
            return;
        }
        try {
            this.ctx.unregisterReceiver(broadcastReceiver);
        } catch (Throwable unused) {
        }
        this.rx = null;
        this.registered = false;
        Trace.i("Bridge: receiver unregistered");
    }

    public void sendPing() {
        send(CMD_PING);
    }

    public void sendRssi() {
        send(CMD_RSSI);
    }

    public void sendConnect() {
        send(CMD_CONNECT);
    }

    public void sendHttpLock() {
        send(CMD_HTTP_LOCK);
    }

    public void sendUnlock() {
        send(CMD_UNLOCK);
    }

    public void sendLock() {
        send(CMD_LOCK);
    }

    public void send(int i) {
        register();
        Intent intent = new Intent(ACTION_CMD);
        intent.setComponent(BRIDGE);
        intent.putExtra("cmd", i);
        intent.putExtra("token", TOKEN);
        intent.addFlags(32);
        try {
            this.ctx.sendBroadcast(intent);
            Trace.i("Bridge: sent cmd=" + i);
        } catch (Throwable th) {
            Trace.e("Bridge: sendBroadcast failed cmd=" + i + " " + th);
        }
    }

    public Reply lastWithin(long j) {
        Reply reply = this.last;
        if (reply != null && SystemClock.elapsedRealtime() - this.lastAt <= j) {
            return reply;
        }
        return null;
    }

    public boolean hasAnyReply() {
        return this.lastAt != 0;
    }

    public Reply lastUnlockWithin(long j) {
        Reply reply = this.lastUnlock;
        if (reply != null && SystemClock.elapsedRealtime() - this.lastUnlockAt <= j) {
            return reply;
        }
        return null;
    }

    public Reply lastLockWithin(long j) {
        Reply reply = this.lastLock;
        if (reply != null && SystemClock.elapsedRealtime() - this.lastLockAt <= j) {
            return reply;
        }
        return null;
    }

    public Reply lastConnectWithin(long j) {
        Reply reply = this.lastConnect;
        if (reply != null && SystemClock.elapsedRealtime() - this.lastConnectAt <= j) {
            return reply;
        }
        return null;
    }

    public Reply lastPingWithin(long j) {
        Reply reply = this.lastPing;
        if (reply != null && SystemClock.elapsedRealtime() - this.lastPingAt <= j) {
            return reply;
        }
        return null;
    }

    public Reply lastPingAny() {
        return this.lastPing;
    }

    public Reply lastRssiWithin(long j) {
        Reply reply = this.lastRssiRep;
        if (reply != null && SystemClock.elapsedRealtime() - this.lastRssiRepAt <= j) {
            return reply;
        }
        return null;
    }

    public Reply lastHttpLockWithin(long j) {
        Reply reply = this.lastHttpLock;
        if (reply != null && SystemClock.elapsedRealtime() - this.lastHttpLockAt <= j) {
            return reply;
        }
        return null;
    }

    
    public void onResult(Intent intent) {
        String str;
        if (intent == null) {
            return;
        }
        int intExtra = intent.getIntExtra("cmd", Integer.MIN_VALUE);
        Reply reply = new Reply();
        reply.cmd = intExtra;
        reply.ok = intent.getBooleanExtra("ok", false);
        reply.err = intent.getStringExtra("err");
        reply.connected = intent.getBooleanExtra("connected", false);
        reply.ready = intent.getBooleanExtra("ready", false);
        reply.success = intent.getBooleanExtra("success", false);
        if (intExtra == CMD_PING) {
            reply.lock = intent.getIntExtra("lock", -1);
            str = "connected";
            reply.lockAge = intent.getLongExtra("lockAge", -1L);
            reply.lockSrc = intent.getStringExtra("lockSrc");
        } else {
            str = "connected";
            if (intExtra == CMD_RSSI) {
                reply.rssi = intent.getIntExtra("rssi", RSSI_UNKNOWN);
                reply.rssiAge = intent.getLongExtra("age", -1L);
            } else if (intExtra == CMD_HTTP_LOCK) {
                reply.lock = intent.getIntExtra("lock", -1);
                reply.lockSrc = intent.getStringExtra("lockSrc");
                reply.rssiAge = intent.getLongExtra("age", -1L);
                reply.httpErr = intent.getStringExtra("err");
            }
        }
        if (intExtra == CMD_HEARTBEAT) {
            reply.connected = intent.getBooleanExtra(str, false);
            reply.lock = intent.getIntExtra("lock", -1);
            reply.lockAge = intent.getLongExtra("lockAge", -1L);
            this.hbConnected = reply.connected;
            this.lastSeenAt = SystemClock.elapsedRealtime();
        } else if (intExtra == CMD_PING) {
            this.lastSeenAt = SystemClock.elapsedRealtime();
        }
        long jElapsedRealtime = SystemClock.elapsedRealtime();
        reply.at = jElapsedRealtime;
        if (intExtra != CMD_HEARTBEAT) {
            // v12b47：心跳回执 ok=false、每 2s 一条——不覆盖“最近业务回执”，
            // 否则 waitReady 的 1s 新鲜就绪判断可能被心跳顶掉而白等一轮 1s（04:51 实测 1.25s 延迟来源之一）。
            this.last = reply;
            this.lastAt = jElapsedRealtime;
        }
        if (intExtra == CMD_UNLOCK) {
            this.lastUnlock = reply;
            this.lastUnlockAt = jElapsedRealtime;
        } else if (intExtra == CMD_LOCK) {
            this.lastLock = reply;
            this.lastLockAt = jElapsedRealtime;
        } else if (intExtra == CMD_CONNECT) {
            this.lastConnect = reply;
            this.lastConnectAt = jElapsedRealtime;
        } else if (intExtra == CMD_PING) {
            this.lastPing = reply;
            this.lastPingAt = jElapsedRealtime;
        } else if (intExtra == CMD_RSSI) {
            this.lastRssiRep = reply;
            this.lastRssiRepAt = jElapsedRealtime;
        } else if (intExtra == CMD_HTTP_LOCK) {
            this.lastHttpLock = reply;
            this.lastHttpLockAt = jElapsedRealtime;
        }
        Trace.i("Bridge: <- " + reply.brief());
        if (intExtra == CMD_HEARTBEAT) {
            Trace.i("Bridge: <- cmd=heartbeat conn=" + reply.connected + " lock=" + reply.lock);
        }
    }

    public long lastSeenAge() {
        if (this.lastSeenAt == 0) {
            return Long.MAX_VALUE;
        }
        return SystemClock.elapsedRealtime() - this.lastSeenAt;
    }

    public boolean hbConnected() {
        return this.hbConnected;
    }

    public boolean isHeartbeatDead() {
        return lastSeenAge() > Thresholds.HB_DEAD_MS;
    }
}
