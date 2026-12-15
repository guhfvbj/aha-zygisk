# AHA — Agents Harness Apps

> **Your apps become your agent's abilities.**  
> **你的应用，成为智能体的能力。**

**AHA**（仓库：[`guhfvbj/aha-zygisk`](https://github.com/guhfvbj/aha-zygisk)，当前版本 `v0.2.0`）是一套面向 Android 9–17（API 28–37）的端侧应用协议自动化与能力编排体系。基于独立、零 ART Hook、零 APK 依赖的多进程 Zygisk 运行时容器，在日常使用 Android 应用的过程中将应用网络协议静默沉淀为结构化契约与可直接调用的智能体工具集。

---

## 品牌与模块体系

| 名称 | 定位 | 对应载体 / 标识 |
| --- | --- | --- |
| **AHA** | 主项目（Agents Harness Apps） | 端侧应用能力化整体体系 |
| **AHA Runtime** | Zygisk 运行时容器 | `module.prop`：`id=aha_zygisk`，`name=AHA Runtime`，`author=AHA` |
| **AHA Distiller** | 协议蒸馏引擎 | `tools/distill_ndjson.py`（`aha.contract.draft.v1`） |
| **AHA Bridge** | 宿主执行桥 | `com.aha.zygisk.bridge.*`（`HostBridgeServer` / `CompositeProtocolExecutor`） |
| **AHA MCP** | 标准 MCP 服务端 | `tools/aha_mcp.py`（`SERVER_NAME = "aha-mcp"`，暴露 `aha_*` 元工具与已沉淀应用工具） |
| **AHA Console** | WebUI 管理面板 | `webui-src/` → `zygisk-module/webroot/` + `zygisk-module/webui.sh` |
| **`aha`** | 统一命令行工具 | `tools/aha`、`tools/aha_cli.py` |
| **`aha-zygisk`** | GitHub 仓库 | `https://github.com/guhfvbj/aha-zygisk` |

---

## 核心架构边界

整体设计遵循「端侧宿主轻薄、控制与分析在进程外」：
- **宿主进程内（AHA Runtime / AHA Bridge）**：仅承担极低开销的只读网络栈观测采集、被动鉴权快照保鲜与轻量协议执行桥（弱引用登记并复用宿主原生网络客户端与会话上下文），不在宿主进程内运行 MCP 服务端或大模型推理。
- **宿主进程外（AHA Distiller / `aha` CLI / AHA MCP / AHA Console）**：承担本地流量轮转检视、确定性契约蒸馏、样本池离线格式精炼、分页探测调优与标准 MCP / CLI 能力暴露。

```text
日常使用常用 App ──► AHA Runtime 零 ART Hook 多进程静默探测（JSSE TLS HTTP/1.1+HTTP/2 通用兜底 + OkHttp / Retrofit / TTNet / MTOP + 通用 JsBridge / RPC 队列探针框架）
                          │  （另支持 aha import-capture 外部 HAR / mitm-jsonl 零 Hook 导入）
                          ▼  （热路径噪音过滤 + 二进制/Protobuf 按策略放行 + 跨进程文件锁 + 精准冗余采样 + 跨重启单调完整度索引）
                 本地受控轮转原始 NDJSON（按进程分片 capture[-<procTag>]-<ts>-<seq>.jsonl，支持 sub_app_id 子应用维度隔离）
                          │
                          ▼  （AHA Distiller tools/distill_ndjson.py + 无 Schema Protobuf 解包 + 样本池离线精炼）
               声明式协议契约 & 工具定义 ──► AHA MCP / aha CLI ──► 个人 AI 智能体调用
                                                    │
                                                    ▼（子应用/主机快照优先，按需无头唤醒 + 多进程回环桥路由）
                                        AHA Bridge 多进程宿主执行桥（弱引用复用宿主原生 HTTP / MTOP / RPC 客户端与会话上下文）
```

### 核心能力摘要

1. **端侧通用多进程容器底座与 AHA Console**：Zygisk API v5、`scope.hpp` 严格白名单与子进程末尾前缀通配（`pkg:*` / `pkg:prefix*`）、活跃目录单真源快照读取、`sealed memfd` + `SCM_RIGHTS`（含 SELinux 内联流与模块目录兜底）、移交后立即 `dlclose`、同 `.so` 哈希免重启 DEX/Console 热更新，以及完全离线的 SukiSU Ultra / KernelSU / APatch 内置管理面板（`AHA Console`）。
2. **多平面零 ART Hook 静默探测与可插拔容器/RPC 适配器**：
   - **通用 JSSE TLS 兜底平面**：在 `ZygiskEntry.onZygiskLoad()` 早期安装严格 Fail-Open 的优先级 1 `AhaJSSE`（`AhaJsseProvider`）并包装 `HttpsURLConnection` 默认工厂，内置纯 Java HTTP/1.1 与 HTTP/2 + RFC 7541 HPACK 明文流解析器，配合 64 条冷启缓冲与 `CaptureObservationScope` + `CapturePipeline` 跨层去重，零调优覆盖标准/混淆/临时客户端；
   - **高层框架责任链平面**：结合 `DexStaticHolderIndexer`（APK/DEX 二进制静态持有索引与 `/proc/self/maps`+`/proc/self/mem` 三布局解包 DEX 重构）、`ObjectGraphScanner`、`ChainProxySupport` 与增量多 Activity 补扫，原生适配 OkHttp（含 R8 混淆）、Retrofit、ByteDance TTNet 与 MTOP 过滤链；
   - **通用应用层容器 & RPC 队列观测框架**：提供面向混合/小程序容器的 `GenericJsBridgeProbe`（SPI `JsBridgeAdapter`，内置微信 `:appbrand*` 的 `WeChatAppBrandAdapter`）与面向私有 RPC 队列的 `GenericRpcSceneProbe` + `RpcProtocolExecutor`（SPI `RpcQueueAdapter` + `ReflectiveObjectSerializer`，内置微信 `NetSceneQueue` 只读观测与写操作安全护栏适配器 `WeChatNetSceneAdapter`），无相关运行环境时 O(1) 跳过零额外扫描开销。
3. **多进程安全落盘、子应用隔离与二进制/Protobuf 通用解包**：
   - 子进程采用按进程隔离的 NDJSON 分片名（`capture-<procTag>-<ts>-<seq>.jsonl`）、按进程独立的桥接端点（`.bridge_endpoints/<safe_proc>.json`）以及基于 `CaptureFileLock`（`FileChannel.lock()` + Reload-Merge-AtomicRename）的跨进程安全合并；
   - `CaptureRecord`、`AuthSnapshotVault`、`distill_ndjson.py`、`aha_cli.py` 与 `aha_mcp.py` 全面支持 `sub_app_id` / `sub_app_name` 子应用维度隔离；
   - `CapturePolicyRegistry` 新增 `allow_protobuf` 与 `allow_binary_pattern` 放行规则（有界 Base64 落盘），配合纯标准库无 Schema Protobuf/gRPC 解码器 `tools/protobuf_wire.py` 自动还原字段结构树；
   - `tools/capture_importer.py`（`aha import-capture` / MCP `aha_import_capture`）支持将外部 HAR / `mitm-jsonl` / NDJSON 一键导入为标准 AHA 分片并同步合并 `auth_snapshot.json`。
4. **省电 `auth_only` 模式、早丢弃与被动鉴权快照**：`Http1StreamParser`/`Http2StreamParser` 在请求/响应头解析完成后立即零分配跳过媒体/非放行二进制与已沉淀响应体；通过 `<captureDir>/settled_endpoints.txt`（支持 `full`/`auth_only`/`errors_only` 免重启热切换）可在日常使用时切入 `auth_only` 省电态，同时通过 `AuthSnapshotVault`（`auth_snapshot.json`，含请求头、Cookie、鉴权查询参数及 `sub_apps` 隔离槽）持续保鲜会话与版本信息；`webui.sh sync-settled` 自动保留模式指令并对齐 FUSE/SELinux 标签。
5. **零 UI 无头唤醒、多进程 AHA Bridge、`aha` CLI 与 AHA MCP**：端侧 `bridge/` 提供弱引用 + Host 亲和客户端注册表（含 `RPC_QUEUE`）、OkHttp/MTOP/RPC 反射执行底座与 `127.0.0.1` 鉴权回环桥 `HostBridgeServer`；进程外提供 `tools/distill_ndjson.py`、`tools/protobuf_wire.py`、`tools/capture_importer.py`、`tools/response_formatter.py`、`tools/response_sample_store.py`、统一 CLI `tools/aha` / `tools/aha_cli.py`（支持多进程 `--process` / `target_process` / `sub_app_id` 路由、HTTP Keep-Alive 连接池、`page_parallel`/`cursor_sequential`/`none` 分页、`probe-pagination`、`fetch-media`、`samples`、`import-capture` 与默认快照优先执行）及零依赖 stdio MCP 服务端 `tools/aha_mcp.py`。

---

## 正式开发文档导航

| 文档 | 内容范围 |
| --- | --- |
| [01. 系统架构与技术路线](docs/01-architecture-and-roadmap.md) | 总体目标、端侧/进程外分工、全模块依赖矩阵、线程与锁模型、强弱引用所有权边界、资源预算与故障降级 |
| [02. Native 加载器与 Companion 协议](docs/02-native-loader-and-protocol.md) | `CMakeLists.txt` 约束、`scope.hpp` 语法、Companion 二进制帧（`AHZS`/`AHZI`）与 `sealed memfd` 校验、JNI 移交契约与 `customize.sh`/`action.sh`/`webui.sh` 规格 |
| [03. 网络探测与精准冗余采集规格](docs/03-probes-and-capture-spec.md) | `ObjectGraphScanner`、`DexStaticHolderIndexer`、`ChainProxySupport`、`WeakIdentitySet`、JSSE TLS（`AhaJsseProvider`，HTTP/1.1+HTTP/2）/OkHttp/Retrofit/TTNet/MTOP 多平面探测器、跨层去重、噪音过滤与完整 NDJSON 逐字段 Schema |
| [04. 宿主执行桥、离线蒸馏与网关接入](docs/04-host-bridge-and-distillation.md) | `HostClientRegistry`、`OkHttpProtocolExecutor`/`MtopProtocolExecutor`、`HostBridgeServer`、`tools/distill_ndjson.py`、样本池、AHA MCP 协作与新增协议栈扩展指南 |
| [05. 构建、测试与真机联调手册](docs/05-build-test-and-dev-guide.md) | 外部构建机环境、Gradle/C++/Python/Shell/JS 验证命令、AHA Console 使用、刷入配置、免重启热更、拉取蒸馏实操与排障清单 |

---

## 目录结构

```text
aha-zygisk/
├── README.md
├── docs/
│   ├── 01-architecture-and-roadmap.md          # 系统架构、线程/引用模型与资源预算
│   ├── 02-native-loader-and-protocol.md        # Native 加载器、scope.hpp 与 Companion 协议
│   ├── 03-probes-and-capture-spec.md           # 零 ART Hook 探测器、精准冗余与 NDJSON Schema
│   ├── 04-host-bridge-and-distillation.md      # AHA Bridge、AHA Distiller、AHA MCP 与扩展指南
│   └── 05-build-test-and-dev-guide.md          # 构建、测试、真机部署与排障手册
├── app/
│   ├── build.gradle.kts                        # SingleArtifact.AAR 提取 -> d8 单 DEX -> aha-zygisk ZIP
│   ├── proguard-rules.pro                      # R8 保留规则（com.aha.zygisk.**）
│   └── src/
│       ├── main/
│       │   ├── cpp/                            # CMakeLists.txt, zygisk.hpp, scope.hpp, zygisk_entry.cpp
│       │   └── java/com/aha/zygisk/
│       │       ├── ZygiskEntry.java            # Native 移交入口与 Application 就绪等待
│       │       ├── RuntimeBootstrap.java       # 插件调度与 Application 替换重绑
│       │       ├── runtime/                    # HostPlugin, PluginRegistry, ChainProxySupport, ObjectGraphScanner, DexStaticHolderIndexer, WeakIdentitySet, RuntimeLogger
│       │       ├── probe/                      # NetworkProbe, TrafficProbePlugin, OkHttp/Retrofit/ByteDanceTtnet/Mtop/GenericJsBridge/GenericRpcScene/JsseTlsNetworkProbe + tls/ + jsbridge/ + rpc/
│       │       ├── capture/                    # CaptureFileLock, CaptureObservationScope, CapturedEndpointIndex, CapturePolicyRegistry, SettledEndpointRegistry, AuthSnapshotVault, TrafficNoiseFilter, EndpointNormalizer, PreciseRedundancySampler, PageContextTracker, RotatingNdjsonWriter, CapturePipeline
│       │       ├── bridge/                     # HostClientRegistry, HostBridgeServer, ProtocolRequest/Response, Composite/OkHttp/Mtop/RpcProtocolExecutor
│       │       └── sample/                     # SampleNoopPlugin
│       └── test/
│           ├── cpp/scope_test.cpp              # C++ 作用域解析与后缀通配离线单测
│           └── java/com/aha/zygisk/            # 18 组离线 JUnit 4 单元测试
├── tools/
│   ├── aha                                     # POSIX Shell 便捷入口（调用 tools/aha_cli.py）
│   ├── aha_cli.py                              # 统一管理、导入、蒸馏、同步、样本精炼与多进程工具调用 CLI
│   ├── aha_mcp.py                              # AHA MCP — 零依赖标准 MCP JSON-RPC 2.0 stdio 服务端
│   ├── capture_importer.py                     # 外部抓包导入引擎（HAR / mitm-jsonl / NDJSON -> AHA 分片与快照）
│   ├── distill_ndjson.py                       # AHA Distiller — 纯标准库进程外 NDJSON 契约蒸馏引擎（含子应用分组）
│   ├── protobuf_wire.py                        # 纯标准库无 Schema Protobuf / gRPC 帧解码器
│   ├── response_formatter.py                   # 声明式响应裁剪与 Markdown/JSON 格式化引擎
│   ├── response_sample_store.py                # 有界调用响应样本池与离线格式试跑诊断
│   └── tests/                                  # 7 组离线 Python 单元测试
├── webui-src/                                  # AHA Console Vue 3 + Vite 源码与 Node 单元测试
└── zygisk-module/                              # module.prop, scope.conf, customize.sh, action.sh, webui.sh, webroot/, META-INF/
```

---

## 快速验证命令

```bash
# 1. 外部构建机：运行全部 Java JUnit 4 离线单测并打包零 APK Zygisk 刷机包
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleZygiskDebug
.\gradlew.bat :app:assembleZygiskRelease

# 2. AHA Console 前端单测与打包、离线 Python 单元测试、Shell 与 JS 语法检查
cd webui-src && npm test && npm run build && cd ..
node --check zygisk-module/webroot/app.js
sh -n zygisk-module/webui.sh zygisk-module/action.sh zygisk-module/customize.sh zygisk-module/META-INF/com/google/android/update-binary tools/aha
python3 -B -m unittest discover -s tools/tests -v
```

完整构建环境、C++ 单测、真机刷入、免重启热更与拉取蒸馏实操请参阅 [docs/05-build-test-and-dev-guide.md](docs/05-build-test-and-dev-guide.md)。
