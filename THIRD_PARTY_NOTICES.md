# 第三方声明

## 项目版权

Copyright 2026 AstriaFR.

项目代码采用 [GNU GPL 第 2 版（GPL-2.0-only，仅第 2 版）](LICENSE)。[Kotlin 标准库链接与分发例外](licenses/Kotlin-stdlib-exception.txt) 仅适用于 AstriaFR 有权授予该许可的代码。第三方代码、库和字形保留各自的版权和许可。

## op13-cvchg

进阶充电使用了 op13-cvchg [2.5.0](https://github.com/aapplle/op13-cvchg/tree/v2.5.0) 和 [2.6.0-beta.1](https://github.com/aapplle/op13-cvchg/tree/v2.6.0-beta.1) 的部分实现。上游模块署名为枫落1911。

> Copyright (C) 2025-2026 aapplle

上游采用 **GPL-2.0-only**。[内核目录](kernel/LICENSE)和 [APK 资源目录](src/main/assets/LICENSE-op13-cvchg.txt)均保留上游许可原文。ACol 的 Kotlin 例外不改变上述授权。

| 上游来源（未标注版本的条目取自 2.5.0） | ACol 中的用途与改动（2026-12-29 至 2027-01-01） |
| --- | --- |
| `src/cvchg.c` 的 A–G 组 | [hooks.h](kernel/hooks.h) 改写了阶梯电压、判满、温区、UFCS PDO、AP SVOOC、TFG 和 PPS 过流阈值相关实现。[acol_charge.c](kernel/acol_charge.c) 按单协议管理注册、状态回读、超时和撤销，使用 ACol 自有的 ABI 1。 |
| `src/rust/control/`、`src/rust/device.rs` 和 `src/rust/power.rs` | [AdvancedChargePolicy.java](daemon/src/cn/astriafr/acobattery/daemon/AdvancedChargePolicy.java) 改写电压控制、PPS 步进等待和 TFG 规则。[AdvancedHandshake.java](daemon/src/cn/astriafr/acobattery/daemon/AdvancedHandshake.java) 与 [AdvancedChargeDevice.java](daemon/src/cn/astriafr/acobattery/daemon/AdvancedChargeDevice.java) 参考了重协商和设备参数读取逻辑。[AdvancedPps55.java](daemon/src/cn/astriafr/acobattery/daemon/AdvancedPps55.java) 改写了 PPS 5 A 机型筛选、过流阈值回读及功率计算。ACol 后台负责协议调度、温控和恢复。 |
| `src/rust/control/{engine,pid,proto,mod}.rs`、`src/rust/tests.rs` | [AdvancedBusGuard.java](daemon/src/cn/astriafr/acobattery/daemon/AdvancedBusGuard.java) 改写母线保护、硬断检测和 PPS 恒压校正。[AdvancedIsolation.java](daemon/src/cn/astriafr/acobattery/daemon/AdvancedIsolation.java) 参考重协商时的协议隔离顺序。[AdvancedChargeTest.java](tests/AdvancedChargeTest.java) 使用 PJD110 充电样本回放。 |
| 2.6.0-beta.1 的 [控制算法](https://github.com/aapplle/op13-cvchg/tree/v2.6.0-beta.1/src/rust/control) 和 [sys.rs](https://github.com/aapplle/op13-cvchg/blob/v2.6.0-beta.1/src/rust/sys.rs) | `AdvancedChargePolicy`、`AdvancedBusGuard` 和 `AdvancedChargeDevice` 改写恒压调节、内阻估算、采样去重、过压回退、PPS 母线下限校正、TFG 和厂商投票解析。请求余量、步长和写入确认按 ACol 的协议控制流程处理。 |
| 2.6.0-beta.1 的 `src/rust/control/{engine,thresholds,proto}.rs` 和 [power.rs](https://github.com/aapplle/op13-cvchg/blob/v2.6.0-beta.1/src/rust/power.rs) | `AdvancedHandshake`、`AdvancedChargePolicy` 和 [AdvancedPower.java](daemon/src/cn/astriafr/acobattery/daemon/AdvancedPower.java) 改写重协商缓升计时、低电流掉压、尾充交回和功率校验规则。 |
| 2.6.0-beta.1 的 `src/rust/adv_info.rs` | [ChargerDetails.java](daemon/src/cn/astriafr/acobattery/daemon/ChargerDetails.java) 参考驱动字段与输入路径阻抗筛选，使用独立的只读前台订阅及缓冲区。 |

2.5.0 原始 `src/cvchg.c` 的 SHA-256 为 `caf0ced3840a775f3a32d49b42a1c4e61b10f2806ff8d469f7b341bd2a320f1c`。ACol 不打包上游的 `cvchg.ko`、Rust 可执行文件或 WebUI。ACol 模块源码、构建和离线验证方法见[内核模块说明](kernel/README.md)。上游代码和改写部分按 GPL 第 2 版的条款提供，不附带担保。

## 加加电池

电池底层字段、单双电芯识别及 FCC、SOH 补偿反推方法参考 [PlusPlusBattery](https://github.com/dijia1124/PlusPlusBattery)。相关参考代码的 MIT 许可及版权声明保留于 [licenses/PlusPlusBattery-MIT.txt](licenses/PlusPlusBattery-MIT.txt)。

## Roboto

性能监视器使用 [Roboto](https://github.com/google/fonts/tree/main/ofl/roboto) 窄体粗字重的数字和符号轮廓（`wdth=75`、`wght=700`）。字形轮廓按 SIL OFL 分发，版权和许可见 [acol-monitor-OFL.txt](src/main/assets/branding/acol-monitor-OFL.txt)。

## Kotlin 标准库

APK 构建使用并合入 Kotlin 标准库，版权归 JetBrains 及其贡献者所有，原库采用 [Apache License 2.0](licenses/Kotlin-stdlib-Apache-2.0.txt)。例外的适用范围见[项目版权](#项目版权)。Kotlin 上游第三方声明见 [Kotlin 许可证说明](https://github.com/JetBrains/kotlin/blob/v2.3.21/license/README.md)。

## 应用许可文件

[第三方声明](src/main/assets/THIRD_PARTY_NOTICES.txt)随 APK 放在 `assets/` 目录。下表列出同目录中的许可文件。

| 适用对象 | 随包文件 |
| --- | --- |
| ACol 电池 | [GNU GPL 第 2 版](src/main/assets/LICENSE-GPL-2.0.txt)、[Kotlin 标准库链接与分发例外](src/main/assets/LICENSE-Kotlin-stdlib-exception.txt) |
| op13-cvchg | [上游 GPL 第 2 版原文](src/main/assets/LICENSE-op13-cvchg.txt) |
| 加加电池 | [MIT](src/main/assets/LICENSE-PlusPlusBattery-MIT.txt) |
| Roboto 字形 | [SIL OFL 1.1](src/main/assets/branding/acol-monitor-OFL.txt) |
| Kotlin 标准库 | [Apache License 2.0](src/main/assets/LICENSE-Kotlin-stdlib-Apache-2.0.txt) |
