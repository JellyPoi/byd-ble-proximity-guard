# 比亚迪蓝牙钥匙「靠近解锁 / 离开上锁」方案资料包

> 整理日期：2026-12-23（分享版）
> 适用范围：root 后的 Android 手机 + 比亚迪带蓝牙钥匙的车型（开发/验证环境为 OnePlus 3T / Android 9 + 2024 款海豹 06 DM-i / DiLink 3.0，保持在原官方 9.16.1 蓝牙钥匙协议上）。
> 性质：个人技术研究，非官方方案。解锁/上锁涉及车辆控制安全，使用或二次开发前请自行评估风险并仅在自有车辆上测试。

> ## 🧊 项目状态：已冻结（2026-12-24，维护模式 / maintenance-only）
> **本仓库这条「守候端 App + 重打包官方 9.16.1 包内嵌 GuardBridge 桥接」路线正式冻结：只做必要的 bug 修复，不再新增功能。后续方向改为新仓库：<https://github.com/JellyPoi/byd-ble-proximity-lsp>（探索中）——「独立守候端 App + LSPosed 模块注入官方原签 9.19.0 原包（不改包、不重签、不重打包；无桥接 APK、无 9 个 so）」；同样需要 root（Magisk/KernelSU + Zygisk Next + LSPosed），不是无 root 方案。该线截至 2026-12-25 已在 3T（LineageOS 22.2 / Android 15）跑通注入与 BLE 类探测（E1–E3），细节以新仓库 STATE.md / docs/12 为准。**
>
> 冻结版基线 = 守候端 **b53（vc59 / 1.2b53）**，也是本线最后一个版本：
> - **b51**：WATCH_FAR 断链自愈（root am 拉起 + 8004 重连）、lock pull 阶段补发 8004 与 15s 等待、断链重置 lastSeen；
> - **b52**：判近滞回（5dB 过渡带不清零连击）、9001/9002 回执缺失重发一次、relink 8 次一批后 20s 冷却重试；
> - **b53（2026-12-24）**：离线 JVM 真源码仿真实测 20 个场景（b52 14/20 → b53 20/20）后修掉的 6 处问题——其中最关键的是 **P0 老 bug：`watchFarPoll` 里一句孤立的 `z = false;` 覆盖了广播判远结果**，导致断链但仍能扫到弱广播时「RSSI ≤ -71 持续 3s 判远」完全失效（形成 -78~-71 不上锁死区）；另修 30s abort 抑制失效、WATCH_FAR 超时后解锁未重新武装、已解锁期间进程被杀重启后丢上锁态、8006 超时/节流缓存旧值被当新样本、stage2 10s 计时被 lock pull 耗时侵占、lockAck 未校验回执时间。详见 **`docs/04-仿真审计与b53修复.md`**。
> - ⚠️ **b53 仍未经真车走位验收**（b53 装车后尚未走位；b52 同）。预编译 APK 仅作对照，请优先按源码自行构建、评估后再测试；出问题自行承担。
> - 小米 13 / Android 17 / KernelSU 最终阶段**未测试**。

---

## 这个方案是什么

两件套，**全部需要 root**：

1. **守候端 `com.byd.guard`（`components/guard_v3`）**：独立前台服务的蓝牙靠近判定状态机。
   - 自己扫描车机 BLE 广播、按 RSSI 判近/判远；
   - 维护解锁/上锁阈值、滞回、防重复解锁（armed）、连接态停扫、断链自愈；
   - 通过显式广播让官方 App 进程里的桥接执行 `9001`（解锁）/`9002`（上锁）等命令；
   - 通过 root `su <uid> am` 在后台零前台地拉起官方 App（车控 App 被 OEM 省电策略杀掉后能自愈）。
2. **桥接包 `com.byd.aeri.caranywhere`（`components/bridge2`，最新 R14）**：官方 9.16.1 原包重打包（同包名、开发者自签证书），只额外加两样：
   - 一个广播接收器 `GuardBridge`（`com.byd.guard.CMD`）：把守候端命令翻译为官方进程内 `BtKeyService` 反射调用（发 9001/9002、读链路 RSSI、触发 8004 扫描建连、HTTP 查锁态、心跳等）；
   - 一个前台服务 `BridgeFgService`：让官方进程处于 FGS，降低息屏被挂起的概率。
   - 原始 `classes.dex` 等官方条目逐字节保留；需自行提供官方原包与 9 个 native so 才能构建，**资料包不附带官方 APK**。

## 目录

```
README.md                         本文件
docs/
  01-技术方案.md                  主方案（架构、状态机、协议、阈值、构建、部署、限制）
  02-逆向发现与协议细节.md        官方 App 结构 / BLE 命令 / 9.19 蓝牙无感分析要点
  03-上锁链修复与故障复盘.md      12-23 上锁失败链、P0/P1 修法、b52 借鉴优化、经验清单
  04-仿真审计与b53修复.md         12-24 真源码 JVM 仿真 20 场景 A/B、6 处修复（含 P0 判远死代码）与未改边界
  原始记录/                       开发过程中的设计/分析原文（DESIGN-v6-stages、DESIGN-LOCK-RECOVER、ANALYSIS-BRIDGE-8004、ANALYSIS-OHPD、DESIGN-ROOT-PULL）
components/
  guard_v3/src/...                守候端 Java 源码（15 个文件）
  guard_v3/build.sh               守候端构建脚本（无 Gradle；路径/签名需改环境变量）
  guard_v3/AndroidManifest.xml    守候端清单（版本号在 build.sh 里）
  guard_v3/res/...                资源
  bridge2/src/...                 桥接源码（GuardBridge.java、BridgeFgService.java）
  bridge2/build.sh                桥接构建脚本（需提供官方原包/含 9 个 so 的 mod 底包/签名）
  bridge2/work/repack.py,verify.py 重打包与静态自检脚本
prebuilt/
  BydGuard-v12b53.apk             守候端 b53 预编译（vc59 / 1.2b53，最终冻结版；离线仿真 20/20，真车未走位验收）
  BydGuard-v12b52.apk             守候端 b52 预编译（vc58，留档；b53 前的版本）
```

## 快速开始（懂行读者）

- **守候端构建**：`cd components/guard_v3 && SIGNING_KEY=key.pk8 SIGNING_CERT=cert.pem bash build.sh`（脚本顶部 JDK/BT 路径可按本机改；需 aapt2/d8/apksigner 与 Python）。
- **桥接构建**：`cd components/bridge2 && OFFICIAL=官方9.16.1.apk MOD=9so底包.apk SIGNING_KEY=key.pk8 SIGNING_CERT=cert.pem bash build.sh`（重打包官方包，约 373 MB）。其中 `MOD` **不是任意“官方修改包”**，必须是含指定 9 个 `lib/arm64-v8a/*.so` 的底包，说明见下方“关于 9 个 native so 的底包”。
- **源码里的占位符**：车机 BLE MAC 已脱敏为 `XX:XX:XX:XX:XX:XX`（`BleWatcher.CAR_MAC_DEFAULT` 与 `GuardBridge.TARGET_MAC`），使用前换成你车机的 BLE MAC；`TOKEN` 为守候端↔桥接的预共享口令，可自行更换（两端同步）。
- **安装顺序**：先装同签名的官方 9.16.1 改包（桥接 R14，覆盖前需同证书或卸载旧包），再装守候端 b53（或 b52）。详细命令与权限说明见 `docs/01-技术方案.md`。
- **状态提示**：**本线已冻结**，b53 为最后一个版本（b51→b52→b53 的改动见 docs/03、docs/04；b53 经离线 20 场景仿真全部通过，但**未做真车走位验收**）。预编译 APK 仅方便对照，正式复现请按你的设备自行重编并签名。后续请关注新仓库 <https://github.com/JellyPoi/byd-ble-proximity-lsp>。

## 关于桥接构建用的「含 9 个 so 的底包」（先看这段，不然会一头雾水）

桥接 R14 不是只靠 Java 代码就能跑：它是在**官方 9.16.1 原包**上重打包，并搬入 9 个 `lib/arm64-v8a/` 下的 native 库（“native 接管层”），否则改包会被官方 SecNeo 壳自检杀掉/加载不起来。详细见 `docs/02-逆向发现与协议细节.md` §5。

这 9 个 so 的准确来历（**不是全部来自同一个地方**）：

| # | so 文件 | 来历 | 作用（按名称/逆向观察，未逐一消元） |
|---|---|---|---|
| 1 | `libmarsxlog.so` | 来自原始 Walk-up Unlock mod 包，**由本人改过**（`.dynstr` 追加 `DT_NEEDED`，把自研库挂进加载链） | 官方日志库；被改作启动期加载入口 |
| 2 | `libfridagadget.so` | 原始 mod 包 | Frida Gadget（mod 的注入/脚本运行环境） |
| 3 | `libbsh.so` | **不是 mod 的**：本人早期自研的壳 hook 库（`bydshellhook.c` 编译，40,616 B） | 通过 `libmarsxlog` 的 `DT_NEEDED` 随 App 启动进入进程 |
| 4 | `liblsplant.so` | 原始 mod 包 | ART hook 库 LSPlant |
| 5 | `libxdl.so` | 原始 mod 包 | 跨版本 ELF 符号解析/加载辅助 |
| 6 | `libhdex.so` | 原始 mod 包 | dex/hook 辅助运行库 |
| 7–9 | `libtransmap.so`、`libtransmap_ar.so`、`libtransmap_ru.so` | 原始 mod 包 | 原始 mod 的辅助运行库（多语言/资源映射类） |

- **原始 mod 只有 8 个 so**；第 9 个 `libbsh.so` 是本人自研的（原始 mod 包 `E:\wbtools\byd_mod_base.apk` 里没有它）。早期为验证“载体”改过 `libmarsxlog.so` 的 `DT_NEEDED`，产物就是 **`BydMod-memfd-signed.apk`（9-so 底包）**；`bridge2/build.sh` 的 `MOD` 参数要的就是这种 9-so 底包，普通原始 mod 包只有 8 个、不能直接当 `MOD`。
- 上游原始 mod 是 **`shihabal3amri/BYD-Android` 的 Walk-up Unlock**（包内 `com.alamri.proximity`，作者 Shihab Al-Amri）。**该仓库当前已被 GitHub 以 DMCA 屏蔽（2026-09-23，BYD 2026-09-22 投诉），且仓库元数据没有 LICENSE（无许可证 = 默认保留所有权利）**。因此这批 so **不能合法再分发**，本仓库也**不包含**任何 so、mod APK 或改造版底包。
- 桥接的 `classes2.dex` 只有 `com.byd.bridge.GuardBridge`/`BridgeFgService`，**不含 `com.alamri.proximity.*` 业务类**；复用仅是 native 加载层这一个构建依赖。自己复现需从你已合法获得的包中自备该 9-so 底包，本仓库只提供脚本，不提供二进制。

### 没有 9-so 底包，能构建吗？（复现边界与替代路径）

**结论：不能直接构建桥接 APK。** 仓库只含脚本/源码，`bridge2/build.sh` 的 `MOD` 必须指向含那 9 个 so 的底包（原始 mod 只有 8 个，缺自研 `libbsh.so` 也不行）。底包因上述版权/许可证问题不随仓库分发，上游仓库又已被 DMCA 屏蔽，公开网络没有合法下载源。没有底包时：

1. **能做的**：完整阅读/修改/构建**守候端 `guard_v3`**（不依赖底包）；按 `docs/01` 的 FSM/协议/阈值理解方案；用 `docs/02` 自研其它链路。
2. **推荐替代方向：改成 LSPosed 模块 hook 官方原包**（不重签、不再需要 9-so；官方 9.16.1 / 9.19.0 原包保持官方签名）。写一个 LSPosed 模块只注入官方 App 进程，在目标方法上 hook 或反射调用官方 BLE 钥匙类（`BtKeyService` 等；发 9001/9002、读 RSSI 等），替掉 `GuardBridge`/`BridgeFgService`；守候端协议可保留。这样就去掉重打包、签名、9-so 底包三个依赖。（注意 SecNeo 壳需要在 `Application` 初始化之后再加载/调用目标类。）
   - 该方向已在新仓库 `byd-ble-proximity-lsp` 推进：截至 2026-12-25，3T（LineageOS 22.2 / Android 15）上 LSPosed 2.2.3 + `BydProxMod` 已注入官方原签 9.19.0 并通过 BLE 类探测（E2/E3，见新仓库 docs/10）；Android 9 上同样注入会被壳的 Xposed 检测杀掉（新仓库 docs/09）。同样需要 root（Magisk + Zygisk Next + LSPosed）。
3. **自备合法底包**：若你本地留存过早期 `BydMod-memfd-signed.apk`（9 so），按 `docs/01` §6.2 的变量传给 `MOD=...` 即可；请勿把它再次公开上传（含第三方二进制）。
4. **自己重建 native 层**：自研等效加载层 / 做 9 个 so 的最小集消元——目前**未做**，不能保证只带其中某几个能过壳，属于后续工作。

> 所以请把本仓库定位为：**方案源码 + 文档 + 守候端可构建**；**桥接 APK 的构建脚本齐全但需要你自备不可公开分发的 9-so 底包**，不是“clone 下来就能一键出完整两件套”。

## 已知限制

- 要求 root；无 root 方案已废弃（无法后台拉起官方 App、无法注入/反射官方接口、无法绕过 OEM 启动拦截）。
- 依赖官方 9.16.1 的蓝牙钥匙业务类与 so，官方升级/壳变更需重新适配；桥接包与官方 App 同签名才能升级安装，切换须卸载（丢登录态，需重登）。
- OnePlus 3T 上 OHPD/LightIdle 会周期性强杀车控 App 或冻结，本方案用 root 拉起 + keep-alive + 断链自愈缓解，不能阻止系统杀进程，只保证恢复；具体行为见 docs 01/03。
- 官方原生 9.19 的「蓝牙无感」需要服务端按机型/车系下发支持类型（`TYPE_RANGING_PKE/RKE`），普通老车型不开放；本方案不依赖该服务端开关。

## 许可证

Copyright (C) 2026 JellyPoi.

本项目采用 **GPL-3.0**（GNU General Public License v3.0，全文见 `LICENSE`）：你可以自由使用、修改、分发，但**任何分发（包括修改后的衍生作品、打包进其他产物分发）都必须同样以 GPL-3.0 开源并提供完整对应源码**，同时保留版权与许可声明。软件按“现状”提供、不附带担保。

> 说明：GPL 只约束“复制/修改/分发代码”的行为；如果别人只阅读设计思路、独立重写实现，不复制代码，则不受 GPL 约束（本项目也是这样参考他人公开设计并独立实现的）。如果你希望连“网络服务形式使用修改版”也强制开源，可改用 AGPL-3.0（这是客户端/模块，GPL-3.0 已覆盖分发场景）。
> 若后续引入第三方代码，只接受与 GPL-3.0 兼容的许可证（MIT / Apache-2.0 / BSD 等可兼容；GPL-2.0-only 等不兼容）。

## 设计参考与致谢（未复制代码）

本项目的判定思路与工程方法曾阅读、参考以下公开资料/开源项目，**全部逻辑为独立实现，仓库不含其代码或二进制文件**：

- **民间 Walk-up Unlock 方案**（上游仓库 `shihabal3amri/BYD-Android`，包内 `com.alamri.proximity`，作者 Shihab Al-Amri；该仓库现已被 GitHub DMCA 屏蔽、无 LICENSE）：远近距离阈值、两档判近/强档采样、解锁后解除武装（armed）、连接态停扫等**思路参考**。其 Java/smali 代码与 native so **均未包含在本仓库**；9 个 so 的具体来历与不能分发的原因见上文“关于 9 个 native so 的底包”。
- **比亚迪官方 9.19.0 蓝牙无感（`blecs`）静态分析**：b52 的判近滞回/回执重发/断链退避等设计参考；官方 App/APK/资源/反编译产物均未包含在本仓库。
- 官方 App 相关协议/常量说明来自对公开安装包的静态分析与真机日志观察，仅以摘要/文档形式记录。

> 注：本项目在实现完成之后，为对比不同方案，后期曾阅读过 BYDAutoStart 等公开项目；它们**未用于本项目的设计或实现**，因此不列入参考来源。

### 免责声明

非比亚迪官方项目，与比亚迪及相关厂商无关联；不提供任何绕过车辆授权或攻击他人车辆的用途。蓝牙解闭锁属于车辆控制行为，存在误锁/误解锁、电量消耗等风险；请在自有车辆上自行评估并承担使用后果，并遵守当地法律与车辆/软件许可协议。
