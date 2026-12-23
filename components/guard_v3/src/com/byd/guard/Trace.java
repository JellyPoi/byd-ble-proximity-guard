package com.byd.guard;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

public final class Trace {
    private static final long MAX_BYTES = 262144;
    private static final int MAX_LINES = 500;
    public static final String TAG = "BYDGUARD";
    private static File sFile;
    private static HandlerThread sThread;
    private static Handler sWriter;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final SimpleDateFormat WALL = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
    private static final ArrayDeque<String> BUF = new ArrayDeque<>();

    private Trace() {
    }

    public static synchronized void init(Context context) {
        if (sFile == null && context != null) {
            sFile = new File(context.getFilesDir(), "trace.log");
        }
        if (sThread == null) {
            HandlerThread handlerThread = new HandlerThread("guard-trace");
            handlerThread.start();
            sThread = handlerThread;
            sWriter = new Handler(handlerThread.getLooper());
        }
    }

    public static void clearFile() {
        synchronized (Trace.class) {
            BUF.clear();
        }
        Handler handlerWriter = writer();
        if (handlerWriter == null) {
            return;
        }
        handlerWriter.post(new Runnable() {@Override // java.lang.Runnable
            public void run() {
                File file = Trace.sFile;
                if (file == null || !file.exists() || file.delete()) {
                    return;
                }
                Log.w(Trace.TAG, "trace.log delete failed");
            }
        });
    }

    public static void i(String str) {
        add("I", str);
    }

    public static void w(String str) {
        add("W", str);
    }

    public static void e(String str) {
        add("E", str);
    }

    private static synchronized void add(String str, String str2) {
        final String str3 = WALL.format(new Date()) + "|" + SystemClock.elapsedRealtime() + "|" + str + "|" + str2;
        if ("E".equals(str)) {
            Log.e(TAG, str2);
        } else if ("W".equals(str)) {
            Log.w(TAG, str2);
        } else {
            Log.i(TAG, str2);
        }
        BUF.addLast(str3);
        while (true) {
            ArrayDeque<String> arrayDeque = BUF;
            if (arrayDeque.size() <= MAX_LINES) {
                break;
            } else {
                arrayDeque.removeFirst();
            }
        }
        Handler handler = sWriter;
        if (handler == null) {
            return;
        }
        handler.post(new Runnable() {@Override // java.lang.Runnable
            public void run() {
                Trace.append(str3);
            }
        });
    }

    private static synchronized Handler writer() {
        return sWriter;
    }

    
    public static void append(String str) {
        File file = sFile;
        if (file == null) {
            return;
        }
        try {
            if (file.length() >= MAX_BYTES) {
                rotate(file);
            }
            FileOutputStream fileOutputStream = new FileOutputStream(file, true);
            try {
                fileOutputStream.write((str + "\n").getBytes(UTF8));
            } finally {
                fileOutputStream.close();
            }
        } catch (Throwable th) {
            Log.w(TAG, "trace append failed: " + th);
        }
    }

    private static void rotate(File file) {
        StringBuilder sb = new StringBuilder(48000);
        synchronized (Trace.class) {
            Iterator<String> it = BUF.iterator();
            while (it.hasNext()) {
                sb.append(it.next());
                sb.append('\n');
            }
        }
        File file2 = new File(file.getAbsolutePath() + ".tmp");
        FileOutputStream fileOutputStream = null;
        FileOutputStream fileOutputStream2 = null;
        try {
            fileOutputStream2 = new FileOutputStream(file2);
            fileOutputStream2.write(sb.toString().getBytes(UTF8));
            fileOutputStream2.close();
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "trace.log delete before rotate failed");
            }
            if (file2.renameTo(file)) {
                return;
            }
            Log.w(TAG, "trace.log rename failed");
            return;
        } catch (Throwable th) {
            fileOutputStream = fileOutputStream2;
            try {
                Log.w(TAG, "trace rotate failed: " + th);
            } finally {
                if (fileOutputStream != null) {
                    try {
                        fileOutputStream.close();
                    } catch (Throwable unused) {
                    }
                }
            }
        }
    }

    public static synchronized List<String> recent(int i) {
        ArrayList arrayList;
        arrayList = new ArrayList(BUF);
        return new ArrayList(arrayList.subList(Math.max(0, arrayList.size() - i), arrayList.size()));
    }

    public static synchronized int size() {
        return BUF.size();
    }
}
