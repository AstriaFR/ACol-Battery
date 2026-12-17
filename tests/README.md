# 测试目录

本目录保留规则、交互和数据安全方面的行为测试。测试使用明确的输入或操作来验证结果。应用的默认数值和默认状态、固定字号、颜色常量、说明文案及源码排列顺序不作为自动化断言。

## Kotlin 前端和旧数据迁移

| 入口 | 覆盖范围 |
| --- | --- |
| `frontend-import-test.cjs` | 在隔离环境运行正式导出脚本，模拟 5 个 IndexedDB 库和 localStorage。检查只读事务、缺库、被阻塞、分段边界和游标数量 |
| `FrontStoreTest.kt` | 使用独立的随机库名，验证转换失败回滚、去重、统计、增量采集和删除。Android 上从工作线程调用 `FrontStoreTest.run(context)` |
| `front-jvm/MigrationTest.kt` | 将导出分段交给正式 Kotlin 接收逻辑，检查中断与条数不符时回滚、收藏和删除标记保留、重启后不重复导入、清理失败重试及标记不一致时阻止清理 |
| `front-jvm/PagerTest.kt` | 邻页预取、延迟加载、反向切页、透明度和日期边界。用 `cooling.json` 中保存的旧版对照数据，逐行比较 Kotlin 详细档位表 |
| `front-jvm/run.py` | 调用 Node.js 生成迁移样本，再编译并运行读数规则、数据库迁移、翻页和档位对照测试。档位对照直接使用保存的样本，无需旧版页面源码 |

在项目根目录运行 `node tests/frontend-import-test.cjs` 可单独检查导出流程。完整的本地迁移检查使用 `python -B tests/front-jvm/run.py`。设置 `JAVA_HOME` 指向 JDK 17，`KOTLIN_LIB` 指向构建所用 Kotlin 2.3.21 编译器和标准库目录。将以下两个 Maven Central 依赖放到 `build/front-jvm/`，保留原始文件名。

- `org.xerial:sqlite-jdbc:3.49.1.0`
- `com.vaadin.external.google:android-json:0.0.20131108.vaadin1`

测试适配器只提供本机文件和数据库接口。每次运行会创建临时目录，退出时清理。Android WebView 的真实存储来源、系统生命周期与设备端 SQLite 行为仍需在隔离包内验证。测试源码和 JDBC 驱动不参与 APK 构建。

## Java 测试分组

- 核心与采样规则（纯 JDK）：
  - `CoreRulesTest`：电量/功率/充电积分计算、跨重启会话恢复、记录筛选边界、电池详情与充电协议路由。
  - `SamplingTest` 覆盖充电尾充与电学尾充判定、屏幕与电源状态回退、充电加速息屏降频与恢复、双电芯发现、性能、帧率、温度和内存采样规则。
  - `ChargingWatchdogTest.c` 用 Android NDK 单独编译，在可写的隔离临时目录以普通 shell 用户运行。依次传入 `idle`、`quick`、`exit`、`expire`、`release`、`lost`，验证闲置期间无周期读取、快速退出、等待中退出、接管超时、主动释放和监听失效回退。测试使用模拟投票文件。
  - `ChargingHandoffTest` 检查充电加速在 95% 电量和后段电压限流至 2.2 A 时的交接边界，以及相对温度暂停与恢复、固定档、首次实测电流降幅、分档节奏、次数上限和电压保护优先级。
  - `UsageAccountingTest`：时间线边界切分、分时耗电归属与时钟对齐、游戏应用加权帧率。
  - `GaugeUpdateTest`：用隔离节点检查电流计间隔覆写、并发锁、写入中断与恢复。
- 后台桥接与并行上下文（需 `org.json`）：
  - `DaemonBridgeTest`：前后台命令解析与安全拒绝、普通与游戏并行记录上下文隔离。
- 公共规则与数据安全（`common` 包）：
  - `CommonRulesTest`：性能监视器调度与定宽格式、进程超时控制、记录开关门控、快捷磁贴状态及电池历史快照。
  - `RuntimeUpdateTest`：运行包校验解压、路径穿越防护及事务更新/回滚/恢复。
  - `DataSafetyTest` 覆盖错误日志清理、数据库重建与中断恢复、WebView 文件清理边界、原生备份过滤、旧备份恢复与回滚。
  - `StartupDiagnosticsTest`：启动失败隔离、降级提示、回退去重与精简错误报告。
- Android / SQLite / Root 集成测试：
  - `RecordNoticeViewsTest.run(context)` 在包含应用资源的 Android 主线程上执行。直接测量收起与展开的通知，检查不同字号、宽度下的截断、充放电切换和缺失读数，不发送通知。
  - `FrameworkWatchTest`：系统框架 Binder 死亡监听与可选服务降级。
  - `RecordRetentionTest`：使用隔离 SQLite 验证超限清理、收藏和进行中记录保护、确认失败不删除、重启保留设置及收藏分段同步。
  - `DaemonDatabaseTest`：真实 SQLite 中的会话恢复、跨重启续接、事务回滚、游戏独立采样时钟与设置/库表升级。
  - `DeferredStatsTest`：独立临时数据库中的事件批量留存、增量结算、缓存幂等、迟到事件修复、游戏充电边界与时钟跳变。
  - `SafeDatabaseDeviceTest`：设备隔离路径上的 SQLite 损坏保护、降级版本拒绝与压缩验证。
  - `RootSessionStartupTest` 检查内存进程中的 Root 握手、阶段回调和失败诊断，以及 `LegacyImport` 向迁移脚本公开的三个桥接方法。

纯规则测试和 Android 集成测试处于不同层级，不能仅因覆盖同一个功能就互相替代。数据库事务、真实 SQLite 损坏保护和 Root 会话测试继续保留。

## 运行环境

旧数据迁移脚本测试使用 Node.js 22 或更高版本。

不依赖 Android 的 Java 规则测试可在 JDK 上执行。涉及 Android、JSON、SQLite、Binder 或文件权限的 Java 测试，需要对应运行环境或真实实现的适配层；SDK 的 `android.jar` 仅供编译，不能直接代替运行实现。
