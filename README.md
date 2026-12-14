# ProtoHub Zygisk Runtime Container

`protohub-zygisk`（`v0.2.0`）是一个面向 Android 9–17（API 28–37）的**独立、零 ART Hook、零 APK 依赖的多进程 Zygisk 运行时容器**，也是 ProtoHub 端侧协议自动化体系的底层底座。

---

## 项目目标

以独立的零 ART Hook Zygisk 容器为端侧底层，在日常使用手机的过程中，将常用 Android 应用逐步**自动蒸馏为结构化协议接口**，并通过 **MCP（Model Context Protocol）或其他统一工具协议**暴露为可直接调用的工具集，供个人 AI 助手使用。

核心架构边界遵循「端侧宿主轻薄、控制与分析在进程外」：
- **宿主进程内（Zygisk 容器）**：仅承担极低开销的只读网络栈探测采集与轻量协议执行桥（弱引用登记并复用宿主原生网络客户端与会话上下文），不在宿主进程内运行 MCP 服务端或大模型推理。
- **宿主进程外（控制与分析面）**：承担本地流量轮转存储、AI 自主分析与契约更新，以及标准 MCP / 统一工具协议网关。

---

## 正式开发文档导航

| 文档 | 内容范围 |
| --- | --- |
| [01. 系统架构与技术路线](docs/01-architecture-and-roadmap.md) | 总体目标、端侧/进程外分工、全模块依赖矩阵、线程与锁模型、强弱引用所有权边界、资源预算与故障降级 |
| [02. Native 加载器与 Companion 协议](docs/02-native-loader-and-protocol.md) | `CMakeLists.txt` 约束、`scope.hpp` 语法、Companion 二进制帧与 `sealed memfd` 校验、JNI 移交契约与 `customize.sh`/`action.sh`/`webui.sh` 规格 |
| [03. 网络探测与精准冗余采集规格](docs/03-probes-and-capture-spec.md) | `ObjectGraphScanner`、`DexStaticHolderIndexer`、`ChainProxySupport`、`WeakIdentitySet`、JSSE TLS（HTTP/1.1+HTTP/2）/OkHttp/Retrofit/TTNet/MTOP 多平面探测器、跨层去重、噪音过滤与完整 NDJSON 逐字段 Schema |
| [04. 宿主执行桥、离线蒸馏与网关接入](docs/04-host-bridge-and-distillation.md) | `HostClientRegistry`、`OkHttpProtocolExecutor`/`MtopProtocolExecutor`、`tools/distill_ndjson.py` 规则、MCP 网关协作与新增协议栈扩展指南 |
| [05. 构建、测试与真机联调手册](docs/05-build-test-and-dev-guide.md) | 外部构建机环境、Gradle/C++/Python/Shell/JS 验证命令、SukiSU Ultra 内置 WebUI 使用、刷入配置、免重启热更、拉取蒸馏实操与排障清单 |

---

## 整体技术路线

```text
日常使用常用 App ──► Zygisk 零 ART Hook 多平面静默探测（JSSE TLS HTTP/1.1+HTTP/2 通用兜底 + OkHttp / Retrofit / TTNet / MTOP 责任链）
                          │
                          ▼  （热路径噪音过滤 + 跨层去重 + 精准冗余采样 + 初期 Demo 不做脱敏保留原始报文）
                 本地受控轮转原始 NDJSON（宿主私有目录 capture-*.jsonl，单文件与总容量硬上限自动淘汰）
                          │
                          ▼  （离线 tools/distill_ndjson.py 确定性归约 + AI 自主语义精炼与漂移自更新）
               声明式协议契约 & 工具定义 ──► 进程外 MCP / 统一工具网关 ──► 个人 AI 助手调用
                                                        │
                                                        ▼（按需本地 IPC 调度）
                                            宿主内轻量协议执行桥（弱引用复用宿主原生客户端与会话上下文）
```

1. **端侧通用容器底座与内置 WebUI**：Zygisk API v5、`scope.hpp` 严格白名单校验、活跃目录单真源快照读取、`sealed memfd` + `SCM_RIGHTS`、移交后立即 `dlclose`、同 `.so` 哈希免重启 DEX/WebUI 热更新，以及完全离线的 SukiSU Ultra / KernelSU / APatch 内置 WebUI（`webroot/` + `webui.sh`）。
2. **多平面零 ART Hook 静默探测**：
   - **通用 JSSE TLS 兜底平面**：在 `ZygiskEntry.onZygiskLoad()` 早期安装严格 Fail-Open 的优先级 1 `ProtoHubJSSE` Provider 并包装 `HttpsURLConnection` 默认工厂，内置纯 Java HTTP/1.1 与 HTTP/2 + RFC 7541 HPACK 明文流解析器，配合 64 条冷启缓冲与 `CaptureObservationScope` + `CapturePipeline` 跨层去重，零调优覆盖标准/混淆/临时客户端；
   - **高层框架责任链平面**：结合 `DexStaticHolderIndexer`（APK/DEX 二进制静态持有索引与 `/proc/self/maps`+`/proc/self/mem` 三布局解包 DEX 重构）、`ObjectGraphScanner`、`ChainProxySupport` 与增量多 Activity 补扫，原生适配 OkHttp（含 R8 混淆）、Retrofit、ByteDance TTNet 与 MTOP 过滤链。
3. **精准冗余与低功耗采集**：热路径零正则剔除静态资源、埋点心跳与超限包；`PreciseRedundancySampler` 合并跨层重复观测，按归一化端点与 FNV-1a JSON 结构指纹保留有限对照样本，并为非 2xx 错误与新结构变体预留独立槽位；单线程阻塞休眠异步落盘 `.jsonl`。
4. **省电 `auth_only` 模式、早丢弃与被动鉴权快照**：`Http1StreamParser`/`Http2StreamParser` 在请求/响应头解析完成后立即零分配跳过媒体/二进制与已沉淀响应体；通过 `<captureDir>/settled_endpoints.txt`（支持 `full`/`auth_only`/`errors_only` 免重启热切换）可在日常使用时切入 `auth_only` 省电态（JSSE 透传或仅头保鲜、跳过冗余补扫与 `.jsonl` 写盘），同时通过 `AuthSnapshotVault`（`auth_snapshot.json`）持续刷新会话与版本参数；`webui.sh sync-settled` 自动保留模式指令并对齐 FUSE/SELinux 标签。
5. **零 UI 无头唤醒、宿主执行桥与统一 CLI / MCP 服务端**：端侧 `bridge/` 提供弱引用 + Host 亲和客户端注册表、OkHttp/MTOP 反射执行底座与 `127.0.0.1` 鉴权回环桥 `HostBridgeServer`；进程外提供 `tools/distill_ndjson.py`（自动标注可选分页提示）、`tools/response_formatter.py`、统一 CLI `tools/protohub_cli.py`（内置 HTTP Keep-Alive 连接池、`page_parallel`/`cursor_sequential`/`none` 分页、可选 `transport` 429 自适应降并发、`probe-pagination` 实测调优、默认快照优先执行与按需 `webui.sh wake-headless`/`stop-headless` 零 UI 签名刷新，并自动兼容 Linux chroot `nsenter`）及零依赖 stdio MCP 服务端 `tools/protohub_mcp.py`。

---

## 目录结构

```text
protohub-zygisk/
├── README.md
├── docs/
│   ├── 01-architecture-and-roadmap.md          # 系统架构、线程/引用模型与资源预算
│   ├── 02-native-loader-and-protocol.md        # Native 加载器、scope.hpp 与 Companion 协议
│   ├── 03-probes-and-capture-spec.md           # 零 ART Hook 探测器、精准冗余与 NDJSON Schema
│   ├── 04-host-bridge-and-distillation.md      # 宿主执行桥、离线蒸馏与扩展指南
│   └── 05-build-test-and-dev-guide.md          # 构建、测试、真机部署与排障手册
├── app/
│   ├── build.gradle.kts                        # SingleArtifact.AAR 提取 -> d8 单 DEX -> Zygisk ZIP
│   ├── proguard-rules.pro                      # R8 保留规则
│   └── src/
│       ├── main/
│       │   ├── cpp/                            # CMakeLists.txt, zygisk.hpp, scope.hpp, zygisk_entry.cpp
│       │   └── java/com/protohub/zygisk/
│       │       ├── ZygiskEntry.java            # Native 移交入口与 Application 就绪等待
│       │       ├── RuntimeBootstrap.java       # 插件调度与 Application 替换重绑
│       │       ├── runtime/                    # HostPlugin, PluginRegistry, ChainProxySupport, ObjectGraphScanner, DexStaticHolderIndexer, WeakIdentitySet, RuntimeLogger
│       │       ├── probe/                      # NetworkProbe, TrafficProbePlugin, OkHttp/Retrofit/ByteDanceTtnet/Mtop/JsseTlsNetworkProbe + tls/ (HTTP/1.1, HTTP/2, HPACK)
│       │       ├── capture/                    # CaptureObservationScope, SettledEndpointRegistry, AuthSnapshotVault, TrafficNoiseFilter, EndpointNormalizer, PreciseRedundancySampler, PageContextTracker, RotatingNdjsonWriter, CapturePipeline
│       │       ├── bridge/                     # HostClientRegistry, HostBridgeServer, ProtocolRequest/Response, Composite/OkHttp/MtopProtocolExecutor
│       │       └── sample/                     # SampleNoopPlugin
│       └── test/
│           ├── cpp/scope_test.cpp              # C++ 作用域解析离线单测
│           └── java/com/protohub/zygisk/       # 13 组离线 JUnit 4 单元测试
├── tools/
│   ├── distill_ndjson.py                       # 纯标准库进程外 NDJSON 契约蒸馏工具
│   ├── response_formatter.py                   # 声明式响应裁剪与 Markdown/JSON 格式化引擎
│   ├── protohub_cli.py                         # 统一管理、蒸馏、同步与工具调用 CLI（附 tools/protohub）
│   ├── protohub_mcp.py                         # 零依赖标准 MCP JSON-RPC 2.0 stdio 服务端
│   └── tests/                                  # 4 组离线 Python 单元测试
└── zygisk-module/                              # module.prop, scope.conf, customize.sh, action.sh, webui.sh, webroot/, META-INF/
```

---

## 快速验证命令

```bash
# 1. 外部构建机：运行全部 Java JUnit 4 离线单测并打包零 APK Zygisk 刷机包
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleZygiskDebug
.\gradlew.bat :app:assembleZygiskRelease

# 2. 离线 Python 单元测试、Shell 与 WebUI JS 静态语法检查
python3 -B -m unittest discover -s tools/tests -v
sh -n zygisk-module/customize.sh && sh -n zygisk-module/action.sh && sh -n zygisk-module/webui.sh && sh -n zygisk-module/META-INF/com/google/android/update-binary
node --check zygisk-module/webroot/app.js
```

完整构建环境、C++ 单测、真机刷入、免重启热更与拉取蒸馏实操请参阅 [docs/05-build-test-and-dev-guide.md](docs/05-build-test-and-dev-guide.md)。
