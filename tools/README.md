# 构建与资源工具

本目录包含 APK 构建脚本。进阶充电模块的源码和预编译文件位于 [kernel/](../kernel/)。

## APK 构建

需要 Python 3、JDK 17、Kotlin 2.3.21、Android SDK 和 NDK。默认使用 Android 37 平台、Build Tools 37.0.0、NDK 29.0.14206865，可通过参数指定其他已安装版本。构建目标为 Android 13 及以上的 ARM64 设备。

构建脚本使用 Python 标准库。脚本读取清单中已有的版本号，不自动递增编号，也不改写源码中的版本信息。

| 配置 | 环境变量 | 命令参数 |
| --- | --- | --- |
| JDK 根目录 | `JAVA_HOME`，未设置时尝试 PATH 中的 javac | `--java-home` |
| Kotlin 编译器与标准库目录 | `KOTLIN_LIB`，指向 `kotlinc/lib` 或含编译器与标准库的 Gradle `lib` | `--kotlin-lib` |
| SDK 根目录 | `ANDROID_SDK_ROOT` 或 `ANDROID_HOME` | `--sdk` |
| NDK 根目录 | `ANDROID_NDK_HOME` 或 `ANDROID_NDK_ROOT`，默认使用 SDK 下的 `ndk/29.0.14206865` | `--ndk` |
| SDK 平台目录名 | 默认 `android-37`，兼容已安装的 `android-37.0` | `--platform` |
| Build Tools 版本 | 默认 `37.0.0` | `--build-tools` |
| 签名密钥库 | `ACO_KEYSTORE` | `--keystore` |
| 密钥库密码文件 | `ACO_KEYSTORE_PASSWORD_FILE` | `--password-file` |
| 密钥别名 | `ACO_KEY_ALIAS`，默认 `aco` | `--key-alias` |

签名材料由构建者自行提供，密码文件为 UTF-8 文本。覆盖安装已有应用需要相同签名；签名材料不随源码分发。

**进阶充电模块**　APK 构建脚本将 `kernel/modules/` 下已有的 `.ko` 打入 `bin/advanced.zip`。使用随包模块可直接构建 APK。目标内核不匹配或改动了模块源码时，按[内核模块说明](../kernel/README.md)在 Linux 上编译对应模块。目录为空时仍可构建 APK 并使用基础模式。

配置好环境变量后，在项目根目录运行以下命令。

```sh
python tools/build.py --check
python tools/build.py
```

`--check` 检查工具路径、清单和签名配置，不执行构建或验证模块归档。配置及必要文件会在清理构建目录前检查。完整参数见 `python tools/build.py --help`。

脚本按运行系统选择 Windows、Linux 或 macOS 的工具文件名及 NDK 主机目录。Windows 是项目已有的实际构建环境，其他主机环境需自行验证。

APK 与 SHA-256 校验文件输出到 `dist/`，不自动安装或上传。
