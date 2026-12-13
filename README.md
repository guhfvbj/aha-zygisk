# ProtoHub Zygisk Runtime Container

`protohub-zygisk` 是一个面向 Android 9–17（API 28–37）的**独立、零 ART Hook、零 APK 依赖的多进程 Zygisk 运行时容器**，也是 ProtoHub 端侧协议自动化体系的底层底座。

---

## 最终目标与架构定位

- **终极愿景**：以本独立零 ART Hook Zygisk 容器为端侧底层，在用户日常使用手机的过程中，将常用各类 Android 应用逐步**自动蒸馏为结构化协议接口**，并通过 **MCP（Model Context Protocol）或其他统一工具协议**暴露为可直接调用的工具集，供个人 AI 助手使用。
- **架构分工原则（端侧宿主轻薄、控制与分析在进程外）**：
  - **宿主进程内（Zygisk 容器）**：仅承担极低开销的只读网络栈探测采集与轻量协议执行桥（按需复用宿主原生网络客户端与会话上下文），**绝不**将 MCP 服务端或大模型推理塞进宿主 App 进程；
  - **宿主进程外（控制面与分析面）**：由本地受控轮转存储、离线/异步 AI 蒸馏流水线以及独立 MCP / 统一工具协议网关承担流量聚类、语义分析、契约更新与工具暴露。

> 完整分层架构、端到端自动蒸馏闭环、生命周期时序、资源预算红线与 M0–M4 分阶段演进路线图请参阅 [docs/01-architecture-and-roadmap.md](docs/01-architecture-and-roadmap.md)。

---

## 端到端协议自动转换闭环

```text
日常使用常用 App ──► 零 ART Hook 静默探测采集（纯 Java 责任链只读观测 + 非阻塞异步落盘）
                          │
                          ▼  （初期 Demo 阶段不做脱敏，本地单机受控轮转保留完整原始报文；脱敏治理后置至 M4）
                 离线 / 异步 AI 自主蒸馏（确定性聚类 + LLM 语义分析 -> 识别意图、参数角色与响应 Schema）
                          │
                          ▼  （宿主 App 升级引发接口漂移时自动触发重分析与增量更新）
               声明式协议契约 & 工具定义 ──► 进程外 MCP / 统一工具网关 ──► 个人 AI 助手调用
                                                        │
                                                        ▼（按需 IPC 调度）
                                            宿主内轻量协议执行桥（复用原生网络栈与会话上下文）
```

1. **日常静默采集**：在白名单目标进程内通过 `ObjectGraphScanner` 与 `ChainProxySupport` 适配 OkHttp / Retrofit / MTOP / HttpGroup 等常见网络责任链，以非阻塞有界队列异步导出流量与轻量上下文，不干扰前台体验、不额外唤醒后台应用。
2. **分阶段数据策略**：M1–M2 及 M3 初期 Demo 阶段**不做脱敏处理**，在本地单机受控轮转目录保留完整原始报文（头、参数、请求体、响应体），确保 AI 分析无损识别会话字段、分页游标与复杂嵌套结构；可配置脱敏与敏感域过滤统一在 M4 加固阶段引入。
3. **AI 自主分析与更新**：离线/异步蒸馏管线自动归纳高频业务意图、参数角色与响应 Schema，持续生成和增量更新声明式契约，并在接口漂移时自动更新工具定义。
4. **MCP / 工具协议暴露**：进程外统一网关优先通过标准 MCP（预留 HTTP JSON-RPC 等扩展协议）向个人 AI 助手暴露工具，并按需桥接宿主内轻量执行器返回结构化结果。

---

## 分阶段演进路线图概览（M0 -> M4）

| 阶段 | 名称 | 核心目标与交付物 | 当前状态 |
| --- | --- | --- | --- |
| **M0** | 底层底座 | 独立零 ART Hook Zygisk 容器、`scope.conf` 多包名白名单、Companion `sealed memfd` 免重启热更、`HostPlugin` SPI、`ChainProxySupport` / `ObjectGraphScanner` 与离线单测 | 骨架已完成（待外部构建机验证及细节打磨） |
| **M1** | 静默流量探测器与原始导出 Demo | 主流 Java 网络栈通用只读探测器、非阻塞有界异步导出通道、本地轮转原始报文落盘（**不做脱敏**），验证低功耗与主线程零感知 | 规划中 |
| **M2** | AI 自主蒸馏引擎与声明式协议契约 | 离线/异步 AI 分析管线、确定性聚类 + LLM 语义归纳、输入输出契约与清洗规则自动生成、版本漂移检测与增量工具更新 | 规划中 |
| **M3** | 进程内执行桥与 MCP 工具暴露 | 打通「声明式契约 -> 宿主内轻量执行桥 -> 进程外 MCP / 统一工具网关」闭环，供个人 AI 助手实际调用并扩展至多款常用 App | 规划中 |
| **M4** | 脱敏治理与长期稳态加固 | 可配置脱敏引擎、敏感域排除（认证/支付/私信等）、外发前清洗与留存治理、契约审批与回滚、全量离线回归测试集 | 规划中 |

---

## 核心工程特性（M0 底座）

- **零外部框架依赖，零 APK 安装**：以标准 Zygisk 模块刷机包交付（`zygisk/<abi>.so` + `dex/classes.dex` + `scope.conf`），不依赖 Xposed/LSPosed 等外部注入框架，直接兼容 Magisk、KernelSU、SukiSU Ultra、APatch 与 Zygisk Next / ReZygisk。
- **零 ART Hook，保留原生 JIT/AOT 性能**：不修改任何 `ArtMethod`，不触发 ART 反优化（deoptimization）与全局方法分发开销，宿主应用保持原有启动速度与运行期吞吐性能。
- **严格多进程隔离与零常驻开销**：
  - `system_server`、`child zygote` 以及未命中 `scope.conf` 白名单的所有进程在 `preAppSpecialize` / `preServerSpecialize` 立即调用 `DLCLOSE_MODULE_LIBRARY` 卸载，不消耗内存与线程；
  - 命中目标的进程在 `postAppSpecialize` 完成 `InMemoryDexClassLoader` 加载并移交 Java 入口后，由 RAII 守卫强制 `dlclose` 卸载原生 `.so`，进程内原生常驻占用为 0。
- **免重启 DEX 与白名单热更新**：Root Companion 对 `scope.conf` 与 `dex/classes.dex` 均实施 `stat(dev, ino, size, mtime)` 校验缓存，并通过不可变封存 `memfd` + `SCM_RIGHTS` 分发 DEX；首次安装或 `.so` 变更仅需重启一次，后续所有 Java 插件与 `scope.conf` 更新均可在目标进程下次冷启动时免重启生效。
- **面向 Android 15–17 的现代构建配置**：对齐 AGP `9.4.0`、Gradle `9.7.1`、Compile SDK `37`、NDK `28.2.13676358`，启用 `-DANDROID_STL=none`、`-fno-exceptions -fno-rtti`、`-Wl,-z,max-page-size=16384`（16KB 页对齐），直接经 `d8` 输出单 `classes.dex`。

---

## 目录结构

```text
protohub-zygisk/
├── README.md
├── docs/
│   └── 01-architecture-and-roadmap.md          # 架构设计、端到端闭环、预算红线与 M0-M4 演进路线图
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

> 注：若刚执行过免重启刷机热更且设备尚未重启，`/data/adb/modules_update/protohub_zygisk/scope.conf` 当前优先于活跃目录生效；该优先级细节已列入 M0 后续待打磨项（详见架构文档 §8 M0 节）。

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
