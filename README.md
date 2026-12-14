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
| [03. 网络探测与精准冗余采集规格](docs/03-probes-and-capture-spec.md) | `ObjectGraphScanner`、`ChainProxySupport`、`WeakIdentitySet`、OkHttp/Retrofit/MTOP 探测器、噪音过滤、精准冗余采样状态机与完整 NDJSON 逐字段 Schema |
| [04. 宿主执行桥、离线蒸馏与网关接入](docs/04-host-bridge-and-distillation.md) | `HostClientRegistry`、`OkHttpProtocolExecutor`/`MtopProtocolExecutor`、`tools/distill_ndjson.py` 规则、MCP 网关协作与新增协议栈扩展指南 |
| [05. 构建、测试与真机联调手册](docs/05-build-test-and-dev-guide.md) | 外部构建机环境、Gradle/C++/Python/Shell/JS 验证命令、SukiSU Ultra 内置 WebUI 使用、刷入配置、免重启热更、拉取蒸馏实操与排障清单 |

---

## 整体技术路线

```text
日常使用常用 App ──► Zygisk 零 ART Hook 静默探测（OkHttp / Retrofit / MTOP 纯 Java 责任链 + 非破坏读体）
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
2. **多栈零 ART Hook 静默探测**：基于 `ObjectGraphScanner`（支持有限主机包名静态单例、前台 Activity 弱引用根与 JDK `Proxy` 处理器遍历）、`ChainProxySupport` 与 `WeakIdentitySet`，通过 `TrafficProbePlugin` 统一适配标准及 R8 混淆 OkHttp（泛型/结构识别 `OkHttpClient`/`Interceptor`/`Chain`/`Headers`/`peekBody(long)` 与 `BufferedSource.peek()` 非破坏读体，跳过 `isOneShot`）、Retrofit（含多层 `Call.Factory` 解包）与 MTOP 过滤链，并支持有限次低频延迟补扫与 `HttpGroup` 等自定义扩展。
3. **精准冗余与低功耗采集**：热路径零正则剔除静态资源、埋点心跳与超限包；`PreciseRedundancySampler` 合并跨层重复观测，按归一化端点与 FNV-1a JSON 结构指纹保留有限对照样本，并为非 2xx 错误与新结构变体预留独立槽位；单线程阻塞休眠异步落盘 `.jsonl`。
4. **数据脱敏策略**：初期 Demo 默认使用 `CaptureRecordProcessor.PASSTHROUGH` 保留完整原始报文便于无损分析，后期直接注入自定义处理器即可实现字段脱敏与敏感域过滤。
5. **离线蒸馏与轻量执行桥**：进程外 `tools/distill_ndjson.py` 将原始 `.jsonl` 归约为含参数角色、响应 Schema 树与错误变体的 `protohub.contract.draft.v1` 草案，供 AI 精炼与 MCP 网关暴露；端侧 `bridge/` 提供弱引用客户端注册表与 OkHttp 3/4、MTOP 纯 Java 反射执行底座。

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
│       │       ├── runtime/                    # HostPlugin, PluginRegistry, ChainProxySupport, ObjectGraphScanner, WeakIdentitySet, RuntimeLogger
│       │       ├── probe/                      # NetworkProbe, TrafficProbePlugin, OkHttp/Retrofit/MtopNetworkProbe
│       │       ├── capture/                    # TrafficNoiseFilter, EndpointNormalizer, PreciseRedundancySampler, PageContextTracker, RotatingNdjsonWriter, CapturePipeline
│       │       ├── bridge/                     # HostClientRegistry, ProtocolRequest/Response, Composite/OkHttp/MtopProtocolExecutor
│       │       └── sample/                     # SampleNoopPlugin
│       └── test/
│           ├── cpp/scope_test.cpp              # C++ 作用域解析离线单测
│           └── java/com/protohub/zygisk/       # 7 组离线 JUnit 4 单元测试
├── tools/
│   ├── distill_ndjson.py                       # 纯标准库进程外 NDJSON 契约蒸馏工具
│   └── tests/
│       ├── test_distill_ndjson.py              # NDJSON 蒸馏离线单测
│       └── test_webui_assets.py                # WebUI 静态资产、webui.sh 契约与打包一致性离线测试
└── zygisk-module/                              # module.prop, scope.conf, customize.sh, action.sh, webui.sh, webroot/, META-INF/
```

---

## 快速验证命令

```bash
# 1. 外部构建机：运行全部 7 组 Java JUnit 4 离线单测并打包零 APK Zygisk 刷机包
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleZygiskDebug
.\gradlew.bat :app:assembleZygiskRelease

# 2. 离线 Python 单元测试、Shell 与 WebUI JS 静态语法检查
python3 -B -m unittest discover -s tools/tests -v
sh -n zygisk-module/customize.sh && sh -n zygisk-module/action.sh && sh -n zygisk-module/webui.sh && sh -n zygisk-module/META-INF/com/google/android/update-binary
node --check zygisk-module/webroot/app.js
```

完整构建环境、C++ 单测、真机刷入、免重启热更与拉取蒸馏实操请参阅 [docs/05-build-test-and-dev-guide.md](docs/05-build-test-and-dev-guide.md)。
