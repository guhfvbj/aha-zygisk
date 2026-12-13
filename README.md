# ProtoHub Zygisk Runtime Container

`protohub-zygisk` 是一个面向 Android 9–17（API 28–37）的**独立、零 ART Hook、零 APK 依赖的通用多进程 Zygisk 运行时容器**。项目提供轻量级的 Native 加载底座、基于 `scope.conf` 的多包名/多进程白名单调度、基于 `sealed memfd` 的免重启 DEX 热更新通道，以及可扩展的纯 Java 插件化接口层（SPI）。

> 详细架构设计、生命周期时序、资源预算红线与 M0–M3 分阶段演进路线图请参阅 [docs/01-architecture-and-roadmap.md](docs/01-architecture-and-roadmap.md)。

---

## 核心工程特性

- **零外部框架依赖，零 APK 安装**：以标准 Zygisk 模块刷机包交付（`zygisk/<abi>.so` + `dex/classes.dex` + `scope.conf`），不依赖 Xposed/LSPosed 等外部注入框架，直接兼容 Magisk、KernelSU、SukiSU Ultra、APatch 与 Zygisk Next / ReZygisk。
- **零 ART Hook，保留原生 JIT/AOT 性能**：不修改任何 `ArtMethod`，不触发 ART 反优化（deoptimization）与全局方法分发开销，宿主应用保持原有启动速度与运行期吞吐性能。
- **严格多进程隔离与零常驻开销**：
  - `system_server`、`child zygote` 以及未命中 `scope.conf` 白名单的所有进程在 `preAppSpecialize` / `preServerSpecialize` 立即调用 `DLCLOSE_MODULE_LIBRARY` 卸载，不消耗内存与线程；
  - 命中目标的进程在 `postAppSpecialize` 完成 `InMemoryDexClassLoader` 加载并移交 Java 入口后，由 RAII 守卫强制 `dlclose` 卸载原生 `.so`，进程内原生常驻占用为 0。
- **免重启 DEX 与白名单热更新**：Root Companion 对 `scope.conf` 与 `dex/classes.dex` 均实施 `stat(dev, ino, size, mtime)` 校验缓存，优先读取 `modules_update` 目录，并通过不可变封存 `memfd` + `SCM_RIGHTS` 分发 DEX；首次安装或 `.so` 变更仅需重启一次，后续所有 Java 插件与 `scope.conf` 更新均可在目标进程下次冷启动时免重启生效。
- **面向 Android 15–17 的现代构建配置**：对齐 AGP `9.4.0`、Gradle `9.7.1`、Compile SDK `37`、NDK `28.2.13676358`，启用 `-DANDROID_STL=none`、`-fno-exceptions -fno-rtti`、`-Wl,-z,max-page-size=16384`（16KB 页对齐），直接经 `d8` 输出单 `classes.dex`。

---

## 目录结构

```text
protohub-zygisk/
├── README.md
├── docs/
│   └── 01-architecture-and-roadmap.md          # 架构设计、预算红线与 M0-M3 演进路线图
├── build.gradle.kts                            # 根工程 Gradle 插件声明
├── settings.gradle.kts                         # 工程名称与模块注册
├── gradle.properties                           # Gradle / AndroidX 构建参数
├── gradlew / gradlew.bat                       # Gradle 9.7.1 Wrapper
├── gradle/
│   ├── libs.versions.toml                      # 统一版本目录（AGP 9.4.0 / JUnit 4）
│   └── wrapper/
│       ├── gradle-wrapper.jar
│       └── gradle-wrapper.properties
├── app/
│   ├── build.gradle.kts                        # 纯库编译 -> 单 classes.dex -> Zygisk ZIP 打包
│   ├── proguard-rules.pro                      # R8 保留规则
│   └── src/
│       ├── main/
│       │   ├── cpp/
│       │   │   ├── CMakeLists.txt              # C++17 无 STL、16KB 页对齐构建脚本
│       │   │   ├── zygisk.hpp                  # 官方 Zygisk API v5 头文件
│       │   │   └── zygisk_entry.cpp            # 多进程白名单、Companion 协议与 memfd 加载器
│       │   └── java/com/protohub/zygisk/
│       │       ├── ZygiskEntry.java            # Native 移交入口与 Application 就绪等待
│       │       ├── RuntimeBootstrap.java       # 插件调度与 Application 替换重绑
│       │       ├── runtime/
│       │       │   ├── AppRuntimeContext.java  # 进程上下文与轻量反射缓存辅助
│       │       │   ├── HostPlugin.java         # 插件 SPI 接口
│       │       │   ├── PluginRegistry.java     # 线程安全插件注册与进程路由表
│       │       │   ├── ChainProxySupport.java  # 纯 Java 动态代理与 CopyOnWriteArrayList 工具
│       │       │   ├── ObjectGraphScanner.java # 带深度/节点/时间预算的轻量对象发现器
│       │       │   └── RuntimeLogger.java      # 有界环形内存日志 + Logcat 封装
│       │       └── sample/
│       │           └── SampleNoopPlugin.java   # 最小零依赖示例插件
│       └── test/java/com/protohub/zygisk/
│           ├── PluginRegistryTest.java         # 路由表与示例插件单元测试
│           ├── ChainProxySupportTest.java      # 动态代理与 COW 原子替换单元测试
│           ├── ObjectGraphScannerTest.java     # 对象扫描深度/节点预算与防环测试
│           └── RuntimeLoggerTest.java          # 有界环形覆盖与截断测试
└── zygisk-module/
    ├── module.prop                             # 模块元信息（与 app/build.gradle.kts 强校验）
    ├── scope.conf                              # 目标进程白名单模板（默认不启用任何第三方应用）
    ├── customize.sh                            # 安装校验、用户配置保留与免重启热同步脚本
    ├── action.sh                               # Root 管理器一键诊断、热同步与目标重载脚本
    └── META-INF/com/google/android/
        ├── update-binary
        └── updater-script
```

---

## 配置目标进程白名单（`scope.conf`）

模块默认附带的 [`zygisk-module/scope.conf`](zygisk-module/scope.conf) 不启用任何第三方应用，所有示例行均以 `#` 注释。

刷入模块后，可通过 Root Shell 编辑设备上的 `/data/adb/modules/protohub_zygisk/scope.conf`：

```ini
# 每行填写一个精确的 Android 进程名（与 Zygote nice_name 一致）
# 支持 '#' 整行注释与行内注释，自动忽略空行与首尾空白
com.example.demo
com.example.demo:worker   # 支持独立子进程配置
```

保存后**无需重启设备**。Root Companion 在下次应用启动时自动通过 `stat` 感知 `scope.conf` 变更并刷新内存缓存，目标进程冷启动即生效。

---

## 外部构建机编译与测试

请在配置好 JDK 21、Android SDK（API 37 + build-tools）与 NDK `28.2.13676358` 的 Windows / Linux 构建机上执行以下命令（确保 `local.properties` 已配置 `sdk.dir` 或已导出 `ANDROID_HOME`）：

### 1. 运行离线 JUnit 4 单元测试

```bash
# Linux / macOS
./gradlew :app:testDebugUnitTest

# Windows (PowerShell / CMD)
.\gradlew.bat :app:testDebugUnitTest
```

### 2. 构建独立 Zygisk 刷机包（零 APK）

```bash
# 构建 Debug 刷机包
./gradlew :app:assembleZygiskDebug

# 构建 Release 刷机包（启用 R8 混淆裁剪 + RelWithDebInfo 原生产物）
./gradlew :app:assembleZygiskRelease
```

产物路径：
- `app/build/outputs/zygisk/protohub-zygisk-v0.1.0-debug.zip`
- `app/build/outputs/zygisk/protohub-zygisk-v0.1.0-release.zip`

---

## 刷入与免重启热更新流程

1. **首次刷入**：在 SukiSU Ultra / KernelSU / APatch / Magisk 管理器中刷入生成的 ZIP 包，并**重启一次设备**以让 Zygisk 注册 `zygisk/<abi>.so`。
2. **配置作用域**：向 `/data/adb/modules/protohub_zygisk/scope.conf` 添加需要托管的进程名。
3. **免重启热更新**：当仅修改 Java 插件逻辑（原生 `.so` 的 SHA-256 未变更）并重新刷入新 ZIP 时：
   - `customize.sh` 会自动保留设备已有的自定义 `scope.conf`，并将新 `dex/classes.dex`、`action.sh`、`module.prop` 原子同步至 `/data/adb/modules/protohub_zygisk/`；
   - 无需重启设备，强行停止并重新启动目标应用（或在 Root 管理器中点击模块 **Action** 按钮）即可通过 Companion 刷新 `sealed memfd` 并加载新版 DEX。
4. **日志查看**：
   ```bash
   adb logcat -s ProtoHubZygisk
   ```
