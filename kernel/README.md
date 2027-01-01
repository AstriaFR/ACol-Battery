# ACol 进阶充电模块 · Linux 构建

`acol_charge.ko` 是进阶模式可选的内核组件。基础模式不依赖它。预检仅选择候选模块，后台在兼容的有线快充会话中才加载、注册和回读。协议与 Hook 分级见[技术说明](../技术说明.md#进阶模式)。

## 构建与归档

在 ACol Battery 项目根目录执行。需要 Linux、Python 3、GNU Make、与目标内核匹配的 LLVM 工具链，以及已经完成构建的 Android ARM64 内核输出目录。目录中应有可用的 Makefile、生成头文件、.config 和非空 Module.symvers。KDIR 尽量使用无空格的绝对路径。模块源码可放在带空格的项目路径中，脚本会在 /tmp 临时构建。

```sh
make -C kernel KDIR=/path/to/android-kernel/out LLVM=1
```

使用独立工具链时，可传入带末尾斜线的 LLVM=/path/to/clang/bin/。构建要求 CONFIG_ARM64、CONFIG_MODULES、CONFIG_MODULE_UNLOAD、CONFIG_KPROBES 均为 y。目标内核还必须导出模块所需符号。保留 modpost 的检查结果。若缺少导出、版本不一致或内核要求签名，应换用目标内核对应的构建材料和签名流程。不要用其他版本的符号表代替。

构建成功后，`bundle.py` 按 `vermagic` 中的 Android KMI 和 `.config` 中的页大小写入 `kernel/modules/`，例如 `6.6-android15-8-4k.ko`。脚本识别 4、16 和 64 KiB 页。每个目标需使用对应内核输出目录分别构建。同一键重新构建会替换先前的本地文件。使用另行构建并签名的同版模块时可单独归档。

```sh
python3 kernel/bundle.py --stage /path/to/android-kernel/out /path/to/acol_charge.ko
```

## 随包分发与验证

[APK 构建脚本](../tools/build.py)读取 `kernel/modules/*.ko`，在 `payload.zip` 内生成 `bin/advanced.zip`。归档脚本校验 ARM64 ELF、模块名、ABI 和 KMI，写入以 `acol_charge 1` 开头的 `index`，每个条目包含匹配键和 SHA-256。单个模块最大 2 MiB，整个 `advanced.zip` 最大 8 MiB。没有模块时只写入索引头。

`kernel/modules/` 是本地生成物目录。修改 `hooks.h` 或 `acol_charge.c` 后应重新构建各目标，APK 构建不会判断已有模块与源码是否同步。下面的命令单独检查归档和宿主机行为，不生成 APK。

```sh
mkdir -p build
python3 kernel/bundle.py build/advanced.zip
python3 -B tests/advanced_bundle.py
python3 -B tests/advanced_kernel.py
```

最后两项分别使用合成的 ELF 数据和宿主机 C 模拟接口。它们不加载内核模块，也不验证实际驱动结构、符号导出、签名、温度与电压反馈或硬件响应。KMI 匹配仅用于选择候选模块。正式使用前仍需在隔离环境逐项验证当前设备驱动的注册、命中、回读、撤销、失联恢复及卸载。

## 会话与回读

- [acol_charge.c](acol_charge.c) 使用 ABI 1。每个实例绑定一个归属标识和一个协议。先注册，再由后台按能力启用相应控制。`control` 回读为 13 列，包含协议、能力、控制值、恢复计数和停用状态。
- PPS 以 `8 55` 注册可选的 5 A 扩展，普通 `8` 仅注册常规 PPS 功能。扩展复用能力位 8 和控制命令第 8 列，目标为 0、6400 或 11400 mA。`pps_unlock_stat` 依次返回扫描、捕获、改写、原值、实值、目标、异常和改写次数。
- AP 的 `svooc_stat` 为 19 列，分别确认 VOOC 与 VOOCPHY 的 Warm 状态。后台兼容旧的 18 列读数，但不会据此启用双层 Warm。模块 ABI 一致也应核对各状态接口。
- 注册后进阶租约为 8 秒。[原生监护](../daemon/src/charging_watchdog.h)在超时后先尝试撤销协议电流覆盖，再按[模块归属和回读结果](../daemon/src/advanced_watchdog.h)清理临时干预并尝试卸载。模块约 12 秒未续期时自行撤销注册。协议切换后重新建立会话。
- `control` 第 12 列统计无法确认恢复的字段。已恢复原值和已确认的外部替换分别计数。存在未确认项时，监护在核实停用后写入 `charging-advanced.unresolved`，确认模块卸载后清理租约。后台在本次开机期间阻止再次接管。

## 来源与许可

[hooks.h](hooks.h) 改写自 [op13-cvchg](https://github.com/aapplle/op13-cvchg) 2.5.0 的 `src/cvchg.c`（A–G 组）。原文件摘要见文件头。上游版权为 Copyright (C) 2025-2026 aapplle。模块按 [GPL-2.0-only](LICENSE) 提供，具体改动及 Java 后台参考范围见[第三方声明](../THIRD_PARTY_NOTICES.md#op13-cvchg)。
