# 05. 正式开发、构建、测试与真机联调手册

本文档提供 **AHA**（`aha-zygisk`，`v0.2.0`）的外部构建机环境配置、全套离线测试与零 APK 刷机包打包命令、真机部署与免重启热更新流程、流量拉取蒸馏实操步骤以及常见故障排查清单。

---

## 1. 外部构建机环境要求

> **重要约定**：不在 Android 手机本机容器内执行任何 Gradle、Kotlin、Java、CMake 或 NDK 编译构建命令；全部编译打包与 JUnit 测试统一在外部 Windows / Linux 构建机完成。

| 组件 | 要求版本 | 说明 |
| --- | --- | --- |
| JDK | **JDK 21**（或兼容 Gradle 9.7.1 的 JDK） | `app/build.gradle.kts` 使用 `JavaVersion.VERSION_21` |
| Gradle | **9.7.1**（仓库自带 Wrapper） | `gradle/wrapper/gradle-wrapper.properties` |
| AGP | **9.4.0** | `gradle/libs.versions.toml` |
| Android SDK | **Compile SDK 37** + 任意最新 `build-tools`（含 `lib/d8.jar`） | `app/build.gradle.kts` 同时兼容 `platforms/android-37/android.jar`、`platforms/android-37.0/android.jar` 及 `android-37*` 前缀 |
| Android NDK | **`28.2.13676358`** | 默认固定在 `app/build.gradle.kts`，可通过 `-Paha.ndkVersion=...` 覆盖 |
| CMake | NDK 配套 CMake **≥ 3.18** | 构建 `libaha_zygisk.so`（`arm64-v8a` + `armeabi-v7a`） |
| Node.js | **Node.js 20+** | 构建与测试 `webui-src/`（AHA Console） |
| Python | **Python 3.10+**（仅标准库） | 运行 `tools/aha_cli.py`、`tools/aha_mcp.py`、`tools/distill_ndjson.py` 与离线测试 |

构建机请配置 `local.properties`（`sdk.dir=...`）或设置环境变量 `ANDROID_HOME` / `ANDROID_SDK_ROOT`。

---

## 2. 完整构建与测试命令速查

### 2.1 Java 离线 JUnit 4 单元测试（共 15 组测试类）

覆盖模块：`AuthSnapshotVaultTest`、`ByteDanceTtnetProbeTest`、`CapturePolicyRegistryTest`、`CapturedEndpointIndexTest`、`ChainProxySupportTest`、`DexStaticHolderIndexerTest`、`HostBridgeServerTest`、`HostBridgeTest`、`JsseTlsProbeTest`、`NetworkProbesTest`（含 `WeakIdentitySet` 身份与 GC 回收测试）、`ObjectGraphScannerTest`、`PluginRegistryTest`、`RuntimeLoggerTest`、`SettledEndpointRegistryTest`、`TrafficCapturePipelineTest`。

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
- `app/build/outputs/zygisk/aha-zygisk-v0.2.0-debug.zip`
- `app/build/outputs/zygisk/aha-zygisk-v0.2.0-release.zip`

打包门禁自动校验项（失败会直接中断构建）：
1. `zygisk-module/module.prop` 的 `id`（`aha_zygisk`）、`version`（`v0.2.0`）、`versionCode`（`2`）与 `app/build.gradle.kts` 一致；
2. `d8` 输出且仅输出单个 `classes.dex`，大小处于 `8 B .. 16 MiB`；
3. AAR 中 `jni/arm64-v8a/libaha_zygisk.so` 与 `jni/armeabi-v7a/libaha_zygisk.so` 均存在且非空；
4. 模板 `zygisk-module/scope.conf` 仅含注释和空行（防止误把开发者个人包名打进发布包）；
5. `zygisk-module/webui.sh` 与 `zygisk-module/webroot/index.html` 均存在且非空；
6. `customize.sh`、`action.sh`、`webui.sh`、`META-INF/com/google/android/update-binary` 均具备 `0755` 可执行权限，`webroot/**` 文件具备 `0644` 权限。

### 2.3 C++ 作用域解析宿主机单测（`scope_test.cpp`）

```bash
g++ -std=c++17 -Wall -Wextra -Iapp/src/main/cpp app/src/test/cpp/scope_test.cpp -o /tmp/scope_test && /tmp/scope_test
```

### 2.4 AHA Console（WebUI）构建与测试、Python 离线单测及 Shell 静态语法检查

```bash
cd webui-src && npm test && npm run build && cd ..
node --check zygisk-module/webroot/app.js
sh -n zygisk-module/webui.sh zygisk-module/action.sh zygisk-module/customize.sh zygisk-module/META-INF/com/google/android/update-binary tools/aha
python3 -B -m unittest discover -s tools/tests -v
```

其中 `tools/tests/test_webui_assets.py` 会离线校验 `webui.sh` 全部子命令（含 `scope.hpp` 同构边界拦截与原子写回）、`webroot/` 零外链离线契约与双模式桥接结构，以及 `app/build.gradle.kts` 与 `customize.sh` 的打包与热同步一致性。

---

## 3. 真机部署、配置与免重启热更新

### 3.1 首次刷入
1. 确认设备已安装 **KernelSU / SukiSU Ultra / APatch / Magisk** 且已启用 **Zygisk Next / ReZygisk / Magisk Zygisk**（Android 9–17，API 28–37）。
2. 在 Root 管理器中刷入 `aha-zygisk-v0.2.0-debug.zip`（开发联调推荐）或 `aha-zygisk-v0.2.0-release.zip`。
3. **重启一次设备**，让 Zygisk 注册 `zygisk/<abi>.so` 与 Companion。

### 3.2 使用 AHA Console（SukiSU Ultra / KernelSU / APatch 内置 WebUI）管理模块
模块内置完全离线的 **AHA Console**（由 `webui-src/` 构建输出至 `zygisk-module/webroot/`，配合 `webui.sh`），保留管理器的 `/internal/colors.css` 与 `/internal/insets.css` 入口，沿用宿主窗口安全区，控件使用内置双色主题。在 Root 管理器的模块列表中点击 **AHA Runtime** 旁的 **WebUI / 打开** 图标即可进入：
1. **概览（运行 / 日志）**：查看模块版本、启用态、Zygisk 实现与版本、活跃 DEX 体积与 SHA-256 前 12 位、白名单计数，监控运行中托管进程的 PID 与 `resident_so_maps=0` 卸载状态，支持一键强停目标应用；切换至「日志」分段可查看 `action.sh` 只读诊断摘要与 `AhaRuntime` 近期 Logcat，支持按等级与关键词筛选及一键复制。
2. **作用域（应用 / 配置文件）**：支持**应用勾选模式**（优先调用 SukiSU / KernelSU 原生 `getPackagesInfo` 与 `ksu://icon/<pkg>` 展示应用图标、应用名称与版本号，支持搜索与筛选、保留现有 `:suffix` 子进程与注释批量保存）与**原始 `scope.conf` 文本模式**（实时执行与 `scope.hpp` 同构校验并原子替换），免重启并在应用下次冷启动生效。
3. **捕获**：展示白名单各应用的 `aha_captures/capture-*.jsonl` 分片统计（自动兼容 `/proc/1/root/data/user/0/<pkg>` 挂载命名空间回退），支持切换单应用采集模式（`full` / `auth_only` / `errors_only`），展开预览最近捕获记录并在抽屉弹窗查看完整原始请求/响应头与正文，支持一键**导出到 `/sdcard/Download/AhaCaptures/<pkg>/`** 与带二次确认的**清空分片**。
4. **工具**：按应用分组展示已蒸馏沉淀的结构化协议工具契约（同时扫描 `/data/adb/modules/aha_zygisk/tools/` 与 `/data/adb/aha/tools/`，兼容 AHA Distiller 的 `aha.contract.draft.v1` 输出及单应用工具注册表 JSON），支持一键同步去重规则、查看参数与输入/输出 Schema、复制单个工具契约 JSON 以及复制外部 Agent 读取命令（`AHA_RAW_JSON=1 sh /data/adb/modules/aha_zygisk/webui.sh tools`、`tools/aha_cli.py`、`tools/aha_mcp.py`）。

> 若在普通桌面/手机浏览器直接打开 `zygisk-module/webroot/index.html`，页面会提示未连接 WebUI，并提供可选「加载演示数据」便于离线预览界面交互。

#### 外观与导航

点击右上角的双滑杆图标打开外观面板。顶部预览可点按或横向拖动，切换预览不会离开当前页面。设置即时生效，点「完成」或下滑面板顶部的短横条即可返回。

- 主题可跟随系统，也可固定为浅色或深色。常规界面使用蓝色和中性色，警告与危险操作保留独立提示色。
- 「悬浮底栏」在悬浮胶囊和贴底导航间切换。「液态玻璃」只用于悬浮胶囊。长按并横向拖动可观察选中块的折射、色散和回弹，松手后切换页面。
- 「背景模糊」与「渐进式背景模糊」分别控制顶栏、底栏的模糊与边缘渐变。可调模糊半径、玻璃不透明度、边缘折射、色散和高光强度。关闭界面动效或系统启用减少动态效果时，导航直接跟手定位。
- 可隐藏底栏文字、显示白名单条数和工具数量角标，或逐项更换图标。支持 4 MB 以内的 PNG、JPEG、WebP，依赖管理器提供文件选择器。图片在本地缩放为 88 × 88 像素的 PNG。恢复默认外观会保留自定义图标，图标可单独恢复。

外观偏好保存在当前 WebView 的本地存储中（键名 `aha.console.appearance.v1`），不写入模块配置。存储受限时只在当前会话生效。滤镜效果取决于 WebView 的合成能力，缺少 SVG 折射支持时保留高光与阴影，缺少背景模糊时使用实色背景。

设计参考 [SukiSU Nova 悬浮导航](https://github.com/SukiSU-Nova/SukiSU-Nova/blob/main/manager/app/src/main/java/com/sukisu/nova/ui/component/FloatingBottomBar.kt) 和 [ColorUI](https://github.com/weilanwl/coloruicss)。WebUI 采用本地 CSS、SVG 滤镜和指针事件实现，无需外部样式库或在线资源。

### 3.3 命令行配置目标进程白名单（`scope.conf`）
也可直接通过 `tools/aha scope add <pkg>` 或 Root Shell 编辑活跃配置（**无需重启**）：

```bash
adb shell su -c 'cat > /data/adb/modules/aha_zygisk/scope.conf << "EOF"
# 每行一个精确 Android 进程名
com.example.target
EOF
chmod 0600 /data/adb/modules/aha_zygisk/scope.conf'
```

配置保存后，在目标应用**下次冷启动**时由 Root Companion 自动感知并加载；可随时运行诊断脚本确认配置合法性与原生卸载状态：

```bash
adb shell su -c 'sh /data/adb/modules/aha_zygisk/action.sh'
```

正常输出中，正在运行的目标进程应显示 `resident_so_maps=0`（证明 `.so` 在移交后已完整卸载）。

### 3.4 免重启热更新
当仅修改 Java 源码（`probe/`、`capture/`、`bridge/`、`runtime/`）或 AHA Console 资产（`zygisk-module/webui.sh`、`zygisk-module/webroot/**`）而未改动 `app/src/main/cpp/` 时，两个 ABI 的 `.so` SHA-256 保持一致：
1. 重新打包 ZIP 并直接刷入；
2. `customize.sh` 自动检测 `.so` 哈希一致，原子发布新版 `dex/classes.dex`、`action.sh`、`module.prop`、`webui.sh` 与 `webroot/`（自动清理旧静态残留），同时保留设备原有 `scope.conf`；
3. 重新打开 AHA Console 即刻生效；强停并冷启目标应用即可加载新版 DEX，无需重启手机。

---

## 4. 真机联调、日志观察与端到端流量蒸馏

### 4.1 观察加载与探测日志

```bash
adb logcat -s AhaRuntime
```

正常冷启动目标应用后应依次看到：
1. `Java runtime handed off for <proc> (dex buffer released, dlclose scheduled)`
2. `TrafficProbePlugin attached (process=<proc>, initialProbesAttached=..., liveClients=...)`
3. 各探测器挂载日志（如 `OkHttpNetworkProbe attached to ...`、`RetrofitNetworkProbe discovered ...`、`MtopNetworkProbe attached ...`）。

### 4.2 拉取原始 NDJSON 流量并执行离线蒸馏

日常使用目标应用数分钟后，从设备拉取对应应用的原始分片文件（或在设备端直接运行 `tools/aha distill <pkg> --install --sync-settled`）：

```bash
# 查看生成的分片（优先外部私有目录，若无则检查 /data/data/<pkg>/files/aha_captures）
adb shell su -c 'ls -lh /sdcard/Android/data/com.example.target/files/aha_captures/'

# 拉取到本地工作目录
mkdir -p ./captures_target
adb pull /sdcard/Android/data/com.example.target/files/aha_captures/. ./captures_target/

# 运行 AHA Distiller 生成声明式协议契约草案
python3 tools/distill_ndjson.py ./captures_target -o ./target_contract_draft.json
```

---

## 5. 常见故障排查清单

| 现象 | 可能原因 | 排查与处理方式 |
| --- | --- | --- |
| `logcat -s AhaRuntime` 没有任何输出 | 未重启首次安装、Zygisk 未启用、`scope.conf` 存在非法行触发整份 Fail-Closed 拒绝、或进程名不匹配 | 执行 `sh /data/adb/modules/aha_zygisk/action.sh` 检查模块启用态和 `scope.conf` 语法；用 `pidof` 核对精确进程名（含 `:suffix`） |
| `Java runtime handed off` 出现，但 `initialProbesAttached=0` | 宿主客户端为懒加载尚未初始化、使用自定义非 OkHttp/MTOP 栈、或对象图深度超过默认 `4` | 等待 20 秒观察 4 轮 `aha-probe-rescan` 延迟补扫日志；确认宿主是否使用 OkHttp/Retrofit/MTOP；必要时补充 `RootProvider` 或新增 `NetworkProbe` |
| 探测器已挂载，但 `aha_captures/` 下无 `.jsonl` 文件 | 触发了 `TrafficNoiseFilter`（如仅访问图片/埋点），或应用尚未发起业务 API 请求，或分片落在内部私有目录 | 在目标应用内操作真实业务列表/搜索页面；同时检查 `/data/data/<pkg>/files/aha_captures/` |
| 热更新刷入后仍是旧 Java 逻辑 | 改动了 C++ 代码导致 `.so` SHA-256 变化，或目标应用尚未冷启动 | 查看 `customize.sh` 刷入输出提示；若提示需要重启则重启一次，否则 `am force-stop <pkg>` 后冷启 |
| 外部构建机报错找不到 `android.jar` 或 `d8.jar` | `local.properties` 缺失或 SDK 37 平台目录名差异 | 确认 `ANDROID_HOME` 或 `local.properties` 指向正确 SDK 根目录，且已安装 `platforms/android-37`（或 `android-37.0`）与任一 `build-tools` |
| `distill_ndjson.py` 报告 `malformed_lines_skipped > 0` | 拉取了宿主正在写入且未刷完尾行的当前活跃分片 | 属正常容错保护，工具会自动跳过不完整尾行而不中断；建议优先消费已轮转的旧分片或在目标应用切后台后再拉取 |
