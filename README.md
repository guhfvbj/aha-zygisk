# ProtoHub Zygisk Runtime

`protohub-zygisk` 是一个面向 Android 9–17（API 28–37）的**独立、零 ART Hook、零 APK 依赖的 Zygisk 静默流量采集与协议桥运行时底座**。

---

## 总体目标与架构定位

- **总体目标**：以本独立零 ART Hook Zygisk 容器为端侧底层，在用户日常正常使用常用 Android 应用的过程中静默采集高信噪比原始流量，经由进程外离线/异步 AI 蒸馏流水线自动归约为结构化协议契约，并最终通过 **MCP（Model Context Protocol）或其他统一工具协议**暴露为可直接调用的工具集，供个人 AI 助手使用。
- **架构分工原则（端侧宿主轻薄、控制与分析在进程外）**：
  - **宿主进程内（Zygisk 容器）**：仅承担零 ART Hook 的纯 Java 网络栈只读探测采集、精准冗余筛选、异步 NDJSON 轮转导出，以及基于弱引用客户端注册表的轻量协议执行桥；**绝不**在宿主进程内运行 MCP 服务端或大模型推理。
  - **宿主进程外（控制面与分析面）**：由离线/异步蒸馏脚本（如 `tools/distill_ndjson.py`）、大模型语义分析流水线与独立 MCP / HTTP JSON-RPC 统一工具网关承担契约归约、漂移更新与工具暴露。

> 完整架构设计与技术路线请参阅 [docs/01-architecture-and-roadmap.md](docs/01-architecture-and-roadmap.md)。

---

## 整体技术路线闭环

```text
日常使用常用 App ──► 零 ART Hook 多栈网络探测器（OkHttp / Retrofit / MTOP，预留 HttpGroup 扩展）
                          │
                          ▼  热路径噪音预过滤 + 跨层去重 + 精准冗余采样 + 轻量前台 Activity 标记
                 非阻塞有界队列 -> 单线程按需休眠异步导出原始 NDJSON (.jsonl)（带磁盘配额轮转）
                          │
                          ▼  （初期 Demo 保留完整原始报文便于无损分析；管线预留脱敏处理器扩展口）
                 进程外离线 / 异步蒸馏（tools/distill_ndjson.py + LLM 语义分析 -> 声明式协议契约）
                          │
                          ▼
               进程外统一工具网关（MCP / HTTP JSON-RPC）──► 个人 AI 助手调用
                          │
                          ▼（按需调度）
               宿主内轻量协议执行桥（WeakReference 客户端注册表 + OkHttp/MTOP 反射执行器）
```

---

## 核心工程能力

- **严谨的 Native 加载与单真源配置（`app/src/main/cpp/`）**：
  - `scope.hpp` 实施严格的 Android 进程名语法校验（拒绝非法字符、超长项与超额条目）；
  - Root Companion 仅以活跃目录 `/data/adb/modules/protohub_zygisk/` 为唯一真源，通过 `O_NOFOLLOW` + 双 `stat` 快照读取、空作用域自动回收 DEX 缓存、`F_GET_SEALS` 全量封存校验与 `SCM_RIGHTS` 传递不可变 `memfd`；
  - 非白名单进程、`system_server`、`child zygote` 在 `preAppSpecialize`/`preServerSpecialize` 立即 `DLCLOSE_MODULE_LIBRARY` 卸载；白名单进程在 `postAppSpecialize` 完成 `InMemoryDexClassLoader` 移交后由 `DlcloseGuard` 强制卸载 `.so`，常驻原生映射数为 0。
- **多栈零 ART Hook 网络探测（`probe/`）**：
  - `TrafficProbePlugin` 统一调度 `RetrofitNetworkProbe`（支持常规与 R8 混淆结构特征识别并自动联动底层 OkHttp）、`OkHttpNetworkProbe`（`CopyOnWriteArrayList` 原子挂入纯 Java `Interceptor` 动态代理，使用 `Response.peekBody` 非破坏读取响应流）与 `MtopNetworkProbe`（`AbstractFilterManager` `beforeFilters`/`afterFilters` 动态代理包装与 `getName()` 透传），并开放 `NetworkProbe` 接口供后续接入 `HttpGroup` 等框架。
  - 启动期仅执行有限次低频延迟重扫以覆盖懒加载客户端，扫完即退，不留常驻高频轮询线程。
- **低功耗高效率采集与精准冗余（`capture/`）**：
  - `TrafficNoiseFilter` 在热路径直接剔除图片/音视频/字体/静态前端资源、埋点/心跳/日志上报、非业务二进制与超限大包；
  - `PreciseRedundancySampler` 融合跨层去重窗口、按归一化端点与参数键分组、有限份对照样本保留、**非 2xx 错误预留槽位**、**新响应结构指纹预留槽位**与重复计数抑制；
  - `PageContextTracker` 通过 `ActivityLifecycleCallbacks` 轻量记录前台 Activity 与时间偏移（零视图遍历）；
  - `RotatingNdjsonWriter` 通过有界队列 + 单线程阻塞休眠异步输出原始 `.jsonl` 分片，并强制执行单分片上限与总磁盘配额淘汰；`CaptureRecordProcessor` 预留后期可配置脱敏扩展口。
- **弱引用客户端注册表与轻量协议执行桥（`bridge/`）**：
  - `HostClientRegistry` 仅以 `WeakReference` 登记存活宿主客户端，不阻碍 GC；
  - `CompositeProtocolExecutor`、`OkHttpProtocolExecutor` 与 `MtopProtocolExecutor` 提供声明式 `ProtocolRequest` -> `ProtocolResponse` 纯 Java 执行能力。
- **离线 NDJSON 蒸馏辅助工具（`tools/distill_ndjson.py`）**：
  - 仅依赖 Python 标准库，汇总 `.jsonl` 原始流量，自动归约请求参数角色（必填/选填/常量/枚举候选/分页候选）、响应 JSON Schema 树、错误变体与 MCP 友好的工具契约草案。

---

## 目录结构

```text
protohub-zygisk/
├── README.md
├── docs/
│   └── 01-architecture-and-roadmap.md
├── build.gradle.kts / settings.gradle.kts / gradle.properties / gradlew*
├── gradle/
│   ├── libs.versions.toml
│   └── wrapper/
├── app/
│   ├── build.gradle.kts                        # SingleArtifact.AAR 提取 + JavaExec d8.jar 打包
│   ├── proguard-rules.pro                      # R8 保留规则
│   └── src/
│       ├── main/
│       │   ├── cpp/
│       │   │   ├── CMakeLists.txt
│       │   │   ├── scope.hpp                   # 严格 scope.conf 进程名解析器
│       │   │   ├── zygisk.hpp                  # Zygisk API v5 头文件
│       │   │   └── zygisk_entry.cpp            # Companion 单真源缓存 + sealed memfd 加载器
│       │   └── java/com/protohub/zygisk/
│       │       ├── ZygiskEntry.java
│       │       ├── RuntimeBootstrap.java
│       │       ├── runtime/                    # AppRuntimeContext / HostPlugin / PluginRegistry / ChainProxySupport / ObjectGraphScanner / RuntimeLogger
│       │       ├── capture/                    # CaptureRecord / TrafficNoiseFilter / EndpointNormalizer / PreciseRedundancySampler / PageContextTracker / CaptureRecordProcessor / CaptureSink / RotatingNdjsonWriter / CapturePipeline
│       │       ├── bridge/                     # HostClientRegistry / ProtocolRequest / ProtocolResponse / HostProtocolExecutor / OkHttpProtocolExecutor / MtopProtocolExecutor / CompositeProtocolExecutor
│       │       ├── probe/                      # NetworkProbe / OkHttpNetworkProbe / RetrofitNetworkProbe / MtopNetworkProbe / TrafficProbePlugin
│       │       └── sample/                     # SampleNoopPlugin
│       └── test/
│           ├── cpp/scope_test.cpp
│           └── java/com/protohub/zygisk/       # 7 组离线 JUnit 4 单元测试
├── tools/
│   ├── distill_ndjson.py                       # 零第三方依赖离线 NDJSON 蒸馏脚本
│   └── tests/test_distill_ndjson.py            # Python unittest 测试集
└── zygisk-module/
    ├── module.prop                             # v0.2.0 / versionCode=2
    ├── scope.conf                              # 默认空白名单模板
    ├── customize.sh                            # mktemp+chmod+mv 原子热发布 + 活跃 scope.conf 保护
    ├── action.sh                               # 只读诊断（版本/DEX/作用域校验/进程 .so 映射核验）
    └── META-INF/com/google/android/
        ├── update-binary
        └── updater-script
```

---

## 原始 NDJSON 输出格式与离线蒸馏脚本用法

端侧捕获样本默认写入目标应用私有目录 `.../files/protohub_captures/capture-<ts>-<seq>.jsonl`，每行为一条完整原始 JSON 记录（包含 `timestamp_ms`、`package_name`、`stack`、`method`、`url`、`endpoint_key`、`query_params`、`request_headers`、`request_body`、`status_code`、`response_headers`、`response_body`、`page_activity`、`page_offset_ms`、`schema_fingerprint`、`sample_reason`、`duplicate_suppressed_count` 等字段）。

导出 `.jsonl` 文件或目录到本地后，可直接运行离线蒸馏工具生成契约草案：

```bash
# 对单个文件或整个目录执行离线蒸馏并输出契约草案 JSON
python3 tools/distill_ndjson.py /path/to/protohub_captures -o contracts-draft.json

# 运行 Python 离线单元测试
python3 -m unittest discover -s tools/tests -v
```

---

## 配置白名单（`scope.conf`）

刷入模块后，编辑活跃目录下的 `/data/adb/modules/protohub_zygisk/scope.conf`（每行一个精确 Android 进程名，支持 `#` 注释，保存后下次冷启动自动生效，升级刷包时绝不覆盖用户活跃配置）：

```ini
com.example.demo
com.example.demo:worker
```

---

## 外部构建机编译与验证

在配置好 JDK 21、Android SDK（API 37，自动兼容 `platforms/android-37` 与 `platforms/android-37.0` 目录布局）及 NDK `28.2.13676358` 的 Windows / Linux 构建机上执行：

```bash
# 运行离线 JUnit 4 单元测试（Windows 使用 .\gradlew.bat）
./gradlew :app:testDebugUnitTest

# 打包 Debug / Release 独立 Zygisk 刷机包（零 APK）
./gradlew :app:assembleZygiskDebug
./gradlew :app:assembleZygiskRelease
```

产物位于 `app/build/outputs/zygisk/protohub-zygisk-v0.2.0-{debug,release}.zip`。首次安装或 `.so` 变更需重启一次；仅更新 Java 逻辑且双 ABI `.so` 哈希一致时，`customize.sh` 自动原子热同步 `dex/classes.dex`，无需重启即可在目标应用下次冷启动时生效。
