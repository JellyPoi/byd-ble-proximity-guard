package com.byd.guard;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

/**
 * 拉起官方车控 App 的桥接前台服务（v12b39 零前台方案；v12b40 清理重构，行为不变）。
 *
 * 背景：3T(OxygenOS 9) 的 OnePlusAppBootManager.canServiceGo 对 action=2/boot=0 的第三方 App
 * 只放行「调用 uid == 目标 App uid」；uid=0(root) 直接 am 会被静默拦截（am 报
 * "Error: Not found; no service started." 且退出码非 0）。因此以目标 App 的 uid 执行 am：
 *   su -c "su <uid> -c 'am start-foreground-service --user 0 -n <FG_SERVICE_COMP>'"
 * 只发一条拉起命令，不写任何系统文件/配置。
 * 注意：--user 0 必需；缺省 user=-2 时 uid=app 的 am 会报 INTERACT_ACROSS_USERS SecurityException。
 *
 * 硬判据：绝不把官方 App 拉到前台 → 默认禁止 Activity 回退（仅排障时可改 ALLOW_ACTIVITY_FALLBACK）。
 */
public final class Launcher {
    public static final String PKG = "com.byd.aeri.caranywhere";
    public static final String FG_SERVICE = "com.byd.bridge.BridgeFgService";
    public static final String FG_SERVICE_COMP = PKG + "/" + FG_SERVICE;
    /** 官方 App 启动 Activity（仅旧路径/排障用，正常流程不会拉起它） */
    public static final String DEFAULT_COMP = PKG + "/com.byd.aeri.splash.module_splash.activity.SeaLaunchActivity";

    /** 旧路径 Activity 启动标志：NEW_TASK|BROUGHT_TO_FRONT|RESET_TASK_IF_NEEDED = 0x10600000 */
    private static final int ACTIVITY_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK
            | 0x00400000 /* FLAG_ACTIVITY_BROUGHT_TO_FRONT (@hide) */
            | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED;

    /** root 拉起命令超时：首次未授权时 Magisk 弹框会卡在这里，超时后按失败处理 */
    private static final long SU_TIMEOUT_MS = 8000L;
    /** 子进程结束后等待读线程收尾输出的上限 */
    private static final long READER_JOIN_MS = 500L;
    private static final int EXIT_TIMEOUT = -9;
    private static final int EXIT_EXEC_ERROR = -1;
    /** detail / Trace 里最多保留的输出字符数 */
    private static final int MAX_DETAIL_LEN = 160;
    /** am 子进程输出里出现这些词即视为失败（如 "Error: ..."、"Security exception"） */
    private static final String[] ROOT_FAILURE_MARKERS = {
            "error", "exception", "denial", "not found", "security", "failure"
    };

    // v12b39：零前台拉起——守候端通过 root 调 am 拉起桥接前台服务（只做调用，不写任何系统文件/配置）
    private static final boolean USE_ROOT_PULL = true;
    // v12b39：硬判据要求绝不把官方 App 拉到前台，默认禁止 Activity 回退
    private static final boolean ALLOW_ACTIVITY_FALLBACK = false;

    public interface Prober {
        boolean officialRunning();
    }

    public static class Result {
        public String comp;
        public String detail;
        public long ms;
        public boolean ok;
        public String via;
    }

    private Launcher() {
    }

    /**
     * root 拉起 BridgeFgService（零前台）。成功判据：su 退出码 0、未超时、输出无失败标记。
     */
    public static Result launchRoot(Context context) {
        Result result = new Result();
        result.comp = FG_SERVICE_COMP;
        long start = SystemClock.elapsedRealtime();
        try {
            int uid = context.getPackageManager().getApplicationInfo(PKG, 0).uid;
            // FG_SERVICE_COMP / uid 均为无引号、无空格、无元字符的安全字面量，单引号包裹内层 am 命令即可
            String inner = "am start-foreground-service --user 0 -n " + FG_SERVICE_COMP;
            String cmd = "su " + uid + " -c '" + inner + "'";
            Exec e = exec(new String[]{"su", "-c", cmd}, SU_TIMEOUT_MS);
            boolean ok = e.exit == 0 && !e.timeout && !hasFailureMarker(e.out);
            result.ok = ok;
            result.via = ok ? "root" : "none";
            result.ms = SystemClock.elapsedRealtime() - start;
            result.detail = "uid=" + uid + " exit=" + e.exit + (e.timeout ? " timeout" : "")
                    + " out=[" + shorten(e.out) + "]";
            if (ok) {
                Trace.i("Launcher: root OK uid=" + uid + " ms=" + result.ms + " out=[" + shorten(e.out) + "]");
            } else {
                Trace.w("Launcher: root FAILED uid=" + uid + " exit=" + e.exit + " timeout=" + e.timeout
                        + " ms=" + result.ms + " out=[" + shorten(e.out) + "]");
            }
            return result;
        } catch (Throwable th) {
            result.ok = false;
            result.via = "none";
            result.ms = SystemClock.elapsedRealtime() - start;
            result.detail = "root threw: " + th;
            Trace.e("Launcher: root threw " + th);
            return result;
        }
    }

    private static boolean hasFailureMarker(String out) {
        if (out == null) {
            return false;
        }
        String lower = out.toLowerCase();
        for (String marker : ROOT_FAILURE_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * FSM 主拉起入口。USE_ROOT_PULL=true 时走 root；否则走旧的 Activity 路径（仅排障）。
     */
    public static Result launch(Context context, String str) {
        if (USE_ROOT_PULL) {
            return launchBgPreferred(context, str);
        }
        return launchActivity(context, str);
    }

    /**
     * 旧路径：直接 startActivity(SeaLaunchActivity)，会闪前台。仅 USE_ROOT_PULL=false 或
     * ALLOW_ACTIVITY_FALLBACK=true（排障）时可达。
     */
    private static Result launchActivity(Context context, String str) {
        Result result = new Result();
        result.comp = str;
        long start = SystemClock.elapsedRealtime();
        StringBuilder sb = new StringBuilder("intent failed: ");
        try {
            ComponentName cn = ComponentName.unflattenFromString(str);
            Intent intent;
            if (cn != null) {
                intent = new Intent(Intent.ACTION_MAIN);
                intent.setComponent(cn);
            } else {
                intent = context.getPackageManager().getLaunchIntentForPackage(PKG);
                if (intent == null) {
                    throw new IllegalStateException("no launch intent for " + PKG);
                }
            }
            intent.addFlags(ACTIVITY_FLAGS);
            context.startActivity(intent);
            result.ok = true;
            result.via = "intent";
            result.ms = SystemClock.elapsedRealtime() - start;
            result.detail = str;
            Trace.i("Launcher: OK via=intent ms=" + result.ms + " comp=" + str);
            return result;
        } catch (Throwable th) {
            sb.append(th);
            Trace.w("Launcher: intent failed: " + th);
            result.ok = false;
            result.via = "none";
            result.ms = SystemClock.elapsedRealtime() - start;
            result.detail = sb.toString();
            Trace.e("Launcher: FAILED ms=" + result.ms + " " + result.detail);
            return result;
        }
    }

    /**
     * 进程内 startForegroundService（无 UI）。OEM 未拦截调用方 uid 时可成功；被拦时抛异常。
     */
    public static Result launchBg(Context context) {
        Result result = new Result();
        result.comp = FG_SERVICE_COMP;
        long start = SystemClock.elapsedRealtime();
        StringBuilder sb = new StringBuilder("startForegroundService failed: ");
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(PKG, FG_SERVICE));
            context.startForegroundService(intent);
            result.ok = true;
            result.via = "startForegroundService";
            result.ms = SystemClock.elapsedRealtime() - start;
            result.detail = FG_SERVICE_COMP;
            Trace.i("Launcher: bg ok via=startForegroundService ms=" + result.ms);
            return result;
        } catch (Throwable th) {
            sb.append(th);
            Trace.w("Launcher: fgs denied (" + th.getClass().getSimpleName() + ") " + th);
            result.ok = false;
            result.via = "none";
            result.ms = SystemClock.elapsedRealtime() - start;
            result.detail = sb.toString();
            Trace.e("Launcher: bg FAILED ms=" + result.ms + " " + result.detail);
            return result;
        }
    }

    /**
     * 推荐的拉起顺序：root（零前台）→ 进程内 startForegroundService（无 UI）→ 失败即返回失败。
     * Activity 回退默认关闭（硬判据：不得把官方 App 拉到前台）。
     */
    public static Result launchBgPreferred(Context context, String str) {
        Result root = null;
        if (USE_ROOT_PULL) {
            root = launchRoot(context);
            if (root.ok) {
                return root;
            }
        }
        Result bg = launchBg(context);
        if (bg.ok) {
            if (root != null) {
                bg.detail = "root[" + root.detail + "] bg ok";
            }
            return bg;
        }
        if (ALLOW_ACTIVITY_FALLBACK) {
            Trace.w("Launcher: fallback to activity (root/bg failed)");
            Result act = launchActivity(context, str);
            act.detail = (root != null ? "root[" + root.detail + "] " : "") + "bg[" + bg.detail + "] act[" + act.detail + "]";
            return act;
        }
        Result fail = root != null ? root : bg;
        fail.detail = (root != null ? "root[" + root.detail + "] " : "") + "bg[" + bg.detail + "]";
        return fail;
    }

    /** su/am 子进程执行结果 */
    private static final class Exec {
        int exit = EXIT_EXEC_ERROR;
        String out = "";
        boolean timeout;
    }

    /**
     * 执行命令并收集合并后的 stdout/stderr（UTF-8）。
     * 超时则强杀子进程并置 EXIT_TIMEOUT；输出收集线程在子进程结束后最多再等 READER_JOIN_MS。
     */
    private static Exec exec(String[] argv, long timeoutMs) {
        Exec exec = new Exec();
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.redirectErrorStream(true);
            process = pb.start();
            final StringBuilder out = new StringBuilder();
            final InputStream in = process.getInputStream();
            final Process proc = process;
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            out.append(line).append('\n');
                        }
                    } catch (Throwable ignored) {
                        // 进程被杀/流被关时读线程退出即可
                    }
                }
            }, "guard-su-reader");
            reader.setDaemon(true);
            reader.start();
            boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                exec.timeout = true;
                exec.exit = EXIT_TIMEOUT;
                try {
                    proc.destroyForcibly();
                } catch (Throwable ignored) {
                }
            } else {
                exec.exit = process.exitValue();
            }
            try {
                reader.join(READER_JOIN_MS);
            } catch (InterruptedException ignored) {
            }
            exec.out = out.toString();
        } catch (Throwable th) {
            exec.exit = EXIT_EXEC_ERROR;
            exec.out = "exec error: " + th;
        } finally {
            if (process != null) {
                try {
                    process.getOutputStream().close();
                } catch (Throwable ignored) {
                }
                try {
                    process.getInputStream().close();
                } catch (Throwable ignored) {
                }
            }
        }
        return exec;
    }

    private static String shorten(String str) {
        if (str == null) {
            return "";
        }
        String s = str.replace('\n', ' ').replace('\r', ' ').trim();
        if (s.length() <= MAX_DETAIL_LEN) {
            return s;
        }
        return s.substring(0, MAX_DETAIL_LEN) + "...";
    }
}
