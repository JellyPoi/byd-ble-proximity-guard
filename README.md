# 比亚迪蓝牙钥匙「靠近解锁 / 离开上锁」方案资料包

> 整理日期：2026-12-23（分享版）
> 适用范围：root 后的 Android 手机 + 比亚迪带蓝牙钥匙的车型（开发/验证环境为 OnePlus 3T / Android 9 + 2024 款海豹 06 DM-i / DiLink 3.0，保持在原官方 9.16.1 蓝牙钥匙协议上）。
> 性质：个人技术研究，非官方方案。解锁/上锁涉及车辆控制安全，使用或二次开发前请自行评估风险并仅在自有车辆上测试。

> ## ⚠️ 项目状态（2026-12-23 发布时）
> **早期开发/研究预览（alpha）——未完成真车验收，不建议直接用于日常用车。**
> - 守候端 **b51**（车上已装）：实现了断链自愈/上锁补 8004 等修复，**尚待真车走位验收**；
> - 守候端 **b52**（源码 + `prebuilt`）：在 b51 上加了滞回/回执重发/退避优化，**只通过编译，未上车验证**；
> - 桥接 **R14** 与 b50 此前在实车有过解锁/上锁成功记录，但会被车机省电策略杀进程，可靠性仍在打磨；
> - 小米 13 / Android 17 / KernelSU 最终阶段**未测试**。
> - 所有预编译 APK 仅作对照，请优先按源码自行构建、评估后再测试；出问题自行承担。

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
  BydGuard-v12b52.apk             守候端 b52 预编译（vc58，已构建未实车验收；b51 在车上）
```

## 快速开始（懂行读者）

- **守候端构建**：`cd components/guard_v3 && SIGNING_KEY=key.pk8 SIGNING_CERT=cert.pem bash build.sh`（脚本顶部 JDK/BT 路径可按本机改；需 aapt2/d8/apksigner 与 Python）。
- **桥接构建**：`cd components/bridge2 && OFFICIAL=官方9.16.1.apk MOD=含9个so的包.apk SIGNING_KEY=key.pk8 SIGNING_CERT=cert.pem bash build.sh`（重打包官方包，约 373 MB）。
- **源码里的占位符**：车机 BLE MAC 已脱敏为 `XX:XX:XX:XX:XX:XX`（`BleWatcher.CAR_MAC_DEFAULT` 与 `GuardBridge.TARGET_MAC`），使用前换成你车机的 BLE MAC；`TOKEN` 为守候端↔桥接的预共享口令，可自行更换（两端同步）。
- **安装顺序**：先装同签名的官方 9.16.1 改包（桥接 R14，覆盖前需同证书或卸载旧包），再装守候端 b51/b52。详细命令与权限说明见 `docs/01-技术方案.md`。
- **状态提示**：b51 是 12-23 在车上准备验证的基线；b52 在 b51 上增加 4 项借鉴优化（见 docs/03），**b52 未实车验收**。预编译 APK 仅方便对照，正式复现请按你的设备自行重编并签名。

## 已知限制

- 要求 root；无 root 方案已废弃（无法后台拉起官方 App、无法注入/反射官方接口、无法绕过 OEM 启动拦截）。
- 依赖官方 9.16.1 的蓝牙钥匙业务类与 so，官方升级/壳变更需重新适配；桥接包与官方 App 同签名才能升级安装，切换须卸载（丢登录态，需重登）。
- OnePlus 3T 上 OHPD/LightIdle 会周期性强杀车控 App 或冻结，本方案用 root 拉起 + keep-alive + 断链自愈缓解，不能阻止系统杀进程，只保证恢复；具体行为见 docs 01/03。
- 官方原生 9.19 的「蓝牙无感」需要服务端按机型/车系下发支持类型（`TYPE_RANGING_PKE/RKE`），普通老车型不开放；本方案不依赖该服务端开关。

## 许可证

Copyright (C) 2026 BydProxGuard contributors.

本项目采用 **GPL-3.0**（GNU General Public License v3.0，全文见 `LICENSE`）：你可以自由使用、修改、分发，但**任何分发（包括修改后的衍生作品、打包进其他产物分发）都必须同样以 GPL-3.0 开源并提供完整对应源码**，同时保留版权与许可声明。软件按“现状”提供、不附带担保。

> 说明：GPL 只约束“复制/修改/分发代码”的行为；如果别人只阅读设计思路、独立重写实现，不复制代码，则不受 GPL 约束（我们也正是这样参考了他人公开设计的）。如果你希望连“网络服务形式使用修改版”也强制开源，可改用 AGPL-3.0（本项目为客户端/模块，GPL-3.0 已覆盖分发场景）。
> 若后续引入第三方代码，只接受与 GPL-3.0 兼容的许可证（MIT / Apache-2.0 / BSD 等可兼容；GPL-2.0-only 等不兼容）。

## 设计参考与致谢（未复制代码）

本项目的判定思路与工程方法曾阅读、参考以下公开资料/开源项目，**全部逻辑为独立实现，仓库不含其代码或二进制文件**：

- **BYDAutoStart**（https://github.com/On-dream/BYDAutoStart ，GPL-3.0）：BLE 接近判定、解锁后的离车抑制窗口、落锁会话/退避等设计思路参考；未复制其 Kotlin/Java 源码、未包含其 APK/so。
- **民间 proximity mod 方案**（`com.alamri.proximity`，公开讨论/分析资料）：远近距离阈值、解锁解除武装（armed）、连接态停扫等思路参考；其代码与 9 个 native so 均未包含在本仓库，构建说明只要求使用者自行提供合法底包。
- 官方 App 相关协议/常量说明来自对公开安装包的静态分析与真机日志观察，仅以摘要/文档形式记录，仓库不分发官方 APK、反编译产物或受版权保护的资源。

### 免责声明

非比亚迪官方项目，与比亚迪及相关厂商无关联；不提供任何绕过车辆授权或攻击他人车辆的用途。蓝牙解闭锁属于车辆控制行为，存在误锁/误解锁、电量消耗等风险；请在自有车辆上自行评估并承担使用后果，并遵守当地法律与车辆/软件许可协议。
