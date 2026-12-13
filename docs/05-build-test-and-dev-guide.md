# 05. 正式开发、构建、测试与真机联调手册

本文档提供 `protohub-zygisk`（`v0.2.0`）的外部构建机环境配置、全套离线测试与零 APK 刷机包打包命令、真机部署与免重启热更新流程、流量拉取蒸馏实操步骤以及常见故障排查清单。

---

## 1. 外部构建机环境要求

> **重要约定**：不在 Android 手机本机容器内执行任何 Gradle、Kotlin、Java、CMake 或 NDK 编译构建命令；全部编译打包与 JUnit 测试统一在外部 Windows / Linux 构建机完成。

| 组件 | 要求版本 | 说明 |
| --- | --- | --- |
| JDK | **JDK 21**（或兼容 Gradle 9.7.1 的 JDK） | `app/build.gradle.kts` 使用 `JavaVersion.VERSION_11` 字节码目标 |
| Gradle | **9.7.1**（仓库自带 Wrapper） | `gradle/wrapper/gradle-wrapper.properties` |
| AGP | **9.4.0** | `gradle/libs.versions.toml` |
| Android SDK | **Compile SDK 37** + 任意最新 `build-tools`（含 `lib/d8.jar`） | `app/build.gradle.kts` 同时兼容 `platforms/android-37/android.jar`、`platforms/android-37.0/android.jar` 及 `android-37*` 前缀 |
| Android NDK | **`28.2.13676358`** | 已在 `app/build.gradle.kts` 中固定，避免触发意外下载 |
| CMake | NDK 配套 CMake **≥ 3.18** | 构建 `libprotohub_zygisk.so`（`arm64-v8a` + `armeabi-v7a`） |
| Python | **Python 3.10+**（仅标准库） | 运行 `tools/distill_ndjson.py` 与离线测试 |

构建机请配置 `local.properties`（`sdk.dir=...`）或设置环境变量 `ANDROID_HOME` / `ANDROID_SDK_ROOT`。

---

## 2. 完整构建与测试命令速查

### 2.1 Java 离线 JUnit 4 单元测试（共 7 组测试类）

覆盖模块：`PluginRegistryTest`、`ChainProxySupportTest`、`ObjectGraphScannerTest`、`RuntimeLoggerTest`、`TrafficCapturePipelineTest`、`NetworkProbesTest`（含 `WeakIdentitySet` 身份与 GC 回收测试）、`HostBridgeTest`。

```bash
# Windows (PowerShell / CMD)
.\gradlew.bat :app:testDebugUnitTest

# Linux / macOS
./gradlew :app:testDebugUnitTest
```

### 2.2 构建独立 Zygisk 刷机包（零 APK，从同变体 `SingleArtifact.AAR` 打包）

```bash
# Debug 刷机包（不混淆，开启 VERBOSE_LOGS）
.\gradlew.bat :app:assembleZygiskDebug

# Release 刷机包（R8 裁剪 + RelWithDebInfo 原生库，关闭冗余调试日志）
.\gradlew.bat :app:assembleZygiskRelease
```

产出文件：
- `app/build/outputs/zygisk/protohub-zygisk-v0.2.0-debug.zip`
- `app/build/outputs/zygisk/protohub-zygisk-v0.2.0-release.zip`

打包门禁自动校验项（失败会直接中断构建）：
1. `zygisk-module/module.prop` 的 `id`（`protohub_zygisk`）、`version`（`v0.2.0`）、`versionCode`（`2`）与 `app/build.gradle.kts` 一致；
2. `d8` 输出且仅输出单个 `classes.dex`，大小处于 `8 B .. 16 MiB`；
3. AAR 中 `jni/arm64-v8a/libprotohub_zygisk.so` 与 `jni/armeabi-v7a/libprotohub_zygisk.so` 均存在且非空；
4. 模板 `zygisk-module/scope.conf` 仅含注释和空行（防止误把开发者个人包名打进发布包）；
5. `customize.sh`、`action.sh`、`META-INF/com/google/android/update-binary` 均具备 `0755` 可执行权限。

### 2.3 C++ 作用域解析宿主机单测（`scope_test.cpp`）

```bash
g++ -std=c++17 -Wall -Wextra -Iapp/src/main/cpp app/src/test/cpp/scope_test.cpp -o /tmp/scope_test && /tmp/scope_test
```

### 2.4 Python 离线蒸馏工具单测与 Shell 静态语法检查

```bash
python3 -B -m unittest discover -s tools/tests -v
sh -n zygisk-module/customize.sh && sh -n zygisk-module/action.sh && sh -n zygisk-module/META-INF/com/google/android/update-binary
```

---

## 3. 真机部署、配置与免重启热更新

### 3.1 首次刷入
1. 确认设备已安装 **KernelSU / SukiSU Ultra / APatch / Magisk** 且已启用 **Zygisk Next / ReZygisk / Magisk Zygisk**（Android 9–17，API 28–37）。
2. 在 Root 管理器中刷入 `protohub-zygisk-v0.2.0-debug.zip`（开发联调推荐）或 `release.zip`。
3. **重启一次设备**，让 Zygisk 注册 `zygisk/<abi>.so` 与 Companion。

### 3.2 配置目标进程白名单（`scope.conf`）
刷入后默认白名单为空，不托管任何第三方应用。通过 Root Shell 编辑活跃配置（**无需重启**）：

```bash
adb shell su -c 'cat > /data/adb/modules/protohub_zygisk/scope.conf << "EOF"
# 每行一个精确 Android 进程名
com.example.target
EOF
chmod 0600 /data/adb/modules/protohub_zygisk/scope.conf'
```

配置保存后，在目标应用**下次冷启动**时由 Root Companion 自动感知并加载；可随时运行诊断脚本确认配置合法性与原生卸载状态：

```bash
adb shell su -c 'sh /data/adb/modules/protohub_zygisk/action.sh'
```

正常输出中，正在运行的目标进程应显示 `resident_so_maps=0`（证明 `.so` 在移交后已完整卸载）。

### 3.3 免重启热更新
当仅修改 Java 源码（`probe/`、`capture/`、`bridge/`、`runtime/`）而未改动 `app/src/main/cpp/` 时，两个 ABI 的 `.so` SHA-256 保持一致：
1. 重新打包 ZIP 并直接刷入；
2. `customize.sh` 自动检测 `.so` 哈希一致，原子发布新版 `dex/classes.dex`、`action.sh` 与 `module.prop`，同时保留设备原有 `scope.conf`；
3. 强停并冷启目标应用即可加载新版 DEX，无需重启手机。

---

## 4. 真机联调、日志观察与端到端流量蒸馏

### 4.1 观察加载与探测日志

```bash
adb logcat -s ProtoHubZygisk
```

正常冷启动目标应用后应依次看到：
1. `Java runtime handed off for <proc> (memfd unmapped, dlclose scheduled)`
2. `TrafficProbePlugin attached (process=<proc>, initialProbesAttached=..., liveClients=...)`
3. 各探测器挂载日志（如 `OkHttpNetworkProbe attached to ...`、`RetrofitNetworkProbe discovered ...`、`MtopNetworkProbe attached ...`）。

### 4.2 拉取原始 NDJSON 流量并执行离线蒸馏

日常使用目标应用数分钟后，从设备拉取对应应用的原始分片文件：

```bash
# 查看生成的分片（优先外部私有目录，若无则检查 /data/data/<pkg>/files/protohub_captures）
adb shell su -c 'ls -lh /sdcard/Android/data/com.example.target/files/protohub_captures/'

# 拉取到本地工作目录
mkdir -p ./captures_target
adb pull /sdcard/Android/data/com.example.target/files/protohub_captures/. ./captures_target/

# 运行离线蒸馏工具生成声明式协议契约草案
python3 tools/distill_ndjson.py ./captures_target -o ./target_contract_draft.json
```

---

## 5. 常见故障排查清单

| 现象 | 可能原因 | 排查与处理方式 |
| --- | --- | --- |
| `logcat -s ProtoHubZygisk` 没有任何输出 | 未重启首次安装、Zygisk 未启用、`scope.conf` 存在非法行触发整份 Fail-Closed 拒绝、或进程名不匹配 | 执行 `sh /data/adb/modules/protohub_zygisk/action.sh` 检查模块启用态和 `scope.conf` 语法；用 `pidof` 核对精确进程名（含 `:suffix`） |
| `Java runtime handed off` 出现，但 `initialProbesAttached=0` | 宿主客户端为懒加载尚未初始化、使用自定义非 OkHttp/MTOP 栈、或对象图深度超过默认 `4` | 等待 20 秒观察 4 轮 `protohub-probe-rescan` 延迟补扫日志；确认宿主是否使用 OkHttp/Retrofit/MTOP；必要时补充 `RootProvider` 或新增 `NetworkProbe` |
| 探测器已挂载，但 `protohub_captures/` 下无 `.jsonl` 文件 | 触发了 `TrafficNoiseFilter`（如仅访问图片/埋点），或应用尚未发起业务 API 请求，或分片落在内部私有目录 | 在目标应用内操作真实业务列表/搜索页面；同时检查 `/data/data/<pkg>/files/protohub_captures/` |
| 热更新刷入后仍是旧 Java 逻辑 | 改动了 C++ 代码导致 `.so` SHA-256 变化，或目标应用尚未冷启动 | 查看 `customize.sh` 刷入输出提示；若提示需要重启则重启一次，否则 `am force-stop <pkg>` 后冷启 |
| 外部构建机报错找不到 `android.jar` 或 `d8.jar` | `local.properties` 缺失或 SDK 37 平台目录名差异 | 确认 `ANDROID_HOME` 或 `local.properties` 指向正确 SDK 根目录，且已安装 `platforms/android-37`（或 `android-37.0`）与任一 `build-tools` |
| `distill_ndjson.py` 报告 `malformed_lines_skipped > 0` | 拉取了宿主正在写入且未刷完尾行的当前活跃分片 | 属正常容错保护，工具会自动跳过不完整尾行而不中断；建议优先消费已轮转的旧分片或在目标应用切后台后再拉取 |
