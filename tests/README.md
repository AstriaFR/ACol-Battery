# ACol 电池测试说明

以下命令在项目根目录执行。测试使用模拟节点、临时文件和隔离数据库。断言聚焦行为、边界和异常恢复，避免绑定默认配置、界面文案或源码布局。

## 本机测试

| 范围 | 测试入口 | 主要验证项 |
| --- | --- | --- |
| 采样与统计 | `CoreRulesTest`、`SamplingTest`、`UsageAccountingTest` | 电芯换算、尾充锁定与续接、RM 稳定段积分、性能采样、分时耗电和应用归因 |
| 充电控制 | `DeviceProfileTest`、`ChargingHandoffTest`、`ChargingFloatVoltageTest`、`GaugeUpdateTest` | 设备树、温区与协议交接、浮充上限、节点写入与恢复 |
| 充电事件 | `AdvancedChargeTest`、`ChargeEventsStoreTest`、`DeviceProfileTest`、`ChartTest`、`DaemonBridgeTest` | 浮充、协议判满与取样、WARM 和 HOT、保护票与控制事件去重、掉压和中断恢复、压差、升流响应、重协商、时间和单位显示、查询参数校验 |
| 进阶充电 | [AdvancedChargeTest.java](AdvancedChargeTest.java) | 协议分级、多行投票、AP 首帧、双层 Warm、TFG、三协议降流限幅与保护优先级、PPS 恒压 54 组回放、母线恢复与硬断、过压暂停、低电流掉压与尾充交回、功率校验、重协商计时及重复采样、协议隔离与退出 |
| 模块与监护 | [advanced_bundle.py](advanced_bundle.py)、[advanced_kernel.py](advanced_kernel.py) | 空索引、KMI 与页大小、模块 ABI、协议控制、回读和异常清理 |
| 后台与启动 | `DaemonBridgeTest`、`FrameworkWatchTest`、`RootSessionStartupTest`、`RuntimePreflightTest` | 命令校验、关闭异常、并行记录、Binder 回调、Root 握手、旧进程与标记一致但 JAR 过期的检测 |
| 公共组件与数据安全 | `CommonRulesTest`、`StartupDiagnosticsTest`、`RuntimeUpdateTest`、`DataSafetyTest` | 状态同步、启动诊断、更新回滚、重建与备份恢复 |
| 前端与迁移 | `ReadingRulesTest`、`ChartTest`、`ParameterTest`、`MigrationTest`、`RetentionClientTest` | 读数、翻页与曲线、参数预设与降温表、旧库迁移、收藏同步 |

**Java**　用 JDK 17 编译 `common/src`、`daemon/src` 和所选测试，按包名运行测试类的 `main`。类路径中将 `android-json` 放在 SDK 的 `android.jar` 前。`RootSessionStartupTest` 另需应用编译产物和 Kotlin 标准库。`DeviceProfileTest` 可传入本地充电模块文件，核对温区枚举。

**初始化**　`RuntimePreflightTest` 使用应用编译产物和本地 `sh`，首个参数可指定解释器路径。`RuntimeUpdateTest` 在类路径含 SQLite JDBC 时验证 16 升 17 后中断更新、重新部署及 WAL 和活动记录完整性。

**进阶充电**　Java 入口为 `cn.astriafr.acobattery.daemon.AdvancedChargeTest`。下列两项可单独运行，无需手机和内核构建树。第二项默认用 `gcc` 编译 `AdvancedKernelTest.c` 与 `AdvancedWatchdogTest.c`，也可用 `CC` 指定支持 GNU C11 的编译器路径。

```sh
python -B tests/advanced_bundle.py
python -B tests/advanced_kernel.py
```

归档测试使用合成数据，宿主机测试模拟内核接口。实际模块归档与设备验证范围见[内核模块说明](../kernel/README.md)。

**前端**　使用 Python 3、Node.js 22+。`JAVA_HOME` 指向 JDK 17，`KOTLIN_LIB` 指向 Kotlin 2.3.21 编译器和标准库所在目录。将 `sqlite-jdbc-3.49.1.0.jar` 和 `android-json-0.0.20131108.vaadin1.jar` 放入 `build/front-jvm/`。

```sh
python -B tests/front-jvm/run.py      # 完整前端测试，含导出、迁移和 FrontStoreTest
node tests/frontend-import-test.cjs   # 单独验证旧版数据导出与清理
```

**息屏接电回归**　运行 Java 测试 `QuietPlugRetryTest`。Linux 主机可用 JDK JNI 头文件直接验证原生事件过滤及实际静默等待入口：

```sh
cc -std=gnu11 -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" tests/QuietPlugEventTest.c -pthread -o /tmp/acol-quiet-plug-test
timeout 5 /tmp/acol-quiet-plug-test
```

## Android 设备测试

使用隔离环境验证 Android 资源、SQLite 和原生监护。下表中的 `<id>` 使用唯一的字母数字串，传入的测试目录须尚未创建。

| 测试入口 | 运行要求与范围 |
| --- | --- |
| `FrontStoreTest.run(context)`、`RecordNoticeViewsTest.run(context)` | 前者在工作线程验证数据库事务，后者在应用主线程测量通知布局 |
| `DaemonDatabaseTest`、`RecordRetentionTest` | 验证会话续接、事务回滚、库表升级、清理与收藏保护 |
| `ChargeEventsStoreTest` | 验证同一时刻的事件排序、增量读取、长列表、会话隔离和删除联动 |
| `DeferredStatsTest` | 传入 `/data/local/tmp/acol-deferred-test-<id>`，验证增量结算、迟到事件和供电边界 |
| `SafeDatabaseDeviceTest` | 传入 `/data/local/tmp/acol-database-maintenance-test-<id>`，验证损坏保护、版本检查和压缩 |
| `AppIconResourceTest` | 通过 `app_process` 传入已安装的包名，至少一个有图标，验证并发渲染和缺失资源处理 |
| `ChargingWatchdogTest.c` | 用 NDK 编译，以非 Root 用户在可写临时目录分别运行 `idle`、`quick`、`exit`、`expire`、`release`、`lost` 六种模式 |
