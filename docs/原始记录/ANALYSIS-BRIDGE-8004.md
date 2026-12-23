# R13 桥接补丁静态分析：8004 扫描 / 日志 / 8006 / 8008 / FGS（只读）

分析对象：`exp/bridge2/BYDBridge2-R13-signed.apk`（包内 `classes2.dex` sha256 `ebef83d8…` 与
`exp/bridge2/build/dex/classes2.dex` 完全一致 → **`exp/bridge2/src` 即 R13 源码**）。
另用 jadx 反编译 R12/R13 的 `classes2.dex` 核对（`evidence/pm/work/ble_batt/runs/tmp_bridge_decomp/out_r12|out_r13/`）。

## 0. 结论速览

- 8004 = **空 `ScanFilter`（全匹配）+ `SCAN_MODE_LOW_LATENCY` + reportDelay=0 + 最长 40 s** 的持续扫描；
  每一条扫描结果（**不分 MAC、不限流**）都打一条 `Log.i`（TAG=`BYDBRIDGE`，`scan rssi=… age=… mac=…`）。
  无 Toast、无震动、无逐条广播。逐条日志是刷屏与 CPU 的主嫌之一，扫描模式（LOW_LATENCY 100% 占空比）是另一个。
- R13 新增 **8008 心跳：BridgeFgService 每 2 s 向 `com.byd.guard` 发一次广播**（并每次做 4 次反射），
  即使守候端没发 8004 也会常醒两个进程 —— 也是 R13 的固定 CPU/唤醒开销。
- 日志无开关/无级别判断，**不能靠设置或 logcat 关闭**；降日志/改扫描模式/改心跳周期都必须改源码并重打 APK（R14）。
  若不想重打 APK：只能从守候端侧少发 8004/8006，或发 `cmd=8003` 停掉 FGS（同时停掉 8008 心跳）。

## 1. 8004 处理流程（`src/com/byd/bridge/GuardBridge.java`）

| 项 | 值 | 位置 |
|---|---|---|
| 入口 | `handle()` → `startScanConnect()`：独立线程 `BYDBRIDGE-scan`，忙则回 `scan_busy` | :322-326, :596-613 |
| 目标 MAC | 硬编码 `XX:XX:XX:XX:XX:XX`（静态随机地址，不能走系统 ScanFilter 地址匹配） | :70 |
| 过滤 | `Collections.singletonList(new ScanFilter.Builder().build())` 单个**空 filter=全匹配** | :662 |
| 设置 | `SCAN_MODE_LOW_LATENCY`(2)、`setReportDelay(0)`；未设 callbackType/matchMode/numOfMatches | :663-666 |
| 时长 | `SCAN_MAX_MS=40000`，循环 `sleep(150)` 等停；`requestConnect` 返回 true / `onScanFailed` / 异常才提前停 | :72, :676-685 |
| 逐条回调 | `onScanResult`/`onBatchScanResults` → `onHit()`：**先无条件 `Log.i`**，再按 MAC 比对；非目标 MAC 到此为止 | :640-653, :707-716 |
| 命中目标 MAC | 最多 `MAX_TRY=3` 次 `requestConnect()`（`newDirectConnect(dev,false,rssi)` → `BtKeyService.requestConnect`），`age>FRESH_MS=3000` 丢弃；成功一次即停 | :74-76, :718-727, :731-757 |
| 广播/回执 | 启动时 `result(8004,true,"scan_started")` 一条；结束时 `resultEx(8004, ok="requestConnect".equals(reason), …)` 一条 | :668, :694 |
| Toast/震动/通知 | **均无**（整个类没有 Toast/Vibrator/Notification 调用） | — |

说明：空 ScanFilter 是有意为之 —— 系统把它当 filtered scan，息屏不被挂起（R4 实测记录见 `exp/bridge2/README.md`）；
LOW_LATENCY 是 100% 占空比连续扫描，周边所有 BLE 广播都会回调到 `onScanResult`，所以日志量与周边设备数成正比
（观测 04:37:40 半秒 12 条 ≈ 24 条/s 与此吻合）。

## 2. `scan rssi=…` 日志来源与频率上限

- 唯一来源：`GuardBridge.onHit()` 的 `Log.i(TAG, "scan rssi=" + rssi + " age=" + age + " mac=" + mac)`（GuardBridge.java:714），
  TAG=`BYDBRIDGE`（:55），级别 **INFO**，每次回调必打，**无节流、无去重、无非目标 MAC 抑制、无开关/调试标志**。
- 频率上限 = 系统 ScanCallback 回调频率（LOW_LATENCY + reportDelay=0 时每条广播一次，几十条/s 量级），桥接侧不设上限。
  一条日志还附带 `getAddress()` 字符串分配 + 拼接 + logd 写入，属于每结果固定开销。
- 同批还有：启动/结束各 1 条 `scan start/stop …`、命中目标最多 3 组 `reqConnect ok=… try=… age=…`。
- **不可在运行期关闭**：R13 无 `BuildConfig`/系统属性/extra 控制日志级别。可被外部看见的只有 logcat；不重打 APK 无法降级。

## 3. 8006 / 8008 / FGS 通知

### 8006（读连接态 GATT 链路 RSSI，GuardBridge.java:909-1205）
- 桥接侧入口 `readLinkRssi()`：节流 `RSSI_THROTTLE_MS=1000`（1 s 内重复请求直接回缓存值）；未节流时依次试三条反射源，
  第一条可用即停：① `com.byd.ble.rssi.c`（仅当官方 `isMonitoring=true` 才 `requestSingleRssiRead()`，不会主动开监控）
  ② `BtKeyBleManger.readRssiPublic()`（Nordic `readRssi().with(cb).enqueue()`，未连接则跳过）
  ③ `com.byd.ble.baseble.core.c` 私有 `bluetoothGatt.readRemoteRssi()`。
- 触发后最多等 `RSSI_WAIT_MS=1500`，**每 50 ms 轮询一次** `sLastRssiAt`（:954-960）；结果回调 `RssiHandler` 每次 `Log.i("rssi src=… rssi=…")`（:1592）。
- 实际频率由守候端决定：`exp/guard_v3/src/com/byd/guard/GuardFsm.java:688-730` 的 `linkPoll` 每 `LINK_POLL_MS=1000 ms` 发一次 8006
  （仅当 `hbConnected()` 为真或链路 10 s 内刚成功）。另注意 `GuardBridge.onReceive` 对**每条广播都 `new Thread("BYDBRIDGE-dispatch")` + `goAsync()`**（:137-154），
  8006 的接收线程会阻塞到拿到结果或 1.5 s 超时，与 1 s 轮询叠加时可能短暂堆叠线程。

### 8008 心跳（R13 新增）
- `BridgeFgService.onCreate()` 在 `startForeground()` 之后启动守护线程 `BYDBRIDGE-hb`：**先立即发一次、之后每 2000 ms** 调
  `GuardBridge.sendHeartbeat()`（BridgeFgService.java:57-68）；`onDestroy` 置 `hbRun=false` 并 interrupt（:77-86）。
- `sendHeartbeat()`（GuardBridge.java:870-888）：`readTriple()` 每次重新 `Class.forName`+`getInstance`+3 个反射调用，然后
  `sendBroadcast` 到 `com.byd.guard`（显式 setPackage），带 `cmd=8008/connected/ready/success/lock/lockAge/t`。
- 即：**只要 FGS 活着，每 2 s 唤醒一次守候端进程**（守候端 `BridgeClient.onResult` 还会写 `Trace.i("Bridge: <- cmd=heartbeat …")`）。
  与 8004 无关，是常驻开销；R13 在 04:37:33 拉起 FGS 后心跳立即开始。

### FGS 通知（BridgeFgService.java:17-55，manifest）
- 渠道 id `byd_bridge_fg`，名「钥匙守候」，`NotificationManager.IMPORTANCE_LOW`，`setShowBadge(false)`（:33-39）；
  通知 `startForeground(8002, n)`，标题「钥匙守候」/内容「保持连接就绪」/`setOngoing(true)`/`setShowWhen(false)`/图标 `stat_sys_data_bluetooth`（:44-50）。
- IMPORTANCE_LOW 本身即**无声音、不弹横幅、不亮屏**，已是 FGS 可用的最低可见档；未显式 `setSound(null)`/`setVibrate(null)`（对 LOW 无影响）。
  渠道重要性创建后 App 不可再下调（只能用户在系统设置里改）；改渠道代码只对全新安装/清数据生效。
- manifest：`<service android:name="com.byd.bridge.BridgeFgService" exported="true" foregroundServiceType="16"(connectedDevice)>`
  （R12 build.sh 注释与 README 写 exported=false，实际产物为 **true**）；新增权限 `POST_NOTIFICATIONS`、`FOREGROUND_SERVICE_CONNECTED_DEVICE`（`FOREGROUND_SERVICE` 原包已有）。
- `onStartCommand` 返回 `START_STICKY`。

## 4. 降 CPU / 降日志的改点与风险

必须重打桥接 APK（R14：改 `exp/bridge2/src` → `build.sh`，同证书 `CN=BYD Test`，`install -r` 可原地覆盖保数据）。
不重打 APK 的替代：守候端侧减少/停发 8004、拉长 8006 轮询，或发 `cmd=8003` 停 FGS+心跳。

| # | 改点（文件:行） | 做法 | 风险 / 回归面 |
|---|---|---|---|
| 1 | `GuardBridge.onHit` :714 | `Log.i`→`Log.d`，或仅目标 MAC 命中才打，或加 1 s 节流 | **零行为风险**；只影响 logcat。首选。 |
| 2 | `RssiHandler.invoke` :1592 | 同上降为 `Log.d`/节流 | 零行为风险 |
| 3 | `runScanConnect` :663-666 | `SCAN_MODE_LOW_LATENCY`→`BALANCED`(1)/`LOW_POWER`(0)，或 `setReportDelay(300~500)` 批处理 | 只影响 8004：息屏 filtered scan 低占空比下发现延迟/成功率可能下降（R4 已证息屏挂起敏感），需真机回归；`reportDelay` 过大可能触碰 `FRESH_MS=3000` |
| 4 | `runScanConnect` :676-686 | 目标 MAC 连续命中 N 次或 `readTriple()` 已 `connected=true` 即提前 `stopScan` | 只影响 8004，降低最长 40 s 的扫描尾巴；需避免车还没 ready 就停 |
| 5 | `requestConnect` 路径 | 目标 MAC 的 `requestConnect` 失败后加退避（如 ≥1 s 再试） | 只影响 8004 重试节奏，最多 3 次，影响小 |
| 6 | `BridgeFgService` :62 / `GuardBridge.sendHeartbeat` :870-888 | 周期 2000→3000 ms；反射句柄缓存为 static | **涉及守候端协议**：当前守候端 `Thresholds.HB_DEAD_MS=6000`（guard_v3 v12b39），周期须留余量（建议 ≤3 s）；改大可能被误判心跳死亡触发 FSM 中止。需与设备上守候端版本一起确认。 |
| 7 | 通知渠道 :34-39 | 已是 IMPORTANCE_LOW，无更静默空间（除非用户在系统里关该渠道通知） | 仅外观 |

不影响项：9001/9002（就绪门禁 + `onSendBtKeyCmd`）、8001、8002/8003、8005、8007、ping(0) 逻辑均独立于 8004 分支；
1–5 改动不触碰任何官方车控/官方 BLE 代码（全反射旁路），官方 App 车控功能无回归面。真正有回归风险的是 #3（息屏扫描能力）与 #6（与守候端心跳超时的耦合）。

## 5. R13 vs R12 差异（已核对两个 APK 的 dex）

- `classes.dex` 相同（sha256 `a8354818…`，官方原 dex 未动）；APK 条目数均 15247；manifest 无差异（FGS 声明/权限是 R12 加的，见 `build.sh` 头注释）。
- `classes2.dex`：R12 39896 B → R13 40852 B，jadx 反编译逐行 diff **仅两处**：
  1. `BridgeFgService`：新增字段 `hbRun/hbThread`；`onCreate` 末尾启动 `BYDBRIDGE-hb` 线程（立刻发 + `Thread.sleep(2000L)` 循环调 `GuardBridge.sendHeartbeat`）；`onDestroy` 停线程；
  2. `GuardBridge`：新增 `static void sendHeartbeat(Context)`（组 `cmd=8008` 广播到 `com.byd.guard`，带 connected/ready/success/lock/lockAge/t）。
- 即 R13 = R12 + 8008 心跳保活；8004/8006/9001/9002 等逻辑与 R12 完全一致。
