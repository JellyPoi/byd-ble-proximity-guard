# 零前台方案 v1：用 root 拉起桥接前台服务

> 2026-12-21　适用：一加 3T（Android 9 / Magisk，过程测试机）→ 小米 13（Android 17 / 澎湃 OS 4 / KSU，最终验证）
> 前置结论来自 2026-12-21 03:28 实测，见 `STATE §7.24`。

---

## 1. 目标与硬判据

- 目标：官方纯净包 + 桥接包（R13）+ 守候端，等价 MOD 的靠近解锁 / 离车上锁。
- **硬判据**：任何时刻需要解锁/上锁，**都不得把官方 App 拉到前台**（不得改变 `mResumedActivity`）。
- 前提：设备有 root（3T=Magisk；小米 13=KSU）。只用 Android 自身机制（`am`、`Service/FGS`、广播），**不引入 hook/注入类工具**。

---

## 2. 已成立的关键事实（实测）

| 事实 | 证据 |
|---|---|
| root 冷启 `BridgeFgService` **成功** | `am start-foreground-service …/com.byd.bridge.BridgeFgService` → pid 8520/8547 |
| **不抢焦点** | `mResumedActivity` 仍是 `net.oneplus.h2launcher/.Launcher` |
| 不崩 | `logcat -b crash` 空；`BYDBRIDGE: foreground started id=8002` |
| 心跳恢复 | `BYDGUARD: <- cmd=heartbeat conn=false` 每 2 s |
| **每 boot 首启闸门** | 重启后未启动过时同一条命令报 `Not found`；先 `am start -n …/SeaLaunchActivity` 一次即解除 |
| 旧的“服务冷启必崩”是误判 | 那次崩的是 `:pushservice` 的 `GService`（二级进程缺 provider），不是主进程 |
| 3T 装的是 R13 | `base.apk` md5 `89ac9f1b…` = `BYDBridge2-R13-signed.apk` |

---

## 3. 架构

```
守候端（com.byd.guard，自己的 FGS，常驻、省电）
  │  BLE 广播扫描（已有，占空比）
  │  判近/判远（已有：阈值、armed、far 表、abort 不释放）
  │
  ├─ 需要连车时：su -c am start-foreground-service -n …/BridgeFgService
  │     └─ 桥接进程起（无 UI）→ 广播 8004/8006 → 建 GATT → 链路 RSSI
  │
  ├─ 9001 / 9002（走桥接广播，已有协议）
  │
  └─ 用完：su -c am stop-service -n …/BridgeFgService → 回收
```

**关键点**：唯一被替换的是「拉起」这一步——从 `Launcher.launch`（Activity，闪前台）换成 **root `am start-foreground-service`**（无 UI）。其余链路（8004/8006/9001/9002、判近判远、心跳、armed、待发）全部沿用 `guard_v3` 已有实现。

---

## 4. root 获取

- 守候端内调用 `su -c <cmd>`。Magisk 首次会弹授权框，需用户点一次「允许」；3T 的 Magisk 政策表当前只有 `uid=2000`（adb shell），`uid=10207`（守候端）尚无记录 → 首次调用会弹。
- 可选：用 root 预置政策（`magisk --sqlite` 写 `policies`），避免弹窗；也可做成 Magisk/KSU 模块提供固定路径的 helper。
- 选型：先用**简单 su**（改动最小、可回退）；若小米 KSU 对 su 调用有额外限制，再改模块。

---

## 5. 流程与时序（与现有 guard_v3 的衔接）

1. 守候端 FGS 常驻，BLE 扫描（远场占空比 3 s 扫 / 6 s 停；近场 `LOW_LATENCY`）。
2. 广播 RSSI 连续 2 次 ≥ `PULL_ABS(-92)` → 走既有 `pull gate`（心跳死才拉）。
3. **拉起**：`su -c am start-foreground-service …/BridgeFgService`（替换现有 `Launcher` 调用）。
4. 桥接起来后走既有 8004 预连接 → 链路 RSSI → `-75 ×3` → 9001。
5. 9001 成功 → 既有 `WATCH_FAR` 流程；走远 → 9002。
6. 用后回收：9001/9002 或 FAR 60 s 后 `su -c am stop-service …/BridgeFgService`（省电，避免 App 常驻）。

---

## 6. 未验证项（必须在设计定稿前处理）

| # | 问题 | 怎么验 |
|---|---|---|
| U1 | **每 boot 首启闸门能否被 root 绕过** | 重启后不拉 Activity，直接 `su am start-foreground-service`（已见 Not found）；试 `pm enable` / `cmd appops` / 清 OEM 冻结状态 / 预置白名单，看有无系统原生办法 |
| U2 | 3T 的「省电策略」是否影响守候端 BLE 扫描与桥接 FGS | 查设置项 + 实测：息屏放置 10 分钟，看是否仍扫描/收心跳 |
| U3 | 车在范围内时端到端能否解锁（当前 −96~−100 太远） | 把车开到 5 m 内，跑一次完整 episode |
| U4 | 小米 13（KSU / Android 17）上 `su am start-foreground-service` 是否同样可行 | 最终阶段再测，不提前 |

**U1 是唯一可能推翻本方案的**：若每 boot 首启闸门无法用 root 绕过，则每次开机后需一次 Activity（会闪一次）；那时要评估"只在开机后第一次需要时闪"是否可接受，或找其他绕法。

---

## 7. 质量闸门（每条改动必须过）

- 改前：写清「改什么 / 判据 / 预期值 / 回滚点」。
- 改后：同条件实测一次，记录 **`mResumedActivity`、pid、crash、关键日志串**。
- 一次只动一个变量；旧的拉起路径（`Launcher`）不删，用开关切换，便于 A/B。
- 任一项不达标 → 回滚，不叠加下一项。

---

## 8. 与上一版（b38）的差异

- b38 的「拉起」走 `Launcher.launch`（Activity，会闪）；本方案改为 root 起 `BridgeFgService`（不闪）。
- b38 的判定链（阈值/armed/far/abort/待发）**全部保留**——它们与"怎么拉起"正交。

---

## 9. v2 实测修订（2026-12-21 04:45，依据 STATE §7.25）

### 9.1 拉起命令（替换 §4/§5 的 `su -c am start-foreground-service`）
```
su -c 'su <车控App的uid> -c "am start-foreground-service --user 0 -n com.byd.aeri.caranywhere/com.byd.bridge.BridgeFgService"'
```
- 为什么不能 uid=0 直接 am：OxygenOS 的 `OnePlusAppBootManager.canServiceGo` 对 action=2/boot=0 的第三方 App 只放行 callingUid==目标 uid；root/shell 都被静默拦成 `Error: Not found`。
- 为什么必须 `--user 0`：内层 am 以 10206 运行时默认 user=-2，报 `INTERACT_ACROSS_USERS` SecurityException。
- 不改任何系统文件/配置/数据库/脚本；只做拉起调用（用户红线）。
- 实测通过场景：亮屏桌面、keyguard 亮屏锁屏、重启后未解锁 keyguard、b39 守候端内（trace `Launcher: root OK uid=10206 ms=209`）。
- 证据口径：截屏（整屏像素差只落在状态栏或锁屏新增通知卡）、`mCurrentFocus`/`mResumedActivity`、events（无 `am_create_activity`/`am_set_resumed_activity`）、`am_proc_start … for service`、`BYDBRIDGE: BridgeFgService foreground started id=8002`。

### 9.2 b39 落地（guard_v3，vc45）
- `Launcher.launchRoot()` 主路径；`launchBgPreferred`= root → 进程内 `startForegroundService`（无 UI）→ 失败即报错；`ALLOW_ACTIVITY_FALLBACK=false`（硬判据）。
- `BootReceiver.DEFAULT_AUTO_FIRST_LAUNCH=false`（旧"开机首启车控"默认关，避免闪前台）。
- su 授权：Magisk 隐藏包 `mvgj.uuz` 超级用户页把 BydGuard 打开（policy=2）；首次未授权时 su 会弹框，8s 超时杀进程。

### 9.3 新发现：3T 的省电策略 = OHPD/BgDetect
- `com.android.server.am.OnePlusHighPowerDetector`：按后台 CPU 使用率分级（阈值 20/15/10/20%，检查周期 5/5/10/20 min，最小窗口 180s；最近 5 min 内前台过跳过）→ 超阈 `forceStopPackage`，**FGS 也杀**。
- 04:37:43 高压测试后 guard（level 0 usage 74）与 caranywhere（total 31）一起被 force-stop。
- 白名单 `whiteAppListSet` 来自资源/OnlineConfig，用户不可设；doze 白名单（电池优化）是否豁免未见代码依据。
- 待办：正常占空比长时观察是否触发；若触发再评估「加白名单」是否为可用的系统原生手段（需用户同意）。

### 9.4 仍未闭合
- 重启后守候端不自启（OEM `canReceiverGo` 拦 BOOT_COMPLETED）→ 在「不改配置/不写脚本」前提下需用户手动开一次；是否做其它纯调用方案待用户定。
- 重启后未解锁即拉起曾出现 1 次冷启 SIGSEGV（04:13:07），su-uid 路径在 04:22:58 未复现，待观察。
- U3（真车 -75 端到端）未验；U4（小米 13/KSU）最终阶段再测。
