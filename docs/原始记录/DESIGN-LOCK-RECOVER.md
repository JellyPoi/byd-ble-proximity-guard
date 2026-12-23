# 上锁链（离车上锁）证据梳理与改进设计（2026-12-23）

状态源：`STATE.md §7.41`；日志：`runs/trace_1223.log`、`runs/lc_1223_guard.log`（logcat BYDGUARD 恢复，trace.log 已轮转）
代码：`exp/guard_v3/src/com/byd/guard/GuardFsm.java`（b50）、`exp/bridge2/src/com/byd/bridge/GuardBridge.java`（R14）
参照：`evidence/jadx-classes2/sources/com/alamri/proximity/`（MOD）

---

## 1. 今天失败链（16:32–16:36，b50 + R14，锚点 unlock=−70 lock=−78）

| 时间 | 事件 | 证据 |
|---|---|---|
| 16:28:55.85 | 解锁 #3 成功（9001 ok、ack ok）→ WATCH_FAR | trace |
| 16:29–16:32:47 | GATT 连着，链路 −58~−68（still near）；16:30:39 far−78 → stage2 −65 → abort | trace |
| **16:32:47.27** | **OHPD level0 usage 33 → force stop caranywhere（uid 10206）** | logcat OHPD / events am_kill |
| 16:32:48–50 | link poll no reply ×3；16:32:52 hb=false → GATT 断 | trace |
| 16:32:56.93 | `far confirmed (no advert 246208ms)` → stage1 → root OK 212ms → 16:32:58 NEAR-FAST −63 → cancel | trace（246208ms 为假数字：连接期扫描暂停 lastSeen 陈旧） |
| 16:33:08.42 | FAR −79 → stage1 → 16:33:12 NEAR −62 → cancel | trace |
| **16:34:39.55** | **LEAVING −77 → `lock pull started` → root OK 105ms** | trace |
| **16:34:47.78** | **`lock pull timeout (8231ms, cmd=0 ok=true c/r/s=false/false/false)` → kind=2 上锁未确认 → IDLE**；**9002 从未发出** | trace（最后一次 9002 是 16:13:45.80，成功） |
| 16:35:08–10 | connect→discover OK → 0.23s 后官方 `cancelOpen()`→`close()`（16:35:25/43 同） | BluetoothGatt 日志 |
| 16:35:56.552 | `[LightIdle][All finishing] kill caranywhere(19636)`（同毫秒 16:35:56.55 link connected） | events |
| 16:36:25.93 | 25 rounds no fresh reply → 放弃 9001 → FAIL_NOT_READY → COOLDOWN | trace |
| 16:37:37 | 车离开扫描范围（no advert 61s）→ session end → 不再上锁 | trace |

同型失败：16:16:50 `lock pull timeout (8344ms, c/r/s=false/false/false)`；12-22 03:59:43 同。
今天成功上锁仅 16:13:45.80（走 `far by link`，GATT 还连着 → lock pull 614ms connected → stage2 −83/−83/−81 → 9002 → lock=2）。

## 2. 当前上锁代码路径（b50）

```
unlock ack ok → WATCH_FAR（linkPoll 1s 8006；watchFarPoll 500ms）
  ├─ GATT 连着：far by link (3 样本 ≤LOCK_FIRE 且中位 ≤LOCK_FIRE)
  │     → beginLockPull（root am start，等 connected ≤8s）
  │     → connected 已真（约 0.5–0.7s）→ beginFarStage2（farLinkPoll 500ms，8006×3 ≤LOCK_FIRE）
  │     → issueLockNow（9002）→ lock verify（lock=2）→ IDLE
  └─ GATT 已断（心跳死/linkPoll 无回应）：
        watchFarPoll 走广播三行表：
          LEAVING（≤LOCK_PREP=−71 持续 3s）/ FAR 回调 / no advert ≥10s
        → beginLockPull：
             root am start（Launcher.launchBgPreferred）
             lockPullPoll 每 500ms：sendPing；看 lastWithin(3s).connected
             8s（LOCK_PULL_WAIT_MS=8000）未 connected → fireLockResult(2) kind=2 → IDLE
```
**缺口**：`beginLockPull` 全程**不发 8004**（只有 PREPARE/NEAR 会发，`onPrepare` 在 `unlockIssued==true` 时直接 return → WATCH_FAR 里不会触发 PREPARE）。
桥接只有收到 8004 才 `scan hit → reqConnect`；App 被 root 拉起后不会自己扫/连（R14 BridgeFgService onCreate 只起 8008 心跳线程）。
→ GATT 已断 + 广播判远时，8 秒里 `c/r/s=false/false/false` 是必然结果；等待时间再长也没用。

**8 秒起点**：`beginLockPull()` 里 `lockPullAt = elapsedRealtime()`；`lockPullPoll` 用 `now − lockPullAt < 8000` 继续、否则 timeout。即从“广播判远（far confirmed）那一刻”起算，同时开始 root 拉起 App。

## 3. 关键证据（汇总）

- **[实测]** 今日 3 次解锁成功（16:11:34、16:14:07、16:28:55）；上锁仅 16:13:45 一次成功。
- **[实测]** 系统杀 App（今天）：OHPD level3 16:15:15（usage 29）；OHPD level0 force-stop 16:27:47 / 16:32:47（usage 33）；LightIdle kill 16:35:56。
- **[实测]** 3T 官方 App 冷启动：reboot 压测 root→foreground started 4.4–8.9s；16:11 约 2.5s；16:34:52→8004 响应 4.4s。小米 13 冷启 6–8s（用户口径）。
- **[实测]** 12-22 04:18:47 官方 App 无 8004 自己连上（心跳 conn false→true）→ 官方 App 活着时有自连接能力；被 force-stop 后不自启（16:32:47–16:32:57 无进程）。
- **[实测]** 官方连接后 0.2s 自断（`cancelOpen`）：16:18 8 次（8 轮 8004 全此形态）、16:35 3 次；原因未定；16:28 成功那次无 cancel。
- **[实测]** 3T 电池优化 UI：路径 设置→电池优化（HighPowerApplicationsActivity）；BydGuard / 比亚迪 / BYD 控车 均为“优化电池使用”。临时切 BydGuard“不优化”→ `dumpsys deviceidle whitelist` 出现 `user,com.byd.guard,10207`；已改回（当前与测试前一致）。→ UI 开关 ↔ deviceidle 白名单同一件事。
- **[代码]** OHPD 不读 deviceidle 白名单：`isProcInWhiteList` 只用 `whiteAppListSet`（开机日志固定表：google/oneplus/导航/运动类，无 byd）；只引用 `DeviceIdleController.LIGHTIDLE_STATUS` 常量。→ “不优化”不豁免 OHPD。
- **[代码]** `OnePlusProcessManager.canSuspendUid` 的 `checkWhiteUid` 用 `IDeviceIdleController.getAppIdUserWhitelist()`（deviceidle 白名单）→ 命中 `SUSPEND_FAIL_NOTRY` → “不优化”能免 OEM 120s 冻结。**用户决定 3T 不做“不优化”测试，维持被省电策略管理的条件。**
- **[代码+文案]** MOD（com.alamri.proximity）：
  - `BydBridge.send` 仅 `ready()`（connected && ready && hasSuccess && 地址匹配）才调 `onSendBtKeyCmd`；
  - `ProximityPolicy`：FAR 确认 → `pending=LOCK, deadline=+12s`；`expire()` 过期 → `visitedNear=false`，不重试不重连；
  - 唯一 `requestConnect` 在 `prepareKey()`，条件 `approaching = armed && fresh && raw ≥ near−6`（默认 −81）；解锁后 armed=false，FAR（默认 −88）确认才 armed=true 且 raw 已 ≤ −88 → 离开方向不连；
  - `UiText.java`：“允许后台活动…**强行停止应用后，请重新打开比亚迪**”（help_hint）；“请打开比亚迪以恢复后台检测”（resume）。→ MOD 同样不处理 force-stop。
- **[代码]** 广播判远时 `no advert` 假数字：`BleWatcher.setLinkConnected(false)` 未重置 `lastSeenAt`；连接期扫描暂停 → lastSeen 陈旧（16:15:29 241847ms、16:32:56 246208ms）。

## 4. 设计原则

1. 9002 只能走 BLE（`BtKeyService.onSendBtKeyCmd`）；“能发出去的窗口”= 人/手机还在 BLE 范围。**越早触发越好**。
2. **断链要立刻治，而不是等走远才治**：最常见的断链原因是系统杀/冻 App（此时人还在车边、RSSI −60 左右）→ 应当检测到断链就立即拉起+8004 重连，恢复链路后继续 `far by link` 主路径（在还连着时确认 FAR → stage2 → 9002）。
3. 自然走远（没被杀）：链路 RSSI 会先穿过 LOCK_FIRE → `far by link`；只需阈值/抖动合理，不必等广播兜底。
4. 广播判远（LEAVING/FAR/no advert）只做**兜底**：lock pull 必须自己完成「拉起 → 8004 → 连接 → stage2」；等待预算按冷启时间定（3T 2.5–9s、小米 6–8s）。

## 5. 改动方案（建议 b51）

### P0：WATCH_FAR 断链自愈（新增）
- 检测（state==WATCH_FAR 且 started 且 !lockIssued）：
  - `bridge.isHeartbeatDead()`（>6s 无心跳），或
  - `linkPoll` 连续 no reply ≥2（或 hbConnected 由 true 变 false），或
  - 距上次 `lastLinkOkAt` 超过 ≤3s 且此前处于连接态。
- 动作：`root am start`（解冻/拉起）→ `bridge.sendConnect()`（8004）→ 每 2s 重试，直到 connected 或重试 8 次（30s 内），带退避；connected 后 linkPoll 自动恢复 8006 采样（现状：`hbConnected()&&!dead` 起、`lastLinkOkFresh` 维持）。
- 记录日志：`FSM: relink ...`（start/ok/fail/give up）。
- 效果（用今天日志推演）：16:32:47 被 OHPD 杀 → 16:32:48–50 即检出 → 拉起 19636（约 4s）→ 8004 → 连上 → 继续 8006 → 16:34:39 走远时 `far by link` 正常 → stage2 → 9002（不再掉进 lock pull timeout）。
- 风险：WATCH_FAR 内多几次 root am/8004；用 2s 退避 + 8 次上限约束；若期间用户靠近（NEAR）则取消（现有逻辑）。

### P1：lock pull 补 8004 + 窗口按冷启放宽
- `beginLockPull`：拉起成功后如果还没 connected（ping/心跳 c=false）→ 发 8004，并每 2s 重发（直到 connected 或超时）；回执 `scan_busy`/`no_reply` 也重试。
- `LOCK_PULL_WAIT_MS` 8000 → **15000**（3T 最慢 9s 冷启 + 扫描/连接 2–3s；小米 6–8s+2–3s）；超时仍 kind=2。
- 期间收到 near（NEAR-FAST/NEAR）→ 现有 `near again → cancel lock pull` 保留。
- 另：`setLinkConnected(false)`（或 resumeScan）时把 `BleWatcher.lastSeenAt = now`，消除假 `no advert 246s` 误触发（b49 扫描暂停后的次生问题）。

### P2（已否决）：不调阈值
- 用户明确：抖动是正常的，不能“因噎废食”；把上锁阈值调低（−84 / −88）会要求走更远才上锁——距离远了信号同样会抖动，而且不安全 → **不改阈值**（保持当前锚点 unlock=−70 / lock=−78）。
- 结论：抖动的处理靠 P0（断链即恢复 + 连接态 far by link 主路径），不靠放松阈值。

### 不做
- 3T “不优化”测试（用户明确：要在被省电策略管理的条件下实现功能）。
- 不借 MOD 的 LOCK 12s 放弃：本项目要更长的 15s + 重连重试。

## 6. 验收判据（下次走位）
- 解锁 ack 后若系统杀 App：trace 出现 `FSM: relink start ...` → `root OK` → `cmd=8004 ok=true` → `link mode on` 或心跳 c/r/s=true → 之后 `far by link` → `far stage2` → `9002` → `lock=2`。
- 广播兜底：出现 `lock pull started` → `lock pull connected=true (waited=…)` → `far stage2 … confirmed` → `9002`。
- 不再出现 `lock pull timeout ... c/r/s=false/false/false`（除非人已走出 BLE 范围且 15s 内连不上）。
- 不再出现 `no advert 246208ms` 这类假数字（断链后 10s 宽限）。

## 7. 时间预算（估算）
- 断链检出 ≤1–2s → root 拉起（解冻 0.2s / 冷启 3T 2.5–9s、小米 6–8s）→ 8004 扫描命中 0.2–1s → requestConnect→connected 1–2s → 8006 采样 3×0.5s = 1.5s → 9002。
- 最坏（人已开始走、App 冷启 9s）：约 12–14s；人从 −78 走到断链一般 7–15s（步速 1.4m/s、BLE 约 15–20m 断）。所以 **P0（断即恢复）比 P1 更关键**：人还在车边时被杀的场景有充足时间；P1 只兜“已走远才拉起”的窄窗口。
