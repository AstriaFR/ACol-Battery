# 测试目录

本目录保留规则、交互和数据安全方面的行为测试。测试使用明确的输入或操作来验证结果。应用的默认数值和默认状态、固定字号、颜色常量、说明文案及源码排列顺序不作为自动化断言。

主题测试只关注亮暗状态和系统栏更新时序，不校验具体配色。图表命中、滚动位置与可见性属于交互逻辑，继续保留相应检查。

## 前端测试入口

| 入口 | 覆盖范围 |
| --- | --- |
| `charts-test.cjs` | 图表量程与单双电芯基准、时间轴与标注、曲线命中、温度平滑、息屏投影、性能曲线、每日/周期使用统计及 CSV 导出 |
| `battery-test.cjs` | 电池说明弹窗焦点与滚动保留、补偿档位与满充容量基准、历史快照增删、健康趋势及游标分页 |
| `records-test.cjs` | 实时游标、记录筛选、分页、异步响应、容量变化显示及延迟统计结算 |
| `record-energy-test.cjs` | 分时耗电缓存、归属修补、IndexedDB 重试与清理、并发读取及手势 |
| `settings-test.cjs` | 采样间隔编码校验、确认取消、记录与游戏开关、勾选记忆、恢复默认及键盘输入 |
| `ui-shell-test.cjs` | 启动进度与错误保留、请求超时、主题与系统栏同步、页面进退动效及边缘滚动指示器 |

`helpers.cjs` 为合并后的测试场景统一隔离浏览器和原生接口替身，不是独立测试入口。

## Java 测试分组

- 核心与采样规则（纯 JDK）：
  - `CoreRulesTest`：电量/功率/充电积分计算、跨重启会话恢复、记录筛选边界、电池详情与充电协议路由。
  - `SamplingTest`：充电尾充与电学尾充判定、屏幕与电源状态回退、双电芯发现、性能/帧率/温度/内存采样规则。
  - `UsageAccountingTest`：时间线边界切分、分时耗电归属与时钟对齐、游戏应用加权帧率。
  - `GaugeUpdateTest`：用隔离节点检查电流计间隔覆写、并发锁、写入中断与恢复。
- 后台桥接与并行上下文（需 `org.json`）：
  - `DaemonBridgeTest`：前后台命令解析与安全拒绝、普通与游戏并行记录上下文隔离。
- 公共规则与数据安全（`common` 包）：
  - `CommonRulesTest`：性能监视器调度与定宽格式、进程超时控制、记录开关门控、快捷磁贴状态及电池历史快照。
  - `RuntimeUpdateTest`：运行包校验解压、路径穿越防护及事务更新/回滚/恢复。
  - `DataSafetyTest`：错误日志分页与全量清理、数据库重建与中断恢复、数据备份导出与回滚恢复。
  - `StartupDiagnosticsTest`：启动失败隔离、降级提示、回退去重与精简错误报告。
- Android / SQLite / Root 集成测试：
  - `FrameworkWatchTest`：系统框架 Binder 死亡监听与可选服务降级。
  - `DaemonDatabaseTest`：真实 SQLite 中的会话恢复、跨重启续接、事务回滚、游戏独立采样时钟与设置/库表升级。
  - `DeferredStatsTest`：独立临时数据库中的事件批量留存、增量结算、缓存幂等、迟到事件修复、游戏充电边界与时钟跳变。
  - `SafeDatabaseDeviceTest`：设备隔离路径上的 SQLite 损坏保护、降级版本拒绝与压缩验证。
  - `RootSessionStartupTest`：内存进程中的 Root 握手、阶段回调、失败诊断与 WebView 桥接可见性。

纯规则测试和 Android 集成测试处于不同层级，不能仅因覆盖同一个功能就互相替代。数据库事务、真实 SQLite 损坏保护和 Root 会话测试继续保留。

## 运行环境

前端测试要求 Node.js 22 或更高版本。根目录 `package.json` 将 `.js` 文件声明为 ES 模块；测试入口使用 `.cjs`，仍按 CommonJS 执行。`record-energy-test.cjs` 使用 VM 模块，需要以下启动参数：

```sh
node --experimental-vm-modules tests/record-energy-test.cjs
```

不依赖 Android 的 Java 规则测试可在 JDK 上执行。涉及 Android、JSON、SQLite、Binder 或文件权限的 Java 测试，需要对应运行环境或真实实现的适配层；SDK 的 `android.jar` 仅供编译，不能直接代替运行实现。
