# OHPD / BgDetect 规则分析（OnePlus 3T OxygenOS 9，services.jar 反编译）

- 材料 A：`runs/tmp_services/OHPD.java`（jadx 默认模式，可读部分）
- 材料 B：`OHPD_fallback.java`（同 dex `classes.dex`、`jadx -m fallback --single-class com.android.server.am.OnePlusHighPowerDetector`，原始指令，~18.9k 行；本机路径 `c:\Users\63219\WorkBuddy\spaces\2026_11_24_19-26-47\tmp\ohpd\OHPD_fallback.java`）。
  `handleMyMessage`、`checkExcessiveCpuUsageLocked`、`getBgPowerHungryList` 三个方法在 OHPD.java 里是 `throw UnsupportedOperationException`（OHPD.java:716-722, 2830-2836, 16510），**全部判定逻辑都在 `checkExcessiveCpuUsageLocked` 里**，下文用 `FB:行` 指 fallback 文件行号。
- 辅助：`AMS.java:3220-3320`（`curCpuTimeBgMonitor` 累加 / begin/do/finishCpuStatistics）、`AMS.java:23180-23190`（前台↔后台切换时重置基线）。
- 注释：`FB` = `OHPD_fallback.java`；`OHPD` = `OHPD.java`。

---

## 1. usage 的口径（Q1）

| 项 | 结论 | 证据 |
|---|---|---|
| CPU 时间来源 | AMS `updateCpuStatsNow()` 里遍历 `ProcessCpuTracker`，对 `stats.working` 的进程 `ProcessRecord.curCpuTimeBgMonitor += stats.rel_utime + stats.rel_stime`（单调累加计数器，单位 ms，AOSP 中 rel_* 已由 jiffies×1000/USER_HZ 换算成 ms） | AMS.java:3244；FB:2105-2106 先 `mAms.updateCpuStatsNow()` |
| 窗口 | `r7 = uptimeMillis() - mLastCpuCheckUptime[level]`，即"上一次同 level 检查时刻→现在"。四个 level 各自独立时间戳 `mLastCpuCheckUptime[4]` | FB:2086, 2145-2150, 2455-2456 |
| 归一公式 | `usage = 100 * (curCpuTimeBgMonitor - lastCpuTimeBgMonitor[level]) / r7`，r7 为 ms → **单核百分比：100 = 占满 1 个核**（8 核全开最多 800） | FB:2711-2719（gms 示例）、FB:3136-3164；cputrack.log 实测 55110ms/172761ms≈31 与日志 `usage 31` 一致（bgdetect.md A3） |
| 基线更新 | 检查末尾 `updateProcUsg()` 把 `lastCpuTimeBgMonitor[level]=curCpuTimeBgMonitor`（并记 rx/tx 字节基线） | FB:4533, 18798-18815 |
| 进程状态切换 | 进程由"重要"(setProcState<9) 变为"非重要"(>=9) 时，AMS 把 4 个 level 的 `lastCpuTimeBgMonitor[i]` 全部重置为当前值（离开前台后重新计） | AMS.java:23180-23189 |
| `during 300069` | 不是 OHPD 的日志串（dex 里无 ` during ` 对应 BgDetect 格式，OHPD 只在 forked 路径输出 `) ... during `）。推断是 `[BgDetect]forked proc <name>(pid : X uid: Y) <usage> during <fork时间/时长>` 类日志由同 dex 其他 OnePlus 类打印，与 300069ms≈300s 的窗口一致；**具体字段未确认** | dex 字符串扫描；FB:6621-6639 |
| `total usage` | **同 uid 多进程合计**：主循环里"未被单独命中"的进程（usage 不落在本 level 区间，或被 lastFg 等豁免）把各自 usage 按 uid 累加到 `ArrayMap<uid,Integer>`，另记 `uid→AppInfo(pkgName,pid,info_uid)`；随后遍历该表，`uid 合计 ∈ [MIN[level], MAX[level])` 即当成一个"整体超标" | FB:4449-4530（累加+日志 `accumulate usage X from procName .. to uid Y`），FB:8804-8859（遍历+`uid N pkgName P usage U`），FB:8887-8894（区间判断） |
| 04:37:43 实例 | guard 单进程 74%（≥20 直接命中进程级）；caranywhere 主进程 + `:tools` 各自 <20 未单独命中，合计 31%（≥20）命中 uid 级 | 见 §7 |

## 2. level 0/1/2/3 阈值区间与动作（Q2）

阈值表（静态初值，开机后会被 OnlineConfig 覆盖）：`MIN=[20,15,10,20]`、`MAX=[1000,20,15,1000]`（OHPD.java:395-396；OnlineConfig 同值见 logcat）。
检查区间：**`MIN[level] <= usage < MAX[level]`** 才算命中（FB:4296-4306；日志 `catch level=L MIN<=usage<MAX` FB:4324-4346）。

| level | 触发区间（单核%） | 采样窗口 / 周期 | 命中后动作（按代码） | 证据 |
|---|---|---|---|---|
| 0 | [20, 1000) | 首次开机+300s，之后每 300s；最小 180s | **直接强杀**：`forceStopPackage(pkg, userId)`（日志 `[BgDetect]force stop <pkg> (uid) level 0` / `[BgDetect] total usage N over thold, force stop <pkg> (uid) level 0`）。仅两类例外走 `ProcessRecord.kill()`：包名在 `level0KillList` 资源数组、或等于当前输入法包名（日志 `[BgDetect] kill <proc> due to abnormally busy`）。另一例外：pkg+userId 已在"高耗电通知集合"里 → 只通知不杀（见 §3 末尾注） | FB:7453-7568, 7615-7630, 8938-8971, 9009-9058, 7240-7319 |
| 1 | [15, 20) | 300s / 300s | 只提醒：`addToMap(mHighPowerPkgMap)` + `notifyBgDetectIfNecessary(pkg,pid,uid,"lru_high",1)` → 通知渠道 `OP_HP_NOTIFICATION`；不杀 | FB:7778-7799, 7819-7851；OHPD.java:130, 1789, 1855 |
| 2 | [10, 15) | 600s / 600s | 只记账：`addToMap(mMediumPowerPkgMap)`（供 设置→电池 高耗电列表 `getBgPowerHungryList` 展示）；不杀、不单独发通知 | FB:7898-7946；OHPD.java:3160-3177 |
| 3 | [20, 1000) | 1200s / 1200s | `app.kill("[BgDetect] kill <proc> (uid) level 3", true)`（杀进程不 force-stop）；跳过：uid 在 skipMap、`isProviderBoundByFG`（被前台进程 bind 的 provider）、或已在通知集合 | FB:7948-7980；OHPD.java:2863-2882 |

- `mKillMechanism` 只在"uid 已在 skipMap"分支里起作用：level3 且 `checkSmallAdjKillList`（`killProcList` 资源数组）或 level0 且 `checkQuickSmallAdjKillList`（写死 `com.google.android.gms.persistent`，OHPD.java:514-515）→ 若未被前台 service 绑定则 `app.kill(... due to abnormally busy)`；否则仅记 skip（FB:6961-7106）。**普通 level-0 forceStop 不依赖 mKillMechanism**。
- "total usage / kill / force stop" 两条路径都只在 level 0 做：`over thold, kill` 是 `mAms.killUid(appId, userId)`（level0KillList/输入法）；`over thold, force stop` 是 `forceStopPackage(pkg, userId)`（FB:9037-9082）。
- 另有电量骤降(PowerDrain, level0 且 电量掉 1% 落在 300s 内 或 温度≥44℃) 的 `[BgDetect][PD] total usage ... force stop/kill` 变体（OHPD.java:582-600, FB:2371-2396, 10440-10590），本次日志未触发。
- 提醒只有 level 1 通知与"跳过时给 huge 候选发通知"（`skip lru_huge`/`accu_huge`/`lru_huge`，type 0）；**level 0 没有"先提醒后杀"的预热流程**，第一次命中即强杀。

## 3. 跳过/豁免条件（Q3，按代码顺序）

进程级 `skipCheck → skipCheckInner(app, uptime, level, reason, isBatteryDrain, lastFGThold, highUsedPkgList, forlightidle=false)`（OHPD.java:3246-3316，FB:15222-15475）：

1. `isProcInWhiteList`：`whiteAppListSet.contains(info.packageName)`（OHPD.java:3400-3407）→ skip `white list pkg`。来源=资源数组 84017159 + OnlineConfig `backgroundprocess_detection_app_whitelist`（OHPD.java:510, 3697-3702）。
2. `isProcInBlackExList`（资源 84017154）→ 不豁免，直接放行去判定（FB:15285）。
3. **small adj**：`!checkSmallAdjKillList(app) && !isProcInBlackList(app) && level<=2 && curAdj<=400 && curAdj!=200` → skip `small adj`。**curAdj==200（前台服务/perceptible）被显式排除在豁免之外**（FB:15289-15307）。
4. `!checkSmallAdjKillList && isImportantProc`（`com.android*`/`com.google.android.*`/`gmsMonitorList` 等系统包，OHPD.java:3226-3234，FB:13672-13712）→ skip `important proc`。
5. **lastFgTime 5 分钟**：`lastFgTime!=0 && uptime-lastFgTime < lastFGTimeThold` → skip `just switch to bg`；默认 `APP_LAST_FOREGROUND_TIME_THRESHOLD=300000ms`；PowerDrain 时改用 `getPDLastFGTimeThold()`（亮屏 1800000ms，灭屏 `Constants.LIST_COMPLETE_TIMEOUT_MS` 值未知）（OHPD.java:380, 382-383, 3215-3217；FB:15319-15347）。
6. level0 且 `isAppBusyLongTime(app)`（lastSkipTime 距今 ≥ `APP_CONT_BUSY_TIME_THOLD`=20min）→ 不再因"联系人 provider / 网络流量"豁免（FB:15349-15368；OHPD.java:385, 3219-3224）。
7. **lastContactProvider 5 分钟**：`APP_LAST_CONTACT_PROVIDER_TIME_THRESHOLD=300000` → skip（FB:15370-15400）。
8. **网络流量**：uid rx 或 tx 增量 > `BG_DETECTION_NETWORK_USAGE_THRESHOLD`（20971520 ≈ 20MB）→ skip（FB:15401-15474；OHPD.java:397）。

其它豁免/前置过滤（`checkExcessiveCpuUsageLocked` 内）：
- **needCheckProc**：level 0/1/2 只有 `setProcState == 3`（FOREGROUND_SERVICE）或 `== 9` 或 `>= 13`（cached 等）才进入判定；`0,1,2,4..8,10..12`（persistent/top/前台/可见等）直接跳过（仅累计计入 uid 总量）。level 3 反过来只查 `>=13` 或 `3,4,5,6,9`（OHPD.java:1976-1987，FB:18482-18532）。若 `needCheckProc==false` 但 `checkBlackList`(84017155)/`checkSmallAdjKillList`(84017157)/`checkBlackExList`/`checkInputAppList`（当前输入法且 setProcState==6）命中，仍会强制进入判定（FB:3672-3696）。
- **系统标志**：`hasSystemFlagNotIsolated`（FLAG_SYSTEM/PERSISTENT 等）、`gmsMonitorList`（84017156）→ 只计 skip（FB:2581-2603）。
- **可见窗口/音频**：`WMS.getVisibleWindowUids()` 的 uid、`AudioManager` 活跃播放 uid → uid 进 skipMap `has visible window` / `audio active`（FB:2229-2230, 5057-5315）。**uid 级 total usage 路径同样查 skipMap**（FB:8896-8916），所以车控 App 若正被前台可见界面或音频占用也会豁免。
- **拦截器**：`isProviderBoundByFG` 只在 level3 的 kill 分支用（FB:7951）。
- **灭屏/亮屏**：`mIsScreenOn` 只影响 ①PowerDrain 的 lastFg 阈值 ②`skip lru_huge` 通知分支（亮屏用 300s lastFg 判、灭屏走另一分支）（FB:5419-5452）③日志；**亮屏照样每 5 分钟做 level0 检查并强杀**。
- **充电 / 省电模式 / 电池优化白名单 / AppOps / Doze 白名单**：整个类里**没有任何读取**（grep `isIgnoringBatteryOptimizations|AppOps|RUN_ANY_IN_BACKGROUND|DeviceIdle|PowerManager|isPowerSave|Charging` 无命中；只读 `Settings.System "doze_mode_policy"` 用于 light-idle/BGC 分支，FB:17177-17199）。`OnePlusAppBootManager`（自启动管理）也不参与判定。
- 因此**用户可在系统设置里操作的豁免入口对 BgDetect 均无效**：电池优化"不优化"、Doze 白名单、自启动管理、应用详情"省电策略"都不改变上述代码路径；唯一白名单是只读的在线配置/资源数组（用户不可设，见 bgdetect.md A4）。

**为什么前台服务（adj 200）仍被杀**：①small adj 豁免显式排除 `curAdj==200`；②needCheckProc 把 `setProcState==3`（FGS）列为**重点检查对象**；③lastFgTime 只在 Activity 进前台时刷新，FGS 不刷新它；④`isImportantProc` 只认 com.android*/com.google.android*/gms 列表。→ FGS 不但不豁免，反而是 level0 的主目标。

> 注（推断）：level0 命中后、`forceStopPackage` 之前会先判 `mCurNotifyHighPkgKeySet`（或 `mCurNotifyPkgKeySet`）`.contains(pkg + userId)`（FB:7229-7239、8925-8926）。该集合元素格式为 `pkg+userId`，正是通知记录集合（FB:17478-17480、17785-17787）；命中则只 `addToMap(mHugePowerPkgMap)+notifyBgDetectIfNecessary(type 0)`，不强杀。集合字段的精确对应关系（High/Medium）未 100% 确认，但**guard/caranywhere 当时不在其中**（否则日志会是 `notify level-0 pkg` 而非 `force stop`）。

## 4. 检查节奏（Q4）

- `startMonitor()` 一次性投递 4 条延迟消息 `CHECK_EXCESSIVE_CPU_DEFAULT/MSG1/MSG2/MSG3`，延迟=`CPU_CHECK_DELAY=[300000,300000,600000,1200000]`（OHPD.java:690-701, 388-393）。调用点不在本次反编译的 AMS/AppBoot 文件里（在 OpAms，未反编译）；logcat 证据（bgdetect.md A1）`13:20:51 level2 uptime:600010 / level0 uptime:300056 / level1 uptime:300033` 表明 **startMonitor 在开机时执行，level0/1 在 uptime≈300s 首查，level2 600s，level3 1200s**。
- 每次检查完成返回 0 → handler 在 `CPU_CHECK_DELAY[level]` 后再投同 level 消息（FB:17574-17602, 17807-17890）；`checkExcessiveCpuUsageLocked` 返回 -1（样本不足）时自己 `removeMessages(MODE_MSGS[level])` 并按 `minCheckDuration - elapsed + 3000ms` 重排（FB:2180-2216）。
- 样本窗口 `r7 = uptime - mLastCpuCheckUptime[level]`；小于 `duration`（level0=CPU_MIN_CHECK_DURATION=180000；level1=300000；level2=600000；level3=1200000）就记日志 `sample period is less than min check duration of level L` 并推迟（FB:2180-2217）。正常稳态：**level0 每 300s 一次、每次看最近 ~300s 的平均 CPU%；level1 同；level2 每 600s 看 600s；level3 每 1200s 看 1200s**。
- 检查在 `mAms` 锁内遍历 `mLruProcesses`（不依赖屏幕亮灭/Doze）；被杀后无"冷却期"概念——同一 App 若重新拉起，下一个 5 分钟检查点（最多 300s 后）仍按同规则重新评估。
- 本次 04:37:43 与节奏吻合：设备约 04:12:4x 重启（STATE §7.25 记 04:13:07 重启后拉起），level0 检查点 ≈ 04:17:4x / 04:22:4x / 04:27:4x / 04:32:4x / **04:37:43**（第 5 拍），窗口=04:32:43→04:37:43 的 5 分钟。

## 5. 开关与 forceStopPackage 语义（Q5）

- `mKillMechanism`：`init()` 读 `persist.sys.ohpd.kcheck`（OHPD.java:135, 522）；`registerReceiver()` 中 `mRegion.equalsIgnoreCase("CN")` 时 `setKillMechanismState(true)` 并写 `persist.sys.ohpd.kcheck=true`、`persist.sys.ohpd.flags|=1`（OHPD.java:605-611, 623-631）；非 CN 时按 SIM 国家（含 cn/in 才开，OHPD.java:634-649）。**只作用于 skipMap 内的快速 kill 分支**（§2）。
- 其它 persist 属性：`persist.sys.ohpd.enable`（默认 true，false 则构造即 return，OHPD.java:132, 472, 480-483）、`persist.sys.ohpd.debug`、`persist.sys.ohpd.flags`、`persist.sys.ohpd.threshold`（`updateCpuThreshold` 可把 4 级阈值改成任意值，OHPD.java:656-688）、`persist.sys.ohpd.debug.bg`（缩短各周期为 60/60/120/120s、阈值时间缩小，OHPD.java:191-192, 379-393）、`persist.sys.ohpd.onlineconfig`、`persist.sys.ohpd.idle_debug/bgc_debug/isolated/notify/...`；均为只读属性，当前 ROM 未设置即默认。
- `forceStopPackage(pkg,userId)`（OHPD.java:3086-3093，FB:13269-13285）= `mAms.forceStopPackage(pkg, userId)`，与 `am force-stop --user <userId>` 调用的同一个 AMS 方法：置 package stopped 标志（之后隐式广播/BOOT_COMPLETED 不再送达，直到用户显式启动）、杀该包全部进程、清 alarm/job、停服务。之后还调 `OnePlusAppBootManager.updateAppStopInfo/updatePowerFlag(0x8000)`（若 IN_USING）与 `postProcessOfForceStop`（清自身记录，FB:18533-18676）。`killUid`/`app.kill` 仅杀进程不进 stopped 态。

## 6. 可操作判据（Q6）

对常驻前台服务的守候端/桥接 App，**会被 level0 直接 force-stop 的条件**（全部满足）：
1. 主进程 `setProcState==3`（FGS）——满足；
2. 最近一个 level0 窗口（稳态 300s，最小 180s，即 ~~5 分钟~~）的平均单核 CPU：
   - **单进程 ≥ 20%**（`usage = 100*Δcpu_ms/Δ窗口ms`，100=1 核；20% ≈ 200ms CPU/秒 ≈ 每 5 分钟 60s CPU），或
   - **同 uid 多进程之和 ≥ 20%**（例：主 12% + :tools 8% = 20%）；
   （区间上限 1000%，实际不会触及）
3. 不命中任何豁免：不在 whiteAppListSet/OnlineConfig 白名单、不是 com.android*/gms 系、当前无可见窗口、过去 5 分钟没有 Activity 前台（lastFgTime）、过去 5 分钟没访问联系人 provider、窗口内流量 <20MB（rx 与 tx 分别判）、近 5 分钟未曾"被跳过"连续 20 分钟以上（影响 provider/网络豁免）。
→ 满足即在**下一拍（≤5 分钟）`forceStopPackage`**；[15,20) 仅通知，[10,15) 仅记账；20 分钟窗口平均 ≥20%（level3）另会 `app.kill` 单进程。
**推论**：持续平均 ≥20% 单核（哪怕只是 1 秒一次轮询的轻负载也易到 20~30%）挡不住；要长期存活必须把**任意 5 分钟滑动段**的平均 CPU 压到 20% 以下（含同 uid 所有子进程合计），而不是靠通知/白名单。占空比式扫描（例如 10 分钟里扫 2 分钟，其余 disarm）平均 74%→15% 量级以下才安全；STATE §7.26 的 15h 存活也是因为 10 分钟后 disarm 停扫，并非豁免。

## 7. 04:37:43 事件还原（对照日志）

1. 04:37:43 level0 检查（开机后第 5 拍）在 `mLruProcesses` 里扫到 guard：`curCpuTimeBgMonitor` 差值 / 300s ≈ **74%** ∈ [20,1000)，`setProcState==3` 通过 needCheckProc，5 项跳过均未命中 → 日志 `[BgDetect]detect excessive cpu on process com.byd.guard(pid : 8196) level 0 usage 74`（FB:4376-4394），pkg 不在通知集合 → `[BgDetect]force stop com.byd.guard (uid 10207) level 0` → `forceStopPackage("com.byd.guard", 0)`（FB:7548-7568）。
2. 同一拍，caranywhere 的 FGS 进程与 `:tools` 各自 usage <20（未单独命中）→ 记入 uid 10206 累计表；遍历累计表时合计 **31%** ∈ [20,1000)，uid 不在 skipMap → `[BgDetect] total usage 31 over thold, force stop com.byd.aeri.caranywhere (uid 10206) level 0` → `forceStopPackage(pkg, 0)`（FB:9037-9058）。
3. 两条路径都在 `checkExcessiveCpuUsageLocked(0, 180000)` 单次调用内先后执行，故两次 `Force stopping` 几乎同时（04:37:43）。

## 8. 未确认 / 未知

- `startMonitor()` 的调用点（OpAms 未反编译）；"开机即 startMonitor" 由 13:20:51 日志 uptime 推得，未见直接代码。
- 资源数组 84017154–84017159（white/black/blackEx/kill/gms/level0Kill）的实际包名内容未取（framework-res，本机无）。
- `r96`/`r11` 集合与 `mCurNotifyHighPkgKeySet`/`mCurNotifyPkgKeySet` 的精确对应（推断为通知 key 集合）；`r81` 推断为当前输入法包名。
- `during 300069` 的打印位置（不在 OHPD 本类；ohpd 内只有 forked 路径含 `during`）。
- `Constants.LIST_COMPLETE_TIMEOUT_MS` 数值（灭屏 PowerDrain 的 lastFg 阈值）。
- PowerDrain `[PD]` 分支细节（fallback 该段丢指令）；`checkLightIdleProcessKillLocked`（灭屏 light-idle 另一套杀法）与 `checkAbnBgKillLocked`（`[BGC]`，OP_FEATURE_BGC）未逐行分析——本次日志 tag 是 `BgDetect`，不涉及。
- `ProcessCpuTracker.rel_utime/rel_stime` 单位按 AOSP 视为 ms 当量；若为 jiffies 则 usage 会 ×10，但实测 74/31 与 `cputrack.log` 毫秒口径完全吻合，故按 ms。
- `needCheckProc` 的 `setProcState` 数值名称按 AOSP 9 常量（3=FOREGROUND_SERVICE、9=HEAVY_WEIGHT、13+=HOME/CACHED）。
