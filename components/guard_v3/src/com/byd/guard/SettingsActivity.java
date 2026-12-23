package com.byd.guard;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 设置页（v12b46：按 DESIGN-v6 §6 锚点化——只暴露 2 个可调锚点“靠近解锁 / 离开上锁”，
 * 其余阈值（走远预备、提前拉起等）由它们加/减偏移自动联动；保存立即生效）。
 */
public class SettingsActivity extends Activity {
    private SharedPreferences sp;
    private EditText etUnlock;
    private EditText etLock;
    private TextView tvDerived;

    @Override // android.app.Activity
    protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        Trace.init(this);
        Trace.i("UI: SettingsActivity onCreate");
        Thresholds.load(this);
        float f = getResources().getDisplayMetrics().density;
        int i = (int) (16.0f * f);
        int i2 = (int) (f * 10.0f);
        int i4 = (int) (f * 6.0f);
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(1);
        linearLayout.setPadding(i, i, i, i);

        TextView textView = new TextView(this);
        textView.setText("守候端设置");
        textView.setTextSize(20.0f);
        textView.setPadding(0, 0, 0, i);
        linearLayout.addView(textView, new LinearLayout.LayoutParams(-1, -2));

        SharedPreferences sharedPreferences = getSharedPreferences(BootReceiver.PREFS, 0);
        this.sp = sharedPreferences;

        // v12b43（B11）：旧“开机首启车控 App”开关已删（会闪前台，违反零前台硬判据；OEM 也拦 BOOT_COMPLETED）
        TextView hintStart = new TextView(this);
        hintStart.setText("重启后请手动打开一次本应用：系统会拦截开机自启。车控 App 由守候端在需要时用 root 后台拉起，不会弹到前台。");
        hintStart.setTextSize(12.0f);
        hintStart.setTextColor(0xFF888888);
        hintStart.setPadding(0, i2, 0, 0);
        linearLayout.addView(hintStart, new LinearLayout.LayoutParams(-1, -2));

        // ===== v12b46：判定阈值（只调两个锚点，其余联动）=====
        TextView tvTh = new TextView(this);
        tvTh.setText("判定阈值（dBm，数值越大越容易触发；如 -75 比 -85 强）——只调这两个，其余自动联动");
        tvTh.setTextSize(14.0f);
        tvTh.setPadding(0, i, 0, 0);
        linearLayout.addView(tvTh, new LinearLayout.LayoutParams(-1, -2));

        this.etUnlock = addThresholdRow(linearLayout, "靠近解锁阈值（锚点，默认 -75）：广播/链路 RSSI ≥ 此值持续→判定靠近并发解锁", Thresholds.UNLOCK_FIRE, i4);
        this.etLock = addThresholdRow(linearLayout, "离开上锁阈值（锚点，默认 -85）：链路 RSSI ≤ 此值连续 3 样本→判定走远并上锁", Thresholds.LOCK_FIRE, i4);

        this.tvDerived = new TextView(this);
        this.tvDerived.setTextSize(12.0f);
        this.tvDerived.setTextColor(0xFF888888);
        this.tvDerived.setPadding(0, i4, 0, 0);
        linearLayout.addView(this.tvDerived, new LinearLayout.LayoutParams(-1, -2));
        refreshDerivedHint();

        LinearLayout rowBtn = new LinearLayout(this);
        rowBtn.setOrientation(0);
        Button btnSave = new Button(this);
        btnSave.setText("保存阈值");
        btnSave.setOnClickListener(new View.OnClickListener() {@Override // android.view.View.OnClickListener
            public void onClick(View view) {
                SettingsActivity.this.saveThresholds();
            }
        });
        rowBtn.addView(btnSave, new LinearLayout.LayoutParams(0, -2, 1.0f));
        Button btnReset = new Button(this);
        btnReset.setText("恢复默认");
        btnReset.setOnClickListener(new View.OnClickListener() {@Override // android.view.View.OnClickListener
            public void onClick(View view) {
                SettingsActivity.this.resetThresholds();
            }
        });
        rowBtn.addView(btnReset, new LinearLayout.LayoutParams(0, -2, 1.0f));
        linearLayout.addView(rowBtn, new LinearLayout.LayoutParams(-1, -2));

        // ===== 开关项 =====
        boolean z2 = this.sp.getBoolean(BleWatcher.KEY_USE_PENDING_SCAN, false);
        Switch r9 = new Switch(this);
        r9.setChecked(z2);
        r9.setText("PendingIntent 扫描模式（息屏保活试验项）");
        r9.setTextSize(15.0f);
        r9.setPadding(0, i, 0, 0);
        linearLayout.addView(r9, new LinearLayout.LayoutParams(-1, -2));
        r9.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {@Override // android.widget.CompoundButton.OnCheckedChangeListener
            public void onCheckedChanged(CompoundButton compoundButton, boolean z3) {
                try {
                    SettingsActivity.this.sp.edit().putBoolean(BleWatcher.KEY_USE_PENDING_SCAN, z3).apply();
                    Trace.i("UI: use_pending_scan -> " + z3);
                    BleWatcher bleWatcher = BleWatcher.INSTANCE;
                    if (bleWatcher != null) {
                        bleWatcher.applyMode(z3);
                    } else {
                        Trace.w("UI: use_pending_scan saved, no BleWatcher yet (applies on next start)");
                    }
                    Toast.makeText(SettingsActivity.this, z3 ? "已开启：扫描改为 PendingIntent 投递" : "已关闭：扫描退回回调式", Toast.LENGTH_SHORT).show();
                } catch (Throwable th) {
                    Trace.w("UI: save use_pending_scan failed: " + th);
                }
            }
        });
        TextView textView3 = new TextView(this);
        textView3.setText("试验项：开启后熄屏仍靠系统批量投递扫描结果；若扫描无声，关掉它即可回退");
        textView3.setTextSize(12.0f);
        textView3.setTextColor(0xFF888888);
        textView3.setPadding(0, i2, 0, 0);
        linearLayout.addView(textView3, new LinearLayout.LayoutParams(-1, -2));

        boolean keep = this.sp.getBoolean(GuardFsm.KEY_KEEP_APP_ALIVE, true);
        Switch swKeep = new Switch(this);
        swKeep.setChecked(keep);
        swKeep.setText("车控 App 常驻内存（不释放，默认开）");
        swKeep.setTextSize(15.0f);
        swKeep.setPadding(0, i, 0, 0);
        linearLayout.addView(swKeep, new LinearLayout.LayoutParams(-1, -2));
        swKeep.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {@Override // android.widget.CompoundButton.OnCheckedChangeListener
            public void onCheckedChanged(CompoundButton compoundButton, boolean z3) {
                try {
                    SettingsActivity.this.sp.edit().putBoolean(GuardFsm.KEY_KEEP_APP_ALIVE, z3).apply();
                    Trace.i("UI: keep_app_alive -> " + z3);
                    Toast.makeText(SettingsActivity.this, z3 ? "已开启：用完不释放车控 App（下次拉起只解冻）" : "已关闭：用完释放（下次冷启动 4~9 秒）", Toast.LENGTH_SHORT).show();
                } catch (Throwable th) {
                    Trace.w("UI: save keep_app_alive failed: " + th);
                }
            }
        });
        TextView textViewKeep = new TextView(this);
        textViewKeep.setText("开启后 episode 结束不再停掉车控 App 桥接服务，进程留在内存由系统冻结/省电策略托管；下次拉起只需解冻（约 0.2 秒），避免冷启动慢。立即生效。");
        textViewKeep.setTextSize(12.0f);
        textViewKeep.setTextColor(0xFF888888);
        textViewKeep.setPadding(0, i2, 0, 0);
        linearLayout.addView(textViewKeep, new LinearLayout.LayoutParams(-1, -2));

        Button button = new Button(this);
        button.setText("运行自检");
        button.setOnClickListener(new View.OnClickListener() {@Override // android.view.View.OnClickListener
            public void onClick(View view) {
                try {
                    SettingsActivity.this.startActivity(new Intent(SettingsActivity.this, (Class<?>) SelfCheckActivity.class));
                    Trace.i("UI: open SelfCheckActivity");
                } catch (Throwable th) {
                    Trace.w("UI: open SelfCheckActivity failed: " + th);
                }
            }
        });
        linearLayout.addView(button, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scrollView = new ScrollView(this);
        scrollView.addView(linearLayout, new ScrollView.LayoutParams(-1, -2));
        setContentView(scrollView);
    }

    private void refreshDerivedHint() {
        this.tvDerived.setText("自动联动：走远预备 = 离开上锁 + " + Thresholds.OFFSET_LOCK_PREP + " = " + Thresholds.LOCK_PREP
                + "；提前拉起 = 靠近解锁 " + Thresholds.OFFSET_PULL_ABS + " = " + Thresholds.PULL_ABS
                + "；解锁预备 = 靠近解锁 " + Thresholds.OFFSET_UNLOCK_PREP + " = " + Thresholds.UNLOCK_PREP
                + "；迟滞退出 = " + Thresholds.UNLOCK_DROP);
    }

    private EditText addThresholdRow(LinearLayout parent, String label, int value, int padTop) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(13.0f);
        tv.setPadding(0, padTop, 0, 0);
        parent.addView(tv, new LinearLayout.LayoutParams(-1, -2));
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
        et.setSingleLine(true);
        et.setTextSize(16.0f);
        et.setText(String.valueOf(value));
        parent.addView(et, new LinearLayout.LayoutParams(-1, -2));
        return et;
    }

    private void saveThresholds() {
        try {
            int u = parse(etUnlock);
            int l = parse(etLock);
            if (u == Integer.MIN_VALUE || l == Integer.MIN_VALUE) {
                Toast.makeText(this, "阈值必须是整数（如 -75）", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!Thresholds.validAnchors(u, l)) {
                Toast.makeText(this, "阈值不合法：需在 -100~-30 且满足 靠近-17 ≤ 离开 ≤ 靠近-7（默认 -75 时 离开取 -92~-82）", Toast.LENGTH_LONG).show();
                return;
            }
            this.sp.edit()
                    .putInt(Thresholds.KEY_UNLOCK_FIRE, u)
                    .putInt(Thresholds.KEY_LOCK_FIRE, l)
                    .remove(Thresholds.KEY_OLD_LOCK_PREP)
                    .remove(Thresholds.KEY_OLD_PULL_ABS)
                    .apply();
            Thresholds.load(this);
            refreshDerivedHint();
            Trace.i("UI: thresholds saved unlock=" + u + " lock=" + l);
            Toast.makeText(this, "已保存并生效", Toast.LENGTH_SHORT).show();
        } catch (Throwable th) {
            Trace.w("UI: save thresholds failed: " + th);
            Toast.makeText(this, "保存失败：" + th, Toast.LENGTH_SHORT).show();
        }
    }

    private void resetThresholds() {
        try {
            this.sp.edit()
                    .putInt(Thresholds.KEY_UNLOCK_FIRE, Thresholds.DEF_UNLOCK_FIRE)
                    .putInt(Thresholds.KEY_LOCK_FIRE, Thresholds.DEF_LOCK_FIRE)
                    .remove(Thresholds.KEY_OLD_LOCK_PREP)
                    .remove(Thresholds.KEY_OLD_PULL_ABS)
                    .apply();
            Thresholds.load(this);
            etUnlock.setText(String.valueOf(Thresholds.DEF_UNLOCK_FIRE));
            etLock.setText(String.valueOf(Thresholds.DEF_LOCK_FIRE));
            refreshDerivedHint();
            Trace.i("UI: thresholds reset to defaults");
            Toast.makeText(this, "已恢复默认阈值", Toast.LENGTH_SHORT).show();
        } catch (Throwable th) {
            Trace.w("UI: reset thresholds failed: " + th);
        }
    }

    private static int parse(EditText et) {
        try {
            String s = et.getText() == null ? "" : et.getText().toString().trim();
            return Integer.parseInt(s);
        } catch (Throwable th) {
            return Integer.MIN_VALUE;
        }
    }
}
