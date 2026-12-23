package com.byd.guard;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

public class SelfCheckActivity extends Activity {
    private static final int REQ_LOC = 41;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {@Override // java.lang.Runnable
        public void run() {
            SelfCheckActivity.this.render();
            SelfCheckActivity.this.h.postDelayed(this, 1000L);
        }
    };
    private TextView status;
    private TextView traceView;

    @Override // android.app.Activity
    protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        Trace.init(this);
        Trace.i("UI: SelfCheckActivity onCreate");
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(1);
        int i = (int) (getResources().getDisplayMetrics().density * 12.0f);
        linearLayout.setPadding(i, i, i, i);
        TextView textView = new TextView(this);
        this.status = textView;
        textView.setTextSize(13.0f);
        this.status.setPadding(0, 0, 0, i);
        linearLayout.addView(this.status, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout linearLayout2 = new LinearLayout(this);
        linearLayout2.setOrientation(0);
        linearLayout2.addView(button("开始守候", new View.OnClickListener() {@Override // android.view.View.OnClickListener
            public void onClick(View view) {
                SelfCheckActivity.this.ensureLocationPermission();
                GuardService.start(SelfCheckActivity.this);
                Toast.makeText(SelfCheckActivity.this, "已请求启动服务", 0).show();
            }
        }), weight());
        linearLayout2.addView(button("停止", new View.OnClickListener() {@Override // android.view.View.OnClickListener
            public void onClick(View view) {
                GuardService.stop(SelfCheckActivity.this);
                Toast.makeText(SelfCheckActivity.this, "已停止", 0).show();
            }
        }), weight());
        linearLayout.addView(linearLayout2);
        LinearLayout linearLayout3 = new LinearLayout(this);
        linearLayout3.setOrientation(0);
        linearLayout3.addView(button("立即执行一次", new View.OnClickListener() {@Override // android.view.View.OnClickListener
            public void onClick(View view) {
                Intent intent = new Intent(SelfCheckActivity.this, (Class<?>) GuardService.class);
                intent.setAction(GuardService.ACTION_LAUNCH_NOW);
                GuardService.start(SelfCheckActivity.this);
                SelfCheckActivity.this.startService(intent);
            }
        }), weight());
        linearLayout3.addView(button("导出 Trace", new View.OnClickListener() {@Override // android.view.View.OnClickListener
            public void onClick(View view) {
                SelfCheckActivity.this.exportTrace();
            }
        }), weight());
        linearLayout.addView(linearLayout3);
        TextView textView2 = new TextView(this);
        textView2.setText("最近 20 条 Trace（BYDGUARD）");
        textView2.setTextSize(12.0f);
        textView2.setPadding(0, i, 0, 0);
        linearLayout.addView(textView2);
        TextView textView3 = new TextView(this);
        this.traceView = textView3;
        textView3.setTextSize(10.0f);
        this.traceView.setTextIsSelectable(true);
        ScrollView scrollView = new ScrollView(this);
        scrollView.addView(this.traceView);
        linearLayout.addView(scrollView, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        setContentView(linearLayout);
        ensureLocationPermission();
    }

    private Button button(String str, View.OnClickListener onClickListener) {
        Button button = new Button(this);
        button.setText(str);
        button.setAllCaps(false);
        button.setOnClickListener(onClickListener);
        LinearLayout.LayoutParams layoutParamsWeight = weight();
        layoutParamsWeight.setMargins(0, 0, 4, 0);
        button.setLayoutParams(layoutParamsWeight);
        return button;
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, -2, 1.0f);
    }

    
    public void ensureLocationPermission() {
        if (checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") != 0) {
            requestPermissions(new String[]{"android.permission.ACCESS_FINE_LOCATION"}, REQ_LOC);
        }
    }

    @Override // android.app.Activity
    public void onRequestPermissionsResult(int i, String[] strArr, int[] iArr) {
        super.onRequestPermissionsResult(i, strArr, iArr);
        if (i == REQ_LOC) {
            boolean z = false;
            if (iArr.length > 0 && iArr[0] == 0) {
                z = true;
            }
            Trace.i("UI: location permission granted=" + z);
            Toast.makeText(this, z ? "定位权限已授予（BLE 扫描必需）" : "未授予定位权限，BLE 扫描无法工作", 1).show();
        }
    }

    
    public void render() {
        StringBuilder sb = new StringBuilder("服务运行: ");
        sb.append(GuardService.RUNNING ? "是" : "否");
        sb.append("\n状态: ");
        sb.append(GuardService.STATE_TEXT);
        sb.append("\nTrace 行数: ");
        sb.append(Trace.size());
        sb.append("\nPID: ");
        sb.append(Process.myPid());
        sb.append('\n');
        if (GuardService.RUNNING && GuardService.STARTED_AT > 0) {
            long jElapsedRealtime = SystemClock.elapsedRealtime() - GuardService.STARTED_AT;
            sb.append("运行时长: ");
            sb.append(jElapsedRealtime / 1000);
            sb.append("s\n");
        }
        sb.append("logcat: adb logcat -s BYDGUARD");
        this.status.setText(sb.toString());
        List<String> listRecent = Trace.recent(20);
        StringBuilder sb2 = new StringBuilder();
        Iterator<String> it = listRecent.iterator();
        while (it.hasNext()) {
            sb2.append(it.next());
            sb2.append('\n');
        }
        this.traceView.setText(sb2.length() == 0 ? "(空)" : sb2.toString());
    }

    
    public void exportTrace() {
        try {
            File externalFilesDir = getExternalFilesDir("export");
            if (externalFilesDir == null) {
                externalFilesDir = new File(getFilesDir(), "export");
            }
            if (!externalFilesDir.exists() && !externalFilesDir.mkdirs()) {
                throw new IllegalStateException("mkdirs failed: " + externalFilesDir);
            }
            File file = new File(externalFilesDir, "trace-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt");
            StringBuilder sb = new StringBuilder();
            Iterator<String> it = Trace.recent(500).iterator();
            while (it.hasNext()) {
                sb.append(it.next());
                sb.append('\n');
            }
            FileOutputStream fileOutputStream = new FileOutputStream(file);
            fileOutputStream.write(sb.toString().getBytes(Charset.forName("UTF-8")));
            fileOutputStream.close();
            Trace.i("UI: trace exported -> " + file.getAbsolutePath());
            Toast.makeText(this, "已导出: " + file.getAbsolutePath(), 1).show();
            render();
        } catch (Throwable th) {
            Trace.e("UI: export failed: " + th);
            Toast.makeText(this, "导出失败: " + th, 1).show();
        }
    }

    @Override // android.app.Activity
    protected void onResume() {
        super.onResume();
        this.h.post(this.refresh);
    }

    @Override // android.app.Activity
    protected void onPause() {
        super.onPause();
        this.h.removeCallbacks(this.refresh);
    }
}
